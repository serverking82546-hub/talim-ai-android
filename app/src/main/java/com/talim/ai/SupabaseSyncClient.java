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
import java.util.Locale;

import javax.net.ssl.HttpsURLConnection;

/**
 * Supabase PostgREST client with:
 * - Encrypted SecurePrefs credential lookup
 * - Real format validation & live reachability/auth probe
 * - Graceful offline queue (never crashes or fakes "Connected" when unreachable/unconfigured)
 */
public class SupabaseSyncClient {
    private static final String TAG = "TalimSupabase";
    private static final int MAX_PENDING_ITEMS = 60;
    private final SecurePrefs prefs;

    public SupabaseSyncClient(SecurePrefs prefs) {
        this.prefs = prefs;
    }

    public boolean isConfiguredWithSession() {
        return !prefs.getSupabaseUrl().isEmpty()
                && !prefs.getSupabaseAnonKey().isEmpty()
                && !prefs.getSecret(SecurePrefs.K_SUPABASE_ACCESS_TOKEN, "").isEmpty()
                && !prefs.getString(SecurePrefs.K_SUPABASE_USER_ID, "").isEmpty();
    }

    public static JSONObject validateConfigFormat(String rawUrl, String rawKey) {
        JSONObject out = new JSONObject();
        try {
            String url = rawUrl == null ? "" : rawUrl.trim();
            String key = rawKey == null ? "" : rawKey.trim();
            if (url.isEmpty() || key.isEmpty()) {
                out.put("status", "Missing");
                out.put("valid", false);
                out.put("detail", url.isEmpty() && key.isEmpty()
                        ? "Supabase URL & Anon Key are missing."
                        : (url.isEmpty() ? "Supabase Project URL is missing." : "Supabase Anon/Publishable Key is missing."));
                return out;
            }
            String uLow = url.toLowerCase(Locale.ROOT);
            String kLow = key.toLowerCase(Locale.ROOT);
            if (!uLow.startsWith("https://") || !uLow.contains(".")) {
                out.put("status", "Invalid URL");
                out.put("valid", false);
                out.put("detail", "Supabase URL must start with https:// (e.g. https://xxxx.supabase.co)");
                return out;
            }
            if (uLow.contains("your-") || uLow.contains("example.com") || uLow.contains("xxxx.supabase")
                    || kLow.contains("your-") || kLow.contains("placeholder") || key.length() < 18) {
                out.put("status", "Format Warning");
                out.put("valid", false);
                out.put("detail", "Supabase URL or Anon Key looks like a placeholder or is too short.");
                return out;
            }
            out.put("status", "Format OK");
            out.put("valid", true);
            out.put("detail", "HTTPS URL & key format valid.");
        } catch (Exception ignored) {}
        return out;
    }

    /**
     * Lightweight real reachability + API key check against Supabase.
     * Never returns "Connected" unless the server actually responds with 2xx.
     */
    public JSONObject testConnection(boolean includeAuthProbe) {
        String urlStr = prefs.getSupabaseUrl().replaceAll("/+$", "");
        String anon = prefs.getSupabaseAnonKey();
        JSONObject out = validateConfigFormat(urlStr, anon);
        if (!out.optBoolean("valid", false)) {
            prefs.putString(SecurePrefs.K_SUPABASE_LAST_ERROR, out.optString("detail"));
            return out;
        }
        if (!includeAuthProbe) return out;

        HttpsURLConnection conn = null;
        try {
            URL url = new URL(urlStr + "/rest/v1/");
            conn = (HttpsURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(4500);
            conn.setReadTimeout(6000);
            conn.setRequestProperty("apikey", anon);
            conn.setRequestProperty("Authorization", "Bearer " + (
                    prefs.getSecret(SecurePrefs.K_SUPABASE_ACCESS_TOKEN, "").isEmpty()
                            ? anon : prefs.getSecret(SecurePrefs.K_SUPABASE_ACCESS_TOKEN, "")
            ));
            int code = conn.getResponseCode();
            out.put("httpCode", code);
            if (code >= 200 && code < 300) {
                out.put("status", "Connected");
                out.put("valid", true);
                out.put("detail", "Supabase REST reachable & key accepted (HTTP " + code + ")");
                out.put("hasSession", isConfiguredWithSession());
                out.put("pendingCount", getPendingQueue().length());
                prefs.putString(SecurePrefs.K_SUPABASE_LAST_ERROR, "");
                prefs.putLong(SecurePrefs.K_SUPABASE_LAST_SYNC_MS, System.currentTimeMillis());
            } else if (code == 401 || code == 403) {
                out.put("status", "Auth Failed");
                out.put("valid", false);
                out.put("detail", "Supabase rejected the Anon/Publishable Key (HTTP " + code + "). Check Project Settings → API.");
                prefs.putString(SecurePrefs.K_SUPABASE_LAST_ERROR, out.optString("detail"));
            } else {
                out.put("status", "Unreachable");
                out.put("valid", false);
                out.put("detail", "Unexpected Supabase response (HTTP " + code + "): " + readSnippet(conn));
                prefs.putString(SecurePrefs.K_SUPABASE_LAST_ERROR, out.optString("detail"));
            }
        } catch (Throwable t) {
            try {
                out.put("status", "Unreachable");
                out.put("valid", false);
                out.put("detail", "Offline or unreachable: " + t.getMessage());
                out.put("pendingCount", getPendingQueue().length());
                prefs.putString(SecurePrefs.K_SUPABASE_LAST_ERROR, out.optString("detail"));
            } catch (Exception ignored) {}
        } finally {
            if (conn != null) conn.disconnect();
        }
        return out;
    }

    public void logAgentStepAsync(String goal, int step, String action, String thought, String pkg, String status) {
        try {
            JSONObject row = new JSONObject();
            row.put("user_id", prefs.getString(SecurePrefs.K_SUPABASE_USER_ID, ""));
            row.put("goal", goal);
            row.put("step_number", step);
            row.put("action", action);
            row.put("thought", thought);
            row.put("target_package", pkg);
            row.put("status", status);
            syncOrQueueAsync("talim_agent_logs", row);
        } catch (Throwable ignored) {}
    }

    public void logHistoryAsync(String prompt, String source) {
        try {
            JSONObject row = new JSONObject();
            row.put("user_id", prefs.getString(SecurePrefs.K_SUPABASE_USER_ID, ""));
            row.put("prompt", prompt);
            row.put("source", source);
            syncOrQueueAsync("talim_history", row);
        } catch (Throwable ignored) {}
    }

    private void syncOrQueueAsync(String table, JSONObject row) {
        if (!isConfiguredWithSession()) {
            enqueuePending(table, row);
            return;
        }
        new Thread(() -> {
            try {
                postRest(table, new JSONArray().put(row));
                prefs.putLong(SecurePrefs.K_SUPABASE_LAST_SYNC_MS, System.currentTimeMillis());
                prefs.putString(SecurePrefs.K_SUPABASE_LAST_ERROR, "");
            } catch (Throwable t) {
                Log.w(TAG, "Offline/sync failed for " + table + ", queued: " + t.getMessage());
                prefs.putString(SecurePrefs.K_SUPABASE_LAST_ERROR, t.getMessage());
                enqueuePending(table, row);
            }
        }, "TalimSbSync").start();
    }

    private synchronized void enqueuePending(String table, JSONObject row) {
        try {
            JSONArray q = getPendingQueue();
            JSONObject env = new JSONObject();
            env.put("table", table);
            env.put("row", row);
            env.put("ts", System.currentTimeMillis());
            q.put(env);
            while (q.length() > MAX_PENDING_ITEMS) q.remove(0);
            prefs.putString(SecurePrefs.K_SUPABASE_PENDING_QUEUE, q.toString());
        } catch (Throwable ignored) {}
    }

    public synchronized JSONArray getPendingQueue() {
        try {
            String raw = prefs.getString(SecurePrefs.K_SUPABASE_PENDING_QUEUE, "[]");
            return new JSONArray(raw == null || raw.isEmpty() ? "[]" : raw);
        } catch (Throwable ignored) {
            return new JSONArray();
        }
    }

    public synchronized JSONObject flushPendingQueue() {
        JSONObject res = new JSONObject();
        JSONArray queue = getPendingQueue();
        int initial = queue.length();
        try {
            res.put("initialCount", initial);
            if (initial == 0) {
                res.put("ok", true);
                res.put("flushed", 0);
                res.put("remaining", 0);
                return res;
            }
            if (!isConfiguredWithSession()) {
                res.put("ok", false);
                res.put("flushed", 0);
                res.put("remaining", initial);
                res.put("error", "Sign in with Supabase to flush offline queue.");
                return res;
            }
            String uid = prefs.getString(SecurePrefs.K_SUPABASE_USER_ID, "");
            JSONArray remaining = new JSONArray();
            int flushed = 0;
            for (int i = 0; i < queue.length(); i++) {
                JSONObject item = queue.optJSONObject(i);
                if (item == null) continue;
                String table = item.optString("table", "");
                JSONObject row = item.optJSONObject("row");
                if (table.isEmpty() || row == null) continue;
                if (row.optString("user_id", "").isEmpty()) row.put("user_id", uid);
                try {
                    postRest(table, new JSONArray().put(row));
                    flushed++;
                } catch (Throwable t) {
                    remaining.put(item);
                }
            }
            prefs.putString(SecurePrefs.K_SUPABASE_PENDING_QUEUE, remaining.toString());
            if (flushed > 0) prefs.putLong(SecurePrefs.K_SUPABASE_LAST_SYNC_MS, System.currentTimeMillis());
            res.put("ok", remaining.length() == 0);
            res.put("flushed", flushed);
            res.put("remaining", remaining.length());
        } catch (Throwable t) {
            try {
                res.put("ok", false);
                res.put("error", t.getMessage());
            } catch (Exception ignored) {}
        }
        return res;
    }

    private void postRest(String table, JSONArray rows) throws Exception {
        String baseUrl = prefs.getSupabaseUrl().replaceAll("/+$", "");
        String anon = prefs.getSupabaseAnonKey();
        String token = prefs.getSecret(SecurePrefs.K_SUPABASE_ACCESS_TOKEN, "");

        URL url = new URL(baseUrl + "/rest/v1/" + table);
        HttpsURLConnection conn = (HttpsURLConnection) url.openConnection();
        try {
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(7000);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("apikey", anon);
            conn.setRequestProperty("Authorization", "Bearer " + token);
            conn.setRequestProperty("Prefer", "return=minimal");
            byte[] data = rows.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) { os.write(data); }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IllegalStateException("HTTP " + code + ": " + readSnippet(conn));
            }
        } finally {
            conn.disconnect();
        }
    }

    private static String readSnippet(HttpsURLConnection conn) {
        try {
            InputStream es = conn.getErrorStream();
            if (es == null) return "";
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(es, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null && sb.length() < 180) sb.append(line);
            }
            return sb.toString();
        } catch (Throwable ignored) { return ""; }
    }
}
