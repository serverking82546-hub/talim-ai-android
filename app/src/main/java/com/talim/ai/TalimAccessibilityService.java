package com.talim.ai;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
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
 * Hardened Android AccessibilityService for reliable Read -> Act screen control:
 * - Clears live instance cleanly in both onUnbind() and onDestroy().
 * - Uses getTargetApplicationRoots() across all non-system/non-overlay windows so node actions
 *   execute on the real foreground app even when triggered from the Floating Orb.
 * - Executes real AccessibilityNodeInfo actions first: ACTION_CLICK, ACTION_LONG_CLICK,
 *   ACTION_SET_TEXT (with ACTION_PASTE fallback), ACTION_SCROLL_FORWARD / ACTION_SCROLL_BACKWARD,
 *   and falls back to deadlock-free HandlerThread dispatchGesture strokes when needed.
 * - Wires performGlobalAction() for BACK, HOME, RECENTS, NOTIFICATIONS, QUICK_SETTINGS, SCREENSHOT, LOCK.
 * - Enforces sensitive-screen guard on OTP, payment/UPI, banking apps, and password fields.
 */
public class TalimAccessibilityService extends AccessibilityService {
    private static final String TAG = "TalimAccessibility";
    private static final int MAX_NODES = 180;
    private static final int MAX_TEXT_LEN = 120;

    private static final String[] SENSITIVE_PACKAGES = {
            "net.one97.paytm", "com.phonepe.app", "com.google.android.apps.nbu.paisa.user",
            "in.org.npci.upiapp", "com.sbi.", "com.icicibank.", "com.snapwork.hdfc",
            "com.axis.mobile", "com.msf.kbank", "com.paypal."
    };

    private static final String[] SENSITIVE_TEXT_HINTS = {
            "enter otp", "one time password", "one-time password", "verification code",
            "upi pin", "enter pin", "enter password", "cvv", "card number",
            "confirm payment", "proceed to pay", "send money", "pay now",
            "bank transfer", "netbanking"
    };

    private static final long MIN_SCREENSHOT_INTERVAL_MS = 1250L;

    private static volatile TalimAccessibilityService instance;
    private static volatile boolean serviceConnected = false;
    private static volatile String lastPackage = "";
    private static volatile String lastClass = "";
    private static volatile long lastUpdateMs = 0L;
    private static volatile String lastActionStatus = "Idle";
    private static volatile String lastError = "";
    private static volatile long lastActionMs = 0L;
    private static volatile String lastScreenshotError = "";
    private static volatile long lastScreenshotAttemptMs = 0L;
    private static volatile long lastScreenshotAtMs = 0L;
    private static final Object SCREENSHOT_LOCK = new Object();
    private static final java.util.concurrent.atomic.AtomicLong SNAPSHOT_SEQ = new java.util.concurrent.atomic.AtomicLong(0L);

    private HandlerThread gestureThread;
    private Handler gestureHandler;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService bgExecutor = Executors.newSingleThreadExecutor();
    private volatile List<ScreenElement> lastSnapshot = Collections.emptyList();
    private volatile String lastSnapshotPkg = "";
    private volatile long lastSnapshotAtMs = 0L;
    private volatile boolean lastSnapshotSensitive = false;
    private volatile String lastSnapshotSensitiveReason = "";

    public static void recordActionStatus(boolean ok, String action, String detail) {
        String label = (action == null || action.trim().isEmpty()) ? "action" : action.trim();
        String msg = (detail == null) ? "" : detail.trim();
        lastActionMs = System.currentTimeMillis();
        if (ok) {
            lastActionStatus = "OK: " + label + (msg.isEmpty() ? "" : " — " + msg);
            lastError = "";
        } else {
            lastActionStatus = "Failed: " + label;
            lastError = msg.isEmpty() ? (label + " failed") : msg;
            Log.w(TAG, "Action failed [" + label + "]: " + lastError);
        }
    }

    public static String getLastActionStatus() { return lastActionStatus; }
    public static String getLastError() { return lastError; }
    public static long getLastActionMs() { return lastActionMs; }
    public static String getLastScreenshotError() { return lastScreenshotError; }
    public static long getLastScreenshotAtMs() { return lastScreenshotAtMs; }

    public static class ScreenElement {
        public final int index;
        public final String text;
        public final String contentDesc;
        public final String viewId;
        public final String className;
        public final String packageName;
        public final boolean clickable;
        public final boolean longClickable;
        public final boolean editable;
        public final boolean scrollable;
        public final boolean checked;
        public final boolean isPassword;
        public final Rect bounds;

        public ScreenElement(
                int index, String text, String contentDesc, String viewId, String className,
                String packageName, boolean clickable, boolean longClickable, boolean editable,
                boolean scrollable, boolean checked, boolean isPassword, Rect bounds
        ) {
            this.index = index;
            this.text = text;
            this.contentDesc = contentDesc;
            this.viewId = viewId;
            this.className = className;
            this.packageName = packageName;
            this.clickable = clickable;
            this.longClickable = longClickable;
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
                String flags = (clickable ? "K" : "") + (longClickable ? "L" : "")
                        + (editable ? "E" : "") + (scrollable ? "S" : "")
                        + (checked ? "C" : "") + (isPassword ? "P" : "");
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
        public final long snapshotId;
        public final long capturedAtMs;
        public final int scrollableCount;

        public ScreenSnapshot(String pkg, String cls, int w, int h, List<ScreenElement> els, String compact, boolean sensitive, String sensitiveReason) {
            this(pkg, cls, w, h, els, compact, sensitive, sensitiveReason, SNAPSHOT_SEQ.incrementAndGet(), System.currentTimeMillis());
        }

        public ScreenSnapshot(String pkg, String cls, int w, int h, List<ScreenElement> els, String compact, boolean sensitive, String sensitiveReason, long snapshotId, long capturedAtMs) {
            this.packageName = pkg;
            this.activityClass = cls;
            this.width = w;
            this.height = h;
            this.elements = els;
            this.compactText = compact;
            this.sensitive = sensitive;
            this.sensitiveReason = sensitiveReason;
            this.snapshotId = snapshotId;
            this.capturedAtMs = capturedAtMs;
            int sc = 0;
            if (els != null) {
                for (ScreenElement e : els) if (e.scrollable) sc++;
            }
            this.scrollableCount = sc;
        }

        public String stateSignature() {
            int hash = packageName.hashCode();
            hash = 31 * hash + elements.size();
            int lim = Math.min(elements.size(), 18);
            for (int i = 0; i < lim; i++) {
                ScreenElement e = elements.get(i);
                hash = 31 * hash + e.bestLabel().hashCode();
                hash = 31 * hash + (e.checked ? 1 : 0);
                hash = 31 * hash + e.bounds.top;
            }
            return packageName + ":" + elements.size() + ":" + hash;
        }

        public JSONObject toJson() {
            JSONObject root = new JSONObject();
            try {
                root.put("package", packageName);
                root.put("activity", activityClass);
                root.put("screen", width + "x" + height);
                root.put("elementCount", elements.size());
                root.put("scrollableCount", scrollableCount);
                root.put("snapshotId", snapshotId);
                root.put("capturedAtMs", capturedAtMs);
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

    public static class SynchronizedFrame {
        public final ScreenSnapshot snapshot;
        public final String jpegBase64;
        public final String screenshotError;
        public final long screenshotAtMs;

        public SynchronizedFrame(ScreenSnapshot snapshot, String jpegBase64, String screenshotError, long screenshotAtMs) {
            this.snapshot = snapshot;
            this.jpegBase64 = jpegBase64;
            this.screenshotError = screenshotError == null ? "" : screenshotError;
            this.screenshotAtMs = screenshotAtMs;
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
        public final boolean verified;

        public ActionResult(boolean ok, String method, String reason, boolean sensitiveBlocked) {
            this(ok, method, reason, sensitiveBlocked, false);
        }

        public ActionResult(boolean ok, String method, String reason, boolean sensitiveBlocked, boolean verified) {
            this.ok = ok;
            this.method = method == null ? "" : method;
            this.reason = reason == null ? "" : reason;
            this.sensitiveBlocked = sensitiveBlocked;
            this.verified = verified;
        }

        public JSONObject toJson(String action) {
            JSONObject o = new JSONObject();
            try {
                o.put("ok", ok);
                o.put("action", action == null ? "" : action);
                o.put("method", method);
                o.put("reason", reason);
                o.put("sensitiveBlocked", sensitiveBlocked);
                o.put("verified", verified);
            } catch (Exception ignored) {}
            return o;
        }
    }

    public static TalimAccessibilityService getInstance() {
        TalimAccessibilityService s = instance;
        if (!serviceConnected || s == null) return null;
        return s;
    }

    public static boolean isServiceConnected() {
        return serviceConnected && instance != null;
    }

    public static boolean isRunning() {
        return isServiceConnected();
    }

    public static String getCurrentForegroundPackage() {
        if (!isServiceConnected()) return "Unavailable (accessibility disconnected)";
        return lastPackage.isEmpty() ? "Unknown" : lastPackage;
    }

    public static String getConnectionDiagnostic(boolean enabledInSettings) {
        if (isServiceConnected()) return "Live AccessibilityService connected";
        if (enabledInSettings) {
            return "Enabled in Settings, but live service is unbound. On Realme UI / ColorOS: "
                    + "App Info -> Allow restricted settings, Battery -> Unrestricted + Auto-launch, "
                    + "Lock Talim AI in Recents, then toggle Accessibility OFF/ON.";
        }
        return "Accessibility service is turned OFF in Android Settings.";
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        lastPackage = "";
        lastClass = "";
        lastUpdateMs = 0L;
        lastActionStatus = "Connected (ready)";
        lastError = "";
        lastScreenshotError = "";
        lastSnapshot = Collections.emptyList();
        if (gestureThread != null) {
            try { gestureThread.quitSafely(); } catch (Throwable ignored) {}
            gestureThread = null;
        }
        gestureThread = new HandlerThread("TalimGestureThread");
        gestureThread.start();
        gestureHandler = new Handler(gestureThread.getLooper());
        instance = this;
        serviceConnected = true;
        Log.i(TAG, "TalimAccessibilityService connected (live)");
    }

    @Override
    public boolean onUnbind(Intent intent) {
        if (instance == this) {
            serviceConnected = false;
            instance = null;
            lastPackage = "";
            lastClass = "";
            lastUpdateMs = 0L;
            lastScreenshotError = "";
            lastScreenshotAtMs = 0L;
            lastSnapshot = Collections.emptyList();
            lastSnapshotPkg = "";
            lastSnapshotAtMs = 0L;
            lastSnapshotSensitive = false;
            lastSnapshotSensitiveReason = "";
            recordActionStatus(false, "accessibility", "Service unbound by Android — toggle OFF/ON in Accessibility Settings.");
        }
        Log.w(TAG, "TalimAccessibilityService unbound");
        return super.onUnbind(intent);
    }

    private boolean isNoiseWindowPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return true;
        String p = pkg.toLowerCase(Locale.ROOT);
        return p.equals("com.android.systemui")
                || p.contains("inputmethod")
                || p.contains("honeyboard")
                || p.contains("swiftkey")
                || p.contains("gboard")
                || p.equals("android");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        CharSequence pkg = event.getPackageName();
        CharSequence cls = event.getClassName();
        int type = event.getEventType();
        if (pkg != null && pkg.length() > 0) {
            String ps = pkg.toString();
            if (isNoiseWindowPackage(ps)) return;
            if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    || (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && lastPackage.isEmpty())) {
                lastPackage = ps;
                if (cls != null && type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) lastClass = cls.toString();
                lastUpdateMs = System.currentTimeMillis();
            }
        } else if (type == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            String livePkg = resolveActiveForegroundPackage();
            if (!livePkg.isEmpty() && !isNoiseWindowPackage(livePkg)) {
                lastPackage = livePkg;
                lastUpdateMs = System.currentTimeMillis();
            }
        }
    }

    private String resolveActiveForegroundPackage() {
        try {
            List<AccessibilityNodeInfo> roots = getTargetApplicationRoots(true);
            if (!roots.isEmpty() && roots.get(0).getPackageName() != null) {
                return roots.get(0).getPackageName().toString();
            }
        } catch (Throwable ignored) {}
        return "";
    }

    @Override public void onInterrupt() {
        recordActionStatus(false, "accessibility", "AccessibilityService interrupted by OS");
        Log.w(TAG, "TalimAccessibilityService interrupted");
    }

    @Override
    public void onDestroy() {
        if (instance == this) {
            serviceConnected = false;
            instance = null;
            lastPackage = "";
            lastClass = "";
            lastUpdateMs = 0L;
            lastScreenshotError = "";
            lastScreenshotAtMs = 0L;
            lastSnapshot = Collections.emptyList();
            lastSnapshotPkg = "";
            lastSnapshotAtMs = 0L;
            lastSnapshotSensitive = false;
            lastSnapshotSensitiveReason = "";
        }
        if (gestureThread != null) {
            try { gestureThread.quitSafely(); } catch (Throwable ignored) {}
            gestureThread = null;
        }
        bgExecutor.shutdownNow();
        super.onDestroy();
    }

    public boolean hasCapability(int capFlag) {
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            return info != null && (info.getCapabilities() & capFlag) != 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Returns candidate interactive application root nodes, skipping system bars, soft keyboards (IME),
     * and overlays so screen reading & node actions target the real foreground app on ColorOS 17 / Realme UI!
     */
    private List<AccessibilityNodeInfo> getTargetApplicationRoots(boolean includeOwnApp) {
        List<AccessibilityNodeInfo> activeForeignRoots = new ArrayList<>();
        List<AccessibilityNodeInfo> foreignRoots = new ArrayList<>();
        List<AccessibilityNodeInfo> ownRoots = new ArrayList<>();
        String myPkg = getPackageName();
        try {
            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows != null && !windows.isEmpty()) {
                for (AccessibilityWindowInfo win : windows) {
                    if (win == null) continue;
                    int type = win.getType();
                    if (type == AccessibilityWindowInfo.TYPE_SYSTEM
                            || type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
                            || type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
                            || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && type == AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY)) {
                        continue;
                    }
                    AccessibilityNodeInfo r = win.getRoot();
                    if (r == null) continue;
                    String pkg = r.getPackageName() != null ? r.getPackageName().toString() : "";
                    if (isNoiseWindowPackage(pkg)) continue;
                    if (myPkg.equals(pkg)) ownRoots.add(r);
                    else if (win.isActive() || win.isFocused()) activeForeignRoots.add(r);
                    else foreignRoots.add(r);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "getWindows error: " + t.getMessage());
        }

        if (!activeForeignRoots.isEmpty()) {
            activeForeignRoots.addAll(foreignRoots);
            return activeForeignRoots;
        }
        if (!foreignRoots.isEmpty()) return foreignRoots;

        AccessibilityNodeInfo active = getRootInActiveWindow();
        if (active != null) {
            String pkg = active.getPackageName() != null ? active.getPackageName().toString() : "";
            if (!isNoiseWindowPackage(pkg) && (includeOwnApp || !myPkg.equals(pkg))) {
                List<AccessibilityNodeInfo> single = new ArrayList<>();
                single.add(active);
                return single;
            }
        }
        if (includeOwnApp && !ownRoots.isEmpty()) return ownRoots;
        return ownRoots;
    }

    public static JSONObject getCapabilitiesReport(DeviceController device) {
        JSONObject root = new JSONObject();
        JSONObject reading = new JSONObject();
        JSONObject control = new JSONObject();
        try {
            boolean enabledInSettings = device != null && device.isAccessibilityEnabledInSettings();
            TalimAccessibilityService svc = getInstance();
            if (svc == null) {
                String why = getConnectionDiagnostic(enabledInSettings);
                reading.put("ready", false).put("status", enabledInSettings ? "Disconnected" : "OFF").put("reason", why);
                control.put("ready", false).put("status", enabledInSettings ? "Disconnected" : "OFF").put("reason", why);
                return root.put("enabledInSettings", enabledInSettings).put("serviceConnected", false)
                        .put("connectionNote", why)
                        .put("lastScreenshotError", lastScreenshotError)
                        .put("sensitive", false).put("sensitiveReason", "")
                        .put("reading", reading).put("control", control);
            }

            boolean canRead = svc.hasCapability(AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT);
            boolean canGestures = svc.hasCapability(AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES);
            boolean canShot = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                    && svc.hasCapability(AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT);

            // Passive diagnostic scan: do NOT clobber active action snapshot cache!
            ScreenSnapshot snap = svc.captureScreenSnapshot(false);
            boolean inSelf = svc.getPackageName().equals(snap.packageName);

            if (!canRead) {
                reading.put("ready", false).put("status", "Blocked")
                        .put("reason", "CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT missing.");
            } else if (snap.elements.isEmpty()) {
                reading.put("ready", false).put("status", "Empty Window")
                        .put("reason", "Active window returned 0 nodes (DRM/protected or lock screen).");
            } else {
                reading.put("ready", true).put("status", "Ready")
                        .put("reason", "Live window readable (" + snap.elements.size() + " nodes, " + snap.scrollableCount + " scroll in " + snap.packageName + ")");
            }

            if (!canGestures) {
                control.put("ready", false).put("status", "Blocked")
                        .put("reason", "Gesture capability missing — disable & re-enable Talim AI in Accessibility Settings.");
            } else if (snap.sensitive) {
                control.put("ready", false).put("status", "Paused (Guard)")
                        .put("reason", "Credential/payment guard active (" + snap.sensitiveReason + ") — screenshot, scroll & nav still allowed.");
            } else if (snap.elements.isEmpty()) {
                control.put("ready", false).put("status", "Limited")
                        .put("reason", "Protected/empty window — global actions (Home/Back/Recents) still work.");
            } else {
                String note = inSelf
                        ? "Live & ready (currently viewing Talim AI — use Floating Orb to control other apps)"
                        : "ACTION_CLICK/LONG_CLICK/SET_TEXT/SCROLL + Gestures live" + (canShot ? " + Screenshot" : "");
                control.put("ready", true).put("status", "Ready").put("reason", note);
            }

            root.put("enabledInSettings", true).put("serviceConnected", true)
                    .put("connectionNote", "Live AccessibilityService connected")
                    .put("lastScreenshotError", lastScreenshotError)
                    .put("activePackage", snap.packageName).put("elementCount", snap.elements.size())
                    .put("scrollableCount", snap.scrollableCount)
                    .put("screenshotCapable", canShot).put("canGestures", canGestures)
                    .put("inOwnApp", inSelf)
                    .put("sensitive", snap.sensitive).put("sensitiveReason", snap.sensitiveReason)
                    .put("reading", reading).put("control", control);
        } catch (Throwable t) {
            try {
                reading.put("ready", false).put("status", "Error").put("reason", t.getMessage());
                control.put("ready", false).put("status", "Error").put("reason", t.getMessage());
                root.put("serviceConnected", false).put("reading", reading).put("control", control);
            } catch (Exception ignored) {}
        }
        return root;
    }

    public DisplayMetrics getRealDisplayMetrics() {
        DisplayMetrics dm = new DisplayMetrics();
        WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        if (wm != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    Rect bounds = wm.getCurrentWindowMetrics().getBounds();
                    dm.widthPixels = bounds.width();
                    dm.heightPixels = bounds.height();
                    dm.density = getResources().getDisplayMetrics().density;
                    if (dm.widthPixels > 0 && dm.heightPixels > 0) return dm;
                } catch (Throwable ignored) {}
            }
            wm.getDefaultDisplay().getRealMetrics(dm);
        } else {
            dm.widthPixels = 1080; dm.heightPixels = 2400;
        }
        return dm;
    }

    public ScreenSnapshot captureScreenSnapshot() {
        return captureScreenSnapshot(true);
    }

    public ScreenSnapshot captureScreenSnapshot(boolean updateActiveCache) {
        DisplayMetrics dm = getRealDisplayMetrics();
        List<ScreenElement> elements = new ArrayList<>();
        String activePkg = "";

        List<AccessibilityNodeInfo> roots = getTargetApplicationRoots(true);
        // Use the single highest-priority active foreground window first to prevent cross-window index corruption.
        if (!roots.isEmpty()) {
            AccessibilityNodeInfo primary = roots.get(0);
            if (primary.getPackageName() != null) activePkg = primary.getPackageName().toString();
            traverseNode(primary, elements, dm.widthPixels, dm.heightPixels, 0);
            // Only inspect a second root if primary returned 0 readable elements (e.g., overlay split dialog).
            if (elements.isEmpty() && roots.size() > 1) {
                AccessibilityNodeInfo secondary = roots.get(1);
                if (secondary.getPackageName() != null) activePkg = secondary.getPackageName().toString();
                traverseNode(secondary, elements, dm.widthPixels, dm.heightPixels, 0);
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                for (AccessibilityNodeInfo r : roots) {
                    try { r.recycle(); } catch (Throwable ignored) {}
                }
            }
        }
        if (activePkg.isEmpty()) activePkg = lastPackage;

        long now = System.currentTimeMillis();
        long snapId = SNAPSHOT_SEQ.incrementAndGet();
        SensitiveCheck sc = detectSensitiveScreen(activePkg, elements);
        if (updateActiveCache) {
            lastSnapshot = Collections.unmodifiableList(elements);
            lastSnapshotPkg = activePkg;
            lastSnapshotAtMs = now;
            lastSnapshotSensitive = sc.sensitive;
            lastSnapshotSensitiveReason = sc.reason;
        }

        StringBuilder sb = new StringBuilder();
        sb.append("App: ").append(activePkg.isEmpty() ? "unknown" : activePkg)
                .append(" (").append(dm.widthPixels).append("x").append(dm.heightPixels).append(")");
        if (sc.sensitive) sb.append(" [SENSITIVE: ").append(sc.reason).append(']');
        sb.append('\n');
        for (ScreenElement el : elements) {
            sb.append('[').append(el.index).append("] ").append(el.shortClass());
            String label = el.bestLabel();
            if (!label.isEmpty()) sb.append(" \"").append(label.replace('\n', ' ')).append('"');
            String flags = (el.clickable ? " click" : "") + (el.longClickable ? " longclick" : "")
                    + (el.editable ? " input" : "") + (el.scrollable ? " scroll" : "")
                    + (el.checked ? " checked" : "") + (el.isPassword ? " password" : "");
            if (!flags.isEmpty()) sb.append(" {").append(flags.trim()).append('}');
            sb.append(" @(").append(el.centerX()).append(',').append(el.centerY()).append(")\n");
        }
        return new ScreenSnapshot(activePkg, lastClass, dm.widthPixels, dm.heightPixels, elements, sb.toString().trim(), sc.sensitive, sc.reason, snapId, now);
    }

    /**
     * Captures screenshot FIRST (absorbing rate-limit cooldown) and then captures the Accessibility node
     * tree immediately after, keeping vision pixels and element coordinates synchronized.
     */
    public SynchronizedFrame captureSynchronizedFrame(int maxWidth, int jpegQuality, boolean wantScreenshot) {
        String jpeg = null;
        String shotErr = "";
        long shotTs = 0L;
        if (wantScreenshot) {
            jpeg = captureScreenshotBase64(maxWidth, jpegQuality);
            shotErr = jpeg == null ? lastScreenshotError : "";
            shotTs = jpeg != null ? lastScreenshotAtMs : 0L;
        }
        ScreenSnapshot snap = captureScreenSnapshot(true);
        return new SynchronizedFrame(snap, jpeg, shotErr, shotTs);
    }

    public static SensitiveCheck detectSensitiveScreen(ScreenSnapshot snap) {
        if (snap == null) return new SensitiveCheck(false, "");
        return detectSensitiveScreen(snap.packageName, snap.elements);
    }

    public static boolean isStrictBankingOrOtpScreen(String pkg, String sensitiveReason) {
        String p = pkg == null ? "" : pkg.toLowerCase(Locale.ROOT);
        for (String sp : SENSITIVE_PACKAGES) {
            if (p.contains(sp)) return true;
        }
        String r = sensitiveReason == null ? "" : sensitiveReason.toLowerCase(Locale.ROOT);
        return r.contains("otp") || r.contains("upi") || r.contains("cvv")
                || r.contains("card number") || r.contains("payment") || r.contains("pay now")
                || r.contains("send money") || r.contains("bank transfer") || r.contains("netbanking")
                || r.contains("verification code") || r.contains("pin");
    }

    public static SensitiveCheck detectSensitiveScreen(String pkg, List<ScreenElement> elements) {
        String p = pkg == null ? "" : pkg.toLowerCase(Locale.ROOT);
        for (String sp : SENSITIVE_PACKAGES) {
            if (p.contains(sp)) return new SensitiveCheck(true, "Payment/Banking app detected (" + pkg + ")");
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
            if (textAll.contains(kw)) return new SensitiveCheck(true, "Sensitive prompt detected (\"" + kw + "\")");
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
        if (desc.isEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.getHintText() != null) {
            desc = truncate(node.getHintText().toString().trim(), MAX_TEXT_LEN);
        }
        String vid = node.getViewIdResourceName() != null ? node.getViewIdResourceName() : "";
        String cls = node.getClassName() != null ? node.getClassName().toString() : "";
        String pkg = node.getPackageName() != null ? node.getPackageName().toString() : "";

        boolean clickable = node.isClickable() || node.isCheckable();
        boolean longClickable = node.isLongClickable();
        boolean editable = node.isEditable();
        boolean scrollable = node.isScrollable();
        boolean checked = node.isChecked();

        if (onScreen && (!text.isEmpty() || !desc.isEmpty() || clickable || longClickable || editable || scrollable || isPass)) {
            out.add(new ScreenElement(
                    out.size(), text, desc, vid, cls, pkg,
                    clickable, longClickable, editable, scrollable, checked, isPass, bounds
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

    public static String mapScreenshotErrorCode(int errorCode) {
        switch (errorCode) {
            case 1: return "Internal system screenshot error (code 1)";
            case 2: return "Accessibility screenshot access denied — re-enable Talim AI in Accessibility Settings (code 2)";
            case 3: return "Screenshot rate-limited (too frequent — wait ~1.3s and retry) (code 3)";
            case 4: return "Invalid display for screenshot (code 4)";
            case 5: return "Invalid/transitioning window for screenshot (code 5)";
            case 6: return "Window is protected by FLAG_SECURE / DRM (banking/video apps block screenshots) (code 6)";
            default: return "Android takeScreenshot failed (code " + errorCode + ")";
        }
    }

    public String captureScreenshotBase64(int maxWidth, int jpegQuality) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            lastScreenshotError = "Screenshot vision requires Android 11+ (API 30).";
            recordActionStatus(false, "screenshot", lastScreenshotError);
            return null;
        }
        if (!hasCapability(AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT)) {
            lastScreenshotError = "Screenshot capability missing — toggle Talim AI OFF/ON in Accessibility Settings.";
            recordActionStatus(false, "screenshot", lastScreenshotError);
            return null;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            lastScreenshotError = "Screenshot skipped on Main UI Thread to prevent freeze.";
            Log.w(TAG, lastScreenshotError);
            return null;
        }
        synchronized (SCREENSHOT_LOCK) {
            long now = System.currentTimeMillis();
            long elapsed = now - lastScreenshotAttemptMs;
            if (lastScreenshotAttemptMs > 0 && elapsed < MIN_SCREENSHOT_INTERVAL_MS) {
                long sleepMs = MIN_SCREENSHOT_INTERVAL_MS - elapsed;
                try { Thread.sleep(sleepMs); } catch (InterruptedException ignored) {
                    lastScreenshotError = "Screenshot cooldown interrupted.";
                    return null;
                }
            }
            String shot = captureScreenshotOnce(maxWidth, jpegQuality, false);
            if (shot == null && lastScreenshotError.contains("(code 3)")) {
                // Single controlled retry after rate-limit interval expires
                try { Thread.sleep(1300L); } catch (InterruptedException ignored) { return null; }
                shot = captureScreenshotOnce(maxWidth, jpegQuality, true);
            } else if (shot == null && lastScreenshotError.contains("(code 5)")) {
                // Single controlled retry after transient ColorOS animation/window transition
                try { Thread.sleep(400L); } catch (InterruptedException ignored) { return null; }
                shot = captureScreenshotOnce(maxWidth, jpegQuality, true);
            }
            return shot;
        }
    }

    private String captureScreenshotOnce(int maxWidth, int jpegQuality, boolean isRetry) {
        lastScreenshotAttemptMs = System.currentTimeMillis();
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> result = new AtomicReference<>(null);
        final AtomicReference<String> errRef = new AtomicReference<>("");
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
                        } else {
                            errRef.set("HardwareBuffer wrap returned null.");
                        }
                    } catch (Throwable t) {
                        errRef.set("Screenshot encode error: " + t.getMessage());
                        Log.w(TAG, errRef.get());
                    } finally {
                        try { screenshot.getHardwareBuffer().close(); } catch (Throwable ignored) {}
                        if (scaled != null && scaled != sw) scaled.recycle();
                        if (sw != null) sw.recycle();
                        if (hw != null) hw.recycle();
                        latch.countDown();
                    }
                }
                @Override public void onFailure(int errorCode) {
                    String mapped = mapScreenshotErrorCode(errorCode);
                    errRef.set(mapped);
                    Log.w(TAG, "takeScreenshot failed" + (isRetry ? " (retry)" : "") + ": " + mapped);
                    latch.countDown();
                }
            });
            boolean finished = latch.await(4, TimeUnit.SECONDS);
            if (!finished) {
                errRef.set("Screenshot timed out after 4s (display/OEM throttle).");
            }
        } catch (Throwable t) {
            errRef.set("captureScreenshotBase64 error: " + t.getMessage());
            Log.w(TAG, errRef.get());
        }
        String shot = result.get();
        if (shot != null && !shot.isEmpty()) {
            lastScreenshotError = "";
            lastScreenshotAtMs = System.currentTimeMillis();
            recordActionStatus(true, "screenshot", "Captured vision frame (" + shot.length() + " b64 chars)");
            return shot;
        }
        String finalErr = errRef.get().isEmpty() ? "Screenshot returned empty frame." : errRef.get();
        lastScreenshotError = finalErr;
        recordActionStatus(false, "screenshot", finalErr);
        return null;
    }

    // =========================================================================
    // FULL REAL NODE ACTIONS (PRIMARY) + DEADLOCK-FREE GESTURES (FALLBACK)
    // =========================================================================

    private boolean verifyUiStateChanged(String beforeSig) {
        if (beforeSig == null || beforeSig.isEmpty() || Looper.myLooper() == Looper.getMainLooper()) {
            return false;
        }
        try { Thread.sleep(220L); } catch (InterruptedException ignored) { return false; }
        ScreenSnapshot after = captureScreenSnapshot(false);
        return !beforeSig.equals(after.stateSignature());
    }

    public ActionResult clickNodeByIndexDetailed(int index) {
        List<ScreenElement> snap = lastSnapshot;
        if (index < 0 || index >= snap.size()) {
            return new ActionResult(false, "none", "Node index " + index + " out of range (size=" + snap.size() + ")", false);
        }
        ScreenElement el = snap.get(index);
        if (el.isPassword) return new ActionResult(false, "guard", "Blocked tap on password field", true);
        if (isStrictBankingOrOtpScreen(lastSnapshotPkg, lastSnapshotSensitiveReason)) {
            return new ActionResult(false, "guard", "Sensitive screen guard paused tap: " + lastSnapshotSensitiveReason, true);
        }
        String beforeSig = lastSnapshotPkg + ":" + snap.size() + ":" + (el.bestLabel().hashCode());

        for (AccessibilityNodeInfo root : getTargetApplicationRoots(true)) {
            AccessibilityNodeInfo node = findBestMatchingNode(root, el);
            if (node != null && tryPerformActionUpwards(node, AccessibilityNodeInfo.ACTION_CLICK, true)) {
                boolean changed = verifyUiStateChanged(beforeSig);
                return new ActionResult(true, "ACTION_CLICK",
                        "Clicked [" + index + "] " + el.bestLabel() + (changed ? " (verified)" : ""), false, changed);
            }
        }
        if (!hasCapability(AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES)) {
            return new ActionResult(false, "blocked", "ACTION_CLICK unsupported on node and gesture capability missing.", false);
        }
        boolean tapped = tap(el.centerX(), el.centerY());
        boolean changed = tapped && verifyUiStateChanged(beforeSig);
        return new ActionResult(tapped, "dispatchGesture",
                tapped ? ("Tapped @(" + el.centerX() + "," + el.centerY() + ")" + (changed ? " (verified)" : ""))
                        : "Gesture dispatch cancelled by OS", false, changed);
    }

    public ActionResult longClickNodeByIndexDetailed(int index) {
        List<ScreenElement> snap = lastSnapshot;
        if (index < 0 || index >= snap.size()) {
            return new ActionResult(false, "none", "Node index " + index + " out of range (size=" + snap.size() + ")", false);
        }
        ScreenElement el = snap.get(index);
        if (el.isPassword) return new ActionResult(false, "guard", "Blocked long-press on password field", true);

        for (AccessibilityNodeInfo root : getTargetApplicationRoots(true)) {
            AccessibilityNodeInfo node = findBestMatchingNode(root, el);
            if (node != null && tryPerformActionUpwards(node, AccessibilityNodeInfo.ACTION_LONG_CLICK, false)) {
                return new ActionResult(true, "ACTION_LONG_CLICK", "Long-clicked [" + index + "] " + el.bestLabel(), false);
            }
        }
        if (!hasCapability(AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES)) {
            return new ActionResult(false, "blocked", "ACTION_LONG_CLICK unsupported and gesture capability missing.", false);
        }
        boolean ok = longPress(el.centerX(), el.centerY(), 680);
        return new ActionResult(ok, "dispatchGesture",
                ok ? "Long-pressed @(" + el.centerX() + "," + el.centerY() + ")" : "Long-press gesture cancelled by OS", false);
    }

    public ActionResult clickNodeByTextDetailed(String query) {
        return performTextNodeAction(query, AccessibilityNodeInfo.ACTION_CLICK, true, "ACTION_CLICK");
    }

    public ActionResult longClickNodeByTextDetailed(String query) {
        return performTextNodeAction(query, AccessibilityNodeInfo.ACTION_LONG_CLICK, false, "ACTION_LONG_CLICK");
    }

    private ActionResult performTextNodeAction(String query, int actionId, boolean isClick, String actionLabel) {
        if (query == null || query.trim().isEmpty()) {
            return new ActionResult(false, "none", "Empty tap label", false);
        }
        String q = query.trim();
        String qLow = q.toLowerCase(Locale.ROOT);

        // Enforce sensitive-screen guard strictly on banking/payment/OTP screens and password nodes
        ScreenSnapshot snap = captureScreenSnapshot();
        boolean isStrictSensitive = isStrictBankingOrOtpScreen(snap.packageName, snap.sensitiveReason);
        boolean looksSensitiveTarget = qLow.matches(".*(password|pin|otp|cvv|pay|confirm payment|send money|transfer|card number).*");
        if (isStrictSensitive || (snap.sensitive && looksSensitiveTarget)) {
            return new ActionResult(false, "guard", "Sensitive screen guard paused action: " + snap.sensitiveReason, true);
        }

        // Fast native live lookup across target application windows (works even beyond MAX_NODES)
        for (AccessibilityNodeInfo root : getTargetApplicationRoots(true)) {
            List<AccessibilityNodeInfo> matches = root.findAccessibilityNodeInfosByText(q);
            if (matches != null && !matches.isEmpty()) {
                AccessibilityNodeInfo exact = null;
                AccessibilityNodeInfo partial = null;
                for (AccessibilityNodeInfo m : matches) {
                    if (m == null || !m.isVisibleToUser() || m.isPassword()) continue;
                    String t = m.getText() != null ? m.getText().toString().trim().toLowerCase(Locale.ROOT) : "";
                    String d = m.getContentDescription() != null ? m.getContentDescription().toString().trim().toLowerCase(Locale.ROOT) : "";
                    if (t.equals(qLow) || d.equals(qLow)) { exact = m; break; }
                    if (partial == null) partial = m;
                }
                AccessibilityNodeInfo chosen = exact != null ? exact : partial;
                if (chosen != null && tryPerformActionUpwards(chosen, actionId, isClick)) {
                    String lbl = chosen.getText() != null ? chosen.getText().toString().trim()
                            : (chosen.getContentDescription() != null ? chosen.getContentDescription().toString().trim() : q);
                    Log.i(TAG, actionLabel + " succeeded via findAccessibilityNodeInfosByText on '" + lbl + "'");
                    return new ActionResult(true, actionLabel, "Clicked '" + truncate(lbl, 40) + "'", false);
                }
            }
        }

        // Semantic fallback for phrases like "search box", "search bar", "input box", "message box"
        String semanticKey = null;
        if (qLow.contains("search")) semanticKey = "search";
        else if (qLow.contains("message") || qLow.contains("chat box") || qLow.contains("type message")) semanticKey = "message";
        else if (qLow.contains("input") || qLow.contains("text box") || qLow.contains("type box")) semanticKey = "input";
        if (semanticKey != null) {
            for (AccessibilityNodeInfo root : getTargetApplicationRoots(true)) {
                AccessibilityNodeInfo sem = findSemanticControlNode(root, semanticKey);
                if (sem != null && !sem.isPassword() && tryPerformActionUpwards(sem, actionId, isClick)) {
                    Log.i(TAG, actionLabel + " succeeded via semantic match for '" + semanticKey + "'");
                    return new ActionResult(true, actionLabel, "Tapped " + semanticKey + " box", false);
                }
            }
        }

        // Fallback to snapshot element (includes contentDescription + hintText + gesture coordinate tap)
        ScreenElement target = findElementByQueryFromList(snap.elements, qLow);
        if (target == null) {
            Log.w(TAG, "Element not found on live screen: '" + q + "' (pkg=" + snap.packageName + ", nodes=" + snap.elements.size() + ")");
            return new ActionResult(false, "none", "Element '" + q + "' not found on screen (" + snap.packageName + ")", false);
        }
        return isClick ? clickNodeByIndexDetailed(target.index) : longClickNodeByIndexDetailed(target.index);
    }

    private AccessibilityNodeInfo findSemanticControlNode(AccessibilityNodeInfo node, String key) {
        if (node == null || !node.isVisibleToUser() || node.isPassword()) return null;
        String t = node.getText() != null ? node.getText().toString().toLowerCase(Locale.ROOT) : "";
        String d = node.getContentDescription() != null ? node.getContentDescription().toString().toLowerCase(Locale.ROOT) : "";
        String h = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.getHintText() != null)
                ? node.getHintText().toString().toLowerCase(Locale.ROOT) : "";
        String vid = node.getViewIdResourceName() != null ? node.getViewIdResourceName().toLowerCase(Locale.ROOT) : "";
        boolean hit = ("input".equals(key) && node.isEditable())
                || t.contains(key) || d.contains(key) || h.contains(key) || vid.contains(key)
                || ("message".equals(key) && (vid.contains("compose") || vid.contains("entry") || d.contains("type a message")));
        if (hit && (node.isEditable() || node.isClickable() || node.isFocusable())) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo found = findSemanticControlNode(node.getChild(i), key);
            if (found != null) return found;
        }
        return null;
    }

    private ScreenElement findElementByQuery(String query) {
        if (query == null || query.trim().isEmpty()) return null;
        return findElementByQueryFromList(captureScreenSnapshot().elements, query.trim().toLowerCase(Locale.ROOT));
    }

    private ScreenElement findElementByQueryFromList(List<ScreenElement> elements, String qLow) {
        ScreenElement partial = null;
        for (ScreenElement el : elements) {
            String t = el.text.toLowerCase(Locale.ROOT);
            String d = el.contentDesc.toLowerCase(Locale.ROOT);
            if (t.equals(qLow) || d.equals(qLow)) return el;
            if (partial == null && (t.contains(qLow) || d.contains(qLow))) partial = el;
        }
        return partial;
    }

    private AccessibilityNodeInfo findBestMatchingNode(AccessibilityNodeInfo root, ScreenElement el) {
        if (root == null || el == null) return null;
        AccessibilityNodeInfo exact = findNodeByBounds(root, el.bounds, el.bestLabel(), el.viewId);
        if (exact != null) return exact;
        if (!el.viewId.isEmpty()) {
            List<AccessibilityNodeInfo> byId = root.findAccessibilityNodeInfosByViewId(el.viewId);
            if (byId != null && !byId.isEmpty()) return byId.get(0);
        }
        if (!el.bestLabel().isEmpty()) {
            List<AccessibilityNodeInfo> byText = root.findAccessibilityNodeInfosByText(el.bestLabel());
            if (byText != null && !byText.isEmpty()) return byText.get(0);
        }
        return null;
    }

    private AccessibilityNodeInfo findNodeByBounds(AccessibilityNodeInfo node, Rect targetBounds, String label, String viewId) {
        if (node == null) return null;
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        if (r.equals(targetBounds)) {
            String nt = node.getText() != null ? node.getText().toString().trim() : "";
            String nd = node.getContentDescription() != null ? node.getContentDescription().toString().trim() : "";
            String nv = node.getViewIdResourceName() != null ? node.getViewIdResourceName() : "";
            if ((label.isEmpty() || label.equals(nt) || label.equals(nd)) && (viewId.isEmpty() || viewId.equals(nv))) {
                return node;
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo found = findNodeByBounds(node.getChild(i), targetBounds, label, viewId);
            if (found != null) return found;
        }
        return null;
    }

    private boolean tryPerformActionUpwards(AccessibilityNodeInfo node, int actionId, boolean checkClickFlag) {
        AccessibilityNodeInfo cur = node;
        int hops = 0;
        while (cur != null && hops < 7) {
            boolean eligible = checkClickFlag ? (cur.isClickable() || cur.isCheckable()) : cur.isLongClickable();
            if (eligible) {
                if (cur.performAction(actionId)) return true;
            }
            cur = cur.getParent();
            hops++;
        }
        // Final attempt directly on the leaf node
        return node.performAction(actionId);
    }

    public ActionResult scrollNodeOrGestureDetailed(String direction) {
        String dir = direction == null ? "down" : direction.trim().toLowerCase(Locale.ROOT);
        if (dir.equals("down") || dir.equals("up")) {
            int act = dir.equals("down")
                    ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
            String actName = dir.equals("down") ? "ACTION_SCROLL_FORWARD" : "ACTION_SCROLL_BACKWARD";
            for (AccessibilityNodeInfo root : getTargetApplicationRoots(true)) {
                AccessibilityNodeInfo best = findLargestScrollable(root);
                if (best != null && best.performAction(act)) {
                    return new ActionResult(true, actName, "Scrolled " + dir + " on " + best.getClassName(), false);
                }
            }
        }
        if (!hasCapability(AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES)) {
            return new ActionResult(false, "blocked", "No scrollable node accepted ACTION_SCROLL and gesture capability missing.", false);
        }
        boolean ok;
        switch (dir) {
            case "up": ok = scrollUp(); break;
            case "left": ok = scrollLeft(); break;
            case "right": ok = scrollRight(); break;
            default: ok = scrollDown(); break;
        }
        return new ActionResult(ok, "dispatchGesture",
                ok ? "Swiped " + dir : "Scroll gesture cancelled by OS (check screen/overlay)", false);
    }

    private AccessibilityNodeInfo findLargestScrollable(AccessibilityNodeInfo node) {
        if (node == null || !node.isVisibleToUser()) return null;
        AccessibilityNodeInfo best = null;
        long bestArea = 0;
        if (node.isScrollable()) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            best = node;
            bestArea = Math.max(1, (long) r.width() * r.height());
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo cand = findLargestScrollable(node.getChild(i));
            if (cand != null) {
                Rect r = new Rect();
                cand.getBoundsInScreen(r);
                long area = (long) r.width() * r.height();
                if (area > bestArea) { best = cand; bestArea = area; }
            }
        }
        return best;
    }

    public ActionResult typeIntoNodeDetailed(int index, String text) {
        List<ScreenElement> snap = lastSnapshot;
        if (index >= 0 && index < snap.size()) {
            ScreenElement el = snap.get(index);
            if (el.isPassword) {
                return new ActionResult(false, "guard", "Password field blocked by sensitive-screen guard", true);
            }
            // Try direct ACTION_SET_TEXT before touching coordinates
            for (AccessibilityNodeInfo root : getTargetApplicationRoots(true)) {
                AccessibilityNodeInfo node = findBestMatchingNode(root, el);
                if (node != null && node.isEditable()) {
                    ActionResult direct = setTextOnNode(node, text);
                    if (direct.ok || direct.sensitiveBlocked) return direct;
                }
            }
            tap(el.centerX(), el.centerY());
            try { Thread.sleep(180); } catch (InterruptedException ignored) {}
        }
        return typeIntoFocusedDetailed(text);
    }

    public ActionResult typeIntoFocusedDetailed(String text) {
        if (text == null) return new ActionResult(false, "none", "Null text", false);
        for (AccessibilityNodeInfo root : getTargetApplicationRoots(true)) {
            AccessibilityNodeInfo target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (target == null) target = findFirstEditable(root);
            if (target != null) return setTextOnNode(target, text);
        }
        return new ActionResult(false, "none", "No editable input field found on target screen", false);
    }

    private ActionResult setTextOnNode(AccessibilityNodeInfo target, String text) {
        if (target.isPassword()) {
            return new ActionResult(false, "guard", "Blocked typing into password field", true);
        }
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            return new ActionResult(true, "ACTION_SET_TEXT", "Text entered directly into input", false);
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
        return new ActionResult(false, "ACTION_SET_TEXT", "Target field rejected ACTION_SET_TEXT & ACTION_PASTE", false);
    }

    public boolean tap(float x, float y) { return dispatchSingleStroke(x, y, x, y, 70); }
    public boolean longPress(float x, float y, long durationMs) { return dispatchSingleStroke(x, y, x, y, Math.max(550, durationMs)); }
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
        boolean isPointTap = Math.abs(x1 - x2) < 4f && Math.abs(y1 - y2) < 4f;
        // Keep swipes away from OEM side-edge back gesture zones (ColorOS / Realme UI),
        // while keeping direct point taps accurate for left/right edge icon buttons.
        float safeX = Math.max(24f, Math.min(80f, dm.widthPixels * 0.06f));
        float edgeX = isPointTap ? 8f : safeX;
        float safeTop = isPointTap ? 8f : Math.max(24f, dm.heightPixels * 0.05f);
        float safeBot = isPointTap ? 8f : Math.max(48f, dm.heightPixels * 0.06f);
        float cx1 = Math.max(edgeX, Math.min(dm.widthPixels - edgeX, x1));
        float cy1 = Math.max(safeTop, Math.min(dm.heightPixels - safeBot, y1));
        float cx2 = Math.max(edgeX, Math.min(dm.widthPixels - edgeX, x2));
        float cy2 = Math.max(safeTop, Math.min(dm.heightPixels - safeBot, y2));

        long safeDur = (cx1 == cx2 && cy1 == cy2) ? Math.max(100L, durationMs) : Math.max(160L, durationMs);
        Path path = new Path();
        path.moveTo(cx1, cy1);
        path.lineTo(cx2, cy2);

        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, safeDur))
                .build();

        Handler cbHandler = gestureHandler != null ? gestureHandler : mainHandler;
        // Avoid deadlocking if called on main looper, while still logging completion/cancellation!
        if (Looper.myLooper() == Looper.getMainLooper()) {
            boolean dispatched = dispatchGesture(gesture, new GestureResultCallback() {
                @Override public void onCompleted(GestureDescription gd) {
                    recordActionStatus(true, "dispatchGesture", "Stroke completed (" + (int) cx1 + "," + (int) cy1 + ")");
                }
                @Override public void onCancelled(GestureDescription gd) {
                    recordActionStatus(false, "dispatchGesture", "Gesture cancelled by Android/OEM skin");
                }
            }, cbHandler);
            if (!dispatched) recordActionStatus(false, "dispatchGesture", "OS rejected gesture dispatch (check Accessibility & overlay)");
            return dispatched;
        }

        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean ok = new AtomicBoolean(false);
        boolean dispatched = dispatchGesture(gesture, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription gd) {
                ok.set(true);
                recordActionStatus(true, "dispatchGesture", "Stroke completed");
                latch.countDown();
            }
            @Override public void onCancelled(GestureDescription gd) {
                ok.set(false);
                recordActionStatus(false, "dispatchGesture", "Gesture cancelled by Android/OEM skin");
                latch.countDown();
            }
        }, cbHandler);
        if (!dispatched) {
            recordActionStatus(false, "dispatchGesture", "OS rejected gesture dispatch (check Accessibility & restricted settings)");
            return false;
        }
        try {
            boolean done = latch.await(safeDur + 1800L, TimeUnit.MILLISECONDS);
            if (!done) {
                recordActionStatus(false, "dispatchGesture", "Gesture timed out after " + (safeDur + 1800L) + "ms");
                return false;
            }
        } catch (InterruptedException ignored) {
            recordActionStatus(false, "dispatchGesture", "Gesture wait interrupted");
            return false;
        }
        return ok.get();
    }

    public boolean scrollDown() {
        DisplayMetrics dm = getRealDisplayMetrics();
        return swipe(dm.widthPixels * 0.5f, dm.heightPixels * 0.74f, dm.widthPixels * 0.5f, dm.heightPixels * 0.25f, 380);
    }
    public boolean scrollUp() {
        DisplayMetrics dm = getRealDisplayMetrics();
        return swipe(dm.widthPixels * 0.5f, dm.heightPixels * 0.27f, dm.widthPixels * 0.5f, dm.heightPixels * 0.76f, 380);
    }
    public boolean scrollLeft() {
        DisplayMetrics dm = getRealDisplayMetrics();
        return swipe(dm.widthPixels * 0.80f, dm.heightPixels * 0.5f, dm.widthPixels * 0.20f, dm.heightPixels * 0.5f, 340);
    }
    public boolean scrollRight() {
        DisplayMetrics dm = getRealDisplayMetrics();
        return swipe(dm.widthPixels * 0.20f, dm.heightPixels * 0.5f, dm.widthPixels * 0.80f, dm.heightPixels * 0.5f, 340);
    }

    public boolean pressEnterOnFocused() {
        for (AccessibilityNodeInfo root : getTargetApplicationRoots(true)) {
            AccessibilityNodeInfo target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (target == null) target = findFirstEditable(root);
            if (target != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId())) return true;
            }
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

    public ActionResult performGlobalDetailed(String name) {
        if (name == null) {
            recordActionStatus(false, "global", "Empty action name");
            return new ActionResult(false, "performGlobalAction", "Empty action name", false);
        }
        String key = name.trim().toLowerCase(Locale.ROOT);
        int code;
        switch (key) {
            case "home":
            case "go_home": code = GLOBAL_ACTION_HOME; break;
            case "back":
            case "go_back": code = GLOBAL_ACTION_BACK; break;
            case "recents":
            case "apps": code = GLOBAL_ACTION_RECENTS; break;
            case "notifications":
            case "open_notifications": code = GLOBAL_ACTION_NOTIFICATIONS; break;
            case "quick_settings": code = GLOBAL_ACTION_QUICK_SETTINGS; break;
            case "power":
            case "power_dialog": code = GLOBAL_ACTION_POWER_DIALOG; break;
            case "screenshot":
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                    recordActionStatus(false, key, "Global screenshot requires Android 9+");
                    return new ActionResult(false, "performGlobalAction", "Global screenshot requires Android 9+", false);
                }
                code = GLOBAL_ACTION_TAKE_SCREENSHOT;
                break;
            case "lock":
            case "lock_screen":
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                    recordActionStatus(false, key, "Lock screen requires Android 9+");
                    return new ActionResult(false, "performGlobalAction", "Lock screen requires Android 9+", false);
                }
                code = GLOBAL_ACTION_LOCK_SCREEN;
                break;
            default:
                recordActionStatus(false, key, "Unknown global action: " + name);
                return new ActionResult(false, "performGlobalAction", "Unknown global action: " + name, false);
        }
        try {
            boolean ok = performGlobalAction(code);
            String msg = ok ? "Executed global action: " + key : "Android rejected global action: " + key;
            recordActionStatus(ok, key, msg);
            return new ActionResult(ok, "performGlobalAction", msg, false);
        } catch (Throwable t) {
            String msg = "performGlobalAction exception: " + t.getMessage();
            recordActionStatus(false, key, msg);
            return new ActionResult(false, "performGlobalAction", msg, false);
        }
    }

    public boolean performGlobal(String name) {
        return performGlobalDetailed(name).ok;
    }

    public static String getLastPackage() { return lastPackage; }
    public static long getLastUpdateMs() { return lastUpdateMs; }
}
