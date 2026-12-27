package com.talim.ai;

import android.util.Log;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Autonomous multi-step Android screen-control agent powered by Gemini.
 * Supports ACTION_CLICK, ACTION_LONG_CLICK, ACTION_SET_TEXT, ACTION_SCROLL_FORWARD/BACKWARD,
 * performGlobalAction (back/home/recents/notifications), instant openAppDetailed,
 * and enforces the sensitive-screen guard on OTP, payment/UPI, banking, and password screens.
 */
public class ScreenAgentController {
    private static final String TAG = "TalimAgent";
    private static final int MAX_STEPS = 10;

    public interface AgentCallback {
        void onStep(int step, String action, String message, long latencyMs);
        void onFinished(boolean success, String summary);
    }

    private final GeminiClient gemini;
    private final DeviceController device;
    private final SecurePrefs prefs;
    private final DriveBackupManager drive;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread worker;

    public ScreenAgentController(GeminiClient gemini, DeviceController device, SecurePrefs prefs, DriveBackupManager drive) {
        this.gemini = gemini;
        this.device = device;
        this.prefs = prefs;
        this.drive = drive;
    }

    public boolean isRunning() { return running.get(); }

    public void stop() {
        running.set(false);
        if (worker != null) worker.interrupt();
    }

    /**
     * Unified deterministic Read -> Act command router shared by Floating Orb, Voice tab, and Chat tab.
     * Automatically reads the live active window and executes open app, global actions, scroll,
     * direct tap/long-click by text/description, and text input — enforcing the sensitive-screen guard.
     */
    public static JSONObject tryDirectAction(DeviceController device, String rawText) {
        JSONObject out = new JSONObject();
        try {
            if (rawText == null || rawText.trim().isEmpty()) {
                return out.put("handled", false);
            }
            String text = rawText.trim();
            String q = text.toLowerCase(Locale.ROOT).replaceAll("[.!?।,]+$", "").trim();

            // 0. Instant Device Controls: Volume, Brightness, Media & Flashlight (work everywhere — even without Accessibility!)
            if (device != null) {
                if (q.matches(".*(volume|vol|awaz|awaaz|sound|आवाज़|आवाज|वॉल्यूम|silent\\s+karo).*")) {
                    int stream = android.media.AudioManager.STREAM_MUSIC;
                    if (q.contains("ring")) stream = android.media.AudioManager.STREAM_RING;
                    else if (q.contains("alarm")) stream = android.media.AudioManager.STREAM_ALARM;
                    else if (q.contains("notification")) stream = android.media.AudioManager.STREAM_NOTIFICATION;

                    String volMode = null;
                    java.util.regex.Matcher pctM = java.util.regex.Pattern.compile("(\\d{1,3})\\s*(?:%|percent|प्रतिशत)?").matcher(q);
                    if (q.matches(".*(unmute|chalu|on\\s+karo).*")) volMode = "unmute";
                    else if (q.matches(".*(mute|silent|band\\s+karo|band).*")) volMode = "mute";
                    else if (q.matches(".*(full|max|100).*")) volMode = "full";
                    else if (q.matches(".*(half|aadha|adha).*")) volMode = "half";
                    else if (q.matches(".*(zero|min|minimum).*")) volMode = "zero";
                    else if (pctM.find()) volMode = pctM.group(1);
                    else if (q.matches(".*(up|raise|increase|badha|tez|tej|zyada|jyada|high|higher|louder|बढ़ा|तेज|ज्यादा).*")) volMode = "up";
                    else if (q.matches(".*(down|lower|decrease|kam|dheere|dhire|low|quieter|घटा|कम|धीरे).*")) volMode = "down";

                    if (volMode != null) {
                        JSONObject vr = device.adjustVolumeDetailed(volMode, stream);
                        return vr.put("handled", true).put("action", "volume_" + volMode);
                    }
                }
                if (q.matches(".*(brightness|रोशनी|ब्राइटनेस).*")) {
                    String bMode = null;
                    java.util.regex.Matcher pctM = java.util.regex.Pattern.compile("(\\d{1,3})\\s*(?:%|percent)?").matcher(q);
                    if (q.matches(".*(full|max|100).*")) bMode = "full";
                    else if (q.matches(".*(half|aadha|50).*")) bMode = "half";
                    else if (q.matches(".*(low|min|dim|minimum).*")) bMode = "low";
                    else if (pctM.find()) bMode = pctM.group(1);
                    else if (q.matches(".*(up|increase|badha|tez|high|brighter|बढ़ा).*")) bMode = "up";
                    else if (q.matches(".*(down|decrease|kam|dheere|lower|कम).*")) bMode = "down";
                    if (bMode != null) {
                        JSONObject br = device.adjustBrightnessDetailed(bMode);
                        return br.put("handled", true).put("action", "brightness_" + bMode);
                    }
                }
                if (q.matches("^(pause|stop)\\s+(video|song|music|audio|gaana|gana)$|^(video|song|music|gaana|gana)\\s+(pause|stop|roko|band\\s+karo)$")) {
                    return device.dispatchMediaKey("pause").put("handled", true).put("action", "media_pause");
                }
                if (q.matches("^(play|resume)\\s+(video|song|music|audio|gaana|gana)$|^(video|song|music|gaana|gana)\\s+(play|resume|chalao)$")) {
                    return device.dispatchMediaKey("play").put("handled", true).put("action", "media_play");
                }
                if (q.matches(".*(next\\s+(song|video|track)|agla\\s+(gaana|gana|video)|अगला\\s+गाना).*")) {
                    return device.dispatchMediaKey("next").put("handled", true).put("action", "media_next");
                }
                if (q.matches(".*(previous\\s+(song|video|track)|pichla\\s+(gaana|gana|video)|पिछला\\s+गाना).*")) {
                    return device.dispatchMediaKey("previous").put("handled", true).put("action", "media_prev");
                }
                if (q.matches(".*(torch|flashlight|flash\\s+light|टॉर्च|फ्लैशलाइट).*")) {
                    String tMode = "toggle";
                    if (q.matches(".*(on|jalao|chalu|start|जलाओ).*")) tMode = "on";
                    else if (q.matches(".*(off|band|bujhao|stop|बंद).*")) tMode = "off";
                    JSONObject tr = device.setTorchDetailed(tMode);
                    return tr.put("handled", true).put("action", "torch_" + tMode);
                }
            }

            // 0.5. Built-in Offline Core Command Brain (Settings, YouTube/Google/Maps/PlayStore macros,
            //      Battery/Time/Date/Clipboard, Alarm/Timer/Call, Lock/Power, Scroll Top/Bottom,
            //      Ordinal Taps & Common Buttons — ZERO internet or API key required!)
            if (device != null) {
                JSONObject offline = OfflineCommandBrain.tryExecuteOffline(device.getContext(), device, text);
                if (offline.optBoolean("handled", false)) {
                    String redir = offline.optString("redirectCommand", "").trim();
                    if (!redir.isEmpty()) {
                        return tryDirectAction(device, redir);
                    }
                    return offline;
                }
            }

            // 1. Multi-step compound goals -> hand off to Gemini ScreenAgent loop (only if offline macros didn't handle it)
            if (q.contains("khol ke") || q.contains("open and ") || q.contains("me ja ke")
                    || q.contains("me jakar") || q.contains("search ") || q.contains("dhoondho")
                    || q.contains("dhundo") || q.contains("bhejo")) {
                // If it starts with app launch ("YouTube khol ke ..."), launch app first and pass followUpGoal!
                JSONObject launch = device != null ? device.launchAppByVoice(text) : new JSONObject();
                if (launch.optBoolean("isLaunch", false)) {
                    launch.put("handled", true);
                    return launch;
                }
                return out.put("handled", false).put("needsAgent", true).put("goal", text);
            }

            // 1.5. Hands-free Screen Read ("screen par kya likha hai padh kar sunao", "is screen pe kya hai")
            if (q.matches(".*(screen.*(padh|read|kya\\s+hai|kya\\s+likha|explain|batao|sunao)|kya\\s+likha\\s+hai|read\\s+(this|screen)|what('?s|\\s+is)\\s+on\\s+(the\\s+|my\\s+)?screen|स्क्रीन.*(पढ़|क्या\\s+लिखा|बताओ|सुनाओ)).*")) {
                return out.put("handled", false).put("needsReadScreen", true).put("goal", text);
            }

            // 2. Global Navigation Actions (require live AccessibilityService)
            String globalCmd = null;
            String globalLabel = "";
            if (q.matches("^(go\\s+)?back(\\s+(jao|karo|chalo|button))?$|^(peeche|piche|wapas)(\\s+(jao|karo|chalo))?$|^वापस(\\s*जाओ)?$|^पीछे(\\s*जाओ)?$")) {
                globalCmd = "back"; globalLabel = "Back";
            } else if (q.matches("^(go\\s+)?home(\\s+(jao|karo|chalo|screen))?$|^होम(\\s*स्क्रीन|\\s*जाओ)?$")) {
                globalCmd = "home"; globalLabel = "Home";
            } else if (q.matches("^(open\\s+)?(recents?|recent\\s+apps?)(\\s+(kholo|dikhao))?$|^रीसेंट$")) {
                globalCmd = "recents"; globalLabel = "Recents";
            } else if (q.matches("^(open|show|pull)\\s+notifications?$|^notification\\s+(shade|panel|kholo)$")) {
                globalCmd = "notifications"; globalLabel = "Notifications";
            } else if (q.matches("^(open\\s+)?quick\\s+settings$")) {
                globalCmd = "quick_settings"; globalLabel = "Quick Settings";
            } else if (q.matches("^(take\\s+(a\\s+)?)?screenshot(\\s+lo|\\s+le\\s+lo)?$|^स्क्रीनशॉट(\\s*लो)?$")) {
                globalCmd = "screenshot"; globalLabel = "Screenshot";
            }

            if (globalCmd != null) {
                TalimAccessibilityService acc = TalimAccessibilityService.getInstance();
                if (acc == null) {
                    return out.put("handled", true).put("ok", false).put("action", globalCmd)
                            .put("spoken", "Accessibility screen control live connected nahi hai. Control tab se enable karo.")
                            .put("reason", "AccessibilityService live instance not connected");
                }
                TalimAccessibilityService.ActionResult r = acc.performGlobalDetailed(globalCmd);
                return out.put("handled", true).put("ok", r.ok).put("action", globalCmd)
                        .put("method", r.method).put("reason", r.reason)
                        .put("spoken", r.ok ? (globalLabel + " kar diya.") : ("Action fail: " + r.reason));
            }

            // 3. Scroll Actions (explicit direction before fallback!)
            String scrollDir = null;
            if (q.matches(".*(scroll\\s+up|upar\\s+scroll|scroll\\s+upar|upar\\s+(karo|jao)|ऊपर\\s*(स्क्रॉल|जाओ|करो)).*")) {
                scrollDir = "up";
            } else if (q.matches(".*(scroll\\s+down|neeche\\s+scroll|niche\\s+scroll|scroll\\s+(neeche|niche)|(neeche|niche)\\s+(karo|jao)|नीचे\\s*(स्क्रॉल|जाओ|करो)).*")) {
                scrollDir = "down";
            } else if (q.matches(".*(scroll\\s+left|left\\s+scroll).*")) {
                scrollDir = "left";
            } else if (q.matches(".*(scroll\\s+right|right\\s+scroll).*")) {
                scrollDir = "right";
            }
            if (scrollDir != null) {
                TalimAccessibilityService acc = TalimAccessibilityService.getInstance();
                if (acc == null) {
                    return out.put("handled", true).put("ok", false).put("action", "scroll_" + scrollDir)
                            .put("spoken", "Scroll ke liye Accessibility screen control live on karo.")
                            .put("reason", "AccessibilityService live instance not connected");
                }
                TalimAccessibilityService.ActionResult r = acc.scrollNodeOrGestureDetailed(scrollDir);
                return out.put("handled", true).put("ok", r.ok).put("action", "scroll_" + scrollDir)
                        .put("method", r.method).put("reason", r.reason)
                        .put("spoken", r.ok ? ("Screen " + scrollDir + " scroll kar di.") : ("Scroll fail: " + r.reason));
            }

            // 4. Direct Text Input ("type hello", "likho namaste", "hello type karo")
            String typePayload = extractTypePayload(text);
            if (typePayload != null && !typePayload.isEmpty()) {
                TalimAccessibilityService acc = TalimAccessibilityService.getInstance();
                if (acc == null) {
                    return out.put("handled", true).put("ok", false).put("action", "type")
                            .put("spoken", "Type karne ke liye Accessibility screen control on karo.")
                            .put("reason", "AccessibilityService live instance not connected");
                }
                TalimAccessibilityService.ScreenSnapshot snap = acc.captureScreenSnapshot();
                if (snap.sensitive) {
                    return out.put("handled", true).put("ok", false).put("action", "type")
                            .put("sensitiveBlocked", true).put("reason", snap.sensitiveReason)
                            .put("spoken", "Safety guard: OTP ya password screen par auto-typing paused hai.");
                }
                TalimAccessibilityService.ActionResult r = acc.typeIntoFocusedDetailed(typePayload);
                return out.put("handled", true).put("ok", r.ok).put("action", "type")
                        .put("method", r.method).put("reason", r.reason).put("sensitiveBlocked", r.sensitiveBlocked)
                        .put("spoken", r.ok ? ("Typed: " + typePayload) : (r.sensitiveBlocked ? "Safety guard: " + r.reason : "Type fail: " + r.reason));
            }

            // 5. Direct Tap / Long-Press by Text or Content Description ("tap Search", "click Settings", "Settings dabao")
            boolean isLong = q.startsWith("long press ") || q.startsWith("long click ") || q.contains("long press ");
            String tapTarget = extractTapTarget(text);
            if (tapTarget != null && !tapTarget.isEmpty()) {
                TalimAccessibilityService acc = TalimAccessibilityService.getInstance();
                if (acc == null) {
                    return out.put("handled", true).put("ok", false).put("action", isLong ? "long_click_text" : "click_text")
                            .put("spoken", "Tap karne ke liye Accessibility screen control on karo.")
                            .put("reason", "AccessibilityService live instance not connected");
                }
                TalimAccessibilityService.ActionResult r = isLong
                        ? acc.longClickNodeByTextDetailed(tapTarget)
                        : acc.clickNodeByTextDetailed(tapTarget);
                return out.put("handled", true).put("ok", r.ok)
                        .put("action", isLong ? "long_click_text" : "click_text")
                        .put("method", r.method).put("reason", r.reason).put("sensitiveBlocked", r.sensitiveBlocked)
                        .put("spoken", r.ok ? ((isLong ? "Long pressed " : "Tapped ") + tapTarget + ".") : (r.sensitiveBlocked ? "Safety guard: " + r.reason : "Tap fail: " + r.reason));
            }

            // 6. Voice / Chat App Launch (Hindi / Devanagari / Hinglish / English + fuzzy match)
            if (device != null) {
                JSONObject launch = device.launchAppByVoice(text);
                if (launch.optBoolean("isLaunch", false)) {
                    launch.put("handled", true);
                    return launch;
                }
            }

            return out.put("handled", false);
        } catch (Throwable t) {
            try { return out.put("handled", false).put("error", t.getMessage()); } catch (Exception ignored) { return out; }
        }
    }

    private static String extractTypePayload(String raw) {
        String s = raw.trim();
        java.util.regex.Matcher m1 = java.util.regex.Pattern.compile(
                "^(?:please\\s+)?(?:type|likho|likh\\s+do|enter\\s+text)\\s+[\"']?(.+?)[\"']?$",
                java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE
        ).matcher(s);
        if (m1.matches()) return m1.group(1).trim();

        java.util.regex.Matcher m2 = java.util.regex.Pattern.compile(
                "^[\"']?(.+?)[\"']?\\s+(?:type\\s+karo|likh\\s+do|likho)$",
                java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE
        ).matcher(s);
        if (m2.matches()) return m2.group(1).trim();
        return null;
    }

    private static String extractTapTarget(String raw) {
        String s = raw.trim().replaceAll("[.!?।]+$", "");
        java.util.regex.Matcher m1 = java.util.regex.Pattern.compile(
                "^(?:please\\s+)?(?:long\\s+press|long\\s+click|tap|click|press|hit|dabao)\\s+(?:on\\s+|par\\s+)?(?:the\\s+)?[\"']?(.+?)[\"']?(?:\\s+button|\\s+option|\\s+icon)?$",
                java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE
        ).matcher(s);
        if (m1.matches()) return m1.group(1).trim();

        java.util.regex.Matcher m2 = java.util.regex.Pattern.compile(
                "^[\"']?(.+?)[\"']?\\s+(?:par|pe|ko)?\\s*(?:tap\\s+karo|click\\s+karo|press\\s+karo|dabao|daba\\s+do|दबाओ|क्लिक\\s+करो|टैप\\s+करो)$",
                java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE
        ).matcher(s);
        if (m2.matches()) return m2.group(1).trim();
        return null;
    }

    public void runGoalAsync(String goal, boolean useVision, AgentCallback callback) {
        if (goal == null || goal.trim().isEmpty()) {
            if (callback != null) callback.onFinished(false, "Goal khali hai.");
            return;
        }
        if (running.getAndSet(true)) {
            if (callback != null) callback.onFinished(false, "Ek screen task pehle se chal raha hai. Pehle Stop karo.");
            return;
        }

        worker = new Thread(() -> {
            // 0. Try zero-latency offline core command brain FIRST (works even with no API key / offline / Accessibility off for device actions!)
            try {
                JSONObject direct = tryDirectAction(device, goal);
                if (direct.optBoolean("handled", false)) {
                    boolean ok = direct.optBoolean("ok", false);
                    String spoken = direct.optString("spoken", ok ? "Done (offline core)." : direct.optString("reason", direct.optString("error", "Blocked")));
                    if (callback != null) callback.onStep(1, direct.optString("action", "offline_core"), spoken, 0L);
                    drive.appendOrbLog("[Offline Core] " + goal + " -> " + spoken, "agent");
                    finish(callback, ok, spoken);
                    return;
                }
            } catch (Throwable ignored) {}

            if (!TalimAccessibilityService.isRunning()) {
                finish(callback, false, "Accessibility (Screen Control) live connected nahi hai — Control tab se enable karo.");
                return;
            }
            List<String> stepHistory = new ArrayList<>();
            boolean prevStepFailed = false;
            try {
                for (int step = 1; step <= MAX_STEPS && running.get(); step++) {
                    TalimAccessibilityService acc = TalimAccessibilityService.getInstance();
                    if (acc == null) {
                        finish(callback, false, "Accessibility service disconnect ho gayi.");
                        return;
                    }

                    TalimAccessibilityService.ScreenSnapshot snap = acc.captureScreenSnapshot();
                    String jpeg = null;
                    boolean shouldCaptureVision = prefs.getBoolean(SecurePrefs.K_USE_VISION_SCREEN, true)
                            && ((useVision && (step == 1 || snap.elements.size() < 6 || prevStepFailed))
                                || (!useVision && snap.elements.size() < 4));
                    if (shouldCaptureVision) {
                        jpeg = acc.captureScreenshotBase64(720, 62);
                        if (jpeg == null && callback != null) {
                            String shotErr = TalimAccessibilityService.getLastScreenshotError();
                            if (!shotErr.isEmpty()) {
                                callback.onStep(step, "screenshot_skip", "Vision skipped: " + shotErr, 0L);
                            }
                        }
                    }

                    GeminiClient.GeminiReply reply = gemini.decideScreenAction(goal, snap, jpeg, stepHistory);
                    if (!running.get()) {
                        finish(callback, false, "Task ruk gaya (Stopped by user).");
                        return;
                    }
                    if (!reply.ok) {
                        finish(callback, false, reply.offline ? reply.error : "Gemini error: " + reply.error);
                        return;
                    }

                    JSONObject cmd = parseJsonLoose(reply.text);
                    if (cmd == null || !cmd.has("action")) {
                        finish(callback, false, "AI action JSON incomplete/invalid — skipped for safety: " + reply.text);
                        return;
                    }

                    String action = cmd.optString("action", "").trim().toLowerCase(Locale.ROOT);
                    if (!isValidActionName(action)) {
                        finish(callback, false, "AI returned unknown action '" + action + "' — aborted safely.");
                        return;
                    }
                    String thought = cmd.optString("thought", "").trim();
                    String statusReply = cmd.optString("reply", thought).trim();
                    String textArg = cmd.optString("text", "");
                    int idx = cmd.optInt("index", -1);
                    float x = (float) cmd.optDouble("x", 0);
                    float y = (float) cmd.optDouble("y", 0);
                    float x2 = (float) cmd.optDouble("x2", 0);
                    float y2 = (float) cmd.optDouble("y2", 0);

                    if (action.equals("done")) {
                        if (callback != null) callback.onStep(step, action, statusReply, reply.latencyMs);
                        drive.appendOrbLog("[Agent Done] " + goal + " -> " + statusReply, "agent");
                        finish(callback, true, statusReply.isEmpty() ? "Task complete ho gaya!" : statusReply);
                        return;
                    }
                    if (action.equals("ask_user")) {
                        drive.appendOrbLog("[Agent Pause] " + goal + " -> " + statusReply, "agent");
                        finish(callback, false, "User confirmation needed: " + statusReply);
                        return;
                    }

                    if (snap.sensitive && !isSafeOnSensitiveScreen(action)) {
                        drive.appendOrbLog("[Agent Guard] Paused on " + snap.packageName + ": " + snap.sensitiveReason, "agent");
                        finish(callback, false, "Safety guard paused: " + snap.sensitiveReason + ". Please complete manually.");
                        return;
                    }

                    String stepNote = statusReply.isEmpty() ? action : statusReply;
                    String outcome = executeStepDetailed(acc, action, idx, textArg, x, y, x2, y2);
                    if (outcome.startsWith("GUARD:")) {
                        finish(callback, false, outcome.substring(6).trim());
                        return;
                    }
                    prevStepFailed = outcome.startsWith("FAIL:");

                    if (callback != null) callback.onStep(step, action, stepNote + " [" + outcome + "]", reply.latencyMs);
                    drive.appendOrbLog("[Agent] " + action + " -> " + outcome, "agent");
                    stepHistory.add(action + (idx >= 0 ? "[" + idx + "]" : "") + (!textArg.isEmpty() ? " '" + textArg + "'" : "") + " -> " + outcome);

                    long waitMs = action.equals("open_app") ? 1400 : (action.equals("wait") ? 1100 : 750);
                    Thread.sleep(waitMs);
                }
                finish(callback, false, "Max steps (" + MAX_STEPS + ") complete ho gaye. Progress screen par check karo.");
            } catch (InterruptedException ignored) {
                finish(callback, false, "Screen agent stopped.");
            } catch (Throwable t) {
                Log.w(TAG, "Agent crashed: " + t.getMessage());
                finish(callback, false, "Agent error: " + t.getMessage());
            } finally {
                running.set(false);
            }
        }, "TalimScreenAgent");
        worker.start();
    }

    public static boolean isValidActionName(String action) {
        if (action == null || action.isEmpty()) return false;
        switch (action) {
            case "tap_node":
            case "long_click_node":
            case "tap_text":
            case "long_click_text":
            case "tap_xy":
            case "type_node":
            case "type_text":
            case "swipe":
            case "scroll_down":
            case "scroll_up":
            case "scroll_left":
            case "scroll_right":
            case "open_app":
            case "back":
            case "home":
            case "recents":
            case "notifications":
            case "quick_settings":
            case "screenshot":
            case "lock":
            case "enter":
            case "wait":
            case "done":
            case "ask_user":
                return true;
            default:
                return false;
        }
    }

    private static boolean isSafeOnSensitiveScreen(String action) {
        switch (action) {
            case "open_app":
            case "home":
            case "back":
            case "recents":
            case "notifications":
            case "quick_settings":
            case "screenshot":
            case "lock":
            case "scroll_down":
            case "scroll_up":
            case "scroll_left":
            case "scroll_right":
            case "wait":
                return true;
            default:
                return false;
        }
    }

    private String executeStepDetailed(
            TalimAccessibilityService acc, String action, int idx, String text,
            float x, float y, float x2, float y2
    ) {
        TalimAccessibilityService.ActionResult r;
        switch (action) {
            case "tap_node":
                r = acc.clickNodeByIndexDetailed(idx);
                return r.sensitiveBlocked ? ("GUARD: " + r.reason) : ((r.ok ? "OK:" : "FAIL:") + r.method + " " + r.reason);
            case "long_click_node":
                r = acc.longClickNodeByIndexDetailed(idx);
                return r.sensitiveBlocked ? ("GUARD: " + r.reason) : ((r.ok ? "OK:" : "FAIL:") + r.method + " " + r.reason);
            case "tap_text":
                r = acc.clickNodeByTextDetailed(text);
                return r.sensitiveBlocked ? ("GUARD: " + r.reason) : ((r.ok ? "OK:" : "FAIL:") + r.method + " " + r.reason);
            case "long_click_text":
                r = acc.longClickNodeByTextDetailed(text);
                return r.sensitiveBlocked ? ("GUARD: " + r.reason) : ((r.ok ? "OK:" : "FAIL:") + r.method + " " + r.reason);
            case "tap_xy":
                return acc.tap(x, y) ? "OK:tap_xy" : "FAIL:tap_xy";
            case "type_node":
                r = acc.typeIntoNodeDetailed(idx, text);
                return r.sensitiveBlocked ? ("GUARD: " + r.reason) : ((r.ok ? "OK:" : "FAIL:") + r.method + " " + r.reason);
            case "type_text":
                r = acc.typeIntoFocusedDetailed(text);
                return r.sensitiveBlocked ? ("GUARD: " + r.reason) : ((r.ok ? "OK:" : "FAIL:") + r.method + " " + r.reason);
            case "swipe":
                return acc.swipe(x, y, x2, y2, 320) ? "OK:swipe" : "FAIL:swipe";
            case "scroll_down":
                r = acc.scrollNodeOrGestureDetailed("down");
                return (r.ok ? "OK:" : "FAIL:") + r.method + " " + r.reason;
            case "scroll_up":
                r = acc.scrollNodeOrGestureDetailed("up");
                return (r.ok ? "OK:" : "FAIL:") + r.method + " " + r.reason;
            case "scroll_left":
                r = acc.scrollNodeOrGestureDetailed("left");
                return (r.ok ? "OK:" : "FAIL:") + r.method;
            case "scroll_right":
                r = acc.scrollNodeOrGestureDetailed("right");
                return (r.ok ? "OK:" : "FAIL:") + r.method;
            case "open_app":
                JSONObject lr = device.openAppDetailed(text);
                return lr.optBoolean("ok", false)
                        ? "OK:" + lr.optString("method") + " " + lr.optString("packageName")
                        : "FAIL:" + lr.optString("error");
            case "back":
            case "home":
            case "recents":
            case "notifications":
            case "quick_settings":
            case "screenshot":
            case "lock":
                r = acc.performGlobalDetailed(action);
                return (r.ok ? "OK:" : "FAIL:") + r.reason;
            case "enter":
                return acc.pressEnterOnFocused() ? "OK:enter" : "FAIL:enter";
            case "wait":
                return "OK:wait";
            default:
                return "FAIL:unknown_action";
        }
    }

    private JSONObject parseJsonLoose(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.startsWith("```")) {
            s = s.replaceFirst("^```(?:json)?\\s*", "").replaceFirst("\\s*```$", "").trim();
        }
        try { return new JSONObject(s); } catch (Exception ignored) {}
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start >= 0 && end > start) {
            try { return new JSONObject(s.substring(start, end + 1)); } catch (Exception ignored) {}
        }
        return null;
    }

    private void finish(AgentCallback callback, boolean ok, String msg) {
        running.set(false);
        if (callback != null) callback.onFinished(ok, msg);
    }
}
