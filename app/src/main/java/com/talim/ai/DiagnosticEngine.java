package com.talim.ai;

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
 * Real, live-only Self-Scan & Auto-Repair Diagnostic Engine.
 * Zero static/mock errors: checks live APIs (optional), live Accessibility/NotificationListener
 * service instances, real OS permissions, TTS engine state, and voice-pack SHA-256 integrity.
 */
public class DiagnosticEngine {

    private final SecurePrefs prefs;
    private final DeviceController device;
    private final SupabaseSyncClient supabase;
    private final VoiceController voice;
    private final VoicePackManager voicePack;

    public DiagnosticEngine(
            SecurePrefs prefs,
            DeviceController device,
            SupabaseSyncClient supabase,
            VoiceController voice,
            VoicePackManager voicePack
    ) {
        this.prefs = prefs;
        this.device = device;
        this.supabase = supabase;
        this.voice = voice;
        this.voicePack = voicePack;
    }

    /**
     * Checks Gemini API key format (catching empty, placeholders, and Alza vs AIza typo)
     * plus optional lightweight GET /v1beta/models?pageSize=1 live verification.
     */
    public JSONObject checkGeminiKey(boolean verifyNetwork) {
        JSONObject out = new JSONObject();
        try {
            String key = prefs.getGeminiApiKey();
            if (key == null) key = "";
            key = key.trim();

            if (key.isEmpty()) {
                out.put("status", "Missing");
                out.put("ok", false);
                out.put("detail", "Gemini API Key missing — Vault me apni key add karo.");
                out.put("fixType", "open_gemini_vault");
                return out;
            }
            String low = key.toLowerCase(Locale.ROOT);
            if (low.contains("your") || low.contains("placeholder") || low.contains("demo")
                    || low.contains("paste") || low.contains("xxx") || key.equals("AIza...")) {
                out.put("status", "Format Warning");
                out.put("ok", false);
                out.put("detail", "Gemini API Key placeholder lag rahi hai — real Google AI Studio key paste karo.");
                out.put("fixType", "open_gemini_vault");
                return out;
            }
            if (key.startsWith("Alza")) {
                out.put("status", "Format Warning");
                out.put("ok", false);
                out.put("detail", "Typo detected: 'Alza...' (lowercase L) mila — Gemini key 'AIza...' (capital I) se start hoti hai.");
                out.put("fixType", "open_gemini_vault");
                return out;
            }
            if (!key.startsWith("AIza") || key.length() < 30) {
                out.put("status", "Format Warning");
                out.put("ok", false);
                out.put("detail", "Unusual Gemini key format (expected 'AIza...' ~39 chars). Please double-check.");
                out.put("fixType", "open_gemini_vault");
                return out;
            }

            if (!verifyNetwork) {
                out.put("status", "OK");
                out.put("ok", true);
                out.put("detail", "Gemini key format OK (" + key.length() + " chars).");
                return out;
            }

            // Lightweight live key check (zero token generation cost)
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
                    out.put("status", "OK");
                    out.put("ok", true);
                    out.put("detail", "Gemini API Key live verified (HTTP " + code + ", model=" + prefs.getGeminiModel() + ").");
                } else if (code == 400 || code == 401 || code == 403) {
                    out.put("status", "Auth Failed");
                    out.put("ok", false);
                    out.put("detail", "Gemini API rejected key (HTTP " + code + "): " + readSnippet(conn));
                    out.put("fixType", "open_gemini_vault");
                } else {
                    out.put("status", "Format Warning");
                    out.put("ok", false);
                    out.put("detail", "Gemini reachable but returned HTTP " + code + ".");
                    out.put("fixType", "open_gemini_vault");
                }
            } catch (Throwable t) {
                // Offline shouldn't falsely say invalid format
                out.put("status", "Unreachable");
                out.put("ok", false);
                out.put("detail", "Format valid, but offline/unreachable to verify live: " + t.getMessage());
                out.put("fixType", "open_gemini_vault");
            } finally {
                if (conn != null) conn.disconnect();
            }
        } catch (Exception ignored) {}
        return out;
    }

    public JSONObject runFullScan(boolean verifyNetwork) {
        JSONObject report = new JSONObject();
        JSONArray issues = new JSONArray();
        try {
            // 1. Gemini API Key
            JSONObject geminiRes = checkGeminiKey(verifyNetwork);
            report.put("gemini", geminiRes);
            if (!geminiRes.optBoolean("ok", false)) {
                addIssue(issues, "API Key", "GEMINI_" + geminiRes.optString("status").toUpperCase(Locale.ROOT).replace(' ', '_'),
                        geminiRes.optString("status"), geminiRes.optString("detail"),
                        geminiRes.optString("status").equals("Unreachable") ? "warning" : "error",
                        "open_gemini_vault", "Fix Key");
            }

            // 2. Supabase Config & Reachability
            JSONObject sbRes = supabase.testConnection(verifyNetwork);
            sbRes.put("pendingCount", supabase.getPendingQueue().length());
            report.put("supabase", sbRes);
            if (!sbRes.optBoolean("valid", false)) {
                addIssue(issues, "Supabase", "SUPABASE_" + sbRes.optString("status").toUpperCase(Locale.ROOT).replace(' ', '_'),
                        sbRes.optString("status"), sbRes.optString("detail"),
                        "warning", "open_supabase_vault", "Configure");
            }

            // 3. Permissions & Live Services
            JSONObject perms = device.getPermissionStatusJson();
            report.put("permissions", perms);

            JSONObject screenCaps = TalimAccessibilityService.getCapabilitiesReport(device);
            report.put("screen", screenCaps);

            if (!perms.optBoolean("microphone", false)) {
                addIssue(issues, "Permission", "MIC_OFF", "Missing",
                        "Microphone permission OFF — voice commands won't listen.",
                        "error", "request_mic", "Allow");
            }
            if (!perms.optBoolean("overlay", false)) {
                addIssue(issues, "Overlay", "OVERLAY_OFF", "Missing",
                        "Display Over Other Apps OFF — required for Floating Orb.",
                        "warning", "open_overlay", "Turn ON");
            } else if (!perms.optBoolean("orb_running", false)) {
                addIssue(issues, "Overlay", "ORB_STOPPED", "Stopped",
                        "Floating Orb permission granted, but orb is currently stopped.",
                        "info", "start_orb", "Start Orb");
            }

            boolean accInSettings = perms.optBoolean("accessibility_enabled", false);
            boolean accLive = perms.optBoolean("accessibility_connected", false);
            if (!accLive) {
                addIssue(issues, "Screen Control", accInSettings ? "ACCESSIBILITY_UNBOUND" : "ACCESSIBILITY_OFF",
                        accInSettings ? "Disconnected" : "OFF",
                        accInSettings
                                ? "Accessibility enabled in Settings, but service instance is NOT connected (toggle OFF/ON or allow restricted settings)."
                                : "Accessibility Service OFF — required for screen reading & touch control.",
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
                addIssue(issues, "Permission", "NOTIF_OFF", "Missing",
                        "Post Notifications permission OFF — foreground orb status hidden.",
                        "warning", "open_notif_settings", "Allow");
            }
            boolean nlSettings = perms.optBoolean("notif_listener_enabled", false);
            boolean nlLive = perms.optBoolean("notif_listener_connected", false);
            if (!nlLive) {
                addIssue(issues, "Notifications", nlSettings ? "NL_UNBOUND" : "NL_OFF",
                        nlSettings ? "Disconnected" : "OFF",
                        nlSettings
                                ? "Notification Access ON in Settings, but listener not connected yet."
                                : "Notification Access OFF — needed to read/reply to WhatsApp & SMS.",
                        "info", "open_notif_listener", "Turn ON");
            }
            if (!perms.optBoolean("battery", false)) {
                addIssue(issues, "Battery", "BATTERY_OPT", "Restricted",
                        "Battery optimization ON — OS may kill Floating Orb in background.",
                        "info", "open_battery", "Unrestrict");
            }
            if (!perms.optBoolean("alarms", false)) {
                addIssue(issues, "Alarms", "EXACT_ALARM_OFF", "OFF",
                        "Exact Alarms permission OFF — scheduled reminders may drift.",
                        "info", "open_alarms", "Allow");
            }

            // 4. Voice / TTS + Downloaded Voice Pack Integrity
            JSONObject voiceStatus = voice.getVoiceStatusJson();
            JSONObject packStatus = voicePack.verifyIntegrity();
            voiceStatus.put("pack", packStatus);
            report.put("voice", voiceStatus);

            String ttsState = voiceStatus.optString("ttsState", "INITIALIZING");
            if (ttsState.equals("FAILED") || ttsState.equals("UNSUPPORTED")) {
                addIssue(issues, "Voice/TTS", "TTS_" + ttsState, ttsState,
                        "Native Android TextToSpeech unavailable — check device TTS engine.",
                        "error", "open_tts_settings", "TTS Settings");
            } else if (ttsState.equals("READY") && voiceStatus.optInt("hiVoiceCount", 0) == 0) {
                addIssue(issues, "Voice/TTS", "TTS_NO_HINDI", "Missing Voice",
                        "No local Hindi (hi-IN) TTS voice detected — install Google TTS voice data for natural Hinglish.",
                        "warning", "install_tts_data", "Install Voice");
            }

            String packSt = packStatus.optString("status", "Missing");
            if (packSt.equals("Corrupt")) {
                addIssue(issues, "Voice Pack", "PACK_CORRUPT", "Corrupt",
                        packStatus.optString("detail", "Voice pack failed SHA-256 check."),
                        "error", "repair_voice_pack", "Repair");
            } else if (packSt.equals("Missing")) {
                addIssue(issues, "Voice Pack", "PACK_MISSING", "Missing",
                        "Offline voice pack not built/downloaded yet (app uses live TTS fallback).",
                        "info", "build_voice_pack", "Build Pack");
            }

            int issueCount = issues.length();
            boolean hasHardError = false;
            for (int i = 0; i < issueCount; i++) {
                JSONObject iss = issues.optJSONObject(i);
                if (iss != null && "error".equals(iss.optString("severity"))) {
                    hasHardError = true;
                    break;
                }
            }

            report.put("issues", issues);
            report.put("issueCount", issueCount);
            report.put("hasErrors", hasHardError);
            report.put("overallOk", issueCount == 0);
            report.put("scannedAtMs", System.currentTimeMillis());
            report.put("summaryText", issueCount == 0
                    ? "All live checks passed! Gemini, Supabase, permissions, screen control & voice pack verified."
                    : issueCount + " live item(s) need attention — tap any Fix button below:");
            report.put("spokenReport", buildSpokenReport(issues));
        } catch (Throwable t) {
            try {
                report.put("overallOk", false);
                report.put("error", t.getMessage());
            } catch (Exception ignored) {}
        }
        return report;
    }

    private static void addIssue(JSONArray arr, String category, String code, String status,
                                 String label, String severity, String fixType, String fixLabel) {
        try {
            JSONObject o = new JSONObject();
            o.put("category", category);
            o.put("code", code);
            o.put("status", status);
            o.put("label", label);
            o.put("severity", severity);
            o.put("fixType", fixType);
            o.put("fixLabel", fixLabel);
            arr.put(o);
        } catch (Exception ignored) {}
    }

    private static String buildSpokenReport(JSONArray issues) {
        if (issues.length() == 0) {
            return "Sab kuch verified OK hai: Gemini key, Supabase, permissions, screen control aur voice pack healthy hain.";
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
                String line;
                while ((line = br.readLine()) != null && sb.length() < 160) sb.append(line);
            }
            return sb.toString();
        } catch (Throwable ignored) { return ""; }
    }
}
