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
    private final SupabaseSyncClient supabase;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread worker;

    public ScreenAgentController(GeminiClient gemini, DeviceController device, SecurePrefs prefs, SupabaseSyncClient supabase) {
        this.gemini = gemini;
        this.device = device;
        this.prefs = prefs;
        this.supabase = supabase;
    }

    public boolean isRunning() { return running.get(); }

    public void stop() {
        running.set(false);
        if (worker != null) worker.interrupt();
    }

    public void runGoalAsync(String goal, boolean useVision, AgentCallback callback) {
        if (goal == null || goal.trim().isEmpty()) {
            if (callback != null) callback.onFinished(false, "Goal khali hai.");
            return;
        }
        if (!TalimAccessibilityService.isRunning()) {
            if (callback != null) callback.onFinished(false, "Accessibility (Screen Control) live connected nahi hai — Control tab se enable karo.");
            return;
        }
        if (running.getAndSet(true)) {
            if (callback != null) callback.onFinished(false, "Ek screen task pehle se chal raha hai. Pehle Stop karo.");
            return;
        }

        worker = new Thread(() -> {
            List<String> stepHistory = new ArrayList<>();
            try {
                for (int step = 1; step <= MAX_STEPS && running.get(); step++) {
                    TalimAccessibilityService acc = TalimAccessibilityService.getInstance();
                    if (acc == null) {
                        finish(callback, false, "Accessibility service disconnect ho gayi.");
                        return;
                    }

                    TalimAccessibilityService.ScreenSnapshot snap = acc.captureScreenSnapshot();
                    if (snap.sensitive && step > 1) {
                        supabase.logAgentStepAsync(goal, step, "guard_pause", snap.sensitiveReason, snap.packageName, "paused");
                        finish(callback, false, "Safety guard paused: " + snap.sensitiveReason + ". Please complete manually.");
                        return;
                    }

                    String jpeg = null;
                    if ((useVision || snap.elements.size() < 4) && prefs.getBoolean(SecurePrefs.K_USE_VISION_SCREEN, true)) {
                        jpeg = acc.captureScreenshotBase64(720, 62);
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
                    if (cmd == null) {
                        finish(callback, false, "AI action samajh nahi aaya: " + reply.text);
                        return;
                    }

                    String action = cmd.optString("action", "wait").trim().toLowerCase(Locale.ROOT);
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
                        supabase.logAgentStepAsync(goal, step, action, thought, snap.packageName, "done");
                        finish(callback, true, statusReply.isEmpty() ? "Task complete ho gaya!" : statusReply);
                        return;
                    }
                    if (action.equals("ask_user")) {
                        supabase.logAgentStepAsync(goal, step, action, thought, snap.packageName, "paused");
                        finish(callback, false, "User confirmation needed: " + statusReply);
                        return;
                    }

                    if (snap.sensitive && !action.equals("open_app") && !action.equals("home") && !action.equals("back")) {
                        supabase.logAgentStepAsync(goal, step, "guard_pause", snap.sensitiveReason, snap.packageName, "paused");
                        finish(callback, false, "Safety guard paused: " + snap.sensitiveReason + ". Please complete manually.");
                        return;
                    }

                    String stepNote = statusReply.isEmpty() ? action : statusReply;
                    String outcome = executeStepDetailed(acc, action, idx, textArg, x, y, x2, y2);
                    if (outcome.startsWith("GUARD:")) {
                        finish(callback, false, outcome.substring(6).trim());
                        return;
                    }

                    if (callback != null) callback.onStep(step, action, stepNote + " [" + outcome + "]", reply.latencyMs);
                    supabase.logAgentStepAsync(goal, step, action, thought + " | " + outcome, snap.packageName, outcome.startsWith("OK") ? "ok" : "warn");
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
