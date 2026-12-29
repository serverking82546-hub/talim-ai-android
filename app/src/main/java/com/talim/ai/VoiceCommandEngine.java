package com.talim.ai;

import org.json.JSONObject;

import java.util.List;

/**
 * Unified top-level Voice & Text Command Engine shared by FloatingOrbService, AndroidBridge,
 * and ScreenAgentController. Routes offline-capable single & multi-step commands through
 * CommandIntentParser -> CommandExecutionQueue -> ScreenControlManager with explicit confirmation
 * handling and zero Gemini dependency for basic phone control.
 */
public final class VoiceCommandEngine {
    private static volatile List<CommandIntentParser.ParsedCommand> pendingPlan = null;
    private static volatile String pendingRaw = "";
    private static volatile String pendingPrompt = "";
    private static volatile long pendingAtMs = 0L;
    private static final long CONFIRM_TTL_MS = 60_000L;

    private VoiceCommandEngine() {}

    public static JSONObject getPendingConfirmationJson() {
        JSONObject j = new JSONObject();
        try {
            boolean active = pendingPlan != null && (System.currentTimeMillis() - pendingAtMs) < CONFIRM_TTL_MS;
            if (!active) clearPending();
            j.put("pending", active).put("prompt", active ? pendingPrompt : "").put("command", active ? pendingRaw : "");
        } catch (Exception ignored) {}
        return j;
    }

    public static void clearPending() {
        pendingPlan = null;
        pendingRaw = "";
        pendingPrompt = "";
        pendingAtMs = 0L;
    }

    public static JSONObject confirmPending(DeviceController device, boolean approve) {
        JSONObject out = new JSONObject();
        try {
            List<CommandIntentParser.ParsedCommand> plan = pendingPlan;
            String raw = pendingRaw;
            boolean expired = (System.currentTimeMillis() - pendingAtMs) >= CONFIRM_TTL_MS;
            clearPending();
            if (plan == null || plan.isEmpty() || expired) {
                return out.put("handled", true).put("ok", false).put("spoken", "Koi pending confirmation nahi hai.");
            }
            if (!approve) {
                return out.put("handled", true).put("ok", true).put("cancelled", true)
                        .put("spoken", "Theek hai, action cancel kar diya.");
            }
            return CommandExecutionQueue.runPlan(raw, plan, true, true,
                    (step, conf) -> ScreenControlManager.executeSingleStep(device, step, conf));
        } catch (Throwable t) {
            try { return out.put("handled", true).put("ok", false).put("error", t.getMessage()); }
            catch (Exception ignored) { return out; }
        }
    }

    public static JSONObject processCommand(DeviceController device, String rawText) {
        JSONObject out = new JSONObject();
        try {
            if (rawText == null || rawText.trim().isEmpty()) return out.put("handled", false);
            List<CommandIntentParser.ParsedCommand> plan = CommandIntentParser.parsePlan(rawText);
            if (plan.isEmpty()) return out.put("handled", false);

            CommandIntentParser.ParsedCommand first = plan.get(0);
            if (first.type == CommandIntentParser.IntentType.CONFIRM_YES) {
                return confirmPending(device, true);
            }
            if (first.type == CommandIntentParser.IntentType.CONFIRM_NO) {
                return confirmPending(device, false);
            }
            if (first.type == CommandIntentParser.IntentType.STOP_LISTENING) {
                return out.put("handled", true).put("ok", true).put("action", "stop_listening")
                        .put("spoken", "Talk mode band kar raha hoon.");
            }
            if (first.type == CommandIntentParser.IntentType.DISMISS_WAKE) {
                return out.put("handled", true).put("ok", true).put("action", "dismiss_wake")
                        .put("spoken", "Theek hai, zaroorat ho to Talim bol kar bula lena.");
            }
            if (first.type == CommandIntentParser.IntentType.CAMERA_VISION) {
                return out.put("handled", false).put("needsCameraVision", true)
                        .put("useFront", "front".equals(first.target)).put("goal", first.raw);
            }

            // If ANY step in the plan is UNKNOWN and no offline rule matches, let ScreenAgentController/OfflineCommandBrain check first
            boolean hasUnknown = false;
            for (CommandIntentParser.ParsedCommand s : plan) {
                if (s.type == CommandIntentParser.IntentType.UNKNOWN) { hasUnknown = true; break; }
            }
            if (hasUnknown && plan.size() == 1) {
                if (device != null && device.getContext() != null) {
                    JSONObject offline = OfflineCommandBrain.tryExecuteOffline(device.getContext(), device, rawText);
                    if (offline.optBoolean("handled", false)) return offline;
                }
                return out.put("handled", false);
            }

            JSONObject res = CommandExecutionQueue.runPlan(rawText, plan, false, false,
                    (step, conf) -> ScreenControlManager.executeSingleStep(device, step, conf));
            if (res.optBoolean("needsConfirmation", false)) {
                int idx = res.optInt("pendingStepIndex", 0);
                pendingPlan = plan.subList(idx, plan.size());
                pendingRaw = rawText;
                pendingPrompt = res.optString("confirmationPrompt", "Confirm this action?");
                pendingAtMs = System.currentTimeMillis();
            }
            return res;
        } catch (Throwable t) {
            try { return out.put("handled", false).put("ok", false).put("error", t.getMessage()); }
            catch (Exception ignored) { return out; }
        }
    }
}
