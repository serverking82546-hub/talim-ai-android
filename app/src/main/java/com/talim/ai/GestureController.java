package com.talim.ai;

import android.util.DisplayMetrics;

/**
 * High-level GestureController built on TalimAccessibilityService:
 * Supports single tap, double tap, long press, directional swipes (normal or short "thoda"),
 * scroll forward/backward, and scroll-to-visible-target loops with honest verification.
 */
public final class GestureController {
    private static final int MAX_SCROLL_SEARCH_STEPS = 6;

    private GestureController() {}

    public static TalimAccessibilityService.ActionResult swipeDirection(
            TalimAccessibilityService acc, String dir, boolean shortStep
    ) {
        if (acc == null) {
            return new TalimAccessibilityService.ActionResult(false, "none", "AccessibilityService live instance not connected", false);
        }
        DisplayMetrics dm = acc.getRealDisplayMetrics();
        int w = dm.widthPixels;
        int h = dm.heightPixels;
        float fracStart = shortStep ? 0.62f : 0.76f;
        float fracEnd = shortStep ? 0.38f : 0.24f;
        long dur = shortStep ? 280L : 380L;
        String d = dir == null ? "down" : dir.trim().toLowerCase(java.util.Locale.ROOT);
        float x1, y1, x2, y2;
        switch (d) {
            case "up":
                x1 = w * 0.5f; y1 = h * fracEnd; x2 = w * 0.5f; y2 = h * fracStart;
                break;
            case "left":
                x1 = w * (shortStep ? 0.66f : 0.82f); y1 = h * 0.5f;
                x2 = w * (shortStep ? 0.34f : 0.18f); y2 = h * 0.5f;
                break;
            case "right":
                x1 = w * (shortStep ? 0.34f : 0.18f); y1 = h * 0.5f;
                x2 = w * (shortStep ? 0.66f : 0.82f); y2 = h * 0.5f;
                break;
            default:
                x1 = w * 0.5f; y1 = h * fracStart; x2 = w * 0.5f; y2 = h * fracEnd;
                break;
        }
        TalimAccessibilityService.ScreenSnapshot before = acc.captureScreenSnapshot(false);
        boolean ok = acc.swipe(x1, y1, x2, y2, dur);
        boolean changed = false;
        if (ok) {
            try { Thread.sleep(240L); } catch (InterruptedException ignored) {}
            TalimAccessibilityService.ScreenSnapshot after = acc.captureScreenSnapshot(false);
            changed = ActionVerificationManager.verifyScreenTransition(
                    before.packageName, after.packageName, before.stateSignature(), after.stateSignature(), null, null
            ).verified;
        }
        return new TalimAccessibilityService.ActionResult(ok, "dispatchGesture",
                ok ? ("Swiped " + d + (shortStep ? " (short)" : "") + (changed ? " (verified)" : " (no tree delta)"))
                        : "Swipe gesture rejected/cancelled by Android/OEM", false, changed);
    }

    public static TalimAccessibilityService.ActionResult scrollToVisibleTarget(
            TalimAccessibilityService acc, String targetQuery
    ) {
        if (acc == null) {
            return new TalimAccessibilityService.ActionResult(false, "none", "AccessibilityService live instance not connected", false);
        }
        String q = targetQuery == null ? "" : targetQuery.trim();
        if (q.isEmpty()) {
            return new TalimAccessibilityService.ActionResult(false, "none", "Empty scroll target", false);
        }
        for (int i = 0; i < MAX_SCROLL_SEARCH_STEPS; i++) {
            if (!ScreenStateManager.isAutomationEnabled()) {
                return new TalimAccessibilityService.ActionResult(false, "emergency_stop", "Automation stopped by user", false);
            }
            TalimAccessibilityService.ScreenSnapshot snap = acc.captureScreenSnapshot(true);
            TalimAccessibilityService.ScreenElement found = AccessibilityNodeManager.findBestMatchByLabels(snap, q);
            if (found != null) {
                return new TalimAccessibilityService.ActionResult(true, "scroll_to_target",
                        "Found '" + found.bestLabel() + "' at [" + found.index + "] after " + i + " scroll(s)", false, true);
            }
            TalimAccessibilityService.ActionResult sc = acc.scrollNodeOrGestureDetailed("down");
            if (!sc.ok) return sc;
            try { Thread.sleep(360L); } catch (InterruptedException ignored) { break; }
        }
        return new TalimAccessibilityService.ActionResult(false, "scroll_to_target",
                "Target '" + q + "' not visible after " + MAX_SCROLL_SEARCH_STEPS + " scrolls.", false, false);
    }

    public static TalimAccessibilityService.ActionResult doubleTapElementByText(
            TalimAccessibilityService acc, String query
    ) {
        if (acc == null) {
            return new TalimAccessibilityService.ActionResult(false, "none", "AccessibilityService live instance not connected", false);
        }
        TalimAccessibilityService.ScreenSnapshot snap = acc.captureScreenSnapshot(true);
        if (snap.sensitive) {
            return new TalimAccessibilityService.ActionResult(false, "guard", "Sensitive screen guard paused double-tap: " + snap.sensitiveReason, true);
        }
        TalimAccessibilityService.ScreenElement el = AccessibilityNodeManager.findBestMatchByLabels(snap, query);
        if (el == null) {
            return new TalimAccessibilityService.ActionResult(false, "none", "Element '" + query + "' not found for double tap.", false);
        }
        boolean ok = acc.doubleTap(el.centerX(), el.centerY());
        return new TalimAccessibilityService.ActionResult(ok, "double_tap",
                ok ? ("Double-tapped '" + el.bestLabel() + "'") : "Double-tap gesture cancelled", false, ok);
    }
}
