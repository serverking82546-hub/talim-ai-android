package com.talim.ai;

import android.graphics.Bitmap;

import java.util.ArrayList;
import java.util.List;

/**
 * Intelligent offline-capable ScreenReader built on AccessibilityNodeManager + OfflineOCRManager.
 * Strictly masks/skips passwords, OTP hints, and banking input contents.
 */
public final class ScreenReader {
    private ScreenReader() {}

    public static String describeCurrentApp(TalimAccessibilityService acc) {
        if (acc == null) return "Accessibility screen control live connected nahi hai.";
        TalimAccessibilityService.ScreenSnapshot snap = acc.captureScreenSnapshot(false);
        String pkg = snap.packageName.isEmpty() ? "Unknown" : snap.packageName;
        return "Abhi '" + shortName(pkg) + "' (" + pkg + ") open hai. "
                + snap.elements.size() + " elements visible hain"
                + (snap.sensitive ? " (Sensitive screen guard active)." : ".");
    }

    public static String listVisibleButtons(TalimAccessibilityService acc) {
        if (acc == null) return "Accessibility screen control live connected nahi hai.";
        TalimAccessibilityService.ScreenSnapshot snap = acc.captureScreenSnapshot(false);
        if (snap.sensitive) {
            return "Sensitive/credential screen detect hui hai (" + snap.sensitiveReason + "). Privacy ke liye buttons list skip kar rahi hoon.";
        }
        List<TalimAccessibilityService.ScreenElement> btns = AccessibilityNodeManager.findButtons(snap);
        if (btns.isEmpty()) return "Is screen par koi labelled button nahi mila.";
        List<String> names = new ArrayList<>();
        for (TalimAccessibilityService.ScreenElement el : btns) {
            String lbl = el.bestLabel().replace('\n', ' ').trim();
            if (!lbl.isEmpty() && !names.contains(lbl)) names.add(trim(lbl, 28));
            if (names.size() >= 10) break;
        }
        return names.isEmpty()
                ? (btns.size() + " unlabelled clickable controls visible hain — Aim Grid (A1..H12) se tap kar sakte ho.")
                : ("Visible buttons: " + join(names, ", "));
    }

    public static String listVisibleOptions(TalimAccessibilityService acc) {
        if (acc == null) return "Accessibility screen control live connected nahi hai.";
        TalimAccessibilityService.ScreenSnapshot snap = acc.captureScreenSnapshot(false);
        if (snap.sensitive) return "Sensitive screen guard active hai — options hide kiye gaye hain.";
        List<String> items = new ArrayList<>();
        for (TalimAccessibilityService.ScreenElement el : snap.elements) {
            if (el.isPassword) continue;
            String lbl = el.bestLabel().replace('\n', ' ').trim();
            if (lbl.length() >= 2 && !items.contains(lbl)) items.add(trim(lbl, 30));
            if (items.size() >= 12) break;
        }
        return items.isEmpty() ? "Koi readable options nahi mile." : ("Screen options: " + join(items, ", "));
    }

    public static String findSearchField(TalimAccessibilityService acc) {
        if (acc == null) return "Accessibility screen control live connected nahi hai.";
        TalimAccessibilityService.ScreenSnapshot snap = acc.captureScreenSnapshot(false);
        TalimAccessibilityService.ScreenElement el = AccessibilityNodeManager.findSearchElement(snap);
        if (el == null) return "Is screen par search field/button visible nahi hai.";
        String pos = AccessibilityNodeManager.describeBoundsHint(el, snap.width, snap.height);
        return "Search control '" + (el.bestLabel().isEmpty() ? "Search" : el.bestLabel())
                + "' screen ke " + pos + " hisse me @(" + el.centerX() + "," + el.centerY() + ") par hai.";
    }

    public static String readVisibleTextOffline(TalimAccessibilityService acc, boolean tryOcrFallback) {
        if (acc == null) return "Accessibility screen control live connected nahi hai.";
        TalimAccessibilityService.ScreenSnapshot snap = acc.captureScreenSnapshot(false);
        if (snap.sensitive) {
            return "Privacy guard: " + shortName(snap.packageName) + " par sensitive field detect hui hai (" + snap.sensitiveReason + "). Content read nahi kiya ja raha.";
        }
        if (!snap.elements.isEmpty()) {
            return OfflineCommandBrain.summarizeSnapshotOffline(snap);
        }
        if (tryOcrFallback) {
            Bitmap bmp = acc.captureRawScreenshotBitmapForOcr();
            try {
                OfflineOCRManager.OcrResult ocr = OfflineOCRManager.analyzeBitmap(bmp);
                if (!ocr.text.isEmpty()) return "Offline OCR (" + shortName(snap.packageName) + "): " + trim(ocr.text, 260);
                return ocr.note;
            } finally {
                if (bmp != null) bmp.recycle();
            }
        }
        return "Is screen par readable Accessibility text nahi mila.";
    }

    public static String summarizeScreenOffline(TalimAccessibilityService acc) {
        if (acc == null) return "Accessibility screen control live connected nahi hai.";
        TalimAccessibilityService.ScreenSnapshot snap = acc.captureScreenSnapshot(false);
        if (snap.sensitive) return "Sensitive screen active hai (" + snap.sensitiveReason + ") — summary withheld for safety.";
        int btns = AccessibilityNodeManager.findButtons(snap).size();
        int inputs = AccessibilityNodeManager.findEditableFields(snap).size();
        int scrolls = snap.scrollableCount;
        String base = readVisibleTextOffline(acc, false);
        return shortName(snap.packageName) + " page: " + btns + " clickable, " + inputs + " input, " + scrolls
                + " scrollable" + (snap.popupOpen ? " (popup open)" : "") + ". " + base;
    }

    private static String shortName(String pkg) {
        if (pkg == null || pkg.isEmpty()) return "app";
        int dot = pkg.lastIndexOf('.');
        return dot >= 0 && dot < pkg.length() - 1 ? pkg.substring(dot + 1) : pkg;
    }

    private static String trim(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    private static String join(List<String> list, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(list.get(i));
        }
        return sb.toString();
    }
}
