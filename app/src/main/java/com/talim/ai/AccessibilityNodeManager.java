package com.talim.ai;

import android.graphics.Rect;
import android.os.Build;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Semantic AccessibilityNodeInfo inspection utilities with safe node recycling on API < 33.
 * Centralizes discovery of buttons, editable fields, clickable nodes, scrollable containers,
 * image descriptions, selected elements, focused elements, and search fields.
 */
public final class AccessibilityNodeManager {
    private AccessibilityNodeManager() {}

    public static void recycleQuietly(AccessibilityNodeInfo node) {
        if (node != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            try { node.recycle(); } catch (Throwable ignored) {}
        }
    }

    public static String nodeLabel(AccessibilityNodeInfo node) {
        if (node == null) return "";
        if (node.isPassword()) return "";
        CharSequence t = node.getText();
        if (t != null && t.length() > 0) return t.toString().trim();
        CharSequence d = node.getContentDescription();
        if (d != null && d.length() > 0) return d.toString().trim();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.getHintText() != null) {
            return node.getHintText().toString().trim();
        }
        return "";
    }

    public static boolean isButtonLike(TalimAccessibilityService.ScreenElement el) {
        if (el == null || el.isPassword) return false;
        String cls = el.className.toLowerCase(Locale.ROOT);
        return el.clickable && (cls.contains("button") || cls.contains("tab") || cls.contains("chip")
                || cls.contains("image") || !el.bestLabel().isEmpty());
    }

    public static List<TalimAccessibilityService.ScreenElement> findButtons(TalimAccessibilityService.ScreenSnapshot snap) {
        List<TalimAccessibilityService.ScreenElement> out = new ArrayList<>();
        if (snap == null) return out;
        for (TalimAccessibilityService.ScreenElement el : snap.elements) {
            if (isButtonLike(el)) out.add(el);
        }
        return out;
    }

    public static List<TalimAccessibilityService.ScreenElement> findEditableFields(TalimAccessibilityService.ScreenSnapshot snap) {
        List<TalimAccessibilityService.ScreenElement> out = new ArrayList<>();
        if (snap == null) return out;
        for (TalimAccessibilityService.ScreenElement el : snap.elements) {
            if (el.editable && !el.isPassword) out.add(el);
        }
        return out;
    }

    public static List<TalimAccessibilityService.ScreenElement> findScrollableContainers(TalimAccessibilityService.ScreenSnapshot snap) {
        List<TalimAccessibilityService.ScreenElement> out = new ArrayList<>();
        if (snap == null) return out;
        for (TalimAccessibilityService.ScreenElement el : snap.elements) {
            if (el.scrollable) out.add(el);
        }
        return out;
    }

    public static List<TalimAccessibilityService.ScreenElement> findImageDescriptions(TalimAccessibilityService.ScreenSnapshot snap) {
        List<TalimAccessibilityService.ScreenElement> out = new ArrayList<>();
        if (snap == null) return out;
        for (TalimAccessibilityService.ScreenElement el : snap.elements) {
            if (el.className.toLowerCase(Locale.ROOT).contains("image") && !el.contentDesc.isEmpty()) {
                out.add(el);
            }
        }
        return out;
    }

    public static List<TalimAccessibilityService.ScreenElement> findSelectedElements(TalimAccessibilityService.ScreenSnapshot snap) {
        List<TalimAccessibilityService.ScreenElement> out = new ArrayList<>();
        if (snap == null) return out;
        for (TalimAccessibilityService.ScreenElement el : snap.elements) {
            if (el.checked) out.add(el);
        }
        return out;
    }

    public static TalimAccessibilityService.ScreenElement findSearchElement(TalimAccessibilityService.ScreenSnapshot snap) {
        if (snap == null) return null;
        TalimAccessibilityService.ScreenElement fallbackEditable = null;
        for (TalimAccessibilityService.ScreenElement el : snap.elements) {
            if (el.isPassword) continue;
            String t = el.text.toLowerCase(Locale.ROOT);
            String d = el.contentDesc.toLowerCase(Locale.ROOT);
            String id = el.viewId.toLowerCase(Locale.ROOT);
            if (t.contains("search") || d.contains("search") || id.contains("search")
                    || t.contains("खोज") || d.contains("explore")) {
                if (el.editable) return el;
                if (fallbackEditable == null) fallbackEditable = el;
            }
        }
        return fallbackEditable;
    }

    public static TalimAccessibilityService.ScreenElement findBestMatchByLabels(
            TalimAccessibilityService.ScreenSnapshot snap, String... keywords
    ) {
        if (snap == null || keywords == null) return null;
        TalimAccessibilityService.ScreenElement partial = null;
        for (String kw : keywords) {
            if (kw == null || kw.trim().isEmpty()) continue;
            String q = kw.trim().toLowerCase(Locale.ROOT);
            for (TalimAccessibilityService.ScreenElement el : snap.elements) {
                if (el.isPassword) continue;
                String t = el.text.toLowerCase(Locale.ROOT);
                String d = el.contentDesc.toLowerCase(Locale.ROOT);
                String id = el.viewId.toLowerCase(Locale.ROOT);
                if (t.equals(q) || d.equals(q)) return el;
                if (partial == null && (t.contains(q) || d.contains(q) || id.contains(q))) {
                    partial = el;
                }
            }
        }
        return partial;
    }

    public static String describeBoundsHint(TalimAccessibilityService.ScreenElement el, int w, int h) {
        if (el == null || w <= 0 || h <= 0) return "";
        Rect r = el.bounds;
        String v = r.centerY() < h / 3 ? "top" : (r.centerY() > (2 * h) / 3 ? "bottom" : "middle");
        String hz = r.centerX() < w / 3 ? "left" : (r.centerX() > (2 * w) / 3 ? "right" : "center");
        return v + "-" + hz;
    }
}
