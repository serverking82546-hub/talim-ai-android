package com.talim.ai;

import android.util.Log;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Autonomous multi-step Android screen-control agent powered by Gemini.
 * Reads live screen nodes (+ optional vision screenshot), asks Gemini for the next action,
 * executes it via TalimAccessibilityService, and stops safely on completion or sensitive actions.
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

    public boolean isRunning() {
        return running.get();
    }

    public void stop() {
        running.set(false);
        if (worker != null) {
            worker.interrupt();
        }
    }

    public void runGoalAsync(String goal, boolean useVision, AgentCallback callback) {
        if (goal == null || goal.trim().isEmpty()) {
            if (callback != null) callback.onFinished(false, "Goal khali hai.");
            return;
        }
        if (!TalimAccessibilityService.isRunning()) {
            if (callback != null) callback.onFinished(false, "Accessibility (Screen Control) OFF hai — Control tab se enable karo.");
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
                    String jpeg = null;
                    boolean needVision = useVision || snap.elements.size() < 4;
                    if (needVision && prefs.getBoolean(SecurePrefs.K_USE_VISION_SCREEN, true)) {
                        jpeg = acc.captureScreenshotBase64(720, 62);
                    }

                    GeminiClient.GeminiReply reply = gemini.decideScreenAction(goal, snap, jpeg, stepHistory);
                    if (!running.get()) {
                        finish(callback, false, "Task ruk gaya (Stopped by user).");
                        return;
                    }
                    if (!reply.ok) {
                        finish(callback, false, "Gemini error: " + reply.error);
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

                    if (callback != null) {
                        callback.onStep(step, action, statusReply.isEmpty() ? action : statusReply, reply.latencyMs);
                    }
                    supabase.logAgentStepAsync(goal, step, action, thought, snap.packageName, "exec");

                    if (action.equals("done")) {
                        finish(callback, true, statusReply.isEmpty() ? "Task complete ho gaya!" : statusReply);
                        return;
                    }
                    if (action.equals("ask_user")) {
                        finish(callback, false, "User confirmation needed: " + statusReply);
                        return;
                    }

                    // Safety guardrail: block automatic confirmation on sensitive actions
                    if (isSensitiveAction(action, textArg, thought, statusReply, snap, idx)) {
                        finish(callback, false, "Safety pause: sensitive action detect hua (" + (statusReply.isEmpty() ? "payment/password/delete" : statusReply) + "). Khud confirm karo.");
                        return;
                    }

                    boolean acted = executeStep(acc, action, idx, textArg, x, y, x2, y2);
                    stepHistory.add(action + (idx >= 0 ? "[" + idx + "]" : "") + (!textArg.isEmpty() ? " '" + textArg + "'" : "") + " -> " + (acted ? "ok" : "fail"));

                    // Give Android UI time to settle after navigation/tap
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

    private boolean executeStep(
            TalimAccessibilityService acc,
            String action,
            int idx,
            String text,
            float x,
            float y,
            float x2,
            float y2
    ) {
        switch (action) {
            case "tap_node":
                return acc.tapNodeByIndex(idx);
            case "tap_text":
                return acc.tapByText(text);
            case "tap_xy":
                return acc.tap(x, y);
            case "type_node":
                return acc.typeIntoNode(idx, text);
            case "type_text":
                return acc.typeIntoFocused(text);
            case "swipe":
                return acc.swipe(x, y, x2, y2, 320);
            case "scroll_down":
                return acc.scrollDown();
            case "scroll_up":
                return acc.scrollUp();
            case "scroll_left":
                return acc.scrollLeft();
            case "scroll_right":
                return acc.scrollRight();
            case "open_app":
                return device.openApp(text);
            case "back":
                return acc.performGlobal("back");
            case "home":
                return acc.performGlobal("home");
            case "enter":
                return acc.pressEnterOnFocused();
            case "wait":
                return true;
            default:
                return false;
        }
    }

    private boolean isSensitiveAction(
            String action,
            String textArg,
            String thought,
            String reply,
            TalimAccessibilityService.ScreenSnapshot snap,
            int idx
    ) {
        if (!action.startsWith("tap") && !action.startsWith("type")) return false;
        String targetLabel = "";
        if (idx >= 0 && snap != null && idx < snap.elements.size()) {
            TalimAccessibilityService.ScreenElement el = snap.elements.get(idx);
            if (el.isPassword) return true;
            targetLabel = el.bestLabel();
        }
        String combined = (targetLabel + " " + thought + " " + reply).toLowerCase(Locale.ROOT);
        String[] sensitive = {
                "pay now", "send money", "confirm payment", "proceed to pay", "upi pin",
                "transfer", "delete account", "factory reset", "erase all", "format",
                "uninstall", "enter pin", "enter password", "otp"
        };
        for (String s : sensitive) {
            if (combined.contains(s)) return true;
        }
        return false;
    }

    private JSONObject parseJsonLoose(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        try {
            return new JSONObject(s);
        } catch (Exception ignored) {}
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start >= 0 && end > start) {
            try {
                return new JSONObject(s.substring(start, end + 1));
            } catch (Exception ignored) {}
        }
        return null;
    }

    private void finish(AgentCallback callback, boolean ok, String msg) {
        running.set(false);
        if (callback != null) callback.onFinished(ok, msg);
    }
}
