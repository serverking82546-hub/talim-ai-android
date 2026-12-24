package com.talim.ai;

import android.content.Intent;
import android.os.Build;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Guarded @JavascriptInterface exposing every Talim AI v1.2.0 capability with structured
 * JSON responses: screen Read->Act controls, instant voice app launch, Google/Gmail OAuth PKCE,
 * cloud history restore, live Google Search grounding, diagnostics, voice pack, and orb controls.
 */
public class AndroidBridge {
    private final MainActivity activity;
    private final WebView webView;
    private final SecurePrefs prefs;
    private final DeviceController device;
    private final GeminiClient gemini;
    private final ScreenAgentController agent;
    private final VoiceController voice;
    private final VoicePackManager voicePack;
    private final SupabaseSyncClient supabase;
    private final DiagnosticEngine diagnostics;

    public AndroidBridge(
            MainActivity activity, WebView webView, SecurePrefs prefs, DeviceController device,
            GeminiClient gemini, ScreenAgentController agent, VoiceController voice,
            VoicePackManager voicePack, SupabaseSyncClient supabase, DiagnosticEngine diagnostics
    ) {
        this.activity = activity;
        this.webView = webView;
        this.prefs = prefs;
        this.device = device;
        this.gemini = gemini;
        this.agent = agent;
        this.voice = voice;
        this.voicePack = voicePack;
        this.supabase = supabase;
        this.diagnostics = diagnostics;
    }

    private void emitJs(String fnName, String jsonArg) {
        activity.runOnUiThread(() -> {
            if (webView == null) return;
            String safe = jsonArg == null ? "null" : jsonArg;
            webView.evaluateJavascript("if (window." + fnName + ") window." + fnName + "(" + safe + ");", null);
        });
    }

    private static String errJson(String msg) {
        try {
            return new JSONObject().put("ok", false).put("error", msg == null ? "Unknown error" : msg).toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"bridge_error\"}";
        }
    }

    // -------------------------------------------------------------------------
    // HEALTH CHECK & LIVE DIAGNOSTICS
    // -------------------------------------------------------------------------

    @JavascriptInterface
    public String ping() {
        try {
            return new JSONObject().put("ok", true).put("native", true)
                    .put("version", "1.2.0").put("sdkInt", Build.VERSION.SDK_INT).toString();
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface
    public void runSelfDiagnosticsAsync(boolean verifyNetwork) {
        new Thread(() -> {
            try { emitJs("onNativeDiagnostics", diagnostics.runFullScan(verifyNetwork).toString()); }
            catch (Throwable t) { emitJs("onNativeDiagnostics", errJson("Diagnostics failed: " + t.getMessage())); }
        }, "TalimDiagnostics").start();
    }

    // -------------------------------------------------------------------------
    // PERMISSIONS & LIVE SCREEN CAPABILITIES
    // -------------------------------------------------------------------------

    @JavascriptInterface public String getPermissionStatusJson() {
        try { return device.getPermissionStatusJson().toString(); } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public String getScreenCapabilitiesJson() {
        try { return TalimAccessibilityService.getCapabilitiesReport(device).toString(); } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public void openOverlaySettings() { device.openOverlaySettings(); }
    @JavascriptInterface public void openAccessibilitySettings() { device.openAccessibilitySettings(); }
    @JavascriptInterface public void openNotificationSettings() { device.openNotificationSettings(); }
    @JavascriptInterface public void openNotificationListenerSettings() { device.openNotificationListenerSettings(); }
    @JavascriptInterface public void openBatterySettings() { device.openBatterySettings(); }
    @JavascriptInterface public void openAlarmSettings() { device.openAlarmSettings(); }
    @JavascriptInterface public void openAppSettings() { device.openAppSettings(); }
    @JavascriptInterface public void openTtsSettings() { device.openTtsSettings(); }
    @JavascriptInterface public void openInstallTtsData() { device.openInstallTtsData(); }
    @JavascriptInterface public void requestMicPermission() { activity.requestRuntimePermissions(); }

    // -------------------------------------------------------------------------
    // SECURE CONFIG, GOOGLE/GMAIL OAUTH PKCE & SUPABASE RESTORE
    // -------------------------------------------------------------------------

    @JavascriptInterface
    public String syncConfig(String geminiKey, String model, String sbUrl, String sbAnonKey) {
        try {
            prefs.putSecret(SecurePrefs.K_GEMINI_KEY, geminiKey);
            if (model != null && !model.trim().isEmpty()) prefs.putString(SecurePrefs.K_GEMINI_MODEL, model.trim());
            prefs.putSecret(SecurePrefs.K_SUPABASE_URL, sbUrl);
            prefs.putSecret(SecurePrefs.K_SUPABASE_ANON_KEY, sbAnonKey);
            gemini.warmUpAsync();
            return "{\"ok\":true}";
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface
    public String saveSupabaseConfig(String sbUrl, String sbAnonKey) {
        try {
            prefs.putSecret(SecurePrefs.K_SUPABASE_URL, sbUrl);
            prefs.putSecret(SecurePrefs.K_SUPABASE_ANON_KEY, sbAnonKey);
            return SupabaseSyncClient.validateConfigFormat(sbUrl, sbAnonKey).toString();
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public String getSupabaseConfigJson() {
        try {
            return new JSONObject()
                    .put("url", prefs.getSupabaseUrl())
                    .put("hasAnonKey", !prefs.getSupabaseAnonKey().isEmpty())
                    .put("hasSession", supabase.isConfiguredWithSession())
                    .put("email", prefs.getString(SecurePrefs.K_SUPABASE_USER_EMAIL, ""))
                    .put("pendingCount", supabase.getPendingQueue().length())
                    .put("lastSyncMs", prefs.getLong(SecurePrefs.K_SUPABASE_LAST_SYNC_MS, 0L))
                    .put("lastError", prefs.getString(SecurePrefs.K_SUPABASE_LAST_ERROR, ""))
                    .toString();
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public String getAuthSessionJson() {
        try { return supabase.getSessionStatusJson().toString(); } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface
    public String startGoogleSignIn() {
        try {
            JSONObject res = supabase.buildGoogleOAuthUrl();
            if (!res.optBoolean("ok", false)) return res.toString();
            boolean opened = device.openUrlInBrowser(res.optString("authUrl"));
            if (!opened) return errJson("Could not open browser for Google Sign-In.");
            return new JSONObject().put("ok", true).put("redirectUri", res.optString("redirectUri")).toString();
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface
    public void refreshSupabaseSessionAsync() {
        new Thread(() -> {
            try { emitJs("onNativeAuthEvent", supabase.refreshSessionIfNeeded(false).toString()); }
            catch (Throwable t) { emitJs("onNativeAuthEvent", errJson(t.getMessage())); }
        }, "TalimAuthRefresh").start();
    }

    @JavascriptInterface
    public void restoreCloudDataAsync() {
        new Thread(() -> {
            try {
                supabase.flushPendingQueue();
                emitJs("onNativeCloudRestored", supabase.restoreAllFromCloud().toString());
            } catch (Throwable t) {
                emitJs("onNativeCloudRestored", errJson(t.getMessage()));
            }
        }, "TalimCloudRestore").start();
    }

    @JavascriptInterface
    public void signOutSupabaseAsync() {
        new Thread(() -> {
            try { emitJs("onNativeAuthEvent", new JSONObject().put("ok", true).put("signedOut", true).put("session", supabase.signOut()).toString()); }
            catch (Throwable t) { emitJs("onNativeAuthEvent", errJson(t.getMessage())); }
        }, "TalimAuthLogout").start();
    }

    @JavascriptInterface
    public void syncSupabaseSessionFull(String accessToken, String refreshToken, long expiresAtMs, String userId, String email) {
        supabase.saveSessionFromWeb(accessToken, refreshToken, expiresAtMs, userId, email);
        if (accessToken != null && !accessToken.isEmpty()) flushSupabaseQueueAsync();
    }

    @JavascriptInterface
    public void syncSupabaseSession(String accessToken, String userId) {
        supabase.saveSessionFromWeb(accessToken, "", 0L, userId, null);
        if (accessToken != null && !accessToken.isEmpty()) flushSupabaseQueueAsync();
    }

    @JavascriptInterface
    public void saveProfileCloudAsync(String profileJson) {
        try { supabase.saveProfileCloudAsync(new JSONObject(profileJson)); } catch (Throwable ignored) {}
    }

    @JavascriptInterface
    public void saveMemoryCloudAsync(String content) {
        supabase.saveMemoryCloudAsync(content);
    }

    @JavascriptInterface
    public void saveHistoryCloudAsync(String prompt, String source) {
        supabase.logHistoryAsync(prompt, source == null || source.isEmpty() ? "app" : source);
    }

    @JavascriptInterface
    public void saveMessageCloudAsync(String role, String content, String modelUsed, int latencyMs) {
        supabase.saveMessageCloudAsync(role, content, modelUsed, latencyMs);
    }

    @JavascriptInterface
    public void testSupabaseConnectionAsync() {
        new Thread(() -> {
            try { emitJs("onNativeSupabaseStatus", supabase.testConnection(true).toString()); }
            catch (Throwable t) { emitJs("onNativeSupabaseStatus", errJson(t.getMessage())); }
        }, "TalimSbTest").start();
    }

    @JavascriptInterface
    public void flushSupabaseQueueAsync() {
        new Thread(() -> {
            try { emitJs("onNativeSupabaseQueue", supabase.flushPendingQueue().toString()); }
            catch (Throwable t) { emitJs("onNativeSupabaseQueue", errJson(t.getMessage())); }
        }, "TalimSbFlush").start();
    }

    @JavascriptInterface
    public String getStoredConfigDefaultsJson() {
        try {
            return new JSONObject()
                    .put("hasGeminiKey", !prefs.getGeminiApiKey().isEmpty())
                    .put("geminiModel", prefs.getGeminiModel())
                    .put("supabaseUrl", prefs.getSupabaseUrl())
                    .put("supabaseAnonKey", prefs.getSupabaseAnonKey())
                    .put("useVisionScreen", prefs.getBoolean(SecurePrefs.K_USE_VISION_SCREEN, true))
                    .put("webGroundingMode", prefs.getString(SecurePrefs.K_WEB_GROUNDING_MODE, "auto"))
                    .put("githubRepo", prefs.getString(SecurePrefs.K_GITHUB_REPO, ""))
                    .put("voiceGender", prefs.getString(SecurePrefs.K_VOICE_GENDER, "male"))
                    .put("voiceMuted", prefs.getBoolean(SecurePrefs.K_VOICE_MUTED, false))
                    .put("voicePackUrl", prefs.getString(SecurePrefs.K_VOICE_PACK_URL, ""))
                    .put("orbRunning", FloatingOrbService.isRunning())
                    .put("pendingSyncCount", supabase.getPendingQueue().length())
                    .put("authSession", supabase.getSessionStatusJson())
                    .toString();
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public void setUserContext(String name, String memoriesCsv, String voiceGender) {
        if (name != null) prefs.putString(SecurePrefs.K_USER_NAME, name);
        if (memoriesCsv != null) prefs.putString(SecurePrefs.K_USER_MEMORIES, memoriesCsv);
        if (voiceGender != null) prefs.putString(SecurePrefs.K_VOICE_GENDER, voiceGender);
    }

    @JavascriptInterface public void setVisionScreenEnabled(String enabled) {
        prefs.putBoolean(SecurePrefs.K_USE_VISION_SCREEN, "true".equalsIgnoreCase(enabled));
    }

    @JavascriptInterface public void setWebGroundingMode(String mode) {
        String m = (mode == null) ? "auto" : mode.trim().toLowerCase();
        if (!m.equals("on") && !m.equals("off")) m = "auto";
        prefs.putString(SecurePrefs.K_WEB_GROUNDING_MODE, m);
    }

    @JavascriptInterface public String getWebGroundingMode() {
        return prefs.getString(SecurePrefs.K_WEB_GROUNDING_MODE, "auto");
    }

    @JavascriptInterface public void saveGithubRepo(String repo) {
        prefs.putString(SecurePrefs.K_GITHUB_REPO, repo == null ? "" : repo.trim());
    }

    @JavascriptInterface public void setOrbThemeAccent(String hexColor) {
        if (hexColor == null || hexColor.trim().isEmpty()) return;
        prefs.putString(SecurePrefs.K_ORB_ACCENT, hexColor.trim());
        if (FloatingOrbService.isRunning()) {
            try {
                activity.startService(new Intent(activity, FloatingOrbService.class)
                        .setAction(FloatingOrbService.ACTION_UPDATE_THEME)
                        .putExtra(FloatingOrbService.EXTRA_ACCENT, hexColor.trim()));
            } catch (Throwable ignored) {}
        }
    }

    // -------------------------------------------------------------------------
    // DEVICE ACTIONS, INSTANT VOICE APP LAUNCH & FLOATING ORB
    // -------------------------------------------------------------------------

    @JavascriptInterface public boolean executeAction(String action) {
        try { return device.executeAction(action); } catch (Throwable t) { return false; }
    }

    @JavascriptInterface public String openAppDetailedJson(String query) {
        try { return device.openAppDetailed(query).toString(); } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public String launchAppByVoiceJson(String spokenText) {
        try { return device.launchAppByVoice(spokenText).toString(); } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public boolean setAlarm(int hour, int minute, String label) { return device.setAlarm(hour, minute, label); }
    @JavascriptInterface public boolean setTimer(int seconds, String label) { return device.setTimer(seconds, label); }
    @JavascriptInterface public boolean dialContact(String nameOrNumber) { return device.dialOrCall(nameOrNumber, false); }
    @JavascriptInterface public String readClipboard() { return device.readClipboard(); }
    @JavascriptInterface public void copyClipboard(String text) { device.copyClipboard(text); }

    @JavascriptInterface public boolean startFloatingOrb() {
        try {
            if (!device.isOverlayGranted()) { device.openOverlaySettings(); return false; }
            Intent i = new Intent(activity, FloatingOrbService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) activity.startForegroundService(i);
            else activity.startService(i);
            return true;
        } catch (Throwable t) { return false; }
    }

    @JavascriptInterface public void stopFloatingOrb() {
        try { activity.stopService(new Intent(activity, FloatingOrbService.class)); } catch (Throwable ignored) {}
    }

    @JavascriptInterface public void setBackgroundMicEnabled(String enabled) {
        if ("true".equalsIgnoreCase(enabled) && device.isOverlayGranted()) startFloatingOrb();
    }

    @JavascriptInterface public void onWebViewBackgrounded(String bg) {}

    // -------------------------------------------------------------------------
    // SCREEN READING & READ -> ACT CONTROL
    // -------------------------------------------------------------------------

    @JavascriptInterface public String readScreenSnapshotJson() {
        try {
            TalimAccessibilityService acc = TalimAccessibilityService.getInstance();
            if (acc == null) return errJson("Accessibility Service live connected nahi hai.");
            JSONObject j = acc.captureScreenSnapshot().toJson();
            return j.put("ok", true).toString();
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface
    public String performScreenActionJson(String actionJson) {
        try {
            TalimAccessibilityService acc = TalimAccessibilityService.getInstance();
            JSONObject req = new JSONObject(actionJson == null ? "{}" : actionJson);
            String type = req.optString("type", "").trim().toLowerCase();
            if (type.equals("open_app")) return device.openAppDetailed(req.optString("text", "")).toString();
            if (acc == null) return errJson("Accessibility Service live connected nahi hai.");

            TalimAccessibilityService.ScreenSnapshot snap = acc.captureScreenSnapshot();
            if (snap.sensitive && !type.equals("back") && !type.equals("home") && !type.equals("recents") && !type.equals("notifications")) {
                return new TalimAccessibilityService.ActionResult(false, "guard",
                        "Sensitive screen guard paused action: " + snap.sensitiveReason, true).toJson(type).toString();
            }
            switch (type) {
                case "click_node": return acc.clickNodeByIndexDetailed(req.optInt("index", -1)).toJson(type).toString();
                case "long_click_node": return acc.longClickNodeByIndexDetailed(req.optInt("index", -1)).toJson(type).toString();
                case "click_text": return acc.clickNodeByTextDetailed(req.optString("text", "")).toJson(type).toString();
                case "long_click_text": return acc.longClickNodeByTextDetailed(req.optString("text", "")).toJson(type).toString();
                case "scroll": return acc.scrollNodeOrGestureDetailed(req.optString("direction", "down")).toJson(type).toString();
                case "type_node": return acc.typeIntoNodeDetailed(req.optInt("index", -1), req.optString("text", "")).toJson(type).toString();
                case "type": return acc.typeIntoFocusedDetailed(req.optString("text", "")).toJson(type).toString();
                case "back":
                case "home":
                case "recents":
                case "screenshot":
                case "notifications":
                case "quick_settings":
                case "lock":
                    return acc.performGlobalDetailed(type).toJson(type).toString();
                default:
                    return errJson("Unsupported screen action: " + type);
            }
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    // -------------------------------------------------------------------------
    // GEMINI STREAMING WITH GOOGLE SEARCH GROUNDING
    // -------------------------------------------------------------------------

    @JavascriptInterface
    public void askGeminiStream(String reqId, String prompt, String historyJson, boolean includeScreen) {
        askGeminiStreamWithMode(reqId, prompt, historyJson, includeScreen, "");
    }

    @JavascriptInterface
    public void askGeminiStreamWithMode(String reqId, String prompt, String historyJson, boolean includeScreen, String webModeOverride) {
        new Thread(() -> {
            JSONArray history = null;
            try { if (historyJson != null && !historyJson.isEmpty()) history = new JSONArray(historyJson); }
            catch (Exception ignored) {}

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

            gemini.generateStream(sys.toString(), userPayload, history, jpeg, "MINIMAL", 512, webModeOverride,
                    new GeminiClient.StreamListener() {
                        @Override public void onChunk(String delta, String full) {
                            try {
                                emitJs("onNativeGeminiEvent", new JSONObject()
                                        .put("id", reqId).put("type", "chunk").put("delta", delta).put("text", full).toString());
                            } catch (Exception ignored) {}
                        }
                        @Override public void onComplete(String full, String modelUsed, long latencyMs, boolean grounded, JSONArray sources) {
                            try {
                                emitJs("onNativeGeminiEvent", new JSONObject()
                                        .put("id", reqId).put("type", "done").put("text", full)
                                        .put("model", modelUsed).put("latencyMs", latencyMs)
                                        .put("grounded", grounded).put("sources", sources).toString());
                            } catch (Exception ignored) {}
                        }
                        @Override public void onError(String message, boolean offline) {
                            try {
                                emitJs("onNativeGeminiEvent", new JSONObject()
                                        .put("id", reqId).put("type", "error").put("error", message).put("offline", offline).toString());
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
                emitJs("onNativeScreenSummary", errJson("Accessibility OFF — Control tab se live enable karo."));
                return;
            }
            TalimAccessibilityService.ScreenSnapshot snap = acc.captureScreenSnapshot();
            String jpeg = (includeVision && prefs.getBoolean(SecurePrefs.K_USE_VISION_SCREEN, true))
                    ? acc.captureScreenshotBase64(720, 62) : null;
            GeminiClient.GeminiReply reply = gemini.readAndExplainScreen(question, snap, jpeg);
            try {
                emitJs("onNativeScreenSummary", new JSONObject()
                        .put("ok", reply.ok).put("package", snap.packageName)
                        .put("elementCount", snap.elements.size())
                        .put("sensitive", snap.sensitive).put("sensitiveReason", snap.sensitiveReason)
                        .put("text", reply.text).put("model", reply.modelUsed)
                        .put("latencyMs", reply.latencyMs).put("error", reply.error)
                        .put("usedVision", jpeg != null).toString());
            } catch (Exception ignored) {}
        }, "TalimReadScreen").start();
    }

    @JavascriptInterface
    public void startScreenAgent(String goal, boolean useVision) {
        supabase.logHistoryAsync(goal, "agent");
        agent.runGoalAsync(goal, useVision, new ScreenAgentController.AgentCallback() {
            @Override public void onStep(int step, String action, String message, long latencyMs) {
                try {
                    emitJs("onNativeAgentEvent", new JSONObject()
                            .put("type", "step").put("step", step).put("action", action)
                            .put("message", message).put("latencyMs", latencyMs).toString());
                } catch (Exception ignored) {}
            }
            @Override public void onFinished(boolean success, String summary) {
                try {
                    emitJs("onNativeAgentEvent", new JSONObject()
                            .put("type", "done").put("ok", success).put("summary", summary).toString());
                } catch (Exception ignored) {}
            }
        });
    }

    @JavascriptInterface public void stopScreenAgent() { agent.stop(); }

    // -------------------------------------------------------------------------
    // NOTIFICATIONS, VOICE & DOWNLOADABLE TTS PACK
    // -------------------------------------------------------------------------

    @JavascriptInterface public String getRecentNotificationsJson() {
        try { return TalimNotificationListener.getRecentJson(15).toString(); } catch (Throwable t) { return "[]"; }
    }
    @JavascriptInterface public boolean replyToNotification(String senderQuery, String message) {
        try { return TalimNotificationListener.replyToSender(senderQuery, message); } catch (Throwable t) { return false; }
    }
    @JavascriptInterface public String getVoiceStatusJson() {
        try { return voice.getVoiceStatusJson().toString(); } catch (Throwable t) { return errJson(t.getMessage()); }
    }
    @JavascriptInterface public String getVoicePackStatusJson() {
        try { return voicePack.verifyIntegrity().toString(); } catch (Throwable t) { return errJson(t.getMessage()); }
    }
    @JavascriptInterface public String verifyVoicePackIntegrityJson() { return getVoicePackStatusJson(); }
    @JavascriptInterface public String clearVoicePack() {
        try { return voicePack.clearPack().toString(); } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public void buildOfflineVoicePackAsync() {
        voicePack.buildOfflinePackFromDeviceTtsAsync(voice, new VoicePackManager.ProgressCallback() {
            @Override public void onProgress(int percent, String stage) {
                try { emitJs("onNativeVoicePackEvent", new JSONObject().put("type", "progress").put("progress", percent).put("stage", stage).toString()); }
                catch (Exception ignored) {}
            }
            @Override public void onComplete(boolean ok, JSONObject statusJson, String message) {
                try {
                    emitJs("onNativeVoicePackEvent", new JSONObject().put("type", "complete").put("ok", ok).put("message", message).put("pack", statusJson).toString());
                    emitJs("onNativeAutoRescan", "\"voice_pack\"");
                } catch (Exception ignored) {}
            }
        });
    }

    @JavascriptInterface public void downloadVoicePackAsync(String url, String expectedSha256) {
        voicePack.downloadPackAsync(url, expectedSha256, new VoicePackManager.ProgressCallback() {
            @Override public void onProgress(int percent, String stage) {
                try { emitJs("onNativeVoicePackEvent", new JSONObject().put("type", "progress").put("progress", percent).put("stage", stage).toString()); }
                catch (Exception ignored) {}
            }
            @Override public void onComplete(boolean ok, JSONObject statusJson, String message) {
                try {
                    emitJs("onNativeVoicePackEvent", new JSONObject().put("type", "complete").put("ok", ok).put("message", message).put("pack", statusJson).toString());
                    emitJs("onNativeAutoRescan", "\"voice_pack\"");
                } catch (Exception ignored) {}
            }
        });
    }

    @JavascriptInterface public void speakNative(String text) { voice.speak(text); }
    @JavascriptInterface public void stopSpeakNative() { voice.stopSpeaking(); }
    @JavascriptInterface public void setVoiceMuted(boolean muted) { voice.setMuted(muted); }
    @JavascriptInterface public void pauseVoicePlayback() { voice.pausePlayback(); }
    @JavascriptInterface public void resumeVoicePlayback() { voice.resumePlayback(); }

    @JavascriptInterface public void startNativeMic() {
        voice.startListening(new VoiceController.ListenCallback() {
            @Override public void onReady() { emitJs("onNativeVoiceEvent", "{\"type\":\"ready\"}"); }
            @Override public void onPartial(String text) {
                try { emitJs("onNativeVoiceEvent", new JSONObject().put("type", "partial").put("text", text).toString()); } catch (Exception ignored) {}
            }
            @Override public void onResult(String text) {
                try { emitJs("onNativeVoiceEvent", new JSONObject().put("type", "result").put("text", text).toString()); } catch (Exception ignored) {}
            }
            @Override public void onError(String message) {
                try { emitJs("onNativeVoiceEvent", new JSONObject().put("type", "error").put("error", message).toString()); } catch (Exception ignored) {}
            }
        });
    }

    @JavascriptInterface public void stopNativeMic() { voice.stopListening(); }
}
