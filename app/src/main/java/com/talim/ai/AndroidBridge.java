package com.talim.ai;

import android.Manifest;
import android.content.Intent;
import android.os.Build;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Guarded @JavascriptInterface for Talim AI v1.4.0:
 * - Local-First storage + Google Sign-In & private Drive appDataFolder backup/restore (OAuth 2.0 PKCE)
 * - Manual JSON Export/Import via Android SAF
 * - Onboarding flow: Google Sign-In (optional) -> Terms/Permissions Disclosure -> Gemini API Key only
 * - Gallery avatar photo picker (app-private square crop)
 * - Dual Indian Male / Indian Female downloadable voice packs (cancel/retry/SHA-256)
 * - Single-frame Camera2 vision ("batao tum kya dekh rahe ho") with privacy indicator
 * - "Talim" wake-word & continuous ACTIVE_SESSION control
 * - Real AccessibilityService Read->Act controls & instant voice app launch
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
    private final CameraVisionController cameraVision;
    private final DriveBackupManager drive;
    private final FirebaseCloudAuthManager cloudAuth;
    private final DiagnosticEngine diagnostics;

    public AndroidBridge(
            MainActivity activity, WebView webView, SecurePrefs prefs, DeviceController device,
            GeminiClient gemini, ScreenAgentController agent, VoiceController voice,
            VoicePackManager voicePack, CameraVisionController cameraVision,
            DriveBackupManager drive, FirebaseCloudAuthManager cloudAuth, DiagnosticEngine diagnostics
    ) {
        this.activity = activity;
        this.webView = webView;
        this.prefs = prefs;
        this.device = device;
        this.gemini = gemini;
        this.agent = agent;
        this.voice = voice;
        this.voicePack = voicePack;
        this.cameraVision = cameraVision;
        this.drive = drive;
        this.cloudAuth = cloudAuth;
        this.diagnostics = diagnostics;
    }

    private void emitJs(String fnName, String jsonArg) {
        activity.runOnUiThread(() -> {
            if (webView == null) return;
            webView.evaluateJavascript("if (window." + fnName + ") window." + fnName + "(" + (jsonArg == null ? "null" : jsonArg) + ");", null);
        });
    }

    private static String errJson(String msg) {
        try { return new JSONObject().put("ok", false).put("error", msg == null ? "Unknown error" : msg).toString(); }
        catch (Exception e) { return "{\"ok\":false,\"error\":\"bridge_error\"}"; }
    }

    // -------------------------------------------------------------------------
    // HEALTH CHECK, GOOGLE CLOUD AUTH, ONBOARDING & TERMS DISCLOSURE
    // -------------------------------------------------------------------------

    @JavascriptInterface public String ping() {
        try {
            return new JSONObject().put("ok", true).put("native", true)
                    .put("version", "1.9.0").put("sdkInt", Build.VERSION.SDK_INT).toString();
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public String getTalimDiagnosticsJson() {
        try { return TalimDiagnostics.buildFullReportJson(activity, device).toString(); }
        catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public String getOfflineSpeechStatusJson() {
        try { return OfflineSpeechEngine.getStatusJson(activity).toString(); }
        catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public void openVoiceInputSettings() { device.openVoiceInputSettings(); }

    @JavascriptInterface public String setAutomationEnabled(boolean enabled) {
        try {
            ScreenStateManager.setAutomationEnabled(enabled, enabled ? "" : "Paused by user");
            if (!enabled) {
                agent.stop();
                CommandExecutionQueue.cancel();
            }
            return new JSONObject().put("ok", true).put("automationEnabled", ScreenStateManager.isAutomationEnabled()).toString();
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public String emergencyStopAutomation() {
        try {
            CommandExecutionQueue.cancel();
            agent.stop();
            voice.stopSpeaking();
            VoiceCommandEngine.clearPending();
            return new JSONObject().put("ok", true).put("automationEnabled", false)
                    .put("message", "Emergency stop active — automation paused.").toString();
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public String getPendingConfirmationJson() {
        try { return VoiceCommandEngine.getPendingConfirmationJson().toString(); }
        catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public void confirmPendingActionAsync(String reqId, boolean approve) {
        new Thread(() -> {
            JSONObject res = VoiceCommandEngine.confirmPending(device, approve);
            try { res.put("reqId", reqId == null ? "" : reqId); } catch (Exception ignored) {}
            emitJs("onNativeDirectActionResult", res.toString());
        }, "TalimConfirmAction").start();
    }

    @JavascriptInterface public String setTorchDetailedJson(String mode) {
        try { return device.setTorchDetailed(mode).toString(); }
        catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public String adjustVolumeDetailedJson(String mode, String streamName) {
        try {
            int stream = android.media.AudioManager.STREAM_MUSIC;
            String s = streamName == null ? "" : streamName.trim().toLowerCase();
            if (s.equals("ring")) stream = android.media.AudioManager.STREAM_RING;
            else if (s.equals("alarm")) stream = android.media.AudioManager.STREAM_ALARM;
            else if (s.equals("notification") || s.equals("notif")) stream = android.media.AudioManager.STREAM_NOTIFICATION;
            return device.adjustVolumeDetailed(mode, stream).toString();
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public void openDndPolicySettings() { device.openDndPolicySettings(); }

    @JavascriptInterface public void setCurrentUiScreen(String screenId) {
        activity.setCurrentUiScreen(screenId);
    }

    @JavascriptInterface public String startFirebaseSignIn() {
        try { return cloudAuth.startSignIn().toString(); }
        catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public String signOutFirebase() {
        try { return cloudAuth.signOut().toString(); }
        catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public String getFirebaseAuthStatusJson() {
        try { return cloudAuth.getStatusJson().toString(); }
        catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public void syncFirebaseBackupAsync(String payloadJson, int itemCount) {
        new Thread(() -> {
            JSONObject res = cloudAuth.syncBackupToFirestore(payloadJson, itemCount, "1.9.0");
            emitJs("onNativeFirebaseSyncResult", res.toString());
            emitJs("onNativeFirebaseAuthStatus", cloudAuth.getStatusJson().toString());
        }, "TalimFbSync").start();
    }

    @JavascriptInterface public void restoreFirebaseBackupAsync() {
        new Thread(() -> {
            JSONObject res = cloudAuth.restoreBackupFromFirestore();
            emitJs("onNativeFirebaseRestoreResult", res.toString());
            emitJs("onNativeFirebaseAuthStatus", cloudAuth.getStatusJson().toString());
        }, "TalimFbRestore").start();
    }

    @JavascriptInterface public String saveLocalOnboardingProfile(String name, String nickname) {
        try {
            String n = name == null ? "" : name.trim();
            String nick = nickname == null ? "" : nickname.trim();
            if (!n.isEmpty()) prefs.putString(SecurePrefs.K_USER_NAME, n);
            prefs.putString(SecurePrefs.K_USER_NICKNAME, nick);
            return new JSONObject().put("ok", true).put("name", prefs.getString(SecurePrefs.K_USER_NAME, "Taleem"))
                    .put("nickname", nick).toString();
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public String completeOnboarding() {
        prefs.putBoolean(SecurePrefs.K_ONBOARDING_COMPLETE, true);
        prefs.putBoolean(SecurePrefs.K_ONBOARD_GOOGLE_DONE, true);
        emitJs("onNativeAutoRescan", "\"onboarding_complete\"");
        return "{\"ok\":true,\"onboardingComplete\":true}";
    }

    @JavascriptInterface public boolean isOnboardingComplete() {
        return prefs.getBoolean(SecurePrefs.K_ONBOARDING_COMPLETE, false);
    }

    @JavascriptInterface public String resetOnboarding() {
        prefs.putBoolean(SecurePrefs.K_ONBOARDING_COMPLETE, false);
        return "{\"ok\":true,\"onboardingComplete\":false}";
    }

    @JavascriptInterface public String clearLocalBackupSnapshot() {
        boolean ok = drive != null && drive.clearLocalSnapshot();
        return ok ? "{\"ok\":true}" : errJson("Could not clear local snapshot.");
    }

    @JavascriptInterface public String saveGeminiApiKey(String rawKey, String model) {
        try {
            String key = DiagnosticEngine.sanitizeApiKey(rawKey);
            String[] fmt = DiagnosticEngine.checkKeyFormat(key);
            if ("Missing".equals(fmt[0])) return errJson(fmt[1]);
            if (key.startsWith("Alza")) return errJson(fmt[1]);
            prefs.putSecret(SecurePrefs.K_GEMINI_KEY, key);
            if (model != null && !model.trim().isEmpty()) prefs.putString(SecurePrefs.K_GEMINI_MODEL, model.trim());
            gemini.warmUpAsync();
            emitJs("onNativeAutoRescan", "\"settings_save\"");
            return new JSONObject().put("ok", true).put("warning", !"OK".equals(fmt[0])).put("message", fmt[1]).toString();
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public String acceptTermsDisclosure() {
        prefs.putBoolean(SecurePrefs.K_TERMS_ACCEPTED, true);
        prefs.putLong(SecurePrefs.K_TERMS_ACCEPTED_AT_MS, System.currentTimeMillis());
        emitJs("onNativeAutoRescan", "\"terms\"");
        return "{\"ok\":true,\"accepted\":true}";
    }

    @JavascriptInterface public boolean isTermsAccepted() {
        return prefs.getBoolean(SecurePrefs.K_TERMS_ACCEPTED, false);
    }

    @JavascriptInterface public void runSelfDiagnosticsAsync(boolean verifyNetwork) {
        new Thread(() -> {
            try { emitJs("onNativeDiagnostics", diagnostics.runFullScan(verifyNetwork).toString()); }
            catch (Throwable t) { emitJs("onNativeDiagnostics", errJson("Diagnostics failed: " + t.getMessage())); }
        }, "TalimDiagnostics").start();
    }

    // -------------------------------------------------------------------------
    // GALLERY PROFILE PHOTO PICKER
    // -------------------------------------------------------------------------

    @JavascriptInterface public void pickProfilePhoto() { activity.launchGalleryPicker(); }
    @JavascriptInterface public String getProfilePhotoDataUrl() {
        try { return activity.getProfilePhotoDataUrl(); } catch (Throwable t) { return ""; }
    }
    @JavascriptInterface public boolean removeProfilePhoto() {
        try { return activity.removeProfilePhoto(); } catch (Throwable t) { return false; }
    }

    // -------------------------------------------------------------------------
    // CAMERA SINGLE-FRAME VISION (PRIVACY-GUARDED)
    // -------------------------------------------------------------------------

    @JavascriptInterface public boolean requestCameraPermission() {
        return activity.requestCameraPermissionOrOpenSettings();
    }

    @JavascriptInterface public void captureAndAnalyzeCameraAsync(String question, boolean useFront) {
        if (!cameraVision.hasCameraPermission()) {
            boolean alreadyGranted = activity.requestCameraPermissionOrOpenSettings();
            if (!alreadyGranted) {
                emitJs("onNativeCameraResult", "{\"ok\":false,\"needsPermission\":true,\"error\":\"Camera permission allow karo — Settings khul sakti hai agar permanently denied hai.\"}");
                return;
            }
        }
        cameraVision.captureSingleFrameAsync(useFront, new CameraVisionController.CaptureListener() {
            @Override public void onCameraState(boolean active, String facingLabel) {
                try {
                    emitJs("onNativeCameraState", new JSONObject().put("active", active).put("facing", facingLabel).toString());
                } catch (Exception ignored) {}
            }
            @Override public void onResult(boolean ok, boolean needsPerm, String jpegBase64, String facingLabel, String error) {
                if (!ok) {
                    try {
                        emitJs("onNativeCameraResult", new JSONObject().put("ok", false)
                                .put("needsPermission", needsPerm).put("facing", facingLabel).put("error", error).toString());
                    } catch (Exception ignored) {}
                    return;
                }
                GeminiClient.GeminiReply reply = gemini.analyzeCameraFrame(question, jpegBase64);
                try {
                    emitJs("onNativeCameraResult", new JSONObject()
                            .put("ok", reply.ok).put("offline", reply.offline)
                            .put("facing", facingLabel).put("text", reply.text)
                            .put("model", reply.modelUsed).put("latencyMs", reply.latencyMs)
                            .put("error", reply.error)
                            .put("imageDataUrl", "data:image/jpeg;base64," + jpegBase64).toString());
                } catch (Exception ignored) {}
            }
        });
    }

    // -------------------------------------------------------------------------
    // PERMISSIONS & LIVE SCREEN CAPABILITIES
    // -------------------------------------------------------------------------

    @JavascriptInterface public String getPermissionStatusJson() {
        try {
            return device.getPermissionStatusJson()
                    .put("camera", device.hasPermission(Manifest.permission.CAMERA))
                    .put("terms_accepted", prefs.getBoolean(SecurePrefs.K_TERMS_ACCEPTED, false)).toString();
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public String getScreenCapabilitiesJson() {
        try { return TalimAccessibilityService.getCapabilitiesReport(device).toString(); } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public void openOverlaySettings() { device.openOverlaySettings(); }
    @JavascriptInterface public void openAccessibilitySettings() { device.openAccessibilitySettings(); }
    @JavascriptInterface public void openNotificationSettings() { device.openNotificationSettings(); }
    @JavascriptInterface public void openNotificationListenerSettings() { device.openNotificationListenerSettings(); }
    @JavascriptInterface public void openBatterySettings() { device.openBatterySettings(); }
    @JavascriptInterface public void openOemBackgroundSettings() { device.openOemBackgroundSettings(); }
    @JavascriptInterface public void openAlarmSettings() { device.openAlarmSettings(); }
    @JavascriptInterface public void openAppSettings() { device.openAppSettings(); }
    @JavascriptInterface public void openTtsSettings() { device.openTtsSettings(); }
    @JavascriptInterface public void openInstallTtsData() { device.openInstallTtsData(); }
    @JavascriptInterface public void requestMicPermission() { activity.requestMicPermissionOrOpenSettings(); }
    @JavascriptInterface public String getMicPermissionStatusJson() {
        try { return activity.getMicPermissionStatusJson().toString(); }
        catch (Throwable t) { return errJson(t.getMessage()); }
    }

    // -------------------------------------------------------------------------
    // LOCAL-FIRST STORAGE, GOOGLE DRIVE (appDataFolder) & JSON EXPORT/IMPORT
    // -------------------------------------------------------------------------

    @JavascriptInterface public String syncConfig(String geminiKey, String model) {
        try {
            String clean = DiagnosticEngine.sanitizeApiKey(geminiKey);
            if (!clean.isEmpty()) {
                prefs.putSecret(SecurePrefs.K_GEMINI_KEY, clean);
            }
            if (model != null && !model.trim().isEmpty()) {
                prefs.putString(SecurePrefs.K_GEMINI_MODEL, model.trim());
            }
            gemini.warmUpAsync();
            return "{\"ok\":true}";
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public String getOfflineCoreStatusJson() {
        try { return OfflineCommandBrain.getStatusJson(activity).toString(); }
        catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public String addOfflineShortcut(String trigger, String action) {
        try { return OfflineCommandBrain.addCustomShortcut(activity, trigger, action).toString(); }
        catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public String syncConfig(String geminiKey, String model, String ignoredUrl, String ignoredAnonKey) {
        return syncConfig(geminiKey, model);
    }

    @JavascriptInterface public String setGoogleOAuthClientId(String clientId) {
        try {
            String cid = clientId == null ? "" : clientId.trim();
            if (!cid.isEmpty() && !cid.endsWith(".apps.googleusercontent.com")) {
                return new JSONObject().put("ok", true).put("warning", true)
                        .put("message", "Saved, though Google OAuth Client IDs usually end with .apps.googleusercontent.com").toString();
            }
            prefs.putSecret(SecurePrefs.K_GOOGLE_CLIENT_ID, cid);
            emitJs("onNativeDriveStatus", drive.getStatusJson().toString());
            return new JSONObject().put("ok", true).put("hasClientId", drive.hasOAuthClientId())
                    .put("drive", drive.getStatusJson()).toString();
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public String startGoogleDriveSignIn() {
        try {
            JSONObject res = drive.buildGoogleAuthUrl();
            if (!res.optBoolean("ok", false)) return res.toString();
            if (!device.openUrlInBrowser(res.optString("authUrl"))) {
                return errJson("Could not open browser for Google Sign-In.");
            }
            return new JSONObject().put("ok", true).put("redirectUri", res.optString("redirectUri")).toString();
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public String getDriveBackupStatusJson() {
        try { return drive.getStatusJson().toString(); } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public void testDriveConnectionAsync() {
        new Thread(() -> {
            try { emitJs("onNativeDriveStatus", drive.testDriveConnection().toString()); }
            catch (Throwable t) { emitJs("onNativeDriveStatus", errJson(t.getMessage())); }
        }, "TalimDriveTest").start();
    }

    @JavascriptInterface public void signOutGoogleDriveAsync() {
        new Thread(() -> {
            try {
                JSONObject status = drive.signOut();
                emitJs("onNativeGoogleAuthEvent", new JSONObject().put("ok", true).put("signedOut", true).put("drive", status).toString());
            } catch (Throwable t) {
                emitJs("onNativeGoogleAuthEvent", errJson(t.getMessage()));
            }
        }, "TalimGoogleSignOut").start();
    }

    @JavascriptInterface public String saveLocalBackupSnapshot(String jsonPayload) {
        try {
            boolean ok = drive.saveLocalSnapshot(jsonPayload);
            return new JSONObject().put("ok", ok).put("drive", drive.getStatusJson()).toString();
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public String readLocalBackupSnapshot() {
        try { return drive.readLocalSnapshot(); } catch (Throwable t) { return ""; }
    }

    @JavascriptInterface public String drainOrbLogsJson() {
        try { return drive.drainOrbLogsJson(); } catch (Throwable t) { return "[]"; }
    }

    @JavascriptInterface public void backupNowToDriveAsync(String jsonPayload) {
        new Thread(() -> {
            try {
                JSONObject res = drive.uploadBackupToDrive(jsonPayload);
                emitJs("onNativeDriveBackupResult", res.toString());
                emitJs("onNativeDriveStatus", drive.getStatusJson().toString());
            } catch (Throwable t) {
                emitJs("onNativeDriveBackupResult", errJson(t.getMessage()));
            }
        }, "TalimDriveUpload").start();
    }

    @JavascriptInterface public void restoreFromDriveAsync(boolean autoOnlyIfEmpty) {
        new Thread(() -> {
            try {
                JSONObject res = drive.restoreBackupFromDrive();
                res.put("autoOnlyIfEmpty", autoOnlyIfEmpty);
                res.put("fromLogin", false);
                emitJs("onNativeDriveRestoreResult", res.toString());
                emitJs("onNativeDriveStatus", drive.getStatusJson().toString());
            } catch (Throwable t) {
                emitJs("onNativeDriveRestoreResult", errJson(t.getMessage()));
            }
        }, "TalimDriveRestore").start();
    }

    @JavascriptInterface public void exportBackupJsonToFile(String jsonPayload) {
        activity.launchExportBackup(jsonPayload);
    }

    @JavascriptInterface public void importBackupJsonFromFile() {
        activity.launchImportBackup();
    }

    @JavascriptInterface public void markGoogleOnboardDone() {
        prefs.putBoolean(SecurePrefs.K_ONBOARD_GOOGLE_DONE, true);
    }

    @JavascriptInterface public boolean isGoogleOnboardDone() {
        return prefs.getBoolean(SecurePrefs.K_ONBOARD_GOOGLE_DONE, false);
    }

    @JavascriptInterface public String getStoredConfigDefaultsJson() {
        try {
            return new JSONObject()
                    .put("hasGeminiKey", !prefs.getGeminiApiKey().isEmpty())
                    .put("geminiModel", prefs.getGeminiModel())
                    .put("termsAccepted", prefs.getBoolean(SecurePrefs.K_TERMS_ACCEPTED, false))
                    .put("onboardingComplete", prefs.getBoolean(SecurePrefs.K_ONBOARDING_COMPLETE, false))
                    .put("userName", prefs.getString(SecurePrefs.K_USER_NAME, ""))
                    .put("userNickname", prefs.getString(SecurePrefs.K_USER_NICKNAME, ""))
                    .put("googleOnboardDone", prefs.getBoolean(SecurePrefs.K_ONBOARD_GOOGLE_DONE, false))
                    .put("useVisionScreen", prefs.getBoolean(SecurePrefs.K_USE_VISION_SCREEN, true))
                    .put("webGroundingMode", prefs.getString(SecurePrefs.K_WEB_GROUNDING_MODE, "auto"))
                    .put("githubRepo", prefs.getString(SecurePrefs.K_GITHUB_REPO, ""))
                    .put("voiceGender", prefs.getString(SecurePrefs.K_VOICE_GENDER, "male"))
                    .put("activeVoicePack", voicePack.getActivePackId())
                    .put("voiceMuted", prefs.getBoolean(SecurePrefs.K_VOICE_MUTED, false))
                    .put("wakeModeEnabled", voice.isWakeModeEnabled())
                    .put("wakeSessionState", voice.getSessionState())
                    .put("orbRunning", FloatingOrbService.isRunning())
                    .put("talkModeActive", FloatingOrbService.isTalkModeActive())
                    .put("firebaseAuth", cloudAuth.getStatusJson())
                    .put("driveStatus", drive.getStatusJson())
                    .toString();
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public void setUserContext(String name, String memoriesCsv, String voiceGender) {
        if (name != null) prefs.putString(SecurePrefs.K_USER_NAME, name);
        if (memoriesCsv != null) prefs.putString(SecurePrefs.K_USER_MEMORIES, memoriesCsv);
        if (voiceGender != null) {
            String g = "female".equalsIgnoreCase(voiceGender) ? "female" : "male";
            prefs.putString(SecurePrefs.K_VOICE_GENDER, g);
            voicePack.activatePack("female".equals(g) ? VoicePackManager.PACK_FEMALE : VoicePackManager.PACK_MALE);
            voice.applyGenderPreference(g);
        }
    }

    @JavascriptInterface public void setVisionScreenEnabled(String en) { prefs.putBoolean(SecurePrefs.K_USE_VISION_SCREEN, "true".equalsIgnoreCase(en)); }
    @JavascriptInterface public void setWebGroundingMode(String mode) {
        String m = (mode == null) ? "auto" : mode.trim().toLowerCase();
        prefs.putString(SecurePrefs.K_WEB_GROUNDING_MODE, (m.equals("on") || m.equals("off")) ? m : "auto");
    }
    @JavascriptInterface public String getWebGroundingMode() { return prefs.getString(SecurePrefs.K_WEB_GROUNDING_MODE, "auto"); }
    @JavascriptInterface public void saveGithubRepo(String repo) { prefs.putString(SecurePrefs.K_GITHUB_REPO, repo == null ? "" : repo.trim()); }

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

    @JavascriptInterface public boolean executeAction(String action) { try { return device.executeAction(action); } catch (Throwable t) { return false; } }
    @JavascriptInterface public String openAppDetailedJson(String q) { try { return device.openAppDetailed(q).toString(); } catch (Throwable t) { return errJson(t.getMessage()); } }
    @JavascriptInterface public String launchAppByVoiceJson(String s) { try { return device.launchAppByVoice(s).toString(); } catch (Throwable t) { return errJson(t.getMessage()); } }
    @JavascriptInterface public boolean setAlarm(int h, int m, String l) { return device.setAlarm(h, m, l); }
    @JavascriptInterface public boolean setTimer(int s, String l) { return device.setTimer(s, l); }
    @JavascriptInterface public boolean dialContact(String n) { return device.dialOrCall(n, false); }
    @JavascriptInterface public String readClipboard() { return device.readClipboard(); }
    @JavascriptInterface public void copyClipboard(String t) { device.copyClipboard(t); }

    @JavascriptInterface public boolean startFloatingOrb() {
        try {
            if (!device.isOverlayGranted()) { device.openOverlaySettings(); return false; }
            Intent i = new Intent(activity, FloatingOrbService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) activity.startForegroundService(i);
            else activity.startService(i);
            return true;
        } catch (Throwable t) { return false; }
    }

    @JavascriptInterface public String startTalkModeOrb() {
        try {
            if (!device.hasPermission(Manifest.permission.RECORD_AUDIO)) {
                boolean openingSettings = false;
                JSONObject micInfo = activity.getMicPermissionStatusJson();
                openingSettings = micInfo.optBoolean("permanentlyDenied", false);
                activity.requestMicPermissionOrOpenSettings();
                return new JSONObject().put("ok", false).put("needsMic", true)
                        .put("permanentlyDenied", openingSettings)
                        .put("error", openingSettings
                                ? "Microphone permanently denied — App Settings khul rahi hai, wahan allow karo."
                                : "Microphone permission allow karo — phir Live Voice Session start karo.").toString();
            }
            if (!android.speech.SpeechRecognizer.isRecognitionAvailable(activity)) {
                return new JSONObject().put("ok", false).put("micUnavailable", true)
                        .put("error", "Speech Recognition service is device par available nahi hai.").toString();
            }
            // Stop duplicate in-app mic before foreground Live Voice Session service takes over
            voice.setWakeModeEnabled(false, false);
            Intent i = new Intent(activity, FloatingOrbService.class)
                    .setAction(FloatingOrbService.ACTION_START_TALK_MODE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) activity.startForegroundService(i);
            else activity.startService(i);
            boolean hasOverlay = device.isOverlayGranted();
            return new JSONObject().put("ok", true)
                    .put("overlay", hasOverlay)
                    .put("inAppOnly", !hasOverlay)
                    .put("needsOverlay", !hasOverlay)
                    .put("message", hasOverlay
                            ? "LIVE VOICE SESSION ON! Call notification + Orb active — bolo 'open youtube', 'volume badhao', 'scroll down'."
                            : "LIVE VOICE SESSION ON (call notification active)! Overlay allow karo taaki Floating Orb har app par dikhe.").toString();
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public void stopTalkModeOrb() {
        endLiveVoiceSession();
    }

    @JavascriptInterface public void endLiveVoiceSession() {
        voice.endLiveSession();
        if (FloatingOrbService.isRunning()) {
            try {
                activity.startService(new Intent(activity, FloatingOrbService.class)
                        .setAction(FloatingOrbService.ACTION_END_CONVERSATION));
            } catch (Throwable ignored) {}
        }
    }

    @JavascriptInterface public boolean isTalkModeOrbActive() {
        return FloatingOrbService.isTalkModeActive() || voice.isWakeModeEnabled();
    }
    @JavascriptInterface public void stopFloatingOrb() { try { activity.stopService(new Intent(activity, FloatingOrbService.class)); } catch (Throwable ignored) {} }
    @JavascriptInterface public void setBackgroundMicEnabled(String en) { setWakeModeEnabled("true".equalsIgnoreCase(en)); }
    @JavascriptInterface public void onWebViewBackgrounded(String bg) {}

    // -------------------------------------------------------------------------
    // SCREEN READING & READ -> ACT CONTROL
    // -------------------------------------------------------------------------

    @JavascriptInterface public String readScreenSnapshotJson() {
        try {
            TalimAccessibilityService acc = TalimAccessibilityService.getInstance();
            if (acc == null) return errJson("Accessibility Service live connected nahi hai.");
            return acc.captureScreenSnapshot().toJson().put("ok", true).toString();
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public String tryDirectScreenActionJson(String naturalCommand) {
        try {
            return ScreenAgentController.tryDirectAction(device, naturalCommand).toString();
        } catch (Throwable t) {
            return errJson(t.getMessage());
        }
    }

    @JavascriptInterface public void tryDirectScreenActionAsync(String reqId, String naturalCommand) {
        new Thread(() -> {
            JSONObject res;
            try {
                res = ScreenAgentController.tryDirectAction(device, naturalCommand);
            } catch (Throwable t) {
                try { res = new JSONObject().put("handled", false).put("ok", false).put("error", t.getMessage()); }
                catch (Exception e) { res = new JSONObject(); }
            }
            try { res.put("reqId", reqId == null ? "" : reqId); } catch (Exception ignored) {}
            emitJs("onNativeDirectActionResult", res.toString());
        }, "TalimDirectAction").start();
    }

    @JavascriptInterface public String performScreenActionJson(String actionJson) {
        try {
            TalimAccessibilityService acc = TalimAccessibilityService.getInstance();
            JSONObject req = new JSONObject(actionJson == null ? "{}" : actionJson);
            String type = req.optString("type", "").trim().toLowerCase();
            if (type.equals("open_app")) return device.openAppDetailed(req.optString("text", "")).toString();
            if (acc == null) return errJson("Accessibility Service live connected nahi hai.");

            TalimAccessibilityService.ScreenSnapshot snap = acc.captureScreenSnapshot();
            boolean guardExempt = type.equals("back") || type.equals("home") || type.equals("recents")
                    || type.equals("notifications") || type.equals("quick_settings")
                    || type.equals("screenshot") || type.equals("lock") || type.equals("power_dialog")
                    || type.equals("scroll") || type.equals("scroll_top") || type.equals("scroll_bottom");
            if (snap.sensitive && !guardExempt) {
                return new TalimAccessibilityService.ActionResult(false, "guard",
                        "Sensitive screen guard paused action: " + snap.sensitiveReason, true).toJson(type).toString();
            }
            switch (type) {
                case "click_node": return acc.clickNodeByIndexDetailed(req.optInt("index", -1)).toJson(type).toString();
                case "long_click_node": return acc.longClickNodeByIndexDetailed(req.optInt("index", -1)).toJson(type).toString();
                case "click_text": return acc.clickNodeByTextDetailed(req.optString("text", "")).toJson(type).toString();
                case "long_click_text": return acc.longClickNodeByTextDetailed(req.optString("text", "")).toJson(type).toString();
                case "tap_xy": {
                    float x = (float) req.optDouble("x", -1);
                    float y = (float) req.optDouble("y", -1);
                    if (x < 0 || y < 0) return errJson("Invalid tap coordinates.");
                    boolean ok = acc.tap(x, y);
                    return new TalimAccessibilityService.ActionResult(ok, "dispatchGesture",
                            ok ? ("Tapped @(" + (int) x + "," + (int) y + ")") : "Gesture rejected/cancelled", false).toJson(type).toString();
                }
                case "scroll": return acc.scrollNodeOrGestureDetailed(req.optString("direction", "down")).toJson(type).toString();
                case "scroll_top": {
                    acc.scrollNodeOrGestureDetailed("up");
                    return acc.scrollNodeOrGestureDetailed("up").toJson(type).toString();
                }
                case "scroll_bottom": {
                    acc.scrollNodeOrGestureDetailed("down");
                    return acc.scrollNodeOrGestureDetailed("down").toJson(type).toString();
                }
                case "type_node": return acc.typeIntoNodeDetailed(req.optInt("index", -1), req.optString("text", "")).toJson(type).toString();
                case "type": return acc.typeIntoFocusedDetailed(req.optString("text", "")).toJson(type).toString();
                case "tap_aim":
                    return acc.tapAimDetailed(req.optString("on", ""), req.optInt("x", 0), req.optInt("y", 0),
                            req.optString("cell", ""), req.optString("part", "")).toJson(type).toString();
                case "back": case "home": case "recents": case "screenshot": case "notifications": case "quick_settings": case "lock": case "power_dialog":
                    return acc.performGlobalDetailed(type).toJson(type).toString();
                default: return errJson("Unsupported screen action: " + type);
            }
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    // -------------------------------------------------------------------------
    // GEMINI STREAMING WITH LIVE WEB GROUNDING
    // -------------------------------------------------------------------------

    @JavascriptInterface public void askGeminiStream(String reqId, String prompt, String hist, boolean screen) {
        askGeminiStreamWithMode(reqId, prompt, hist, screen, "");
    }

    @JavascriptInterface public void askGeminiStreamWithMode(String reqId, String prompt, String hist, boolean screen, String mode) {
        new Thread(() -> {
            JSONArray history = null;
            try { if (hist != null && !hist.isEmpty()) history = new JSONArray(hist); } catch (Exception ignored) {}
            String name = prefs.getString(SecurePrefs.K_USER_NAME, "Taleem");
            String mems = prefs.getString(SecurePrefs.K_USER_MEMORIES, "");
            StringBuilder sys = new StringBuilder("You are Talim AI, an ultra-fast personal Android assistant for ").append(name).append(". ");
            if (!mems.isEmpty()) sys.append("Memories: ").append(mems).append(". ");
            sys.append("Reply concisely in Hinglish/Hindi/English.");

            String userPayload = prompt == null ? "" : prompt;
            String jpeg = null;
            if (screen && TalimAccessibilityService.isRunning()) {
                TalimAccessibilityService acc = TalimAccessibilityService.getInstance();
                TalimAccessibilityService.ScreenSnapshot probe = acc.captureScreenSnapshot(false);
                boolean wantShot = probe.elements.size() < 6 && prefs.getBoolean(SecurePrefs.K_USE_VISION_SCREEN, true);
                TalimAccessibilityService.SynchronizedFrame frame = acc.captureSynchronizedFrame(720, 62, wantShot);
                userPayload += "\n\n[LIVE PHONE SCREEN]\n" + frame.snapshot.compactText;
                jpeg = frame.jpegBase64;
            }
            gemini.generateStream(sys.toString(), userPayload, history, jpeg, "MINIMAL", 512, mode, new GeminiClient.StreamListener() {
                @Override public void onChunk(String d, String f) {
                    try { emitJs("onNativeGeminiEvent", new JSONObject().put("id", reqId).put("type", "chunk").put("delta", d).put("text", f).toString()); } catch (Exception ignored) {}
                }
                @Override public void onComplete(String f, String m, long ms, boolean g, JSONArray s) {
                    try { emitJs("onNativeGeminiEvent", new JSONObject().put("id", reqId).put("type", "done").put("text", f).put("model", m).put("latencyMs", ms).put("grounded", g).put("sources", s).toString()); } catch (Exception ignored) {}
                }
                @Override public void onError(String msg, boolean off) {
                    try { emitJs("onNativeGeminiEvent", new JSONObject().put("id", reqId).put("type", "error").put("error", msg).put("offline", off).toString()); } catch (Exception ignored) {}
                }
            });
        }, "TalimGeminiBridge").start();
    }

    @JavascriptInterface public void readAndExplainScreenAsync(String q, boolean vision) {
        new Thread(() -> {
            TalimAccessibilityService acc = TalimAccessibilityService.getInstance();
            if (acc == null) { emitJs("onNativeScreenSummary", errJson("Accessibility OFF — Control tab se live enable karo.")); return; }
            boolean wantShot = vision && prefs.getBoolean(SecurePrefs.K_USE_VISION_SCREEN, true);
            TalimAccessibilityService.SynchronizedFrame frame = acc.captureSynchronizedFrame(720, 62, wantShot);
            TalimAccessibilityService.ScreenSnapshot snap = frame.snapshot;
            String jpeg = frame.jpegBase64;
            String shotErr = wantShot && jpeg == null ? frame.screenshotError : "";
            GeminiClient.GeminiReply r = gemini.readAndExplainScreen(q, snap, jpeg);
            try {
                if (r.ok) {
                    emitJs("onNativeScreenSummary", new JSONObject().put("ok", true).put("package", snap.packageName)
                            .put("elementCount", snap.elements.size()).put("scrollableCount", snap.scrollableCount)
                            .put("sensitive", snap.sensitive).put("sensitiveReason", snap.sensitiveReason)
                            .put("text", r.text).put("model", r.modelUsed).put("latencyMs", r.latencyMs).put("error", "")
                            .put("screenshotError", shotErr)
                            .put("snapshotId", snap.snapshotId)
                            .put("usedVision", jpeg != null).toString());
                } else {
                    String offlineText = OfflineCommandBrain.summarizeSnapshotOffline(snap);
                    emitJs("onNativeScreenSummary", new JSONObject().put("ok", true).put("package", snap.packageName)
                            .put("elementCount", snap.elements.size()).put("scrollableCount", snap.scrollableCount)
                            .put("sensitive", snap.sensitive).put("sensitiveReason", snap.sensitiveReason)
                            .put("text", offlineText + " (AI fallback: " + r.error + ")")
                            .put("model", "offline-core").put("latencyMs", 0).put("error", r.error)
                            .put("offlineFallback", true)
                            .put("screenshotError", shotErr)
                            .put("snapshotId", snap.snapshotId)
                            .put("usedVision", false).toString());
                }
            } catch (Exception ignored) {}
        }, "TalimReadScreen").start();
    }

    @JavascriptInterface public void startScreenAgent(String goal, boolean useVision) {
        drive.appendOrbLog(goal, "agent");
        agent.runGoalAsync(goal, useVision, new ScreenAgentController.AgentCallback() {
            @Override public void onStep(int s, String a, String m, long ms) {
                try { emitJs("onNativeAgentEvent", new JSONObject().put("type", "step").put("step", s).put("action", a).put("message", m).put("latencyMs", ms).toString()); } catch (Exception ignored) {}
            }
            @Override public void onFinished(boolean ok, String sum) {
                try { emitJs("onNativeAgentEvent", new JSONObject().put("type", "done").put("ok", ok).put("summary", sum).toString()); } catch (Exception ignored) {}
            }
        });
    }
    @JavascriptInterface public void stopScreenAgent() { agent.stop(); }

    @JavascriptInterface public String tapAimJson(String on, int x, int y, String cell, String part) {
        try {
            TalimAccessibilityService acc = TalimAccessibilityService.getInstance();
            if (acc == null) return errJson("Accessibility OFF — Control tab se live enable karo.");
            return acc.tapAimDetailed(on, x, y, cell, part).toJson("tap_aim").toString();
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public String zoomScreenRegionJson(String on, int x, int y, String cell, String part, int wNorm, int hNorm) {
        try {
            TalimAccessibilityService acc = TalimAccessibilityService.getInstance();
            if (acc == null) return errJson("Accessibility OFF — Control tab se live enable karo.");
            return acc.zoomRegionDetailed(on, x, y, cell, part, wNorm, hNorm).toString();
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public String getA11yImeStatusJson() {
        try {
            TalimAccessibilityService acc = TalimAccessibilityService.getInstance();
            return new JSONObject()
                    .put("ok", true)
                    .put("apiSupported", A11yIme.isApiSupported())
                    .put("serviceConnected", acc != null)
                    .put("editing", acc != null && A11yIme.editing(acc))
                    .put("sendsOnlyFromButton", acc != null && A11yIme.sendsOnlyFromButton(acc))
                    .toString();
        } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public void triageNotificationAsync(int index) {
        new Thread(() -> {
            try {
                emitJs("onNativeNotificationTriage", TalimNotificationListener.triageRecentItem(gemini, index).toString());
            } catch (Throwable t) {
                emitJs("onNativeNotificationTriage", errJson(t.getMessage()));
            }
        }, "TalimNotifTriage").start();
    }

    // -------------------------------------------------------------------------
    // NOTIFICATIONS, DUAL INDIAN VOICE PACKS & "TALIM" WAKE-WORD SESSION
    // -------------------------------------------------------------------------

    @JavascriptInterface public String getRecentNotificationsJson() { try { return TalimNotificationListener.getRecentJson(15).toString(); } catch (Throwable t) { return "[]"; } }
    @JavascriptInterface public boolean replyToNotification(String s, String m) { try { return TalimNotificationListener.replyToSender(s, m); } catch (Throwable t) { return false; } }
    @JavascriptInterface public String getVoiceStatusJson() { try { return voice.getVoiceStatusJson().toString(); } catch (Throwable t) { return errJson(t.getMessage()); } }
    @JavascriptInterface public String getAllVoicePacksJson() { try { return voicePack.verifyAllPacksJson().toString(); } catch (Throwable t) { return errJson(t.getMessage()); } }
    @JavascriptInterface public String getVoicePackStatusJson() { return getAllVoicePacksJson(); }
    @JavascriptInterface public String verifyVoicePackIntegrityJson() { return getAllVoicePacksJson(); }

    @JavascriptInterface public String activateVoicePack(String packId) {
        voicePack.activatePack(packId);
        voice.applyGenderPreference(VoicePackManager.genderForPack(packId));
        return voice.getVoiceStatusJson().toString();
    }

    @JavascriptInterface public void cancelVoicePack(String packId) { voicePack.cancelOperation(packId); }

    @JavascriptInterface public String clearVoicePackById(String packId) {
        try { return voicePack.clearPack(packId).toString(); } catch (Throwable t) { return errJson(t.getMessage()); }
    }

    @JavascriptInterface public void buildVoicePackAsync(String packId) {
        voicePack.buildOfflinePackAsync(packId, voice, new VoicePackManager.ProgressCallback() {
            @Override public void onProgress(String id, int pct, String stage) {
                try { emitJs("onNativeVoicePackEvent", new JSONObject().put("type", "progress").put("packId", id).put("progress", pct).put("stage", stage).toString()); } catch (Exception ignored) {}
            }
            @Override public void onComplete(String id, boolean ok, boolean cancelled, JSONObject statusJson, String message) {
                try {
                    emitJs("onNativeVoicePackEvent", new JSONObject().put("type", "complete").put("packId", id).put("ok", ok).put("cancelled", cancelled).put("message", message).put("pack", statusJson).put("all", voicePack.verifyAllPacksJson()).toString());
                    emitJs("onNativeAutoRescan", "\"voice_pack\"");
                } catch (Exception ignored) {}
            }
        });
    }

    @JavascriptInterface public void downloadVoicePackByIdAsync(String packId, String url, String sha256) {
        voicePack.downloadPackAsync(packId, url, sha256, new VoicePackManager.ProgressCallback() {
            @Override public void onProgress(String id, int pct, String stage) {
                try { emitJs("onNativeVoicePackEvent", new JSONObject().put("type", "progress").put("packId", id).put("progress", pct).put("stage", stage).toString()); } catch (Exception ignored) {}
            }
            @Override public void onComplete(String id, boolean ok, boolean cancelled, JSONObject statusJson, String message) {
                try {
                    emitJs("onNativeVoicePackEvent", new JSONObject().put("type", "complete").put("packId", id).put("ok", ok).put("cancelled", cancelled).put("message", message).put("pack", statusJson).put("all", voicePack.verifyAllPacksJson()).toString());
                    emitJs("onNativeAutoRescan", "\"voice_pack\"");
                } catch (Exception ignored) {}
            }
        });
    }

    @JavascriptInterface public void setWakeModeEnabled(boolean enabled) { voice.setWakeModeEnabled(enabled); }
    @JavascriptInterface public String getWakeSessionState() { return voice.getSessionState(); }
    @JavascriptInterface public void exitWakeSession() { voice.forceExitActiveSession(); }

    @JavascriptInterface public void speakNative(String t) { voice.speak(t); }
    @JavascriptInterface public void stopSpeakNative() { voice.stopSpeaking(); }
    @JavascriptInterface public void setVoiceMuted(boolean m) { voice.setMuted(m); }
    @JavascriptInterface public void pauseVoicePlayback() { voice.pausePlayback(); }
    @JavascriptInterface public void resumeVoicePlayback() { voice.resumePlayback(); }

    @JavascriptInterface public void startNativeMic() {
        voice.startListening(new VoiceController.ListenCallback() {
            @Override public void onReady() { emitJs("onNativeVoiceEvent", "{\"type\":\"ready\"}"); }
            @Override public void onPartial(String t) { try { emitJs("onNativeVoiceEvent", new JSONObject().put("type", "partial").put("text", t).toString()); } catch (Exception ignored) {} }
            @Override public void onResult(String t) { try { emitJs("onNativeVoiceEvent", new JSONObject().put("type", "result").put("text", t).toString()); } catch (Exception ignored) {} }
            @Override public void onError(String e) { try { emitJs("onNativeVoiceEvent", new JSONObject().put("type", "error").put("error", e).toString()); } catch (Exception ignored) {} }
        });
    }
    @JavascriptInterface public void stopNativeMic() { voice.stopListening(); }
}
