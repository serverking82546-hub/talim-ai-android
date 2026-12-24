package com.talim.ai;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import javax.net.ssl.HttpsURLConnection;

/**
 * Lightweight PostgREST client for native background services (floating orb & screen agent)
 * so actions log cleanly into Supabase when the user is signed in.
 */
public class SupabaseSyncClient {
    private static final String TAG = "TalimSupabase";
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

    public void logAgentStepAsync(String goal, int step, String action, String thought, String pkg, String status) {
        if (!isConfiguredWithSession()) return;
        new Thread(() -> {
            try {
                JSONObject row = new JSONObject();
                row.put("user_id", prefs.getString(SecurePrefs.K_SUPABASE_USER_ID, ""));
                row.put("goal", goal);
                row.put("step_number", step);
                row.put("action", action);
                row.put("thought", thought);
                row.put("target_package", pkg);
                row.put("status", status);
                postRest("talim_agent_logs", new JSONArray().put(row));
            } catch (Throwable t) {
                Log.w(TAG, "Agent log sync skipped: " + t.getMessage());
            }
        }, "TalimSbLog").start();
    }

    public void logHistoryAsync(String prompt, String source) {
        if (!isConfiguredWithSession()) return;
        new Thread(() -> {
            try {
                JSONObject row = new JSONObject();
                row.put("user_id", prefs.getString(SecurePrefs.K_SUPABASE_USER_ID, ""));
                row.put("prompt", prompt);
                row.put("source", source);
                postRest("talim_history", new JSONArray().put(row));
            } catch (Throwable t) {
                Log.w(TAG, "History sync skipped: " + t.getMessage());
            }
        }, "TalimSbHist").start();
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
            try (OutputStream os = conn.getOutputStream()) {
                os.write(data);
            }
            conn.getResponseCode();
        } finally {
            conn.disconnect();
        }
    }
}
