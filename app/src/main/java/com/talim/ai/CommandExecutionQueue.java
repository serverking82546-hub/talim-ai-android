package com.talim.ai;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Sequential verified multi-step command execution queue for Talim AI v1.9.0.
 * Executes one step at a time, waits for settling, checks emergency-stop & confirmation gates,
 * and stops immediately when an intermediate step fails or needs confirmation.
 */
public final class CommandExecutionQueue {
    private static final AtomicBoolean BUSY = new AtomicBoolean(false);
    private static volatile String lastExecutedCmd = "";
    private static volatile long lastExecutedMs = 0L;

    public interface StepExecutor {
        JSONObject executeStep(CommandIntentParser.ParsedCommand step, boolean confirmed);
    }

    private CommandExecutionQueue() {}

    public static boolean isBusy() { return BUSY.get(); }

    public static void cancel() {
        BUSY.set(false);
        ScreenStateManager.setAutomationEnabled(false, "Emergency stop triggered");
    }

    public static JSONObject runPlan(
            String fullRawCommand, List<CommandIntentParser.ParsedCommand> steps,
            boolean skipDedup, boolean confirmed, StepExecutor executor
    ) {
        JSONObject out = new JSONObject();
        try {
            if (steps == null || steps.isEmpty()) {
                return out.put("handled", false).put("ok", false).put("reason", "Empty command plan");
            }
            // Debounce rapid duplicate invocations (allow explicit emergency stop & confirm immediately!)
            CommandIntentParser.ParsedCommand first = steps.get(0);
            boolean urgent = first.type == CommandIntentParser.IntentType.EMERGENCY_STOP
                    || first.type == CommandIntentParser.IntentType.STOP_LISTENING
                    || first.type == CommandIntentParser.IntentType.CONFIRM_YES
                    || first.type == CommandIntentParser.IntentType.CONFIRM_NO;

            long now = System.currentTimeMillis();
            if (!skipDedup && !urgent && ActionVerificationManager.isDuplicateWithinWindow(
                    lastExecutedCmd, lastExecutedMs, fullRawCommand, now, 1200L)) {
                return out.put("handled", true).put("ok", false).put("duplicateSkipped", true)
                        .put("reason", "Duplicate command skipped (<1.2s window)").put("spoken", "");
            }

            if (first.type == CommandIntentParser.IntentType.UNKNOWN && steps.size() == 1) {
                return out.put("handled", false);
            }

            if (!BUSY.compareAndSet(false, true) && !urgent) {
                return out.put("handled", true).put("ok", false)
                        .put("reason", "Ek command abhi chal raha hai — pehle complete hone do ya Stop bolo.")
                        .put("spoken", "Ek command abhi chal raha hai, thoda ruko ya Stop bolo.");
            }
            lastExecutedCmd = fullRawCommand;
            lastExecutedMs = now;

            JSONArray stepLogs = new JSONArray();
            String lastSpoken = "";
            boolean allOk = true;
            for (int i = 0; i < steps.size(); i++) {
                CommandIntentParser.ParsedCommand step = steps.get(i);
                if (!urgent && !ScreenStateManager.isAutomationEnabled()
                        && step.type != CommandIntentParser.IntentType.RESUME_AUTOMATION
                        && step.type != CommandIntentParser.IntentType.CURRENT_APP
                        && step.type != CommandIntentParser.IntentType.SCREEN_READ) {
                    return out.put("handled", true).put("ok", false).put("emergencyStopped", true)
                            .put("steps", stepLogs)
                            .put("reason", "Automation paused (Emergency Stop active). 'Enable automation' bolo ya toggle ON karo.")
                            .put("spoken", "Automation abhi paused hai — pehle Enable Automation karo.");
                }
                if (step.requiresConfirmation && !confirmed) {
                    return out.put("handled", true).put("ok", false).put("needsConfirmation", true)
                            .put("pendingStepIndex", i)
                            .put("confirmationPrompt", step.confirmationPrompt)
                            .put("spoken", step.confirmationPrompt)
                            .put("steps", stepLogs);
                }

                JSONObject sr = executor.executeStep(step, confirmed);
                stepLogs.put(sr);
                if (sr.optBoolean("handled", false) && !sr.optString("spoken").isEmpty()) {
                    lastSpoken = sr.optString("spoken");
                }
                if (!sr.optBoolean("ok", false)) {
                    allOk = false;
                    // Stop multi-step chain immediately on failure instead of blindly executing next steps!
                    return out.put("handled", true).put("ok", false)
                            .put("failedStep", i + 1).put("totalSteps", steps.size())
                            .put("action", sr.optString("action", step.type.name().toLowerCase()))
                            .put("reason", sr.optString("reason", sr.optString("error", "Step failed")))
                            .put("sensitiveBlocked", sr.optBoolean("sensitiveBlocked", false))
                            .put("spoken", sr.optString("spoken", "Step " + (i + 1) + " fail ho gaya."))
                            .put("steps", stepLogs);
                }
                if (i + 1 < steps.size()) {
                    // Brief settling delay after opening apps or scrolling so next step reads fresh window state!
                    long waitMs = (step.type == CommandIntentParser.IntentType.OPEN_APP) ? 1350L : 420L;
                    try { Thread.sleep(waitMs); } catch (InterruptedException ignored) {
                        return out.put("handled", true).put("ok", false).put("reason", "Interrupted").put("steps", stepLogs);
                    }
                }
            }

            String summary = steps.size() > 1
                    ? ("Done (" + steps.size() + " steps): " + lastSpoken)
                    : lastSpoken;
            return out.put("handled", true).put("ok", allOk)
                    .put("totalSteps", steps.size())
                    .put("action", steps.get(steps.size() - 1).type.name().toLowerCase())
                    .put("spoken", summary)
                    .put("offlineCore", true)
                    .put("steps", stepLogs);
        } catch (Throwable t) {
            try { return out.put("handled", false).put("ok", false).put("error", t.getMessage()); }
            catch (Exception ignored) { return out; }
        } finally {
            BUSY.set(false);
        }
    }
}
