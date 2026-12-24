package com.talim.ai;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Full-capability Android AccessibilityService providing:
 * 1. Compact, indexed screen-reading of any active app (with password masking).
 * 2. Separate Screen Reading vs Screen Control readiness diagnostics.
 * 3. Multimodal screenshot capture on Android 11+ (API 30+).
 * 4. Real node click (ACTION_CLICK -> gesture fallback), scroll (ACTION_SCROLL -> swipe fallback),
 *    text input (ACTION_SET_TEXT -> paste fallback, password fields blocked), and global actions.
 * 5. Sensitive-screen guard pausing auto-actions on OTP, payment/UPI, banking, and password screens.
 */
public class TalimAccessibilityService extends AccessibilityService {
    private static final String TAG = "TalimAccessibility";
    private static final int MAX_NODES = 120;
    private static final int MAX_TEXT_LEN = 120;

    private static final String[] SENSITIVE_PACKAGES = {
            "net.one97.paytm", "com.phonepe.app", "com.google.android.apps.nbu.paisa.user",
            "in.org.npci.upiapp", "com.sbi.", "com.icicibank.", "com.snapwork.hdfc",
            "com.axis.mobile", "com.msf.kbank", "com.paypal.", "com.amazon.mShop"
    };

    private static final String[] SENSITIVE_TEXT_HINTS = {
            "enter otp", "one time password", "one-time password", "verification code",
            "upi pin", "enter pin", "enter password", "cvv", "card number",
            "confirm payment", "proceed to pay", "send money", "pay now",
            "bank transfer", "netbanking", "delete account", "factory reset",
            "erase all data", "disable accessibility", "uninstall"
    };

    private static volatile TalimAccessibilityService instance;
    private static volatile String lastPackage = "";
    private static volatile String lastClass = "";
    private static volatile long lastUpdateMs = 0L;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService bgExecutor = Executors.newSingleThreadExecutor();
    private volatile List<ScreenElement> lastSnapshot = Collections.emptyList();

    public static class ScreenElement {
        public final int index;
        public final String text;
        public final String contentDesc;
        public final String viewId;
        public final String className;
        public final String packageName;
        public final boolean clickable;
        public final boolean editable;
        public final boolean scrollable;
        public final boolean checked;
        public final boolean isPassword;
        public final Rect bounds;

        public ScreenElement(
                int index, String text, String contentDesc, String viewId, String className,
                String packageName, boolean clickable, boolean editable, boolean scrollable,
                boolean checked, boolean isPassword, Rect bounds
        ) {
            this.index = index;
            this.text = text;
            this.contentDesc = contentDesc;
            this.viewId = viewId;
            this.className = className;
            this.packageName = packageName;
            this.clickable = clickable;
            this.editable = editable;
            this.scrollable = scrollable;
            this.checked = checked;
            this.isPassword = isPassword;
            this.bounds = new Rect(bounds);
        }

        public String bestLabel() {
            if (!text.isEmpty()) return text;
            if (!contentDesc.isEmpty()) return contentDesc;
            return "";
        }

        public int centerX() { return bounds.centerX(); }
        public int centerY() { return bounds.centerY(); }

        public String shortClass() {
            if (className.isEmpty()) return "View";
            int dot = className.lastIndexOf('.');
            return dot >= 0 ? className.substring(dot + 1) : className;
        }

        public String shortId() {
            if (viewId.isEmpty()) return "";
            int slash = viewId.indexOf(":id/");
            return slash >= 0 ? viewId.substring(slash + 4) : viewId;
        }

        public JSONObject toJson() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("i", index);
                if (!text.isEmpty()) obj.put("t", text);
                if (!contentDesc.isEmpty() && !contentDesc.equals(text)) obj.put("d", contentDesc);
                String sid = shortId();
                if (!sid.isEmpty()) obj.put("id", sid);
                obj.put("c", shortClass());
                obj.put("x", centerX());
                obj.put("y", centerY());
                String flags = (clickable ? "K" : "") + (editable ? "E" : "") + (scrollable ? "S" : "") + (checked ? "C" : "") + (isPassword ? "P" : "");
                if (!flags.isEmpty()) obj.put("f", flags);
            } catch (Exception ignored) {}
            return obj;
        }
    }

    public static class ScreenSnapshot {
        public final String packageName;
        public final String activityClass;
        public final int width;
        public final int height;
        public final List<ScreenElement> elements;
        public final String compactText;
        public final boolean sensitive;
        public final String sensitiveReason;

        public ScreenSnapshot(String pkg, String cls, int w, int h, List<ScreenElement> els, String compact, boolean sensitive, String sensitiveReason) {
            this.packageName = pkg;
            this.activityClass = cls;
            this.width = w;
            this.height = h;
            this.elements = els;
            this.compactText = compact;
            this.sensitive = sensitive;
            this.sensitiveReason = sensitiveReason;
        }

        public JSONObject toJson() {
            JSONObject root = new JSONObject();
            try {
                root.put("package", packageName);
                root.put("activity", activityClass);
                root.put("screen", width + "x" + height);
                root.put("elementCount", elements.size());
                root.put("sensitive", sensitive);
                root.put("sensitiveReason", sensitiveReason);
                root.put("summary", compactText);
                JSONArray arr = new JSONArray();
                for (ScreenElement el : elements) arr.put(el.toJson());
                root.put("elements", arr);
            } catch (Exception ignored) {}
            return root;
        }
    }

    public static class SensitiveCheck {
        public final boolean sensitive;
        public final String reason;

        public SensitiveCheck(boolean sensitive, String reason) {
            this.sensitive = sensitive;
            this.reason = reason == null ? "" : reason;
        }
    }

    public static class ActionResult {
        public final boolean ok;
        public final String method;
        public final String reason;
        public final boolean sensitiveBlocked;

        public ActionResult(boolean ok, String method, String reason, boolean sensitiveBlocked) {
            this.ok = ok;
            this.method = method == null ? "" : method;
            this.reason = reason == null ? "" : reason;
            this.sensitiveBlocked = sensitiveBlocked;
        }

        public JSONObject toJson(String action) {
            JSONObject o = new JSONObject();
            try {
                o.put("ok", ok);
                o.put("action", action == null ? "" : action);
                o.put("method", method);
                o.put("reason", reason);
                o.put("sensitiveBlocked", sensitiveBlocked);
            } catch (Exception ignored) {}
            return o;
        }
    }

    public static TalimAccessibilityService getInstance() { return instance; }
    public static boolean isRunning() { return instance != null; }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        Log.i(TAG, "TalimAccessibilityService connected (live)");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        CharSequence pkg = event.getPackageName();
        CharSequence cls = event.getClassName();
        if (pkg != null && pkg.length() > 0) {
            String p = pkg.toString();
            if (!p.equals(getPackageName()) || event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                lastPackage = p;
                if (cls != null) lastClass = cls.toString();
                lastUpdateMs = System.currentTimeMillis();
            }
        }
    }

    @Override public void onInterrupt() { Log.w(TAG, "TalimAccessibilityService interrupted"); }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (instance == this) instance = null;
        bgExecutor.shutdownNow();
    }

    public boolean hasCapability(int capFlag) {
        AccessibilityServiceInfo info = getServiceInfo();
        return info != null && (info.getCapabilities() & capFlag) != 0;
    }

    /**
     * Separate live readiness report for Screen Reading vs Screen Control,
     * explaining exact failure reasons when reading works but control is blocked/paused.
     */
    public static JSONObject getCapabilitiesReport(DeviceController device) {
        JSONObject root = new JSONObject();
        JSONObject reading = new JSONObject();
        JSONObject control = new JSONObject();
        try {
            boolean enabledInSettings = device != null && device.isAccessibilityEnabledInSettings();
            TalimAccessibilityService svc = instance;
            if (svc == null) {
                String why = enabledInSettings
                        ? "Enabled in Settings, but service instance is not connected yet (toggle OFF/ON or allow restricted settings)."
                        : "Accessibility service is turned OFF in Android Settings.";
                reading.put("ready", false);
                reading.put("status", enabledInSettings ? "Disconnected" : "OFF");
                reading.put("reason", why);
                control.put("ready", false);
                control.put("status", enabledInSettings ? "Disconnected" : "OFF");
                control.put("reason", why);
                root.put("enabledInSettings", enabledInSettings);
                root.put("serviceConnected", false);
                root.put("sensitive", false);
                root.put("sensitiveReason", "");
                root.put("reading", reading);
                root.put("control", control);
                return root;
            }

            boolean canRead = svc.hasCapability(AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT);
            boolean canGestures = svc.hasCapability(AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES);
            boolean canShot = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                    && svc.hasCapability(AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT);

            ScreenSnapshot snap = svc.captureScreenSnapshot();
            if (!canRead) {
                reading.put("ready", false);
                reading.put("status", "Blocked");
                reading.put("reason", "CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT not granted.");
            } else if (snap.elements.isEmpty()) {
                reading.put("ready", false);
                reading.put("status", "Empty Window");
                reading.put("reason", "Active window returned 0 nodes (DRM/protected screen or lock screen).");
            } else {
                reading.put("ready", true);
                reading.put("status", "Ready");
                reading.put("reason", "Live window readable (" + snap.elements.size() + " elements in " + snap.packageName + ")");
            }

            if (!canGestures) {
                control.put("ready", false);
                control.put("status", "Blocked");
                control.put("reason", "Gesture capability missing — re-enable Accessibility service.");
            } else if (snap.sensitive) {
                control.put("ready", false);
                control.put("status", "Paused (Guard)");
                control.put("reason", "Sensitive screen guard active: " + snap.sensitiveReason);
            } else if (snap.elements.isEmpty()) {
                control.put("ready", false);
                control.put("status", "Limited");
                control.put("reason", "Screen tree empty (protected window); global actions still work.");
            } else {
                control.put("ready", true);
                control.put("status", "Ready");
                control.put("reason", "Node clicks, scroll, typing & gestures active" + (canShot ? " + Screenshot" : ""));
            }

            root.put("enabledInSettings", true);
            root.put("serviceConnected", true);
            root.put("activePackage", snap.packageName);
            root.put("elementCount", snap.elements.size());
            root.put("screenshotCapable", canShot);
            root.put("sensitive", snap.sensitive);
            root.put("sensitiveReason", snap.sensitiveReason);
            root.put("reading", reading);
            root.put("control", control);
        } catch (Throwable t) {
            try {
                reading.put("ready", false); reading.put("status", "Error"); reading.put("reason", t.getMessage());
                control.put("ready", false); control.put("status", "Error"); control.put("reason", t.getMessage());
                root.put("serviceConnected", false);
                root.put("reading", reading);
                root.put("control", control);
            } catch (Exception ignored) {}
        }
        return root;
    }

    public DisplayMetrics getRealDisplayMetrics() {
        DisplayMetrics dm = new DisplayMetrics();
        WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        if (wm != null) {
            wm.getDefaultDisplay().getRealMetrics(dm);
        } else {
            dm.widthPixels = 1080;
            dm.heightPixels = 2400;
        }
        return dm;
    }

    /**
     * Reads the active screen (plus dialogs/sheets) into a compact indexed map with password masking
     * and live sensitive-screen guard classification.
     */
    public ScreenSnapshot captureScreenSnapshot() {
        DisplayMetrics dm = getRealDisplayMetrics();
        List<ScreenElement> elements = new ArrayList<>();
        String activePkg = lastPackage;

        List<AccessibilityNodeInfo> roots = new ArrayList<>();
        try {
            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows != null && !windows.isEmpty()) {
                for (AccessibilityWindowInfo win : windows) {
                    if (win == null) continue;
                    int type = win.getType();
                    if (type == AccessibilityWindowInfo.TYPE_SYSTEM) continue;
                    AccessibilityNodeInfo r = win.getRoot();
                    if (r == null) continue;
                    String pkg = r.getPackageName() != null ? r.getPackageName().toString() : "";
                    if (pkg.equals(getPackageName()) && windows.size() > 1 && type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                        continue;
                    }
                    if (win.isActive() && !pkg.isEmpty()) activePkg = pkg;
                    roots.add(r);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "getWindows fallback: " + t.getMessage());
        }

        if (roots.isEmpty()) {
            AccessibilityNodeInfo active = getRootInActiveWindow();
            if (active != null) {
                if (active.getPackageName() != null) activePkg = active.getPackageName().toString();
                roots.add(active);
            }
        }

        for (AccessibilityNodeInfo root : roots) {
            traverseNode(root, elements, dm.widthPixels, dm.heightPixels, 0);
            if (elements.size() >= MAX_NODES) break;
        }

        lastSnapshot = elements;
        SensitiveCheck sc = detectSensitiveScreen(activePkg, elements);

        StringBuilder sb = new StringBuilder();
        sb.append("App: ").append(activePkg.isEmpty() ? "unknown" : activePkg)
                .append(" (").append(dm.widthPixels).append("x").append(dm.heightPixels).append(")");
        if (sc.sensitive) sb.append(" [SENSITIVE: ").append(sc.reason).append(']');
        sb.append('\n');
        for (ScreenElement el : elements) {
            sb.append('[').append(el.index).append("] ").append(el.shortClass());
            String label = el.bestLabel();
            if (!label.isEmpty()) sb.append(" \"").append(label.replace('\n', ' ')).append('"');
            String flags = (el.clickable ? " click" : "")
                    + (el.editable ? " input" : "")
                    + (el.scrollable ? " scroll" : "")
                    + (el.checked ? " checked" : "")
                    + (el.isPassword ? " password" : "");
            if (!flags.isEmpty()) sb.append(" {").append(flags.trim()).append('}');
            sb.append(" @(").append(el.centerX()).append(',').append(el.centerY()).append(")\n");
        }
        return new ScreenSnapshot(activePkg, lastClass, dm.widthPixels, dm.heightPixels, elements, sb.toString().trim(), sc.sensitive, sc.reason);
    }

    public static SensitiveCheck detectSensitiveScreen(ScreenSnapshot snap) {
        if (snap == null) return new SensitiveCheck(false, "");
        return detectSensitiveScreen(snap.packageName, snap.elements);
    }

    public static SensitiveCheck detectSensitiveScreen(String pkg, List<ScreenElement> elements) {
        String p = pkg == null ? "" : pkg.toLowerCase(Locale.ROOT);
        for (String sp : SENSITIVE_PACKAGES) {
            if (p.contains(sp)) {
                return new SensitiveCheck(true, "Payment/Banking app detected (" + pkg + ")");
            }
        }
        boolean hasPassword = false;
        StringBuilder corpus = new StringBuilder();
        if (elements != null) {
            for (ScreenElement el : elements) {
                if (el.isPassword) hasPassword = true;
                if (!el.text.isEmpty()) corpus.append(' ').append(el.text.toLowerCase(Locale.ROOT));
                if (!el.contentDesc.isEmpty()) corpus.append(' ').append(el.contentDesc.toLowerCase(Locale.ROOT));
            }
        }
        if (hasPassword) return new SensitiveCheck(true, "Password input field visible on screen");
        String textAll = corpus.toString();
        for (String kw : SENSITIVE_TEXT_HINTS) {
            if (textAll.contains(kw)) {
                return new SensitiveCheck(true, "Sensitive prompt detected (\"" + kw + "\")");
            }
        }
        return new SensitiveCheck(false, "");
    }

    private void traverseNode(AccessibilityNodeInfo node, List<ScreenElement> out, int screenW, int screenH, int depth) {
        if (node == null || out.size() >= MAX_NODES || depth > 28) return;
        if (!node.isVisibleToUser()) return;

        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        boolean onScreen = bounds.width() > 4 && bounds.height() > 4
                && bounds.right > 0 && bounds.bottom > 0
                && bounds.left < screenW && bounds.top < screenH;

        boolean isPass = node.isPassword();
        String rawText = node.getText() != null ? node.getText().toString().trim() : "";
        String text = isPass && !rawText.isEmpty() ? "••••••••" : truncate(rawText, MAX_TEXT_LEN);
        String desc = node.getContentDescription() != null ? truncate(node.getContentDescription().toString().trim(), MAX_TEXT_LEN) : "";
        String vid = node.getViewIdResourceName() != null ? node.getViewIdResourceName() : "";
        String cls = node.getClassName() != null ? node.getClassName().toString() : "";
        String pkg = node.getPackageName() != null ? node.getPackageName().toString() : "";

        boolean clickable = node.isClickable() || node.isCheckable();
        boolean editable = node.isEditable();
        boolean scrollable = node.isScrollable();
        boolean checked = node.isChecked();

        if (onScreen && (!text.isEmpty() || !desc.isEmpty() || clickable || editable || scrollable || isPass)) {
            out.add(new ScreenElement(
                    out.size(), text, desc, vid, cls, pkg,
                    clickable, editable, scrollable, checked, isPass, bounds
            ));
        }

        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                try {
                    traverseNode(child, out, screenW, screenH, depth + 1);
                } finally {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        try { child.recycle(); } catch (Throwable ignored) {}
                    }
                }
            }
            if (out.size() >= MAX_NODES) break;
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    public String captureScreenshotBase64(int maxWidth, int jpegQuality) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null;
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> result = new AtomicReference<>(null);
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, bgExecutor, new TakeScreenshotCallback() {
                @Override
                public void onSuccess(ScreenshotResult screenshot) {
                    Bitmap hw = null, sw = null, scaled = null;
                    try {
                        hw = Bitmap.wrapHardwareBuffer(screenshot.getHardwareBuffer(), screenshot.getColorSpace());
                        if (hw != null) {
                            sw = hw.copy(Bitmap.Config.ARGB_8888, false);
                            int w = sw.getWidth(), h = sw.getHeight();
                            scaled = (w > maxWidth && maxWidth > 0)
                                    ? Bitmap.createScaledBitmap(sw, maxWidth, Math.max(1, (int) ((long) h * maxWidth / w)), true)
                                    : sw;
                            ByteArrayOutputStream baos = new ByteArrayOutputStream();
                            scaled.compress(Bitmap.CompressFormat.JPEG, Math.max(30, Math.min(90, jpegQuality)), baos);
                            result.set(Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP));
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "Screenshot encode error: " + t.getMessage());
                    } finally {
                        try { screenshot.getHardwareBuffer().close(); } catch (Throwable ignored) {}
                        if (scaled != null && scaled != sw) scaled.recycle();
                        if (sw != null) sw.recycle();
                        if (hw != null) hw.recycle();
                        latch.countDown();
                    }
                }

                @Override
                public void onFailure(int errorCode) {
                    Log.w(TAG, "takeScreenshot failed with code=" + errorCode);
                    latch.countDown();
                }
            });
            latch.await(3, TimeUnit.SECONDS);
        } catch (Throwable t) {
            Log.w(TAG, "captureScreenshotBase64 error: " + t.getMessage());
        }
        return result.get();
    }

    // =========================================================================
    // NODE ACTIONS (PRIMARY) + GESTURES (FALLBACK)
    // =========================================================================

    public ActionResult clickNodeByIndexDetailed(int index) {
        List<ScreenElement> snap = lastSnapshot;
        if (index < 0 || index >= snap.size()) {
            return new ActionResult(false, "none", "Node index " + index + " out of range (size=" + snap.size() + ")", false);
        }
        ScreenElement el = snap.get(index);
        if (el.isPassword) {
            return new ActionResult(false, "guard", "Blocked tap on password field", true);
        }
        // Try real ACTION_CLICK on matching AccessibilityNodeInfo first
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null) {
            AccessibilityNodeInfo node = findNodeByBoundsAndLabel(root, el.bounds, el.bestLabel());
            if (tryPerformClickUpwards(node)) {
                return new ActionResult(true, "ACTION_CLICK", "Clicked node [" + index + "] " + el.bestLabel(), false);
            }
        }
        boolean tapped = tap(el.centerX(), el.centerY());
        return new ActionResult(tapped, "dispatchGesture", tapped ? "Tapped @(" + el.centerX() + "," + el.centerY() + ")" : "Gesture cancelled", false);
    }

    public ActionResult clickNodeByTextDetailed(String query) {
        if (query == null || query.trim().isEmpty()) {
            return new ActionResult(false, "none", "Empty click query", false);
        }
        String q = query.trim().toLowerCase(Locale.ROOT);
        ScreenSnapshot snap = captureScreenSnapshot();
        ScreenElement exact = null, partial = null;
        for (ScreenElement el : snap.elements) {
            String t = el.text.toLowerCase(Locale.ROOT);
            String d = el.contentDesc.toLowerCase(Locale.ROOT);
            if (t.equals(q) || d.equals(q)) { exact = el; break; }
            if (partial == null && (t.contains(q) || d.contains(q))) partial = el;
        }
        ScreenElement target = exact != null ? exact : partial;
        if (target == null) {
            return new ActionResult(false, "none", "Element '" + query + "' not found on screen", false);
        }
        return clickNodeByIndexDetailed(target.index);
    }

    private AccessibilityNodeInfo findNodeByBoundsAndLabel(AccessibilityNodeInfo node, Rect targetBounds, String label) {
        if (node == null) return null;
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        if (r.equals(targetBounds)) {
            String nt = node.getText() != null ? node.getText().toString().trim() : "";
            String nd = node.getContentDescription() != null ? node.getContentDescription().toString().trim() : "";
            if (label.isEmpty() || label.equals(nt) || label.equals(nd)) return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            AccessibilityNodeInfo found = findNodeByBoundsAndLabel(child, targetBounds, label);
            if (found != null) return found;
        }
        return null;
    }

    private boolean tryPerformClickUpwards(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo cur = node;
        int hops = 0;
        while (cur != null && hops < 5) {
            if (cur.isClickable()) {
                return cur.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            }
            cur = cur.getParent();
            hops++;
        }
        return false;
    }

    public ActionResult scrollNodeOrGestureDetailed(String direction) {
        String dir = direction == null ? "down" : direction.trim().toLowerCase(Locale.ROOT);
        if (dir.equals("down") || dir.equals("up")) {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null) {
                AccessibilityNodeInfo scroller = findFirstScrollable(root);
                if (scroller != null) {
                    int act = dir.equals("down")
                            ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                            : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
                    if (scroller.performAction(act)) {
                        return new ActionResult(true, "ACTION_SCROLL", "Scrolled " + dir, false);
                    }
                }
            }
        }
        boolean ok;
        switch (dir) {
            case "up": ok = scrollUp(); break;
            case "left": ok = scrollLeft(); break;
            case "right": ok = scrollRight(); break;
            default: ok = scrollDown(); break;
        }
        return new ActionResult(ok, "dispatchGesture", ok ? "Swiped " + dir : "Scroll gesture failed", false);
    }

    private AccessibilityNodeInfo findFirstScrollable(AccessibilityNodeInfo node) {
        if (node == null) return null;
        if (node.isScrollable() && node.isVisibleToUser()) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo found = findFirstScrollable(node.getChild(i));
            if (found != null) return found;
        }
        return null;
    }

    public ActionResult typeIntoNodeDetailed(int index, String text) {
        List<ScreenElement> snap = lastSnapshot;
        if (index >= 0 && index < snap.size()) {
            ScreenElement el = snap.get(index);
            if (el.isPassword) {
                return new ActionResult(false, "guard", "Password field blocked by sensitive-screen guard", true);
            }
            tap(el.centerX(), el.centerY());
            try { Thread.sleep(160); } catch (InterruptedException ignored) {}
        }
        return typeIntoFocusedDetailed(text);
    }

    public ActionResult typeIntoFocusedDetailed(String text) {
        if (text == null) return new ActionResult(false, "none", "Null text", false);
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return new ActionResult(false, "none", "No active window", false);

        AccessibilityNodeInfo target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (target == null) target = findFirstEditable(root);
        if (target == null) return new ActionResult(false, "none", "No editable input field found on screen", false);
        if (target.isPassword()) {
            return new ActionResult(false, "guard", "Blocked typing into password field", true);
        }

        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            return new ActionResult(true, "ACTION_SET_TEXT", "Text entered", false);
        }
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("talim", text));
                if (target.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
                    return new ActionResult(true, "ACTION_PASTE", "Text pasted via clipboard fallback", false);
                }
            }
        } catch (Throwable ignored) {}
        return new ActionResult(false, "ACTION_SET_TEXT", "Target field rejected text input", false);
    }

    // Legacy boolean wrappers kept for backwards compatibility
    public boolean tap(float x, float y) { return dispatchSingleStroke(x, y, x, y, 65); }
    public boolean longPress(float x, float y, long durationMs) { return dispatchSingleStroke(x, y, x, y, Math.max(500, durationMs)); }
    public boolean doubleTap(float x, float y) {
        boolean first = tap(x, y);
        try { Thread.sleep(110); } catch (InterruptedException ignored) {}
        return first && tap(x, y);
    }
    public boolean swipe(float x1, float y1, float x2, float y2, long durationMs) {
        return dispatchSingleStroke(x1, y1, x2, y2, Math.max(80, Math.min(1800, durationMs)));
    }
    public boolean tapNodeByIndex(int index) { return clickNodeByIndexDetailed(index).ok; }
    public boolean tapByText(String query) { return clickNodeByTextDetailed(query).ok; }
    public boolean typeIntoNode(int index, String text) { return typeIntoNodeDetailed(index, text).ok; }
    public boolean typeIntoFocused(String text) { return typeIntoFocusedDetailed(text).ok; }

    private boolean dispatchSingleStroke(float x1, float y1, float x2, float y2, long durationMs) {
        DisplayMetrics dm = getRealDisplayMetrics();
        float cx1 = Math.max(1f, Math.min(dm.widthPixels - 2f, x1));
        float cy1 = Math.max(1f, Math.min(dm.heightPixels - 2f, y1));
        float cx2 = Math.max(1f, Math.min(dm.widthPixels - 2f, x2));
        float cy2 = Math.max(1f, Math.min(dm.heightPixels - 2f, y2));

        Path path = new Path();
        path.moveTo(cx1, cy1);
        path.lineTo(cx2, cy2);

        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, durationMs))
                .build();

        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean ok = new AtomicBoolean(false);
        mainHandler.post(() -> {
            boolean dispatched = dispatchGesture(gesture, new GestureResultCallback() {
                @Override public void onCompleted(GestureDescription gd) { ok.set(true); latch.countDown(); }
                @Override public void onCancelled(GestureDescription gd) { ok.set(false); latch.countDown(); }
            }, null);
            if (!dispatched) latch.countDown();
        });
        try { latch.await(durationMs + 1500L, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
        return ok.get();
    }

    public boolean scrollDown() {
        DisplayMetrics dm = getRealDisplayMetrics();
        return swipe(dm.widthPixels * 0.5f, dm.heightPixels * 0.76f, dm.widthPixels * 0.5f, dm.heightPixels * 0.24f, 320);
    }
    public boolean scrollUp() {
        DisplayMetrics dm = getRealDisplayMetrics();
        return swipe(dm.widthPixels * 0.5f, dm.heightPixels * 0.28f, dm.widthPixels * 0.5f, dm.heightPixels * 0.78f, 320);
    }
    public boolean scrollLeft() {
        DisplayMetrics dm = getRealDisplayMetrics();
        return swipe(dm.widthPixels * 0.82f, dm.heightPixels * 0.5f, dm.widthPixels * 0.18f, dm.heightPixels * 0.5f, 300);
    }
    public boolean scrollRight() {
        DisplayMetrics dm = getRealDisplayMetrics();
        return swipe(dm.widthPixels * 0.18f, dm.heightPixels * 0.5f, dm.widthPixels * 0.82f, dm.heightPixels * 0.5f, 300);
    }

    public boolean pressEnterOnFocused() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        AccessibilityNodeInfo target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (target == null) target = findFirstEditable(root);
        if (target == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
        }
        return false;
    }

    private AccessibilityNodeInfo findFirstEditable(AccessibilityNodeInfo node) {
        if (node == null) return null;
        if (node.isEditable() && node.isVisibleToUser()) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo found = findFirstEditable(node.getChild(i));
            if (found != null) return found;
        }
        return null;
    }

    public boolean performGlobal(String name) {
        if (name == null) return false;
        switch (name.trim().toLowerCase(Locale.ROOT)) {
            case "home":
            case "go_home": return performGlobalAction(GLOBAL_ACTION_HOME);
            case "back":
            case "go_back": return performGlobalAction(GLOBAL_ACTION_BACK);
            case "recents":
            case "apps": return performGlobalAction(GLOBAL_ACTION_RECENTS);
            case "notifications":
            case "open_notifications": return performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS);
            case "quick_settings": return performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS);
            case "power":
            case "power_dialog": return performGlobalAction(GLOBAL_ACTION_POWER_DIALOG);
            case "screenshot":
                return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT);
            case "lock":
            case "lock_screen":
                return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
            default: return false;
        }
    }

    public static String getLastPackage() { return lastPackage; }
    public static long getLastUpdateMs() { return lastUpdateMs; }
}
