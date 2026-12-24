package com.talim.ai;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import javax.net.ssl.HttpsURLConnection;

/**
 * Ultra-low-latency Gemini API client using native Android HttpsURLConnection
 * (HTTP/2 / TLS keep-alive pooling via Android's built-in OkHttp stack).
 *
 * - Sends API key via x-goog-api-key header (2026 Google AI Studio best practice).
 * - Defaults to gemini-3.5-flash-lite with MINIMAL thinking for fastest reply.
 * - Streams tokens via streamGenerateContent?alt=sse for instant perceived speed.
 * - Supports multimodal screen screenshots + JSON structured actions for screen control.
 */
public class GeminiClient {
    private static final String TAG = "TalimGemini";
    private static final String BASE = "https://generativelanguage.googleapis.com/v1beta/models/";
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int READ_TIMEOUT_MS = 18000;

    private static final String[] FALLBACK_MODELS = {
            "gemini-3.5-flash-lite",
            "gemini-3.6-flash",
            "gemini-3.8-flash",
            "gemini-helium",
            "gemini-3.1-flash-lite"
    };

    public interface StreamListener {
        void onChunk(String deltaText, String fullText);
        void onComplete(String fullText, String modelUsed, long latencyMs);
        void onError(String message);
    }

    public static class GeminiReply {
        public final boolean ok;
        public final String text;
        public final String modelUsed;
        public final long latencyMs;
        public final String error;

        public GeminiReply(boolean ok, String text, String modelUsed, long latencyMs, String error) {
            this.ok = ok;
            this.text = text;
            this.modelUsed = modelUsed;
            this.latencyMs = latencyMs;
            this.error = error;
        }
    }

    private final SecurePrefs prefs;

    public GeminiClient(SecurePrefs prefs) {
        this.prefs = prefs;
    }

    /**
     * Opens a tiny HEAD/OPTIONS-style connection in the background on app launch
     * so DNS + TLS 1.3 handshake to generativelanguage.googleapis.com are already warm.
     */
    public void warmUpAsync() {
        new Thread(() -> {
            HttpsURLConnection conn = null;
            try {
                URL url = new URL("https://generativelanguage.googleapis.com/");
                conn = (HttpsURLConnection) url.openConnection();
                conn.setRequestMethod("HEAD");
                conn.setConnectTimeout(3000);
                conn.setReadTimeout(3000);
                conn.getResponseCode();
            } catch (Throwable ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
        }, "TalimGeminiWarmup").start();
    }

    private List<String> buildModelChain(String preferred) {
        Set<String> set = new LinkedHashSet<>();
        if (preferred != null && !preferred.trim().isEmpty()) {
            set.add(preferred.trim());
        }
        String saved = prefs.getGeminiModel();
        if (saved != null && !saved.trim().isEmpty()) {
            set.add(saved.trim());
        }
        for (String m : FALLBACK_MODELS) set.add(m);
        return new ArrayList<>(set);
    }

    /**
     * Streams a fast reply token-by-token using SSE. Automatically falls back
     * across Gemini Flash/Lite models if a model returns 404/429/503.
     */
    public void generateStream(
            String systemPrompt,
            String userPrompt,
            JSONArray historyTurns,
            String jpegBase64,
            String thinkingLevel,
            int maxTokens,
            StreamListener listener
    ) {
        String apiKey = prefs.getGeminiApiKey();
        if (apiKey == null || apiKey.trim().isEmpty()) {
            if (listener != null) listener.onError("Gemini API key missing — Profile Vault me key add karo.");
            return;
        }
        long startNs = System.nanoTime();
        List<String> models = buildModelChain(null);
        String lastErr = "No Gemini model responded.";

        for (String model : models) {
            HttpsURLConnection conn = null;
            try {
                JSONObject payload = buildPayload(systemPrompt, userPrompt, historyTurns, jpegBase64, thinkingLevel, maxTokens, false);
                URL url = new URL(BASE + encodeModel(model) + ":streamGenerateContent?alt=sse");
                conn = (HttpsURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                conn.setRequestProperty("Accept", "text/event-stream");
                conn.setRequestProperty("x-goog-api-key", apiKey.trim());
                conn.setRequestProperty("Connection", "keep-alive");

                byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(body.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body);
                }

                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    lastErr = "HTTP " + code + " on " + model + ": " + readErrorSnippet(conn);
                    Log.w(TAG, lastErr);
                    // Invalid API key won't succeed on another model — fail fast
                    if (code == 401 || (code == 400 && lastErr.contains("API_KEY_INVALID"))) {
                        if (listener != null) listener.onError("Gemini API key invalid hai. Vault me key check karo.");
                        return;
                    }
                    continue;
                }

                StringBuilder full = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (!line.startsWith("data:")) continue;
                        String jsonStr = line.substring(5).trim();
                        if (jsonStr.isEmpty() || "[DONE]".equals(jsonStr)) continue;
                        String chunk = extractText(jsonStr);
                        if (!chunk.isEmpty()) {
                            full.append(chunk);
                            if (listener != null) listener.onChunk(chunk, full.toString());
                        }
                    }
                }

                String result = full.toString().trim();
                if (!result.isEmpty()) {
                    long ms = (System.nanoTime() - startNs) / 1_000_000L;
                    if (listener != null) listener.onComplete(result, model, ms);
                    return;
                }
            } catch (Throwable t) {
                lastErr = model + ": " + t.getMessage();
                Log.w(TAG, "Stream error on " + lastErr);
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        if (listener != null) listener.onError("Fast reply nahi aaya (" + lastErr + ")");
    }

    /**
     * Synchronous fast call (for screen agent JSON decisions, voice commands, and background overlay).
     */
    public GeminiReply generateFast(
            String systemPrompt,
            String userPrompt,
            String jpegBase64,
            String thinkingLevel,
            int maxTokens,
            boolean jsonMode
    ) {
        String apiKey = prefs.getGeminiApiKey();
        if (apiKey == null || apiKey.trim().isEmpty()) {
            return new GeminiReply(false, "", "", 0L, "Gemini API key missing — Profile Vault me key add karo.");
        }
        long startNs = System.nanoTime();
        List<String> models = buildModelChain(null);
        String lastErr = "No Gemini model responded.";

        for (String model : models) {
            HttpsURLConnection conn = null;
            try {
                JSONObject payload = buildPayload(systemPrompt, userPrompt, null, jpegBase64, thinkingLevel, maxTokens, jsonMode);
                URL url = new URL(BASE + encodeModel(model) + ":generateContent");
                conn = (HttpsURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                conn.setRequestProperty("x-goog-api-key", apiKey.trim());
                conn.setRequestProperty("Connection", "keep-alive");

                byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(body.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body);
                }

                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    lastErr = "HTTP " + code + " on " + model + ": " + readErrorSnippet(conn);
                    Log.w(TAG, lastErr);
                    if (code == 401 || (code == 400 && lastErr.contains("API_KEY_INVALID"))) {
                        return new GeminiReply(false, "", model, 0L, "Gemini API key invalid hai. Vault me check karo.");
                    }
                    continue;
                }

                String raw = readStream(conn.getInputStream());
                String text = extractText(raw).trim();
                if (!text.isEmpty()) {
                    long ms = (System.nanoTime() - startNs) / 1_000_000L;
                    return new GeminiReply(true, text, model, ms, "");
                }
            } catch (Throwable t) {
                lastErr = model + ": " + t.getMessage();
                Log.w(TAG, "Fast call error: " + lastErr);
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return new GeminiReply(false, "", "", (System.nanoTime() - startNs) / 1_000_000L, lastErr);
    }

    /**
     * Reads & explains the active screen (compact node tree + optional compressed screenshot).
     */
    public GeminiReply readAndExplainScreen(String question, TalimAccessibilityService.ScreenSnapshot snapshot, String jpegBase64) {
        String userName = prefs.getString(SecurePrefs.K_USER_NAME, "Taleem");
        String q = (question == null || question.trim().isEmpty())
                ? "Is screen par kya dikh raha hai? Short, clear summary do aur agar koi important button ya alert ho to batao."
                : question.trim();
        String sys = "You are Talim AI, an ultra-fast Android screen reader assistant for " + userName
                + ". Answer naturally and concisely (2-4 short sentences unless asked for detail) in the user's language (Hinglish/Hindi/English). "
                + "Never guess hidden passwords or OTPs.";
        String prompt = "User question: " + q + "\n\nCURRENT SCREEN ELEMENTS:\n"
                + (snapshot != null ? snapshot.compactText : "(Accessibility tree empty — use attached screenshot if present)");
        return generateFast(sys, prompt, jpegBase64, "MINIMAL", 420, false);
    }

    /**
     * Asks Gemini to decide the single next Android screen-control action in strict JSON.
     */
    public GeminiReply decideScreenAction(
            String goal,
            TalimAccessibilityService.ScreenSnapshot snapshot,
            String jpegBase64,
            List<String> historySteps
    ) {
        String sys = "You are Talim AI Screen Agent controlling an Android phone via AccessibilityService.\n"
                + "Return ONLY valid JSON with these fields:\n"
                + "{\"thought\":\"brief reason\",\"action\":\"tap_node|type_node|tap_text|tap_xy|swipe|scroll_down|scroll_up|scroll_left|scroll_right|open_app|back|home|enter|wait|done|ask_user\",\"index\":-1,\"text\":\"\",\"x\":0,\"y\":0,\"x2\":0,\"y2\":0,\"reply\":\"short Hinglish status\"}\n"
                + "Rules:\n"
                + "- Prefer tap_node (using [index] from screen list) or type_node (index + text) whenever possible.\n"
                + "- Use open_app with text like \"youtube\", \"whatsapp\", \"settings\", \"chrome\", \"camera\".\n"
                + "- For typing a search query, first type_node then next step enter or tap the search button.\n"
                + "- NEVER blindly confirm payments, UPI transfers, OTP submissions, password entry, or account deletion — return action=\"ask_user\" with a warning in reply.\n"
                + "- When the goal is accomplished, return action=\"done\" with a short summary in reply.\n"
                + "- Keep thought & reply very short for maximum speed.";

        StringBuilder sb = new StringBuilder();
        sb.append("GOAL: ").append(goal).append("\n");
        if (historySteps != null && !historySteps.isEmpty()) {
            sb.append("PREVIOUS STEPS:\n");
            int start = Math.max(0, historySteps.size() - 5);
            for (int i = start; i < historySteps.size(); i++) {
                sb.append(i + 1).append(". ").append(historySteps.get(i)).append('\n');
            }
        }
        sb.append("\nLIVE SCREEN:\n");
        sb.append(snapshot != null ? snapshot.compactText : "(no screen tree)");
        return generateFast(sys, sb.toString(), jpegBase64, "LOW", 260, true);
    }

    private JSONObject buildPayload(
            String systemPrompt,
            String userPrompt,
            JSONArray historyTurns,
            String jpegBase64,
            String thinkingLevel,
            int maxTokens,
            boolean jsonMode
    ) throws Exception {
        JSONObject root = new JSONObject();

        if (systemPrompt != null && !systemPrompt.trim().isEmpty()) {
            JSONObject sysObj = new JSONObject();
            JSONArray sysParts = new JSONArray();
            sysParts.put(new JSONObject().put("text", systemPrompt.trim()));
            sysObj.put("parts", sysParts);
            root.put("systemInstruction", sysObj);
        }

        JSONArray contents = new JSONArray();
        if (historyTurns != null) {
            for (int i = 0; i < historyTurns.length(); i++) {
                JSONObject turn = historyTurns.optJSONObject(i);
                if (turn == null) continue;
                String role = turn.optString("role", "user");
                String txt = turn.optString("text", "");
                if (txt.trim().isEmpty()) continue;
                String apiRole = role.equals("model") || role.equals("ai") ? "model" : "user";
                JSONObject c = new JSONObject();
                c.put("role", apiRole);
                c.put("parts", new JSONArray().put(new JSONObject().put("text", txt)));
                contents.put(c);
            }
        }

        JSONArray userParts = new JSONArray();
        if (jpegBase64 != null && !jpegBase64.isEmpty()) {
            JSONObject inline = new JSONObject();
            inline.put("mimeType", "image/jpeg");
            inline.put("data", jpegBase64);
            userParts.put(new JSONObject().put("inlineData", inline));
        }
        userParts.put(new JSONObject().put("text", userPrompt == null ? "" : userPrompt));

        JSONObject lastTurn = new JSONObject();
        lastTurn.put("role", "user");
        lastTurn.put("parts", userParts);
        contents.put(lastTurn);
        root.put("contents", contents);

        // Gemini 3.5+/3.6/3.8/Helium safe generationConfig (no deprecated temperature/topK/topP)
        JSONObject genCfg = new JSONObject();
        genCfg.put("maxOutputTokens", Math.max(64, maxTokens));
        if (jsonMode) {
            genCfg.put("responseMimeType", "application/json");
        }
        if (thinkingLevel != null && !thinkingLevel.isEmpty()) {
            genCfg.put("thinkingConfig", new JSONObject().put("thinkingLevel", thinkingLevel));
        }
        root.put("generationConfig", genCfg);
        return root;
    }

    private static String extractText(String jsonStr) {
        try {
            JSONObject obj = new JSONObject(jsonStr);
            JSONArray cands = obj.optJSONArray("candidates");
            if (cands == null || cands.length() == 0) return "";
            JSONObject content = cands.getJSONObject(0).optJSONObject("content");
            if (content == null) return "";
            JSONArray parts = content.optJSONArray("parts");
            if (parts == null) return "";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < parts.length(); i++) {
                JSONObject p = parts.optJSONObject(i);
                if (p == null) continue;
                // Skip internal thought summaries if returned
                if (p.optBoolean("thought", false)) continue;
                String t = p.optString("text", "");
                if (!t.isEmpty()) sb.append(t);
            }
            return sb.toString();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String encodeModel(String model) {
        return model.replaceAll("[^a-zA-Z0-9._-]", "");
    }

    private static String readErrorSnippet(HttpsURLConnection conn) {
        try {
            InputStream es = conn.getErrorStream();
            if (es == null) return "";
            String s = readStream(es);
            return s.length() > 220 ? s.substring(0, 220) : s;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String readStream(InputStream is) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }
}
