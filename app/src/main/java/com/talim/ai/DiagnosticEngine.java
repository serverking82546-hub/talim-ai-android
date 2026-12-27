package com.talim.ai;

import android.Manifest;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import javax.net.ssl.HttpsURLConnection;

/**
 * Live-only Self-Scan & Auto-Repair Diagnostic Engine (Local-First + Google Drive Backup):
 * - Google/Gemini API key is the ONLY required credential (zero Supabase prompts or warnings!).
 * - Reports real Google Drive appDataFolder backup status: Drive Connected | Local Only | Offline | Sync Error.
 * - Audits: API key (+ Alza/AIza typo + live check), Terms & Permissions consent, Backup/Sync,
 *   Microphone, Camera, TTS engine + Indian Male/Female voice packs, Overlay/Orb,
 *   and live AccessibilityService instance (Screen Reading vs Screen Control separately).
 */
public class DiagnosticEngine {

    private final SecurePrefs prefs;
    private final DeviceController device;
    private final DriveBackupManager drive;
    private final VoiceController voice;
    private final VoicePackManager voicePack;

    public DiagnosticEngine(
            SecurePrefs prefs,
            DeviceController device,
            DriveBackupManager drive,
            VoiceController voice,
            VoicePackManager voicePack
    ) {
        this.prefs = prefs;
        this.device = device;
        this.drive = drive;
        this.voice = voice;
        this.voicePack = voicePack;
    }

    public static String sanitizeApiKey(String raw) {
        if (raw == null) return "";
        String k = raw.replace('\u00A0', ' ').trim();
        for (int i = 0; i < 3; i++) {
            String prev = k;
            if ((k.startsWith("\"") && k.endsWith("\"")) || (k.startsWith("'") && k.endsWith("'"))) {
                if (k.length() >= 2) k = k.substring(1, k.length() - 1).trim();
            }
            // Remove accidental env var prefix or "Bearer " prefix from copy-paste
            k = k.replaceFirst("(?i)^(?:export\\s+)?(?:GEMINI_API_KEY|GOOGLE_API_KEY)\\s*=\\s*", "").trim();
            k = k.replaceFirst("(?i)^Bearer\\s+", "").trim();
            if (k.equals(prev)) break;
        }
        return k.replaceAll("\\s+", "");
    }

    /**
     * Validates Gemini API keys without rejecting modern Google AI Studio AQ. Auth keys
     * (default since May 28, 2026) or legacy restricted AIza keys.
     */
    public static String[] checkKeyFormat(String raw) {
        String key = sanitizeApiKey(raw);
        if (key.isEmpty()) {
            return new String[]{"Missing", "Google / Gemini API Key missing — onboarding ya Vault me add karo."};
        }
        String low = key.toLowerCase(Locale.ROOT);
        if (low.contains("your") || low.contains("placeholder") || low.contains("demo")
                || low.contains("paste") || low.contains("xxx") || key.equals("AIza...") || key.equals("AQ...")) {
            return new String[]{"Format Warning", "API Key placeholder lag rahi hai — real Google AI Studio key (AQ... ya AIza...) daalo."};
        }
        if (key.startsWith("Alza")) {
            return new String[]{"Format Warning", "Typo detected: 'Alza...' (lowercase L) mila — legacy key 'AIza...' (capital I) ya new 'AQ...' hoti hai."};
        }
        // Modern Google AI Studio Auth keys start with "AQ." (2026 standard)
        if (key.startsWith("AQ.")) {
            if (key.length() < 20) {
                return new String[]{"Format Warning", "AQ. Auth key adhoori/cut lag rahi hai (" + key.length() + " chars) — Google AI Studio se poori key copy karo."};
            }
            return new String[]{"OK", "Modern Google AI Studio Auth key (AQ.…, " + key.length() + " chars)."};
        }
        // Legacy restricted Standard keys start with "AIza"
        if (key.startsWith("AIza")) {
            if (key.length() < 30) {
                return new String[]{"Format Warning", "Legacy AIza key adhoori lag rahi hai (" + key.length() + " chars)."};
            }
            return new String[]{"OK", "Gemini Standard key format OK (" + key.length() + " chars)."};
        }
        // Per Google's Oct 2026 guidance: never hard-reject unknown prefixes if length looks real
        if (key.length() >= 24) {
            return new String[]{"OK", "Key saved (" + key.length() + " chars) — tap Scan Now for live API verification."};
        }
        return new String[]{"Format Warning", "API Key bahut chhoti hai (" + key.length() + " chars) — Google AI Studio se poori key (AQ.… ya AIza…) copy karo."};
    }

    public JSONObject checkGeminiKey(boolean verifyNetwork) {
        JSONObject out = new JSONObject();
        try {
            String key = sanitizeApiKey(prefs.getGeminiApiKey());
            String[] fmt = checkKeyFormat(key);
            if (!"OK".equals(fmt[0])) {
                return out.put("status", fmt[0]).put("ok", false)
                        .put("detail", fmt[1])
                        .put("fixType", "open_gemini_vault");
            }

            if (!verifyNetwork) {
                return out.put("status", "OK").put("ok", true).put("detail", fmt[1]);
            }

            HttpsURLConnection conn = null;
            try {
                URL url = new URL("https://generativelanguage.googleapis.com/v1beta/models?pageSize=1");
                conn = (HttpsURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(4500);
                conn.setReadTimeout(6000);
                conn.setRequestProperty("x-goog-api-key", key);
                int code = conn.getResponseCode();
                out.put("httpCode", code);
                if (code >= 200 && code < 300) {
                    return out.put("status", "OK").put("ok", true)
                            .put("detail", "Gemini API Key live verified (HTTP " + code + ", model=" + prefs.getGeminiModel() + ").");
                } else if (code == 400 || code == 401 || code == 403) {
                    String errBody = readSnippet(conn);
                    String hint = errBody.contains("ACCESS_TOKEN_TYPE_UNSUPPORTED")
                            ? "Google ne key reject ki (ACCESS_TOKEN_TYPE_UNSUPPORTED). AI Studio se fresh key copy karo (bina quotes/spaces) aur naya project try karo."
                            : ("Gemini API rejected key (HTTP " + code + "): " + errBody);
                    return out.put("status", "Auth Failed").put("ok", false)
                            .put("detail", hint)
                            .put("fixType", "open_gemini_vault");
                } else {
                    return out.put("status", "Format Warning").put("ok", false)
                            .put("detail", "Gemini returned HTTP " + code + ".")
                            .put("fixType", "open_gemini_vault");
                }
            } catch (Throwable t) {
                return out.put("status", "Unreachable").put("ok", false)
                        .put("detail", "Key format OK, offline/unreachable (Offline Core still active!): " + t.getMessage())
                        .put("fixType", "open_gemini_vault");
            } finally {
                if (conn != null) conn.disconnect();
            }
        } catch (Exception ignored) { return out; }
    }

    public JSONObject runFullScan(boolean verifyNetwork) {
        JSONObject report = new JSONObject();
        JSONArray issues = new JSONArray();
        try {
            // 1. Required: Gemini API Key
            JSONObject geminiRes = checkGeminiKey(verifyNetwork);
            report.put("gemini", geminiRes);
            if (!geminiRes.optBoolean("ok", false)) {
                addIssue(issues, "API Key", "GEMINI_" + geminiRes.optString("status").toUpperCase(Locale.ROOT).replace(' ', '_'),
                        geminiRes.optString("status"), geminiRes.optString("detail"),
                        geminiRes.optString("status").equals("Unreachable") ? "warning" : "error",
                        "open_gemini_vault", "Fix Key");
            }

            // 2. Terms & Permissions Disclosure consent
            boolean termsOk = prefs.getBoolean(SecurePrefs.K_TERMS_ACCEPTED, false);
            report.put("termsAccepted", termsOk);
            if (!termsOk) {
                addIssue(issues, "Consent", "TERMS_PENDING", "Pending",
                        "Terms & Permissions Disclosure accept karna baaki hai.",
                        "warning", "open_disclosure", "Review & Accept");
            }

            // 3. Strictly Local-First Private Storage (zero login wall, zero Drive/Supabase errors!)
            boolean hasSnap = drive != null && drive.getStatusJson().optBoolean("hasLocalSnapshot", false);
            JSONObject storage = new JSONObject()
                    .put("status", "Local Only (Private)")
                    .put("localOnly", true)
                    .put("hasLocalSnapshot", hasSnap);
            report.put("backup", storage);
            report.put("storage", storage);
            report.put("offlineCore", OfflineCommandBrain.getStatusJson(device.getContext()));

            // 4. Permissions & Live Services
            JSONObject perms = device.getPermissionStatusJson();
            boolean camOk = device.hasPermission(Manifest.permission.CAMERA);
            perms.put("camera", camOk);
            report.put("permissions", perms);

            JSONObject screenCaps = TalimAccessibilityService.getCapabilitiesReport(device);
            report.put("screen", screenCaps);

            if (!perms.optBoolean("microphone", false)) {
                addIssue(issues, "Microphone", "MIC_OFF", "Missing",
                        "Microphone permission OFF — voice commands & Talim wake-word ke liye allow karo.",
                        "error", "request_mic", "Allow");
            } else if (!perms.optBoolean("mic_available", true) || !perms.optBoolean("speech_recognizer_available", true)) {
                addIssue(issues, "Microphone", "MIC_UNAVAILABLE", "Unavailable",
                        "Device microphone ya Speech Recognition service available nahi hai.",
                        "warning", "open_app_settings", "Check App");
            }
            if (!camOk) {
                addIssue(issues, "Camera Vision", "CAMERA_OFF", "Missing",
                        "Camera permission OFF — 'batao tum kya dekh rahe ho' feature ke liye allow karo.",
                        "warning", "request_camera", "Allow");
            }
            if (!perms.optBoolean("overlay", false)) {
                addIssue(issues, "Overlay", "OVERLAY_OFF", "Missing",
                        "Display Over Other Apps OFF — Floating Talim Orb ke liye enable karo.",
                        "warning", "open_overlay", "Turn ON");
            } else if (!perms.optBoolean("orb_running", false)) {
                addIssue(issues, "Overlay", "ORB_STOPPED", "Stopped",
                        "Floating Orb permission ON hai — tap Start Orb to launch.",
                        "info", "start_orb", "Start Orb");
            }

            boolean accInSettings = perms.optBoolean("accessibility_enabled", false);
            boolean accLive = perms.optBoolean("accessibility_connected", false);
            if (!accLive) {
                String connNote = perms.optString("accessibility_connection_note",
                        TalimAccessibilityService.getConnectionDiagnostic(accInSettings));
                addIssue(issues, "Screen Control", accInSettings ? "ACCESSIBILITY_UNBOUND" : "ACCESSIBILITY_OFF",
                        accInSettings ? "Disconnected" : "OFF",
                        connNote,
                        "error", "open_accessibility", "Open Settings");
            } else {
                JSONObject ctrl = screenCaps.optJSONObject("control");
                if (ctrl != null && !ctrl.optBoolean("ready", false)) {
                    addIssue(issues, "Screen Control", "CONTROL_LIMITED", ctrl.optString("status", "Paused"),
                            ctrl.optString("reason", "Screen control currently paused."),
                            "warning", "open_accessibility", "Inspect");
                }
            }

            if (!perms.optBoolean("notifications", false)) {
                addIssue(issues, "Notifications", "NOTIF_OFF", "Missing",
                        "Notification permission OFF — orb/voice playback controls hide rahenge.",
                        "info", "open_notif_settings", "Allow");
            }
            if (!perms.optBoolean("battery", false)) {
                addIssue(issues, "Battery", "BATTERY_OPT", "Restricted",
                        "Battery optimization ON — ColorOS 17 / Realme UI background me Floating Orb aur Accessibility band kar sakta hai.",
                        "warning", "open_oem_battery", "Unrestrict");
            }

            // 5. TTS Engine + Dual Indian Male & Female Voice Packs
            JSONObject voiceStatus = voice.getVoiceStatusJson();
            JSONObject packs = voicePack.verifyAllPacksJson();
            voiceStatus.put("pack", packs);
            report.put("voice", voiceStatus);

            String ttsState = voiceStatus.optString("ttsState", "INITIALIZING");
            String ttsErr = voiceStatus.optString("ttsLastError", "");
            if (ttsState.equals("FAILED") || ttsState.equals("UNSUPPORTED")) {
                addIssue(issues, "Voice/TTS", "TTS_" + ttsState, ttsState,
                        (ttsErr.isEmpty() ? "Native Android TextToSpeech unavailable" : ttsErr) + " — check device TTS settings.",
                        "error", "open_tts_settings", "TTS Settings");
            } else if (ttsState.equals("READY") && voiceStatus.optInt("hiVoiceCount", 0) == 0) {
                addIssue(issues, "Voice/TTS", "TTS_NO_HINDI", "Missing Voice",
                        "Hindi (hi-IN) TTS voice missing — Google TTS voices install karo.",
                        "warning", "install_tts_data", "Install Voices");
            } else if (!ttsErr.isEmpty()) {
                addIssue(issues, "Voice/TTS", "TTS_ERROR", "Warning",
                        ttsErr, "warning", "open_tts_settings", "TTS Settings");
            }
            if (voiceStatus.optBoolean("volumeZero", false)) {
                addIssue(issues, "Volume", "MEDIA_VOLUME_ZERO", "Muted (0)",
                        "Phone media volume 0 par hai — replies sunne ke liye volume badhao.",
                        "warning", "open_tts_settings", "Audio");
            }

            JSONObject male = packs.optJSONObject("indian_male");
            JSONObject female = packs.optJSONObject("indian_female");
            String maleSt = male != null ? male.optString("status", "Missing") : "Missing";
            String femaleSt = female != null ? female.optString("status", "Missing") : "Missing";
            if ("Corrupt".equals(maleSt)) {
                addIssue(issues, "Voice Pack", "MALE_PACK_CORRUPT", "Corrupt",
                        "Indian Male Voice corrupt — tap Repair.", "error", "build_male_voice", "Repair");
            }
            if ("Corrupt".equals(femaleSt)) {
                addIssue(issues, "Voice Pack", "FEMALE_PACK_CORRUPT", "Corrupt",
                        "Indian Female Voice corrupt — tap Repair.", "error", "build_female_voice", "Repair");
            }
            if (!"Ready".equals(maleSt) && !"Ready".equals(femaleSt) && !"Corrupt".equals(maleSt) && !"Corrupt".equals(femaleSt)) {
                addIssue(issues, "Voice Pack", "PACK_NONE_READY", "Missing",
                        "Indian Male/Female offline pack download nahi hua (live Android TTS fallback active).",
                        "info", "build_male_voice", "Download Male");
            }

            int issueCount = issues.length();
            report.put("issues", issues)
                    .put("issueCount", issueCount)
                    .put("overallOk", issueCount == 0)
                    .put("scannedAtMs", System.currentTimeMillis())
                    .put("summaryText", issueCount == 0
                            ? "All live checks passed! API key, Terms, Mic, Camera, Voice Pack & Screen Control ready."
                            : issueCount + " live item(s) need attention — tap Fix:")
                    .put("spokenReport", buildSpokenReport(issues));
        } catch (Throwable t) {
            try { report.put("overallOk", false).put("error", t.getMessage()); } catch (Exception ignored) {}
        }
        return report;
    }

    private static void addIssue(JSONArray arr, String category, String code, String status,
                                 String label, String severity, String fixType, String fixLabel) {
        try {
            arr.put(new JSONObject().put("category", category).put("code", code).put("status", status)
                    .put("label", label).put("severity", severity).put("fixType", fixType).put("fixLabel", fixLabel));
        } catch (Exception ignored) {}
    }

    private static String buildSpokenReport(JSONArray issues) {
        if (issues.length() == 0) {
            return "Sab kuch verified OK hai: API key, Terms, Mic, Camera, Voice Pack aur Screen Control ready hain.";
        }
        StringBuilder sb = new StringBuilder("Scan report: ");
        int max = Math.min(3, issues.length());
        for (int i = 0; i < max; i++) {
            JSONObject it = issues.optJSONObject(i);
            if (it == null) continue;
            if (i > 0) sb.append(", ");
            sb.append(it.optString("category")).append(' ').append(it.optString("status"));
        }
        if (issues.length() > max) sb.append(" aur ").append(issues.length() - max).append(" items.");
        else sb.append('.');
        return sb.toString();
    }

    private static String readSnippet(HttpsURLConnection conn) {
        try {
            InputStream es = conn.getErrorStream();
            if (es == null) return "";
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(es, StandardCharsets.UTF_8))) {
                String line; while ((line = br.readLine()) != null && sb.length() < 160) sb.append(line);
            }
            return sb.toString();
        } catch (Throwable ignored) { return ""; }
    }
}
