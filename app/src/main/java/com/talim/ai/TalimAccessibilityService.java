package com.talim.ai;

import android.accessibilityservice.AccessibilityService;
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
 * 2. Multimodal screenshot capture on Android 11+ (API 30+).
 * 3. Precision gestures: tap, double-tap, long-press, swipe, scroll left/right/up/down.
 * 4. Smart node actions: tap by index/text, type text with clipboard paste fallback, press enter.
 * 5. System global actions: HOME, BACK, RECENTS, NOTIFICATIONS, QUICK_SETTINGS, SCREENSHOT, LOCK.
 */
public class TalimAccessibilityService extends AccessibilityService {
    private static final String TAG = "TalimAccessibility";
    private static final int MAX_NODES = 120;
    private static final int MAX_TEXT_LEN = 120;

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
                int index,
                String text,
                String contentDesc,
                String viewId,
                String className,
                String packageName,
                boolean clickable,
                boolean editable,
                boolean scrollable,
                boolean checked,
                boolean isPassword,
                Rect bounds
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

        public int centerX() {
            return bounds.centerX();
        }

        public int centerY() {
            return bounds.centerY();
        }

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
                String flags = (clickable ? "K" : "") + (editable ? "E" : "") + (scrollable ? "S" : "") + (checked ? "C" : "");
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

        public ScreenSnapshot(String pkg, String cls, int w, int h, List<ScreenElement> els, String compact) {
            this.packageName = pkg;
            this.activityClass = cls;
            this.width = w;
            this.height = h;
            this.elements = els;
            this.compactText = compact;
        }

        public JSONObject toJson() {
            JSONObject root = new JSONObject();
            try {
                root.put("package", packageName);
                root.put("activity", activityClass);
                root.put("screen", width + "x" + height);
                root.put("elementCount", elements.size());
                root.put("summary", compactText);
                JSONArray arr = new JSONArray();
                for (ScreenElement el : elements) {
                    arr.put(el.toJson());
                }
                root.put("elements", arr);
            } catch (Exception ignored) {}
            return root;
        }
    }

    public static TalimAccessibilityService getInstance() {
        return instance;
    }

    public static boolean isRunning() {
        return instance != null;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        Log.i(TAG, "TalimAccessibilityService connected");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        CharSequence pkg = event.getPackageName();
        CharSequence cls = event.getClassName();
        if (pkg != null && pkg.length() > 0) {
            String p = pkg.toString();
            // Keep focus tracking accurate even when floating overlay is shown
            if (!p.equals(getPackageName()) || event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                lastPackage = p;
                if (cls != null) lastClass = cls.toString();
                lastUpdateMs = System.currentTimeMillis();
            }
        }
    }

    @Override
    public void onInterrupt() {
        Log.w(TAG, "TalimAccessibilityService interrupted");
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (instance == this) instance = null;
        bgExecutor.shutdownNow();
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
     * Reads the active screen (plus interactive dialogs/sheets) into a token-efficient indexed map.
     * Masks password inputs so secrets are never sent to Gemini.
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
                    // Skip system navigation/status chrome and our own floating overlay pill
                    if (type == AccessibilityWindowInfo.TYPE_SYSTEM) continue;
                    AccessibilityNodeInfo r = win.getRoot();
                    if (r == null) continue;
                    String pkg = r.getPackageName() != null ? r.getPackageName().toString() : "";
                    if (pkg.equals(getPackageName()) && windows.size() > 1 && type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                        continue;
                    }
                    if (win.isActive() && !pkg.isEmpty()) {
                        activePkg = pkg;
                    }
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

        StringBuilder sb = new StringBuilder();
        sb.append("App: ").append(activePkg.isEmpty() ? "unknown" : activePkg)
                .append(" (").append(dm.widthPixels).append("x").append(dm.heightPixels).append(")\n");
        for (ScreenElement el : elements) {
            sb.append('[').append(el.index).append("] ").append(el.shortClass());
            String label = el.bestLabel();
            if (!label.isEmpty()) {
                sb.append(" \"").append(label.replace('\n', ' ')).append('"');
            }
            String flags = (el.clickable ? " click" : "")
                    + (el.editable ? " input" : "")
                    + (el.scrollable ? " scroll" : "")
                    + (el.checked ? " checked" : "");
            if (!flags.isEmpty()) sb.append(" {").append(flags.trim()).append('}');
            sb.append(" @(").append(el.centerX()).append(',').append(el.centerY()).append(")\n");
        }
        return new ScreenSnapshot(activePkg, lastClass, dm.widthPixels, dm.heightPixels, elements, sb.toString().trim());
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

        boolean meaningful = onScreen && (!text.isEmpty() || !desc.isEmpty() || clickable || editable || scrollable);
        if (meaningful) {
            out.add(new ScreenElement(
                    out.size(),
                    text,
                    desc,
                    vid,
                    cls,
                    pkg,
                    clickable,
                    editable,
                    scrollable,
                    checked,
                    isPass,
                    bounds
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
        if (s.length() <= max) return s;
        return s.substring(0, max - 1) + "…";
    }

    /**
     * Captures a downscaled JPEG screenshot as base64 on Android 11+ (API 30+).
     * Returns null gracefully on older versions or DRM-protected windows.
     */
    public String captureScreenshotBase64(int maxWidth, int jpegQuality) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null;
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> result = new AtomicReference<>(null);
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, bgExecutor, new TakeScreenshotCallback() {
                @Override
                public void onSuccess(ScreenshotResult screenshot) {
                    Bitmap hw = null;
                    Bitmap sw = null;
                    Bitmap scaled = null;
                    try {
                        hw = Bitmap.wrapHardwareBuffer(screenshot.getHardwareBuffer(), screenshot.getColorSpace());
                        if (hw != null) {
                            sw = hw.copy(Bitmap.Config.ARGB_8888, false);
                            int w = sw.getWidth();
                            int h = sw.getHeight();
                            if (w > maxWidth && maxWidth > 0) {
                                int nh = Math.max(1, (int) ((long) h * maxWidth / w));
                                scaled = Bitmap.createScaledBitmap(sw, maxWidth, nh, true);
                            } else {
                                scaled = sw;
                            }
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
    // PRECISION GESTURES & TOUCH ACTIONS
    // =========================================================================

    public boolean tap(float x, float y) {
        return dispatchSingleStroke(x, y, x, y, 65);
    }

    public boolean longPress(float x, float y, long durationMs) {
        return dispatchSingleStroke(x, y, x, y, Math.max(500, durationMs));
    }

    public boolean doubleTap(float x, float y) {
        boolean first = tap(x, y);
        try { Thread.sleep(110); } catch (InterruptedException ignored) {}
        boolean second = tap(x, y);
        return first && second;
    }

    public boolean swipe(float x1, float y1, float x2, float y2, long durationMs) {
        return dispatchSingleStroke(x1, y1, x2, y2, Math.max(80, Math.min(1800, durationMs)));
    }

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
                @Override
                public void onCompleted(GestureDescription gestureDescription) {
                    ok.set(true);
                    latch.countDown();
                }

                @Override
                public void onCancelled(GestureDescription gestureDescription) {
                    ok.set(false);
                    latch.countDown();
                }
            }, null);
            if (!dispatched) latch.countDown();
        });
        try {
            latch.await(durationMs + 1500L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {}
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

    public boolean tapNodeByIndex(int index) {
        List<ScreenElement> snap = lastSnapshot;
        if (index < 0 || index >= snap.size()) return false;
        ScreenElement el = snap.get(index);
        return tap(el.centerX(), el.centerY());
    }

    public boolean tapByText(String query) {
        if (query == null || query.trim().isEmpty()) return false;
        String q = query.trim().toLowerCase(Locale.ROOT);
        ScreenSnapshot snap = captureScreenSnapshot();
        ScreenElement exact = null;
        ScreenElement partial = null;
        for (ScreenElement el : snap.elements) {
            String t = el.text.toLowerCase(Locale.ROOT);
            String d = el.contentDesc.toLowerCase(Locale.ROOT);
            if (t.equals(q) || d.equals(q)) {
                exact = el;
                break;
            }
            if (partial == null && (t.contains(q) || d.contains(q))) {
                partial = el;
            }
        }
        ScreenElement target = exact != null ? exact : partial;
        if (target == null) return false;
        return tap(target.centerX(), target.centerY());
    }

    public boolean typeIntoNode(int index, String text) {
        List<ScreenElement> snap = lastSnapshot;
        if (index >= 0 && index < snap.size()) {
            ScreenElement el = snap.get(index);
            // Focus/tap first so soft-input and editable node activate cleanly
            tap(el.centerX(), el.centerY());
            try { Thread.sleep(160); } catch (InterruptedException ignored) {}
        }
        return typeIntoFocused(text);
    }

    public boolean typeIntoFocused(String text) {
        if (text == null) return false;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;

        AccessibilityNodeInfo target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (target == null) {
            target = findFirstEditable(root);
        }
        if (target == null) return false;

        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        boolean ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        if (!ok) {
            // Clipboard paste fallback for apps that ignore ACTION_SET_TEXT
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("talim", text));
                    ok = target.performAction(AccessibilityNodeInfo.ACTION_PASTE);
                }
            } catch (Throwable ignored) {}
        }
        return ok;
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
            AccessibilityNodeInfo child = node.getChild(i);
            AccessibilityNodeInfo found = findFirstEditable(child);
            if (found != null) return found;
        }
        return null;
    }

    public boolean performGlobal(String name) {
        if (name == null) return false;
        switch (name.trim().toLowerCase(Locale.ROOT)) {
            case "home":
            case "go_home":
                return performGlobalAction(GLOBAL_ACTION_HOME);
            case "back":
            case "go_back":
                return performGlobalAction(GLOBAL_ACTION_BACK);
            case "recents":
            case "apps":
                return performGlobalAction(GLOBAL_ACTION_RECENTS);
            case "notifications":
            case "open_notifications":
                return performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS);
            case "quick_settings":
                return performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS);
            case "power":
            case "power_dialog":
                return performGlobalAction(GLOBAL_ACTION_POWER_DIALOG);
            case "screenshot":
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    return performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT);
                }
                return false;
            case "lock":
            case "lock_screen":
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    return performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
                }
                return false;
            default:
                return false;
        }
    }

    public static String getLastPackage() {
        return lastPackage;
    }

    public static long getLastUpdateMs() {
        return lastUpdateMs;
    }
}
