package com.talim.ai;

import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Rich @JavascriptInterface exposing every native Android superpower to the Talim AI Web UI:
 * - Real permission status & direct Android settings redirects
 * - Keystore AES-256-GCM synced config (Gemini API Key, model, Supabase URL/Key/Session)
 * - Ultra-fast native Gemini SSE streaming & screen-reading
 * - Full AccessibilityService screen reading, tapping, typing, swiping, scrolling, screenshots
 * - Autonomous multi-step Gemini Screen Control Agent with live callbacks & Stop button
 * - Floating Overlay Orb start/stop
 * - Notification reading & quick reply
 * - Native Android SpeechRecognizer & Hindi/English TTS
 */
public class AndroidBridge {
    private final MainActivity activity;
    private final WebView webView;
    private final SecurePrefs prefs;
    private final DeviceController device;
    private final GeminiClient gemini;
    private final ScreenAgentController agent;
    private final VoiceController voice;
    private final SupabaseSyncClient supabase;

    public AndroidBridge(
            MainActivity activity,
            WebView webView,
            SecurePrefs prefs,
            DeviceController device,
            GeminiClient gemini,
            ScreenAgentController agent,
            VoiceController voice,
            SupabaseSyncClient supabase
    ) {
        this.activity = activity;
        this.webView = webView;
        this.prefs = prefs;
        this.device = device;
        this.gemini = gemini;
        this.agent = agent;
        this.voice = voice;
        this.supabase = supabase;
    }

    private void emitJs(String fnName, String jsonArg) {
        activity.runOnUiThread(() -> {
            String safe = jsonArg == null ? "null" : jsonArg;
            webView.evaluateJavascript("if (window." + fnName + ") window." + fnName + "(" + safe + ");", null);
        });
    }

    // -------------------------------------------------------------------------
    // PERMISSIONS & DIRECT SETTINGS REDIRECTS
    // -------------------------------------------------------------------------

    @JavascriptInterface
    public String getPermissionStatusJson() {
        return device.getPermissionStatusJson().toString();
    }

    @JavascriptInterface public void openOverlaySettings() { device.openOverlaySettings(); }
    @JavascriptInterface public void openAccessibilitySettings() { device.openAccessibilitySettings(); }
    @JavascriptInterface public void openNotificationSettings() { device.openNotificationSettings(); }
    @JavascriptInterface public void openNotificationListenerSettings() { device.openNotificationListenerSettings(); }
    @JavascriptInterface public void openBatterySettings() { device.openBatterySettings(); }
    @JavascriptInterface public void openAlarmSettings() { device.openAlarmSettings(); }
    @JavascriptInterface public void openAppSettings() { device.openAppSettings(); }

    @JavascriptInterface
    public void requestMicPermission() {
        activity.requestRuntimePermissions();
    }

    // -------------------------------------------------------------------------
    // SECURE CONFIG SYNC (ANDROID KEYSTORE AES-256-GCM)
    // -------------------------------------------------------------------------

    @JavascriptInterface
    public void syncConfig(String geminiKey, String model, String sbUrl, String sbAnonKey) {
        prefs.putSecret(SecurePrefs.K_GEMINI_KEY, geminiKey);
        if (model != null && !model.trim().isEmpty()) {
            prefs.putString(SecurePrefs.K_GEMINI_MODEL, model.trim());
        }
        prefs.putSecret(SecurePrefs.K_SUPABASE_URL, sbUrl);
        prefs.putSecret(SecurePrefs.K_SUPABASE_ANON_KEY, sbAnonKey);
        gemini.warmUpAsync();
    }

    @JavascriptInterface
    public String getStoredConfigDefaultsJson() {
        JSONObject j = new JSONObject();
        try {
            j.put("hasGeminiKey", !prefs.getGeminiApiKey().isEmpty());
            j.put("geminiModel", prefs.getGeminiModel());
            j.put("supabaseUrl", prefs.getSupabaseUrl());
            j.put("supabaseAnonKey", prefs.getSupabaseAnonKey());
            j.put("useVisionScreen", prefs.getBoolean(SecurePrefs.K_USE_VISION_SCREEN, true));
            j.put("githubRepo", prefs.getString(SecurePrefs.K_GITHUB_REPO, ""));
            j.put("voiceGender", prefs.getString(SecurePrefs.K_VOICE_GENDER, "male"));
            j.put("orbRunning", FloatingOrbService.isRunning());
        } catch (Exception ignored) {}
        return j.toString();
    }

    @JavascriptInterface
    public void syncSupabaseSession(String accessToken, String userId) {
        prefs.putSecret(SecurePrefs.K_SUPABASE_ACCESS_TOKEN, accessToken);
        prefs.putString(SecurePrefs.K_SUPABASE_USER_ID, userId);
    }

    @JavascriptInterface
    public void setUserContext(String name, String memoriesCsv, String voiceGender) {
        if (name != null) prefs.putString(SecurePrefs.K_USER_NAME, name);
        if (memoriesCsv != null) prefs.putString(SecurePrefs.K_USER_MEMORIES, memoriesCsv);
        if (voiceGender != null) prefs.putString(SecurePrefs.K_VOICE_GENDER, voiceGender);
    }

    @JavascriptInterface
    public void setVisionScreenEnabled(String enabled) {
        prefs.putBoolean(SecurePrefs.K_USE_VISION_SCREEN, "true".equalsIgnoreCase(enabled));
    }

    @JavascriptInterface
    public void saveGithubRepo(String repo) {
        prefs.putString(SecurePrefs.K_GITHUB_REPO, repo == null ? "" : repo.trim());
    }

    // -------------------------------------------------------------------------
    // DEVICE ACTIONS & FLOATING ORB
    // -------------------------------------------------------------------------

    @JavascriptInterface
    public boolean executeAction(String action) {
        return device.executeAction(action);
    }

    @JavascriptInterface
    public boolean setAlarm(int hour, int minute, String label) {
        return device.setAlarm(hour, minute, label);
    }

    @JavascriptInterface
    public boolean setTimer(int seconds, String label) {
        return device.setTimer(seconds, label);
    }

    @JavascriptInterface
    public boolean dialContact(String nameOrNumber) {
        return device.dialOrCall(nameOrNumber, false);
    }

    @JavascriptInterface
    public String readClipboard() {
        return device.readClipboard();
    }

    @JavascriptInterface
    public void copyClipboard(String text) {
        device.copyClipboard(text);
    }

    @JavascriptInterface
    public boolean startFloatingOrb() {
        if (!device.isOverlayGranted()) {
            device.openOverlaySettings();
            return false;
        }
        Intent i = new Intent(activity, FloatingOrbService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            activity.startForegroundService(i);
        } else {
            activity.startService(i);
        }
        return true;
    }

    @JavascriptInterface
    public void stopFloatingOrb() {
        activity.stopService(new Intent(activity, FloatingOrbService.class));
    }

    @JavascriptInterface
    public void setBackgroundMicEnabled(String enabled) {
        if ("true".equalsIgnoreCase(enabled) && device.isOverlayGranted()) {
            startFloatingOrb();
        }
    }

    @JavascriptInterface
    public void onWebViewBackgrounded(String bg) {
        // Hook retained for JS visibility events
    }

    // -------------------------------------------------------------------------
    // SCREEN READING & DIRECT SCREEN CONTROL
    // -------------------------------------------------------------------------

    @JavascriptInterface
    public String readScreenSnapshotJson() {
        TalimAccessibilityService acc = TalimAccessibilityService.getInstance();
        if (acc == null) {
            return "{\"ok\":false,\"error\":\"Accessibility Service OFF\"}";
        }
        JSONObject j = acc.captureScreenSnapshot().toJson();
        try { j.put("ok", true); } catch (Exception ignored) {}
        return j.toString();
    }

    @JavascriptInterface
    public void askGeminiStream(String reqId, String prompt, String historyJson, boolean includeScreen) {
        new Thread(() -> {
            JSONArray history = null;
            try {
                if (historyJson != null && !historyJson.isEmpty()) history = new JSONArray(historyJson);
            } catch (Exception ignored) {}

            String name = prefs.getString(SecurePrefs.K_USER_NAME, "Taleem");
            String mems = prefs.getString(SecurePrefs.K_USER_MEMORIES, "");
            StringBuilder sys = new StringBuilder();
            sys.append("You are Talim AI, an ultra-fast, warm personal Android assistant for ").append(name).append(". ");
            if (!mems.isEmpty()) sys.append("Memories: ").append(mems).append(". ");
            sys.append("Reply concisely and naturally in the user's language (Hinglish/Hindi/English).");

            String userPayload = prompt == null ? "" : prompt;
            String jpeg = null;
            if (includeScreen && TalimAccessibilityService.isRunning()) {
                TalimAccessibilityService acc = TalimAccessibilityService.getInstance();
                TalimAccessibilityService.ScreenSnapshot snap = acc.captureScreenSnapshot();
                userPayload += "\n\n[LIVE PHONE SCREEN]\n" + snap.compactText;
                if (snap.elements.size() < 6 && prefs.getBoolean(SecurePrefs.K_USE_VISION_SCREEN, true)) {
                    jpeg = acc.captureScreenshotBase64(720, 62);
                }
            }

            gemini.generateStream(sys.toString(), userPayload, history, jpeg, "MINIMAL", 512, new GeminiClient.StreamListener() {
                @Override public void onChunk(String delta, String full) {
                    try {
                        JSONObject ev = new JSONObject();
                        ev.put("id", reqId);
                        ev.put("type", "chunk");
                        ev.put("delta", delta);
                        ev.put("text", full);
                        emitJs("onNativeGeminiEvent", ev.toString());
                    } catch (Exception ignored) {}
                }
                @Override public void onComplete(String full, String modelUsed, long latencyMs) {
                    try {
                        JSONObject ev = new JSONObject();
                        ev.put("id", reqId);
                        ev.put("type", "done");
                        ev.put("text", full);
                        ev.put("model", modelUsed);
                        ev.put("latencyMs", latencyMs);
                        emitJs("onNativeGeminiEvent", ev.toString());
                    } catch (Exception ignored) {}
                }
                @Override public void onError(String message) {
                    try {
                        JSONObject ev = new JSONObject();
                        ev.put("id", reqId);
                        ev.put("type", "error");
                        ev.put("error", message);
                        emitJs("onNativeGeminiEvent", ev.toString());
                    } catch (Exception ignored) {}
                }
            });
        }, "TalimGeminiBridge").start();
    }

    @JavascriptInterface
    public void readAndExplainScreenAsync(String question, boolean includeVision) {
        new Thread(() -> {
            TalimAccessibilityService acc = TalimAccessibilityService.getInstance();
            if (acc == null) {
                emitJs("onNativeScreenSummary", "{\"ok\":false,\"error\":\"Accessibility OFF — Control tab se allow karo.\"}");
                return;
            }
            TalimAccessibilityService.ScreenSnapshot snap = acc.captureScreenSnapshot();
            String jpeg = (includeVision && prefs.getBoolean(SecurePrefs.K_USE_VISION_SCREEN, true))
                    ? acc.captureScreenshotBase64(720, 62) : null;
            GeminiClient.GeminiReply reply = gemini.readAndExplainScreen(question, snap, jpeg);
            try {
                JSONObject o = new JSONObject();
                o.put("ok", reply.ok);
                o.put("package", snap.packageName);
                o.put("elementCount", snap.elements.size());
                o.put("text", reply.text);
                o.put("model", reply.modelUsed);
                o.put("latencyMs", reply.latencyMs);
                o.put("error", reply.error);
                o.put("usedVision", jpeg != null);
                emitJs("onNativeScreenSummary", o.toString());
            } catch (Exception ignored) {}
        }, "TalimReadScreen").start();
    }

    @JavascriptInterface
    public void startScreenAgent(String goal, boolean useVision) {
        supabase.logHistoryAsync(goal, "agent");
        agent.runGoalAsync(goal, useVision, new ScreenAgentController.AgentCallback() {
            @Override public void onStep(int step, String action, String message, long latencyMs) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("type", "step");
                    o.put("step", step);
                    o.put("action", action);
                    o.put("message", message);
                    o.put("latencyMs", latencyMs);
                    emitJs("onNativeAgentEvent", o.toString());
                } catch (Exception ignored) {}
            }

            @Override public void onFinished(boolean success, String summary) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("type", "done");
                    o.put("ok", success);
                    o.put("summary", summary);
                    emitJs("onNativeAgentEvent", o.toString());
                } catch (Exception ignored) {}
            }
        });
    }

    @JavascriptInterface
    public void stopScreenAgent() {
        agent.stop();
    }

    // -------------------------------------------------------------------------
    // NOTIFICATIONS READER & QUICK REPLY
    // -------------------------------------------------------------------------

    @JavascriptInterface
    public String getRecentNotificationsJson() {
        return TalimNotificationListener.getRecentJson(15).toString();
    }

    @JavascriptInterface
    public boolean replyToNotification(String senderQuery, String message) {
        return TalimNotificationListener.replyToSender(senderQuery, message);
    }

    // -------------------------------------------------------------------------
    // NATIVE VOICE & TTS
    // -------------------------------------------------------------------------

    @JavascriptInterface
    public void speakNative(String text) {
        voice.speak(text);
    }

    @JavascriptInterface
    public void stopSpeakNative() {
        voice.stopSpeaking();
    }

    @JavascriptInterface
    public void startNativeMic() {
        voice.startListening(new VoiceController.ListenCallback() {
            @Override public void onReady() {
                emitJs("onNativeVoiceEvent", "{\"type\":\"ready\"}");
            }
            @Override public void onPartial(String text) {
                try {
                    emitJs("onNativeVoiceEvent", new JSONObject().put("type", "partial").put("text", text).toString());
                } catch (Exception ignored) {}
            }
            @Override public void onResult(String text) {
                try {
                    emitJs("onNativeVoiceEvent", new JSONObject().put("type", "result").put("text", text).toString());
                } catch (Exception ignored) {}
            }
            @Override public void onError(String message) {
                try {
                    emitJs("onNativeVoiceEvent", new JSONObject().put("type", "error").put("error", message).toString());
                } catch (Exception ignored) {}
            }
        });
    }

    @JavascriptInterface
    public void stopNativeMic() {
        voice.stopListening();
    }
}
