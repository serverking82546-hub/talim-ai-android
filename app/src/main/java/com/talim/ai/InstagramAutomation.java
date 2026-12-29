package com.talim.ai;

import java.util.Locale;

/**
 * Dynamic, semantic Instagram automation controller (zero hardcoded coordinates).
 * Uses AccessibilityNodeManager labels/content descriptions first, falls back cleanly
 * with honest Aim Grid guidance when Instagram hides a node, and strictly requires
 * confirmation before externally visible actions (like, follow, send_message, post).
 */
public final class InstagramAutomation {
    public static final String INSTAGRAM_PKG = "com.instagram.android";

    private InstagramAutomation() {}

    public static String detectInstagramScreen(TalimAccessibilityService.ScreenSnapshot snap) {
        if (snap == null) return "unknown";
        String pkg = snap.packageName == null ? "" : snap.packageName.toLowerCase(Locale.ROOT);
        if (!pkg.contains("instagram")) return "not_instagram";
        if (AccessibilityNodeManager.findBestMatchByLabels(snap, "Add a comment", "Comments") != null) return "comments";
        if (AccessibilityNodeManager.findBestMatchByLabels(snap, "Edit profile", "Share profile", "Posts", "Followers") != null) return "profile";
        if (AccessibilityNodeManager.findBestMatchByLabels(snap, "Search", "Search Meta AI", "Ask Meta AI") != null
                && AccessibilityNodeManager.findEditableFields(snap).size() > 0) return "search";
        if (AccessibilityNodeManager.findBestMatchByLabels(snap, "Audio is muted", "Original audio", "Reels") != null) return "reels";
        if (AccessibilityNodeManager.findBestMatchByLabels(snap, "Notifications", "Activity", "Follow Requests") != null) return "notifications";
        if (AccessibilityNodeManager.findBestMatchByLabels(snap, "Settings and activity", "Account Center") != null) return "settings";
        if (AccessibilityNodeManager.findBestMatchByLabels(snap, "Your story", "Home", "Search and explore") != null) return "feed";
        return "unknown";
    }

    public static TalimAccessibilityService.ActionResult execute(
            DeviceController device, TalimAccessibilityService acc,
            String subAction, String textArg, boolean confirmed
    ) {
        if (acc == null) {
            return new TalimAccessibilityService.ActionResult(false, "none",
                    "AccessibilityService live connected nahi hai — Control tab se enable karo.", false);
        }
        String act = subAction == null ? "" : subAction.trim().toLowerCase(Locale.ROOT);

        // Enforce confirmation gate for externally visible actions
        if (!confirmed && (act.equals("like") || act.equals("follow") || act.equals("post") || act.equals("send_message"))) {
            return new TalimAccessibilityService.ActionResult(false, "confirm_required",
                    "Action '" + act + "' externally visible hai — user confirmation required.", false);
        }

        // Launch Instagram first when not already in foreground for tab actions
        TalimAccessibilityService.ScreenSnapshot snap = acc.captureScreenSnapshot(true);
        if (snap.sensitive) {
            return new TalimAccessibilityService.ActionResult(false, "guard",
                    "Sensitive/login/password screen guard active — automation paused.", true);
        }

        switch (act) {
            case "home_feed":
                return clickAny(acc, "Home", "Home tab", "Feed");
            case "open_search":
                return clickAny(acc, "Search and explore", "Search", "Explore");
            case "open_reels":
                return clickAny(acc, "Reels", "Reels tab");
            case "open_profile":
                return clickAny(acc, "Profile", "Profile tab");
            case "open_notifications":
                return clickAny(acc, "Notifications", "Activity", "Notification");
            case "open_comments":
                return clickAny(acc, "Comment", "Comments", "Add a comment");
            case "open_settings":
                return clickAny(acc, "Options", "Menu", "Settings and activity", "Settings");
            case "read_captions": {
                String txt = ScreenReader.readVisibleTextOffline(acc, false);
                return new TalimAccessibilityService.ActionResult(true, "screen_read", txt, false, true);
            }
            case "draft_caption":
                if (textArg == null || textArg.trim().isEmpty()) {
                    return new TalimAccessibilityService.ActionResult(false, "none", "Caption text khali hai.", false);
                }
                return acc.typeIntoFocusedDetailed(textArg.trim());
            case "search_account": {
                TalimAccessibilityService.ActionResult openS = clickAny(acc, "Search and explore", "Search");
                if (openS.ok) {
                    try { Thread.sleep(350L); } catch (InterruptedException ignored) {}
                }
                TalimAccessibilityService.ActionResult typed = acc.typeIntoFocusedDetailed(textArg == null ? "" : textArg.trim());
                if (typed.ok) {
                    try { Thread.sleep(200L); } catch (InterruptedException ignored) {}
                    acc.pressEnterOnFocused();
                }
                return typed;
            }
            case "open_visible_profile": {
                // Choose first clickable profile/account row below search bar (never hardcoded coords)
                TalimAccessibilityService.ScreenSnapshot cur = acc.captureScreenSnapshot(true);
                int minTop = Math.round(cur.height * 0.16f);
                int maxBot = Math.round(cur.height * 0.88f);
                for (TalimAccessibilityService.ScreenElement el : cur.elements) {
                    if (el.isPassword || el.editable) continue;
                    String lbl = el.bestLabel().toLowerCase(Locale.ROOT);
                    if (el.clickable && el.bounds.top >= minTop && el.bounds.bottom <= maxBot
                            && !lbl.isEmpty() && !lbl.equals("search") && !lbl.equals("clear") && !lbl.equals("back")
                            && !lbl.equals("cancel") && !lbl.equals("reels") && !lbl.equals("home")) {
                        return acc.clickNodeByIndexDetailed(el.index);
                    }
                }
                return new TalimAccessibilityService.ActionResult(false, "none",
                        "Visible matching profile row nahi mila. Aim Grid (e.g. C4) ya online Vision try karo.", false);
            }
            case "open_visible_post": {
                TalimAccessibilityService.ScreenSnapshot cur = acc.captureScreenSnapshot(true);
                int minTop = Math.round(cur.height * 0.14f);
                int maxBot = Math.round(cur.height * 0.88f);
                for (TalimAccessibilityService.ScreenElement el : cur.elements) {
                    if (el.isPassword) continue;
                    String cls = el.className.toLowerCase(Locale.ROOT);
                    String desc = el.contentDesc.toLowerCase(Locale.ROOT);
                    boolean looksMedia = desc.contains("photo") || desc.contains("post") || desc.contains("reel")
                            || desc.contains("video") || cls.contains("imageview");
                    if (looksMedia && el.bounds.top >= minTop && el.bounds.bottom <= maxBot
                            && el.bounds.width() > cur.width / 5 && el.bounds.height() > cur.height / 12) {
                        return acc.clickNodeByIndexDetailed(el.index);
                    }
                }
                return new TalimAccessibilityService.ActionResult(false, "none",
                        "Visible photo/post node nahi mila — Instagram ne description hide kiya ho sakta hai. Aim Grid (e.g. D5) se tap kar sakte ho.", false);
            }
            case "like":
                return clickAny(acc, "Like", "Double tap to like");
            case "follow":
                return clickAny(acc, "Follow");
            case "post":
                return clickAny(acc, "Share", "Post", "Publish");
            case "send_message":
                return clickAny(acc, "Send", "Send message");
            default:
                return new TalimAccessibilityService.ActionResult(false, "none",
                        "Unsupported Instagram action: " + act, false);
        }
    }

    private static TalimAccessibilityService.ActionResult clickAny(TalimAccessibilityService acc, String... labels) {
        for (String lbl : labels) {
            TalimAccessibilityService.ActionResult r = acc.clickNodeByTextDetailed(lbl);
            if (r.ok || r.sensitiveBlocked) return r;
        }
        return new TalimAccessibilityService.ActionResult(false, "none",
                "Control not visible in current app screen (tried semantic labels). Aim Grid (A1..H12) ya scroll try karo.", false);
    }
}
