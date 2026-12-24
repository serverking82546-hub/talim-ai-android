package com.talim.ai;

import android.net.Uri;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;

import javax.net.ssl.HttpsURLConnection;

/**
 * Full Supabase Auth & PostgREST cloud client:
 * - Real one-time Google/Gmail Sign-In using official Supabase Auth OAuth 2.0 + PKCE
 *   with redirect URI com.talim.ai://auth/callback (zero external SDK dependency).
 * - Encrypted token persistence (Android Keystore AES-256-GCM) + auto session refresh.
 * - Full cloud backup & restore (profile, memories, history, chat messages, preferences)
 *   strictly keyed by authenticated user_id / email via Row Level Security.
 * - Graceful offline queue with automatic flush once network returns.
 */
public class SupabaseSyncClient {
    private static final String TAG = "TalimSupabase";
    public static final String OAUTH_REDIRECT_URI = "com.talim.ai://auth/callback";
    private static final int MAX_PENDING_ITEMS = 80;
    private final SecurePrefs prefs;

    public SupabaseSyncClient(SecurePrefs prefs) {
        this.prefs = prefs;
    }

    public boolean isConfigured() {
        return !prefs.getSupabaseUrl().isEmpty() && !prefs.getSupabaseAnonKey().isEmpty();
    }

    public boolean isConfiguredWithSession() {
        return isConfigured()
                && !prefs.getSecret(SecurePrefs.K_SUPABASE_ACCESS_TOKEN, "").isEmpty()
                && !prefs.getString(SecurePrefs.K_SUPABASE_USER_ID, "").isEmpty();
    }

    public JSONObject getSessionStatusJson() {
        JSONObject o = new JSONObject();
        try {
            String email = prefs.getString(SecurePrefs.K_SUPABASE_USER_EMAIL, "");
            String uid = prefs.getString(SecurePrefs.K_SUPABASE_USER_ID, "");
            String token = prefs.getSecret(SecurePrefs.K_SUPABASE_ACCESS_TOKEN, "");
            String refresh = prefs.getSecret(SecurePrefs.K_SUPABASE_REFRESH_TOKEN, "");
            long exp = prefs.getLong(SecurePrefs.K_SUPABASE_EXPIRES_AT_MS, 0L);
            o.put("configured", isConfigured());
            o.put("signedIn", !token.isEmpty() && !uid.isEmpty());
            o.put("hasRefreshToken", !refresh.isEmpty());
            o.put("userId", uid);
            o.put("email", email);
            o.put("displayName", prefs.getString(SecurePrefs.K_USER_NAME, "Taleem"));
            o.put("expiresAtMs", exp);
            o.put("pendingCount", getPendingQueue().length());
            o.put("lastSyncMs", prefs.getLong(SecurePrefs.K_SUPABASE_LAST_SYNC_MS, 0L));
            o.put("lastError", prefs.getString(SecurePrefs.K_SUPABASE_LAST_ERROR, ""));
        } catch (Exception ignored) {}
        return o;
    }

    // =========================================================================
    // GOOGLE / GMAIL OAUTH 2.0 + PKCE (SUPABASE AUTH)
    // =========================================================================

    public JSONObject buildGoogleOAuthUrl() {
        JSONObject out = new JSONObject();
        try {
            String baseUrl = prefs.getSupabaseUrl().replaceAll("/+$", "");
            String anon = prefs.getSupabaseAnonKey();
            JSONObject fmt = validateConfigFormat(baseUrl, anon);
            if (!fmt.optBoolean("valid", false)) {
                return out.put("ok", false).put("error", fmt.optString("detail", "Configure Supabase URL & Anon Key first."));
            }
            byte[] rand = new byte[48];
            new SecureRandom().nextBytes(rand);
            String verifier = Base64.encodeToString(rand, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            String challenge = Base64.encodeToString(digest, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);

            prefs.putSecret(SecurePrefs.K_SUPABASE_PKCE_VERIFIER, verifier);

            String authUrl = baseUrl + "/auth/v1/authorize"
                    + "?provider=google"
                    + "&redirect_to=" + URLEncoder.encode(OAUTH_REDIRECT_URI, "UTF-8")
                    + "&code_challenge=" + URLEncoder.encode(challenge, "UTF-8")
                    + "&code_challenge_method=S256"
                    + "&access_type=offline"
                    + "&prompt=select_account";

            return out.put("ok", true).put("authUrl", authUrl).put("redirectUri", OAUTH_REDIRECT_URI);
        } catch (Throwable t) {
            try { return out.put("ok", false).put("error", "OAuth init error: " + t.getMessage()); }
            catch (Exception ignored) { return out; }
        }
    }

    /**
     * Handles deep link com.talim.ai://auth/callback?code=... (PKCE) or #access_token=...
     */
    public JSONObject handleOAuthCallback(Uri uri) {
        JSONObject out = new JSONObject();
        try {
            if (uri == null) return out.put("ok", false).put("error", "Empty OAuth callback.");

            String err = uri.getQueryParameter("error_description");
            if (err == null || err.isEmpty()) err = uri.getQueryParameter("error");
            if (err != null && !err.isEmpty()) {
                return out.put("ok", false).put("error", "Google Sign-In error: " + err);
            }

            // 1. PKCE authorization code exchange (recommended)
            String code = uri.getQueryParameter("code");
            if (code != null && !code.isEmpty()) {
                String verifier = prefs.getSecret(SecurePrefs.K_SUPABASE_PKCE_VERIFIER, "");
                if (verifier.isEmpty()) {
                    return out.put("ok", false).put("error", "Missing PKCE verifier — please start Google Sign-In again.");
                }
                JSONObject body = new JSONObject()
                        .put("auth_code", code)
                        .put("code_verifier", verifier);
                JSONObject resp = postAuth("/auth/v1/token?grant_type=pkce", body);
                prefs.putSecret(SecurePrefs.K_SUPABASE_PKCE_VERIFIER, "");
                if (!resp.optBoolean("ok", false)) return resp;
                JSONObject session = resp.optJSONObject("data");
                saveSessionFromTokenResponse(session);
                return out.put("ok", true).put("session", getSessionStatusJson());
            }

            // 2. Implicit hash fragment fallback (#access_token=...&refresh_token=...)
            String frag = uri.getFragment();
            if (frag != null && frag.contains("access_token=")) {
                Uri fake = Uri.parse("https://local/?" + frag);
                String access = fake.getQueryParameter("access_token");
                String refresh = fake.getQueryParameter("refresh_token");
                String expIn = fake.getQueryParameter("expires_in");
                if (access != null && !access.isEmpty()) {
                    long expMs = System.currentTimeMillis() + (expIn != null ? Long.parseLong(expIn) * 1000L : 3600_000L);
                    prefs.putSecret(SecurePrefs.K_SUPABASE_ACCESS_TOKEN, access);
                    if (refresh != null && !refresh.isEmpty()) prefs.putSecret(SecurePrefs.K_SUPABASE_REFRESH_TOKEN, refresh);
                    prefs.putLong(SecurePrefs.K_SUPABASE_EXPIRES_AT_MS, expMs);
                    JSONObject user = fetchUserProfileFromAuth(access);
                    if (user != null) saveUserMetadata(user);
                    return out.put("ok", true).put("session", getSessionStatusJson());
                }
            }

            return out.put("ok", false).put("error", "No auth code or token received in callback URL.");
        } catch (Throwable t) {
            try { return out.put("ok", false).put("error", "OAuth callback failed: " + t.getMessage()); }
            catch (Exception ignored) { return out; }
        }
    }

    /**
     * Automatically refreshes Supabase access_token when expired or within 2 minutes of expiry.
     */
    public synchronized JSONObject refreshSessionIfNeeded(boolean force) {
        JSONObject out = new JSONObject();
        try {
            if (!isConfigured()) return out.put("ok", false).put("status", "Missing").put("error", "Supabase not configured.");
            String refresh = prefs.getSecret(SecurePrefs.K_SUPABASE_REFRESH_TOKEN, "");
            String access = prefs.getSecret(SecurePrefs.K_SUPABASE_ACCESS_TOKEN, "");
            long expMs = prefs.getLong(SecurePrefs.K_SUPABASE_EXPIRES_AT_MS, 0L);

            if (!force && !access.isEmpty() && expMs > System.currentTimeMillis() + 120_000L) {
                return out.put("ok", true).put("refreshed", false).put("session", getSessionStatusJson());
            }
            if (refresh.isEmpty()) {
                return out.put("ok", !access.isEmpty()).put("refreshed", false).put("session", getSessionStatusJson());
            }
            JSONObject resp = postAuth("/auth/v1/token?grant_type=refresh_token", new JSONObject().put("refresh_token", refresh));
            if (!resp.optBoolean("ok", false)) {
                prefs.putString(SecurePrefs.K_SUPABASE_LAST_ERROR, resp.optString("error", "Refresh failed"));
                return resp;
            }
            saveSessionFromTokenResponse(resp.optJSONObject("data"));
            return out.put("ok", true).put("refreshed", true).put("session", getSessionStatusJson());
        } catch (Throwable t) {
            try { return out.put("ok", false).put("error", t.getMessage()); }
            catch (Exception ignored) { return out; }
        }
    }

    private void saveSessionFromTokenResponse(JSONObject data) {
        if (data == null) return;
        String access = data.optString("access_token", "");
        String refresh = data.optString("refresh_token", "");
        long expiresIn = data.optLong("expires_in", 3600L);
        if (!access.isEmpty()) prefs.putSecret(SecurePrefs.K_SUPABASE_ACCESS_TOKEN, access);
        if (!refresh.isEmpty()) prefs.putSecret(SecurePrefs.K_SUPABASE_REFRESH_TOKEN, refresh);
        prefs.putLong(SecurePrefs.K_SUPABASE_EXPIRES_AT_MS, System.currentTimeMillis() + expiresIn * 1000L);
        JSONObject user = data.optJSONObject("user");
        if (user != null) saveUserMetadata(user);
        prefs.putLong(SecurePrefs.K_SUPABASE_LAST_SYNC_MS, System.currentTimeMillis());
        prefs.putString(SecurePrefs.K_SUPABASE_LAST_ERROR, "");
    }

    private void saveUserMetadata(JSONObject user) {
        String uid = user.optString("id", "");
        String email = user.optString("email", "");
        if (!uid.isEmpty()) prefs.putString(SecurePrefs.K_SUPABASE_USER_ID, uid);
        if (!email.isEmpty()) prefs.putString(SecurePrefs.K_SUPABASE_USER_EMAIL, email);
        JSONObject meta = user.optJSONObject("user_metadata");
        if (meta != null) {
            String fullName = meta.optString("full_name", meta.optString("name", ""));
            if (!fullName.isEmpty()) prefs.putString(SecurePrefs.K_USER_NAME, fullName);
        }
    }

    public void saveSessionFromWeb(String accessToken, String refreshToken, long expiresAtMs, String userId, String email) {
        if (accessToken == null || accessToken.isEmpty()) {
            prefs.clearSupabaseSession();
            return;
        }
        prefs.putSecret(SecurePrefs.K_SUPABASE_ACCESS_TOKEN, accessToken);
        if (refreshToken != null && !refreshToken.isEmpty()) prefs.putSecret(SecurePrefs.K_SUPABASE_REFRESH_TOKEN, refreshToken);
        if (expiresAtMs > 0) prefs.putLong(SecurePrefs.K_SUPABASE_EXPIRES_AT_MS, expiresAtMs);
        if (userId != null) prefs.putString(SecurePrefs.K_SUPABASE_USER_ID, userId);
        if (email != null) prefs.putString(SecurePrefs.K_SUPABASE_USER_EMAIL, email);
    }

    public JSONObject signOut() {
        try {
            String token = prefs.getSecret(SecurePrefs.K_SUPABASE_ACCESS_TOKEN, "");
            if (isConfigured() && !token.isEmpty()) {
                postAuth("/auth/v1/logout", new JSONObject());
            }
        } catch (Throwable ignored) {}
        prefs.clearSupabaseSession();
        return getSessionStatusJson();
    }

    // =========================================================================
    // FULL CLOUD BACKUP & RESTORE (KEYED STRICTLY BY user_id / RLS)
    // =========================================================================

    public JSONObject restoreAllFromCloud() {
        JSONObject out = new JSONObject();
        try {
            JSONObject ref = refreshSessionIfNeeded(false);
            if (!isConfiguredWithSession()) {
                return out.put("ok", false).put("error", ref.optString("error", "Sign in with Google/Gmail to restore cloud history."));
            }
            String uid = URLEncoder.encode(prefs.getString(SecurePrefs.K_SUPABASE_USER_ID, ""), "UTF-8");
            JSONArray profiles = getRest("talim_profiles?id=eq." + uid + "&limit=1");
            JSONArray memories = getRest("talim_memories?user_id=eq." + uid + "&order=created_at.desc&limit=80");
            JSONArray history = getRest("talim_history?user_id=eq." + uid + "&order=created_at.desc&limit=30");
            JSONArray messages = getRest("talim_messages?user_id=eq." + uid + "&order=created_at.asc&limit=100");

            JSONObject profile = profiles.length() > 0 ? profiles.getJSONObject(0) : null;
            if (profile != null) {
                String dn = profile.optString("display_name", "");
                if (!dn.isEmpty()) prefs.putString(SecurePrefs.K_USER_NAME, dn);
                String pm = profile.optString("preferred_model", "");
                if (!pm.isEmpty()) prefs.putString(SecurePrefs.K_GEMINI_MODEL, pm);
                String vg = profile.optString("voice_gender", "");
                if (!vg.isEmpty()) prefs.putString(SecurePrefs.K_VOICE_GENDER, vg);
                String wm = profile.optString("web_grounding_mode", "");
                if (!wm.isEmpty()) prefs.putString(SecurePrefs.K_WEB_GROUNDING_MODE, wm);
                out.put("profile", profile);
            }

            prefs.putLong(SecurePrefs.K_SUPABASE_LAST_SYNC_MS, System.currentTimeMillis());
            prefs.putString(SecurePrefs.K_SUPABASE_LAST_ERROR, "");
            return out.put("ok", true)
                    .put("session", getSessionStatusJson())
                    .put("memories", memories)
                    .put("history", history)
                    .put("messages", messages);
        } catch (Throwable t) {
            prefs.putString(SecurePrefs.K_SUPABASE_LAST_ERROR, t.getMessage());
            try { return out.put("ok", false).put("error", "Cloud restore failed (offline?): " + t.getMessage()); }
            catch (Exception ignored) { return out; }
        }
    }

    public void saveProfileCloudAsync(JSONObject profileRow) {
        try {
            if (profileRow == null) return;
            String uid = prefs.getString(SecurePrefs.K_SUPABASE_USER_ID, "");
            String email = prefs.getString(SecurePrefs.K_SUPABASE_USER_EMAIL, "");
            if (!uid.isEmpty()) profileRow.put("id", uid);
            if (!email.isEmpty()) profileRow.put("email", email);
            upsertOrQueueAsync("talim_profiles", profileRow);
        } catch (Throwable ignored) {}
    }

    public void saveMessageCloudAsync(String role, String content, String modelUsed, int latencyMs) {
        try {
            JSONObject row = new JSONObject();
            row.put("user_id", prefs.getString(SecurePrefs.K_SUPABASE_USER_ID, ""));
            row.put("role", "user".equals(role) ? "user" : "ai");
            row.put("content", content == null ? "" : content);
            if (modelUsed != null && !modelUsed.isEmpty()) row.put("model_used", modelUsed);
            if (latencyMs > 0) row.put("latency_ms", latencyMs);
            syncOrQueueAsync("talim_messages", row);
        } catch (Throwable ignored) {}
    }

    public void saveMemoryCloudAsync(String content) {
        try {
            JSONObject row = new JSONObject();
            row.put("user_id", prefs.getString(SecurePrefs.K_SUPABASE_USER_ID, ""));
            row.put("content", content == null ? "" : content);
            syncOrQueueAsync("talim_memories", row);
        } catch (Throwable ignored) {}
    }

    // =========================================================================
    // VALIDATION, REACHABILITY PROBE & OFFLINE QUEUE
    // =========================================================================

    public static JSONObject validateConfigFormat(String rawUrl, String rawKey) {
        JSONObject out = new JSONObject();
        try {
            String url = rawUrl == null ? "" : rawUrl.trim();
            String key = rawKey == null ? "" : rawKey.trim();
            if (url.isEmpty() || key.isEmpty()) {
                return out.put("status", "Missing").put("valid", false)
                        .put("detail", url.isEmpty() && key.isEmpty()
                                ? "Supabase URL & Anon Key are missing."
                                : (url.isEmpty() ? "Supabase Project URL is missing." : "Supabase Anon/Publishable Key is missing."));
            }
            String uLow = url.toLowerCase(Locale.ROOT);
            String kLow = key.toLowerCase(Locale.ROOT);
            if (!uLow.startsWith("https://") || !uLow.contains(".")) {
                return out.put("status", "Invalid URL").put("valid", false)
                        .put("detail", "Supabase URL must start with https:// (e.g. https://xxxx.supabase.co)");
            }
            if (uLow.contains("your-") || uLow.contains("example.com") || uLow.contains("xxxx.supabase")
                    || kLow.contains("your-") || kLow.contains("placeholder") || key.length() < 18) {
                return out.put("status", "Format Warning").put("valid", false)
                        .put("detail", "Supabase URL or Anon Key looks like a placeholder or is too short.");
            }
            return out.put("status", "Format OK").put("valid", true).put("detail", "HTTPS URL & key format valid.");
        } catch (Exception ignored) { return out; }
    }

    public JSONObject testConnection(boolean includeAuthProbe) {
        String urlStr = prefs.getSupabaseUrl().replaceAll("/+$", "");
        String anon = prefs.getSupabaseAnonKey();
        JSONObject out = validateConfigFormat(urlStr, anon);
        if (!out.optBoolean("valid", false)) {
            prefs.putString(SecurePrefs.K_SUPABASE_LAST_ERROR, out.optString("detail"));
            return out;
        }
        if (!includeAuthProbe) return out;

        refreshSessionIfNeeded(false);
        HttpsURLConnection conn = null;
        try {
            URL url = new URL(urlStr + "/rest/v1/");
            conn = (HttpsURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(4500);
            conn.setReadTimeout(6000);
            conn.setRequestProperty("apikey", anon);
            String bearer = prefs.getSecret(SecurePrefs.K_SUPABASE_ACCESS_TOKEN, "");
            conn.setRequestProperty("Authorization", "Bearer " + (bearer.isEmpty() ? anon : bearer));
            int code = conn.getResponseCode();
            out.put("httpCode", code);
            if (code >= 200 && code < 300) {
                out.put("status", "Connected").put("valid", true)
                        .put("detail", "Supabase REST reachable & key accepted (HTTP " + code + ")")
                        .put("hasSession", isConfiguredWithSession())
                        .put("email", prefs.getString(SecurePrefs.K_SUPABASE_USER_EMAIL, ""))
                        .put("pendingCount", getPendingQueue().length());
                prefs.putString(SecurePrefs.K_SUPABASE_LAST_ERROR, "");
                prefs.putLong(SecurePrefs.K_SUPABASE_LAST_SYNC_MS, System.currentTimeMillis());
            } else if (code == 401 || code == 403) {
                out.put("status", "Auth Failed").put("valid", false)
                        .put("detail", "Supabase rejected credentials (HTTP " + code + "). Check key or re-sign in with Google.");
                prefs.putString(SecurePrefs.K_SUPABASE_LAST_ERROR, out.optString("detail"));
            } else {
                out.put("status", "Unreachable").put("valid", false)
                        .put("detail", "Unexpected Supabase response (HTTP " + code + "): " + readSnippet(conn));
                prefs.putString(SecurePrefs.K_SUPABASE_LAST_ERROR, out.optString("detail"));
            }
        } catch (Throwable t) {
            try {
                out.put("status", "Unreachable").put("valid", false)
                        .put("detail", "Offline or unreachable: " + t.getMessage())
                        .put("pendingCount", getPendingQueue().length());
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
        postOrUpsertAsync(table, row, false);
    }

    private void upsertOrQueueAsync(String table, JSONObject row) {
        postOrUpsertAsync(table, row, true);
    }

    private void postOrUpsertAsync(String table, JSONObject row, boolean upsert) {
        if (!isConfiguredWithSession()) {
            enqueuePending(table, row, upsert);
            return;
        }
        new Thread(() -> {
            try {
                refreshSessionIfNeeded(false);
                postRest(table, new JSONArray().put(row), upsert);
                prefs.putLong(SecurePrefs.K_SUPABASE_LAST_SYNC_MS, System.currentTimeMillis());
                prefs.putString(SecurePrefs.K_SUPABASE_LAST_ERROR, "");
            } catch (Throwable t) {
                Log.w(TAG, "Offline/sync failed for " + table + ", queued: " + t.getMessage());
                prefs.putString(SecurePrefs.K_SUPABASE_LAST_ERROR, t.getMessage());
                enqueuePending(table, row, upsert);
            }
        }, "TalimSbSync").start();
    }

    private synchronized void enqueuePending(String table, JSONObject row, boolean upsert) {
        try {
            JSONArray q = getPendingQueue();
            JSONObject env = new JSONObject().put("table", table).put("row", row).put("upsert", upsert).put("ts", System.currentTimeMillis());
            q.put(env);
            while (q.length() > MAX_PENDING_ITEMS) q.remove(0);
            prefs.putString(SecurePrefs.K_SUPABASE_PENDING_QUEUE, q.toString());
        } catch (Throwable ignored) {}
    }

    public synchronized JSONArray getPendingQueue() {
        try {
            String raw = prefs.getString(SecurePrefs.K_SUPABASE_PENDING_QUEUE, "[]");
            return new JSONArray(raw == null || raw.isEmpty() ? "[]" : raw);
        } catch (Throwable ignored) { return new JSONArray(); }
    }

    public synchronized JSONObject flushPendingQueue() {
        JSONObject res = new JSONObject();
        JSONArray queue = getPendingQueue();
        int initial = queue.length();
        try {
            res.put("initialCount", initial);
            if (initial == 0) return res.put("ok", true).put("flushed", 0).put("remaining", 0);
            refreshSessionIfNeeded(false);
            if (!isConfiguredWithSession()) {
                return res.put("ok", false).put("flushed", 0).put("remaining", initial)
                        .put("error", "Sign in with Google/Gmail to flush offline queue.");
            }
            String uid = prefs.getString(SecurePrefs.K_SUPABASE_USER_ID, "");
            JSONArray remaining = new JSONArray();
            int flushed = 0;
            for (int i = 0; i < queue.length(); i++) {
                JSONObject item = queue.optJSONObject(i);
                if (item == null) continue;
                String table = item.optString("table", "");
                JSONObject row = item.optJSONObject("row");
                boolean upsert = item.optBoolean("upsert", false);
                if (table.isEmpty() || row == null) continue;
                if (upsert) { if (row.optString("id", "").isEmpty()) row.put("id", uid); }
                else { if (row.optString("user_id", "").isEmpty()) row.put("user_id", uid); }
                try {
                    postRest(table, new JSONArray().put(row), upsert);
                    flushed++;
                } catch (Throwable t) {
                    remaining.put(item);
                }
            }
            prefs.putString(SecurePrefs.K_SUPABASE_PENDING_QUEUE, remaining.toString());
            if (flushed > 0) prefs.putLong(SecurePrefs.K_SUPABASE_LAST_SYNC_MS, System.currentTimeMillis());
            return res.put("ok", remaining.length() == 0).put("flushed", flushed).put("remaining", remaining.length());
        } catch (Throwable t) {
            try { return res.put("ok", false).put("error", t.getMessage()); }
            catch (Exception ignored) { return res; }
        }
    }

    private JSONObject postAuth(String path, JSONObject body) throws Exception {
        JSONObject out = new JSONObject();
        String baseUrl = prefs.getSupabaseUrl().replaceAll("/+$", "");
        String anon = prefs.getSupabaseAnonKey();
        URL url = new URL(baseUrl + path);
        HttpsURLConnection conn = (HttpsURLConnection) url.openConnection();
        try {
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(10000);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("apikey", anon);
            String tok = prefs.getSecret(SecurePrefs.K_SUPABASE_ACCESS_TOKEN, "");
            if (!tok.isEmpty() && path.contains("logout")) conn.setRequestProperty("Authorization", "Bearer " + tok);
            byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) { os.write(data); }
            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                String txt = readAll(conn.getInputStream());
                return out.put("ok", true).put("data", txt.trim().isEmpty() ? new JSONObject() : new JSONObject(txt));
            }
            return out.put("ok", false).put("httpCode", code).put("error", "Auth HTTP " + code + ": " + readSnippet(conn));
        } finally {
            conn.disconnect();
        }
    }

    private JSONObject fetchUserProfileFromAuth(String accessToken) {
        HttpsURLConnection conn = null;
        try {
            String baseUrl = prefs.getSupabaseUrl().replaceAll("/+$", "");
            conn = (HttpsURLConnection) new URL(baseUrl + "/auth/v1/user").openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(7000);
            conn.setRequestProperty("apikey", prefs.getSupabaseAnonKey());
            conn.setRequestProperty("Authorization", "Bearer " + accessToken);
            if (conn.getResponseCode() >= 200 && conn.getResponseCode() < 300) {
                return new JSONObject(readAll(conn.getInputStream()));
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    private JSONArray getRest(String pathAndQuery) throws Exception {
        String baseUrl = prefs.getSupabaseUrl().replaceAll("/+$", "");
        URL url = new URL(baseUrl + "/rest/v1/" + pathAndQuery);
        HttpsURLConnection conn = (HttpsURLConnection) url.openConnection();
        try {
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(9000);
            conn.setRequestProperty("apikey", prefs.getSupabaseAnonKey());
            conn.setRequestProperty("Authorization", "Bearer " + prefs.getSecret(SecurePrefs.K_SUPABASE_ACCESS_TOKEN, ""));
            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                String txt = readAll(conn.getInputStream());
                return txt.trim().isEmpty() ? new JSONArray() : new JSONArray(txt);
            }
            throw new IllegalStateException("HTTP " + code + ": " + readSnippet(conn));
        } finally {
            conn.disconnect();
        }
    }

    private void postRest(String table, JSONArray rows, boolean upsert) throws Exception {
        String baseUrl = prefs.getSupabaseUrl().replaceAll("/+$", "");
        URL url = new URL(baseUrl + "/rest/v1/" + table);
        HttpsURLConnection conn = (HttpsURLConnection) url.openConnection();
        try {
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(8000);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("apikey", prefs.getSupabaseAnonKey());
            conn.setRequestProperty("Authorization", "Bearer " + prefs.getSecret(SecurePrefs.K_SUPABASE_ACCESS_TOKEN, ""));
            conn.setRequestProperty("Prefer", upsert ? "resolution=merge-duplicates,return=minimal" : "return=minimal");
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

    private static String readAll(InputStream is) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
        }
        return sb.toString();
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
