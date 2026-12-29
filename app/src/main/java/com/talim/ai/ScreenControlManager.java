package com.talim.ai;

import android.content.Context;
import android.media.AudioManager;
import android.os.Build;
import android.provider.Settings;
import android.net.Uri;
import android.content.Intent;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Centralized native Android executor mapping parsed CommandIntentParser actions
 * onto AccessibilityNodeManager, GestureController, ScreenReader, InstagramAutomation,
 * A11yIme, AimGridMath, OfflineCommandBrain, and DeviceController with honest verification.
 */
public final class ScreenControlManager {
    private ScreenControlManager() {}

    public static JSONObject executeSingleStep(
            DeviceController device, CommandIntentParser.ParsedCommand cmd, boolean confirmed
    ) {
        JSONObject out = new JSONObject();
        try {
            if (cmd == null) return out.put("handled", false).put("ok", false);
            TalimAccessibilityService acc = TalimAccessibilityService.getInstance();
            Context ctx = device != null ? device.getContext() : null;

            switch (cmd.type) {
                case EMERGENCY_STOP:
                    ScreenStateManager.setAutomationEnabled(false, "Stopped by voice command");
                    return out.put("handled", true).put("ok", true).put("action", "emergency_stop")
                            .put("spoken", "Emergency stop: sab automation rok diya gaya hai.");
                case RESUME_AUTOMATION:
                    ScreenStateManager.setAutomationEnabled(true, "");
                    return out.put("handled", true).put("ok", true).put("action", "resume_automation")
                            .put("spoken", "Automation dobara enable kar diya gaya hai.");
                case CURRENT_APP:
                    return out.put("handled", true).put("ok", acc != null).put("action", "current_app")
                            .put("spoken", ScreenReader.describeCurrentApp(acc));
                case LIST_BUTTONS:
                    return out.put("handled", true).put("ok", acc != null).put("action", "list_buttons")
                            .put("spoken", ScreenReader.listVisibleButtons(acc));
                case LIST_OPTIONS:
                    return out.put("handled", true).put("ok", acc != null).put("action", "list_options")
                            .put("spoken", ScreenReader.listVisibleOptions(acc));
                case FIND_SEARCH_FIELD:
                    return out.put("handled", true).put("ok", acc != null).put("action", "find_search_field")
                            .put("spoken", ScreenReader.findSearchField(acc));
                case SCREEN_SUMMARIZE:
                    return out.put("handled", true).put("ok", acc != null).put("action", "screen_summarize")
                            .put("spoken", ScreenReader.summarizeScreenOffline(acc));
                case SCREEN_READ: {
                    if (acc == null) return needAcc(out, "screen_read");
                    String text = ScreenReader.readVisibleTextOffline(acc, true);
                    return out.put("handled", true).put("ok", true).put("action", "screen_read")
                            .put("needsReadScreen", true).put("spoken", text);
                }
                case NAV_HOME: return runGlobal(acc, "home", "Home screen");
                case NAV_BACK: return runGlobal(acc, "back", "Back");
                case NAV_RECENTS: return runGlobal(acc, "recents", "Recents");
                case NAV_NOTIFICATIONS: return runGlobal(acc, "notifications", "Notifications");
                case NAV_QUICK_SETTINGS: return runGlobal(acc, "quick_settings", "Quick Settings");
                case NAV_POWER_DIALOG: return runGlobal(acc, "power_dialog", "Power menu");
                case NAV_LOCK: return runGlobal(acc, "lock", "Screen lock");
                case SCREENSHOT: return runGlobal(acc, "screenshot", "Screenshot");
                case NAV_PREVIOUS_APP: {
                    String prev = ScreenStateManager.getPreviousForegroundPkg();
                    if (prev.isEmpty() || device == null) {
                        return runGlobal(acc, "recents", "Recents (previous app history unavailable)");
                    }
                    JSONObject lr = device.openAppDetailed(prev);
                    boolean ok = lr.optBoolean("ok", false);
                    return lr.put("handled", true).put("action", "previous_app")
                            .put("spoken", ok ? "Pichhle app par wapas ja raha hoon." : "Pichhla app nahi khula.");
                }
                case CLOSE_APP: {
                    // Android prohibits third-party apps from force-killing other apps; honestly go Home and explain.
                    JSONObject homeRes = runGlobal(acc, "home", "Home");
                    boolean ok = homeRes.optBoolean("ok", false);
                    return homeRes.put("action", "close_app")
                            .put("spoken", ok
                                    ? (cmd.target + " se bahar Home aa gaye. Background se hatane ke liye Recents se swipe karo.")
                                    : "Home action fail — Accessibility enable karo.");
                }
                case OPEN_APP_SETTINGS: {
                    if (acc == null || ctx == null) return needAcc(out, "open_app_settings");
                    String pkg = acc.captureScreenSnapshot(false).packageName;
                    if (pkg == null || pkg.isEmpty()) pkg = ctx.getPackageName();
                    Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try {
                        ctx.startActivity(i);
                        return out.put("handled", true).put("ok", true).put("action", "open_app_settings")
                                .put("spoken", "App settings khol di.");
                    } catch (Throwable t) {
                        return out.put("handled", true).put("ok", false).put("reason", t.getMessage())
                                .put("spoken", "App settings nahi khul payi.");
                    }
                }
                case OPEN_SETTING_PANEL:
                    if (ctx == null) return out.put("handled", false).put("ok", false);
                    JSONObject sr = OfflineCommandBrain.tryOpenSettingPanel(ctx, cmd.raw.toLowerCase(Locale.ROOT));
                    return sr != null ? sr : out.put("handled", false).put("ok", false);
                case OPEN_APP: {
                    if (device == null) return out.put("handled", true).put("ok", false).put("reason", "DeviceController unavailable");
                    JSONObject lr = device.openAppDetailed(cmd.target);
                    boolean ok = lr.optBoolean("ok", false);
                    String lbl = lr.optString("appLabel", cmd.target);
                    return lr.put("handled", true).put("action", "open_app")
                            .put("spoken", ok ? (lbl + " khol diya.") : lr.optString("error", cmd.target + " app nahi mila."));
                }
                case TAP_AIM_CELL: {
                    if (acc == null) return needAcc(out, "tap_aim");
                    TalimAccessibilityService.ActionResult r = acc.tapAimDetailed("", 0, 0, cmd.extra, cmd.part);
                    return r.toJson("tap_aim").put("handled", true)
                            .put("spoken", r.ok ? (cmd.extra + " par tap kar diya.") : ("Tap fail: " + r.reason));
                }
                case TAP_CENTER: {
                    if (acc == null) return needAcc(out, "tap_center");
                    TalimAccessibilityService.ActionResult r = acc.tapAimDetailed("screen", 500, 500, "", "");
                    return r.toJson("tap_center").put("handled", true)
                            .put("spoken", r.ok ? "Screen ke center par tap kar diya." : ("Tap fail: " + r.reason));
                }
                case ZOOM_AIM: {
                    if (acc == null) return needAcc(out, "zoom_aim");
                    String cell = "CENTER".equals(cmd.extra) ? "" : cmd.extra;
                    JSONObject zr = acc.zoomRegionDetailed("screen", 500, 500, cell, cmd.part, 0, 0);
                    boolean ok = zr.optBoolean("ok", false);
                    return zr.put("handled", true).put("action", "zoom_aim")
                            .put("spoken", ok ? ("Area zoom ready (" + zr.optString("aimedAt") + "). Ab lowercase cell ya tap bolo.")
                                    : ("Zoom fail: " + zr.optString("error")));
                }
                case SWIPE: {
                    if (acc == null) return needAcc(out, "swipe_" + cmd.extra);
                    TalimAccessibilityService.ActionResult r = GestureController.swipeDirection(acc, cmd.extra, cmd.shortStep);
                    return r.toJson("swipe_" + cmd.extra).put("handled", true)
                            .put("spoken", r.ok ? (cmd.extra + " swipe kar diya.") : ("Swipe fail: " + r.reason));
                }
                case SCROLL: {
                    if (acc == null) return needAcc(out, "scroll_" + cmd.extra);
                    TalimAccessibilityService.ActionResult r;
                    if ("top".equals(cmd.extra)) {
                        acc.scrollNodeOrGestureDetailed("up");
                        r = acc.scrollNodeOrGestureDetailed("up");
                    } else if ("bottom".equals(cmd.extra)) {
                        acc.scrollNodeOrGestureDetailed("down");
                        r = acc.scrollNodeOrGestureDetailed("down");
                    } else if (cmd.shortStep) {
                        r = GestureController.swipeDirection(acc, cmd.extra, true);
                    } else {
                        r = acc.scrollNodeOrGestureDetailed(cmd.extra);
                    }
                    return r.toJson("scroll_" + cmd.extra).put("handled", true)
                            .put("spoken", r.ok ? ("Screen " + cmd.extra + " scroll kar di.") : ("Scroll fail: " + r.reason));
                }
                case SCROLL_TO_TARGET: {
                    if (acc == null) return needAcc(out, "scroll_to_target");
                    TalimAccessibilityService.ActionResult r = GestureController.scrollToVisibleTarget(acc, cmd.target);
                    return r.toJson("scroll_to_target").put("handled", true)
                            .put("spoken", r.ok ? (cmd.target + " mil gaya.") : r.reason);
                }
                case TAP_TEXT: {
                    if (acc == null) return needAcc(out, "click_text");
                    TalimAccessibilityService.ActionResult r = acc.clickNodeByTextDetailed(cmd.target);
                    return r.toJson("click_text").put("handled", true)
                            .put("spoken", r.ok ? (cmd.target + " par click kar diya.") : (r.sensitiveBlocked ? "Safety guard: " + r.reason : "Tap fail: " + r.reason));
                }
                case DOUBLE_TAP_TEXT: {
                    if (acc == null) return needAcc(out, "double_tap");
                    TalimAccessibilityService.ActionResult r = GestureController.doubleTapElementByText(acc, cmd.target);
                    return r.toJson("double_tap").put("handled", true)
                            .put("spoken", r.ok ? (cmd.target + " par double tap kar diya.") : r.reason);
                }
                case LONG_PRESS_TEXT: {
                    if (acc == null) return needAcc(out, "long_click_text");
                    TalimAccessibilityService.ActionResult r = acc.longClickNodeByTextDetailed(cmd.target);
                    return r.toJson("long_click_text").put("handled", true)
                            .put("spoken", r.ok ? (cmd.target + " par long press kar diya.") : r.reason);
                }
                case TYPE_TEXT:
                case TYPE_REPLACE: {
                    if (acc == null) return needAcc(out, "type");
                    if ("focus_search".equals(cmd.extra)) {
                        acc.clickNodeByTextDetailed("search");
                        TalimAccessibilityService.ActionResult r = acc.waitForEditableAndType(cmd.text, 1400L);
                        return r.toJson("type").put("handled", true)
                                .put("spoken", r.ok ? ("Typed: " + cmd.text) : (r.sensitiveBlocked ? "Safety guard: " + r.reason : "Type fail: " + r.reason));
                    } else if ("focus_message".equals(cmd.extra)) {
                        acc.clickNodeByTextDetailed("message");
                        TalimAccessibilityService.ActionResult r = acc.waitForEditableAndType(cmd.text, 1400L);
                        return r.toJson("type").put("handled", true)
                                .put("spoken", r.ok ? ("Typed: " + cmd.text) : (r.sensitiveBlocked ? "Safety guard: " + r.reason : "Type fail: " + r.reason));
                    }
                    TalimAccessibilityService.ActionResult r = acc.typeIntoFocusedDetailed(cmd.text);
                    return r.toJson("type").put("handled", true)
                            .put("spoken", r.ok ? ("Typed: " + cmd.text) : (r.sensitiveBlocked ? "Safety guard: " + r.reason : "Type fail: " + r.reason));
                }
                case TYPE_APPEND: {
                    if (acc == null) return needAcc(out, "type_append");
                    TalimAccessibilityService.ActionResult r = acc.appendIntoFocusedDetailed(cmd.text);
                    return r.toJson("type_append").put("handled", true)
                            .put("spoken", r.ok ? ("Append kar diya: " + cmd.text) : r.reason);
                }
                case TYPE_CLEAR: {
                    if (acc == null) return needAcc(out, "type_clear");
                    TalimAccessibilityService.ActionResult r = acc.clearFocusedFieldDetailed();
                    return r.toJson("type_clear").put("handled", true)
                            .put("spoken", r.ok ? "Field clear kar diya." : r.reason);
                }
                case TYPE_SELECT_ALL: {
                    if (acc == null) return needAcc(out, "type_select_all");
                    boolean ok = acc.selectAllInFocused();
                    return out.put("handled", true).put("ok", ok).put("action", "type_select_all")
                            .put("spoken", ok ? "Poora text select kar diya." : "Select all unsupported in this field.");
                }
                case TYPE_DELETE: {
                    if (acc == null) return needAcc(out, "type_delete");
                    boolean ok = acc.deleteInFocused();
                    return out.put("handled", true).put("ok", ok).put("action", "type_delete")
                            .put("spoken", ok ? "Text delete kar diya." : "Delete unsupported in this field (Android 13+ A11y IME needed).");
                }
                case KEY_NEWLINE: {
                    if (acc == null) return needAcc(out, "newline");
                    boolean ok = acc.insertNewlineInFocused();
                    return out.put("handled", true).put("ok", ok).put("action", "newline")
                            .put("spoken", ok ? "New line daal di." : "New line insert fail.");
                }
                case KEY_ENTER: {
                    if (acc == null) return needAcc(out, "enter");
                    boolean ok = acc.pressEnterOnFocused();
                    return out.put("handled", true).put("ok", ok).put("action", "enter")
                            .put("spoken", ok ? "Enter daba diya." : "Editor ne Enter reject kiya ya focused field nahi mila.");
                }
                case SEARCH_IN_APP: {
                    if (acc == null) return needAcc(out, "search_in_app");
                    acc.clickNodeByTextDetailed("search");
                    TalimAccessibilityService.ActionResult typed = acc.waitForEditableAndType(cmd.target, 1400L);
                    if (typed.ok) {
                        try { Thread.sleep(160L); } catch (InterruptedException ignored) {}
                        acc.pressEnterOnFocused();
                        return typed.toJson("search_in_app").put("handled", true).put("spoken", "Search kar diya: " + cmd.target);
                    }
                    return typed.toJson("search_in_app").put("handled", true)
                            .put("spoken", "Search box me type nahi ho paya: " + typed.reason);
                }
                case INSTAGRAM_ACTION: {
                    TalimAccessibilityService.ActionResult r = InstagramAutomation.execute(device, acc, cmd.target, cmd.text, confirmed);
                    return r.toJson("instagram_" + cmd.target).put("handled", true)
                            .put("spoken", r.ok ? ("Instagram: " + r.reason) : r.reason);
                }
                case VOLUME: {
                    if (device == null) return out.put("handled", false).put("ok", false);
                    int stream = AudioManager.STREAM_MUSIC;
                    if ("ring".equals(cmd.target)) stream = AudioManager.STREAM_RING;
                    else if ("alarm".equals(cmd.target)) stream = AudioManager.STREAM_ALARM;
                    else if ("notification".equals(cmd.target)) stream = AudioManager.STREAM_NOTIFICATION;
                    return device.adjustVolumeDetailed(cmd.extra, stream).put("handled", true).put("action", "volume_" + cmd.extra);
                }
                case BRIGHTNESS:
                    return device != null
                            ? device.adjustBrightnessDetailed(cmd.extra).put("handled", true).put("action", "brightness_" + cmd.extra)
                            : out.put("handled", false).put("ok", false);
                case TORCH:
                    return device != null
                            ? device.setTorchDetailed(cmd.extra).put("handled", true).put("action", "torch_" + cmd.extra)
                            : out.put("handled", false).put("ok", false);
                case MEDIA_KEY:
                    return device != null
                            ? device.dispatchMediaKey(cmd.extra).put("handled", true).put("action", "media_" + cmd.extra)
                            : out.put("handled", false).put("ok", false);
                case BATTERY_STATUS:
                case TIME_STATUS:
                case DATE_STATUS:
                    if (ctx != null) {
                        if (cmd.type == CommandIntentParser.IntentType.TIME_STATUS) {
                            String tStr = new SimpleDateFormat("hh:mm a", Locale.US).format(new Date());
                            return out.put("handled", true).put("ok", true).put("action", "time")
                                    .put("spoken", "Abhi " + tStr + " ho rahe hain.");
                        }
                        if (cmd.type == CommandIntentParser.IntentType.DATE_STATUS) {
                            String dStr = new SimpleDateFormat("EEEE, dd MMMM yyyy", Locale.ENGLISH).format(new Date());
                            return out.put("handled", true).put("ok", true).put("action", "date")
                                    .put("spoken", "Aaj " + dStr + " hai.");
                        }
                        JSONObject br = OfflineCommandBrain.tryExecuteOffline(ctx, device, "battery kitni hai");
                        if (br.optBoolean("handled", false)) return br;
                    }
                    return out.put("handled", false).put("ok", false);
                default:
                    return out.put("handled", false).put("ok", false);
            }
        } catch (Throwable t) {
            try { return out.put("handled", true).put("ok", false).put("error", t.getMessage()).put("spoken", "Command error: " + t.getMessage()); }
            catch (Exception ignored) { return out; }
        }
    }

    private static JSONObject runGlobal(TalimAccessibilityService acc, String name, String label) throws Exception {
        if (acc == null) return needAcc(new JSONObject(), name);
        TalimAccessibilityService.ActionResult r = acc.performGlobalDetailed(name);
        return r.toJson(name).put("handled", true)
                .put("spoken", r.ok ? (label + " kar diya.") : ("Action fail: " + r.reason));
    }

    private static JSONObject needAcc(JSONObject out, String action) throws Exception {
        return out.put("handled", true).put("ok", false).put("action", action)
                .put("reason", "AccessibilityService live instance not connected")
                .put("spoken", "Accessibility screen control live connected nahi hai. Control tab se enable karo.");
    }
}
