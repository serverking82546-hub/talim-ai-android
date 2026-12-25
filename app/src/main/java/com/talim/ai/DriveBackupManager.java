package com.talim.ai;

import android.content.Context;
import android.net.Uri;
import android.util.Base64;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import javax.net.ssl.HttpsURLConnection;

/**
 * Local-First + Google Drive (appDataFolder) Backup & Restore Manager (zero external dependencies):
 * - Uses official Google OAuth 2.0 + PKCE (S256) with narrow scope:
 *     openid email profile https://www.googleapis.com/auth/drive.appdata
 *   so the app can ONLY access its own hidden appDataFolder, never personal Drive files.
 * - Stores local backup JSON in app-private filesDir/backup/local_state_backup.json first
 *   (fast, offline-capable).
 * - Syncs gzip-compressed assistant_backup.json.gz to Drive appDataFolder via REST v3.
 * - Never includes the user's Gemini API key or OAuth tokens in backup payloads!
 * - Reports honest live status: Drive Connected | Local Only | Offline | Sync Error.
 */
public class DriveBackupManager {
    private static final String TAG = "TalimDriveBackup";
    public static final String OAUTH_REDIRECT_URI = "com.talim.ai:/oauth2redirect";
    public static final String DRIVE_SCOPE = "openid email profile https://www.googleapis.com/auth/drive.appdata";
    private static final String BACKUP_FILE_NAME = "assistant_backup.json.gz";
    private static final String LEGACY_BACKUP_NAME = "assistant_backup.json";

    private final Context context;
    private final SecurePrefs prefs;
    private final File localBackupFile;

    public DriveBackupManager(Context context, SecurePrefs prefs) {
        this.context = context.getApplicationContext();
        this.prefs = prefs;
        File dir = new File(this.context.getFilesDir(), "backup");
        if (!dir.exists()) dir.mkdirs();
        this.localBackupFile = new File(dir, "local_state_backup.json");
    }

    public boolean isSignedIn() {
        return !prefs.getSecret(SecurePrefs.K_GOOGLE_ACCESS_TOKEN, "").isEmpty()
                || !prefs.getSecret(SecurePrefs.K_GOOGLE_REFRESH_TOKEN, "").isEmpty();
    }

    public boolean hasOAuthClientId() {
        return !prefs.getGoogleOAuthClientId().isEmpty();
    }

    public JSONObject getStatusJson() {
        JSONObject o = new JSONObject();
        try {
            boolean signedIn = isSignedIn();
            String savedStatus = prefs.getString(SecurePrefs.K_DRIVE_LAST_STATUS, signedIn ? "Drive Connected" : "Local Only");
            if (!signedIn) savedStatus = "Local Only";
            o.put("status", savedStatus);
            o.put("signedIn", signedIn);
            String overrideId = prefs.getSecret(SecurePrefs.K_GOOGLE_CLIENT_ID, "").trim();
            String effectiveId = prefs.getGoogleOAuthClientId();
            String clientIdSource = !overrideId.isEmpty() ? "override" : (!effectiveId.isEmpty() ? "build_default" : "none");
            o.put("hasClientId", !effectiveId.isEmpty());
            o.put("clientIdMasked", maskClientId(effectiveId));
            o.put("clientIdSource", clientIdSource);
            o.put("email", prefs.getString(SecurePrefs.K_GOOGLE_USER_EMAIL, ""));
            o.put("displayName", prefs.getString(SecurePrefs.K_GOOGLE_USER_NAME, ""));
            o.put("scope", DRIVE_SCOPE);
            o.put("redirectUri", OAUTH_REDIRECT_URI);
            o.put("backupFileName", BACKUP_FILE_NAME);
            o.put("lastBackupMs", prefs.getLong(SecurePrefs.K_DRIVE_LAST_BACKUP_MS, 0L));
            o.put("lastBackupBytes", prefs.getLong(SecurePrefs.K_DRIVE_LAST_BACKUP_BYTES, 0L));
            o.put("dirty", prefs.getBoolean(SecurePrefs.K_DRIVE_DIRTY, false));
            o.put("lastError", prefs.getString(SecurePrefs.K_DRIVE_LAST_ERROR, ""));
            o.put("hasLocalSnapshot", localBackupFile.exists() && localBackupFile.length() > 0);
        } catch (Exception ignored) {}
        return o;
    }

    private static String maskClientId(String cid) {
        if (cid == null || cid.isEmpty()) return "";
        if (cid.length() <= 14) return "***";
        return cid.substring(0, 8) + "…" + cid.substring(cid.length() - 10);
    }

    // =========================================================================
    // LOCAL-FIRST SNAPSHOT (ALWAYS SAVED OFFLINE FIRST)
    // =========================================================================

    public boolean saveLocalSnapshot(String jsonPayload) {
        if (jsonPayload == null || jsonPayload.trim().isEmpty()) return false;
        try {
            try (FileOutputStream fos = new FileOutputStream(localBackupFile)) {
                fos.write(jsonPayload.getBytes(StandardCharsets.UTF_8));
            }
            prefs.putBoolean(SecurePrefs.K_DRIVE_DIRTY, true);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Local backup write failed: " + t.getMessage());
            return false;
        }
    }

    public String readLocalSnapshot() {
        if (!localBackupFile.exists() || localBackupFile.length() == 0) return "";
        try (FileInputStream fis = new FileInputStream(localBackupFile)) {
            return readAll(fis);
        } catch (Throwable ignored) { return ""; }
    }

    public synchronized void appendOrbLog(String text, String source) {
        if (text == null || text.trim().isEmpty()) return;
        File logFile = new File(localBackupFile.getParentFile(), "orb_pending_logs.json");
        try {
            org.json.JSONArray arr = new org.json.JSONArray();
            if (logFile.exists() && logFile.length() > 0) {
                try (FileInputStream fis = new FileInputStream(logFile)) {
                    arr = new org.json.JSONArray(readAll(fis));
                } catch (Throwable ignored) { arr = new org.json.JSONArray(); }
            }
            arr.put(new JSONObject()
                    .put("text", text.trim())
                    .put("source", source == null ? "orb" : source)
                    .put("ts", System.currentTimeMillis()));
            if (arr.length() > 100) {
                org.json.JSONArray trimmed = new org.json.JSONArray();
                for (int i = arr.length() - 100; i < arr.length(); i++) trimmed.put(arr.get(i));
                arr = trimmed;
            }
            try (FileOutputStream fos = new FileOutputStream(logFile)) {
                fos.write(arr.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable t) {
            Log.w(TAG, "Orb log append failed: " + t.getMessage());
        }
    }

    public synchronized String drainOrbLogsJson() {
        File logFile = new File(localBackupFile.getParentFile(), "orb_pending_logs.json");
        if (!logFile.exists() || logFile.length() == 0) return "[]";
        try (FileInputStream fis = new FileInputStream(logFile)) {
            String data = readAll(fis);
            logFile.delete();
            return data.trim().startsWith("[") ? data : "[]";
        } catch (Throwable ignored) {
            return "[]";
        }
    }

    public synchronized boolean clearLocalSnapshot() {
        boolean ok = true;
        try {
            if (localBackupFile.exists()) ok = localBackupFile.delete();
            File logFile = new File(localBackupFile.getParentFile(), "orb_pending_logs.json");
            if (logFile.exists()) logFile.delete();
            prefs.putBoolean(SecurePrefs.K_DRIVE_DIRTY, false);
        } catch (Throwable ignored) { ok = false; }
        return ok;
    }

    // =========================================================================
    // GOOGLE OAUTH 2.0 + PKCE (NARROW drive.appdata SCOPE)
    // =========================================================================

    public JSONObject buildGoogleAuthUrl() {
        JSONObject out = new JSONObject();
        try {
            String clientId = prefs.getGoogleOAuthClientId();
            if (clientId.isEmpty()) {
                return out.put("ok", false).put("needsClientId", true)
                        .put("error", "Google OAuth Client ID not configured yet. Add your Android OAuth Client ID in Backup Settings or use local Export/Import JSON.");
            }
            byte[] rand = new byte[48];
            new SecureRandom().nextBytes(rand);
            String verifier = Base64.encodeToString(rand, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            String challenge = Base64.encodeToString(digest, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            prefs.putSecret(SecurePrefs.K_GOOGLE_PKCE_VERIFIER, verifier);

            String url = "https://accounts.google.com/o/oauth2/v2/auth"
                    + "?client_id=" + URLEncoder.encode(clientId, "UTF-8")
                    + "&redirect_uri=" + URLEncoder.encode(OAUTH_REDIRECT_URI, "UTF-8")
                    + "&response_type=code"
                    + "&scope=" + URLEncoder.encode(DRIVE_SCOPE, "UTF-8")
                    + "&code_challenge=" + URLEncoder.encode(challenge, "UTF-8")
                    + "&code_challenge_method=S256"
                    + "&access_type=offline"
                    + "&prompt=select_account";
            return out.put("ok", true).put("authUrl", url).put("redirectUri", OAUTH_REDIRECT_URI);
        } catch (Throwable t) {
            try { return out.put("ok", false).put("error", "OAuth build error: " + t.getMessage()); }
            catch (Exception ignored) { return out; }
        }
    }

    public JSONObject handleOAuthCallback(Uri uri) {
        JSONObject out = new JSONObject();
        try {
            if (uri == null) return out.put("ok", false).put("error", "Empty OAuth callback.");
            String err = uri.getQueryParameter("error");
            if (err != null && !err.isEmpty()) {
                return out.put("ok", false).put("error", "Google Sign-In cancelled/denied: " + err);
            }
            String code = uri.getQueryParameter("code");
            if (code == null || code.isEmpty()) {
                return out.put("ok", false).put("error", "No authorization code returned from Google.");
            }
            String verifier = prefs.getSecret(SecurePrefs.K_GOOGLE_PKCE_VERIFIER, "");
            String clientId = prefs.getGoogleOAuthClientId();
            if (verifier.isEmpty() || clientId.isEmpty()) {
                return out.put("ok", false).put("error", "Missing PKCE verifier or Client ID — retry Sign-In.");
            }

            String form = "grant_type=authorization_code"
                    + "&client_id=" + URLEncoder.encode(clientId, "UTF-8")
                    + "&redirect_uri=" + URLEncoder.encode(OAUTH_REDIRECT_URI, "UTF-8")
                    + "&code=" + URLEncoder.encode(code, "UTF-8")
                    + "&code_verifier=" + URLEncoder.encode(verifier, "UTF-8");
            JSONObject resp = postForm("https://oauth2.googleapis.com/token", form);
            prefs.putSecret(SecurePrefs.K_GOOGLE_PKCE_VERIFIER, "");
            if (!resp.optBoolean("ok", false)) return resp;

            saveTokenResponse(resp.optJSONObject("data"));
            fetchUserInfo();
            prefs.putString(SecurePrefs.K_DRIVE_LAST_STATUS, "Drive Connected");
            prefs.putString(SecurePrefs.K_DRIVE_LAST_ERROR, "");
            return out.put("ok", true).put("drive", getStatusJson());
        } catch (Throwable t) {
            try { return out.put("ok", false).put("error", "Google token exchange failed: " + t.getMessage()); }
            catch (Exception ignored) { return out; }
        }
    }

    public synchronized JSONObject refreshAccessTokenIfNeeded() {
        JSONObject out = new JSONObject();
        try {
            if (!isSignedIn()) return out.put("ok", false).put("status", "Local Only").put("error", "Not signed in with Google.");
            String access = prefs.getSecret(SecurePrefs.K_GOOGLE_ACCESS_TOKEN, "");
            long exp = prefs.getLong(SecurePrefs.K_GOOGLE_EXPIRES_AT_MS, 0L);
            if (!access.isEmpty() && exp > System.currentTimeMillis() + 120_000L) {
                return out.put("ok", true).put("accessToken", access);
            }
            String refresh = prefs.getSecret(SecurePrefs.K_GOOGLE_REFRESH_TOKEN, "");
            String clientId = prefs.getGoogleOAuthClientId();
            if (refresh.isEmpty() || clientId.isEmpty()) {
                return out.put("ok", !access.isEmpty()).put("accessToken", access)
                        .put("error", refresh.isEmpty() ? "Session expired — please sign in again." : "");
            }
            String form = "grant_type=refresh_token"
                    + "&client_id=" + URLEncoder.encode(clientId, "UTF-8")
                    + "&refresh_token=" + URLEncoder.encode(refresh, "UTF-8");
            JSONObject resp = postForm("https://oauth2.googleapis.com/token", form);
            if (!resp.optBoolean("ok", false)) {
                boolean offline = resp.optBoolean("offline", false);
                prefs.putString(SecurePrefs.K_DRIVE_LAST_STATUS, offline ? "Offline" : "Sync Error");
                prefs.putString(SecurePrefs.K_DRIVE_LAST_ERROR, resp.optString("error", "Token refresh failed"));
                return resp;
            }
            saveTokenResponse(resp.optJSONObject("data"));
            return out.put("ok", true).put("accessToken", prefs.getSecret(SecurePrefs.K_GOOGLE_ACCESS_TOKEN, ""));
        } catch (Throwable t) {
            try { return out.put("ok", false).put("error", t.getMessage()); }
            catch (Exception ignored) { return out; }
        }
    }

    private void saveTokenResponse(JSONObject data) {
        if (data == null) return;
        String at = data.optString("access_token", "");
        String rt = data.optString("refresh_token", "");
        long expSec = data.optLong("expires_in", 3600L);
        if (!at.isEmpty()) prefs.putSecret(SecurePrefs.K_GOOGLE_ACCESS_TOKEN, at);
        if (!rt.isEmpty()) prefs.putSecret(SecurePrefs.K_GOOGLE_REFRESH_TOKEN, rt);
        prefs.putLong(SecurePrefs.K_GOOGLE_EXPIRES_AT_MS, System.currentTimeMillis() + expSec * 1000L);
    }

    private void fetchUserInfo() {
        HttpsURLConnection conn = null;
        try {
            String tok = prefs.getSecret(SecurePrefs.K_GOOGLE_ACCESS_TOKEN, "");
            if (tok.isEmpty()) return;
            conn = (HttpsURLConnection) new URL("https://openidconnect.googleapis.com/v1/userinfo").openConnection();
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(6000);
            conn.setRequestProperty("Authorization", "Bearer " + tok);
            if (conn.getResponseCode() >= 200 && conn.getResponseCode() < 300) {
                JSONObject u = new JSONObject(readAll(conn.getInputStream()));
                if (!u.optString("sub").isEmpty()) prefs.putString(SecurePrefs.K_GOOGLE_USER_ID, u.optString("sub"));
                if (!u.optString("email").isEmpty()) prefs.putString(SecurePrefs.K_GOOGLE_USER_EMAIL, u.optString("email"));
                String name = u.optString("name", "");
                if (!name.isEmpty()) {
                    prefs.putString(SecurePrefs.K_GOOGLE_USER_NAME, name);
                    if (prefs.getString(SecurePrefs.K_USER_NAME, "Taleem").equals("Taleem")) {
                        prefs.putString(SecurePrefs.K_USER_NAME, name);
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public JSONObject signOut() {
        try {
            String tok = prefs.getSecret(SecurePrefs.K_GOOGLE_ACCESS_TOKEN, "");
            if (!tok.isEmpty()) {
                postForm("https://oauth2.googleapis.com/revoke", "token=" + URLEncoder.encode(tok, "UTF-8"));
            }
        } catch (Throwable ignored) {}
        prefs.clearGoogleSession();
        return getStatusJson();
    }

    // =========================================================================
    // GOOGLE DRIVE v3 appDataFolder (GZIP BACKUP / RESTORE / HEALTH CHECK)
    // =========================================================================

    public JSONObject testDriveConnection() {
        if (!isSignedIn()) {
            prefs.putString(SecurePrefs.K_DRIVE_LAST_STATUS, "Local Only");
            return getStatusJson();
        }
        JSONObject tokRes = refreshAccessTokenIfNeeded();
        if (!tokRes.optBoolean("ok", false)) return getStatusJson();

        HttpsURLConnection conn = null;
        try {
            String url = "https://www.googleapis.com/drive/v3/files?spaces=appDataFolder&pageSize=1&fields=files(id,name,modifiedTime,size)";
            conn = (HttpsURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(7000);
            conn.setRequestProperty("Authorization", "Bearer " + tokRes.optString("accessToken"));
            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                prefs.putString(SecurePrefs.K_DRIVE_LAST_STATUS, "Drive Connected");
                prefs.putString(SecurePrefs.K_DRIVE_LAST_ERROR, "");
            } else {
                prefs.putString(SecurePrefs.K_DRIVE_LAST_STATUS, "Sync Error");
                prefs.putString(SecurePrefs.K_DRIVE_LAST_ERROR, "Drive HTTP " + code + ": " + readErr(conn));
            }
        } catch (UnknownHostException | SocketTimeoutException | ConnectException net) {
            prefs.putString(SecurePrefs.K_DRIVE_LAST_STATUS, "Offline");
            prefs.putString(SecurePrefs.K_DRIVE_LAST_ERROR, "Offline — changes saved locally.");
        } catch (Throwable t) {
            prefs.putString(SecurePrefs.K_DRIVE_LAST_STATUS, "Sync Error");
            prefs.putString(SecurePrefs.K_DRIVE_LAST_ERROR, t.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
        return getStatusJson();
    }

    public JSONObject uploadBackupToDrive(String rawJsonPayload) {
        JSONObject out = new JSONObject();
        try {
            String payload = (rawJsonPayload == null || rawJsonPayload.trim().isEmpty()) ? readLocalSnapshot() : rawJsonPayload;
            if (payload.isEmpty()) return out.put("ok", false).put("error", "No local data to back up yet.");
            saveLocalSnapshot(payload);

            if (!isSignedIn()) {
                prefs.putString(SecurePrefs.K_DRIVE_LAST_STATUS, "Local Only");
                return out.put("ok", false).put("localSaved", true).put("status", "Local Only")
                        .put("error", "Saved locally. Sign in with Google to back up to private Drive appDataFolder.");
            }
            JSONObject tokRes = refreshAccessTokenIfNeeded();
            if (!tokRes.optBoolean("ok", false)) return out.put("ok", false).put("localSaved", true).put("error", tokRes.optString("error"));
            String token = tokRes.optString("accessToken");

            byte[] gzBytes = gzipBytes(payload.getBytes(StandardCharsets.UTF_8));
            String fileId = prefs.getString(SecurePrefs.K_DRIVE_FILE_ID, "");
            if (fileId.isEmpty()) fileId = findBackupFileId(token).optString("id", "");

            HttpsURLConnection conn = null;
            try {
                if (fileId.isEmpty()) {
                    String boundary = "talim_" + System.currentTimeMillis();
                    String meta = "{\"name\":\"" + BACKUP_FILE_NAME + "\",\"parents\":[\"appDataFolder\"]}";
                    ByteArrayOutputStream body = new ByteArrayOutputStream();
                    body.write(("--" + boundary + "\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n" + meta + "\r\n").getBytes(StandardCharsets.UTF_8));
                    body.write(("--" + boundary + "\r\nContent-Type: application/gzip\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                    body.write(gzBytes);
                    body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
                    byte[] full = body.toByteArray();

                    conn = (HttpsURLConnection) new URL("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id,modifiedTime,size").openConnection();
                    conn.setRequestMethod("POST");
                    conn.setDoOutput(true);
                    conn.setConnectTimeout(6000);
                    conn.setReadTimeout(15000);
                    conn.setRequestProperty("Authorization", "Bearer " + token);
                    conn.setRequestProperty("Content-Type", "multipart/related; boundary=" + boundary);
                    conn.setFixedLengthStreamingMode(full.length);
                    try (OutputStream os = conn.getOutputStream()) { os.write(full); }
                } else {
                    conn = (HttpsURLConnection) new URL("https://www.googleapis.com/upload/drive/v3/files/" + fileId + "?uploadType=media&fields=id,modifiedTime,size").openConnection();
                    conn.setRequestMethod("PATCH");
                    conn.setDoOutput(true);
                    conn.setConnectTimeout(6000);
                    conn.setReadTimeout(15000);
                    conn.setRequestProperty("Authorization", "Bearer " + token);
                    conn.setRequestProperty("Content-Type", "application/gzip");
                    conn.setFixedLengthStreamingMode(gzBytes.length);
                    try (OutputStream os = conn.getOutputStream()) { os.write(gzBytes); }
                }

                int code = conn.getResponseCode();
                if (code == 404 && !fileId.isEmpty()) {
                    // Remote file was deleted — clear cached id and retry once as create
                    prefs.putString(SecurePrefs.K_DRIVE_FILE_ID, "");
                    conn.disconnect();
                    return uploadBackupToDrive(payload);
                }
                if (code < 200 || code >= 300) {
                    String err = "Drive upload HTTP " + code + ": " + readErr(conn);
                    prefs.putString(SecurePrefs.K_DRIVE_LAST_STATUS, "Sync Error");
                    prefs.putString(SecurePrefs.K_DRIVE_LAST_ERROR, err);
                    return out.put("ok", false).put("localSaved", true).put("status", "Sync Error").put("error", err);
                }
                JSONObject resObj = new JSONObject(readAll(conn.getInputStream()));
                String savedId = resObj.optString("id", fileId);
                prefs.putString(SecurePrefs.K_DRIVE_FILE_ID, savedId);
                prefs.putLong(SecurePrefs.K_DRIVE_LAST_BACKUP_MS, System.currentTimeMillis());
                prefs.putLong(SecurePrefs.K_DRIVE_LAST_BACKUP_BYTES, gzBytes.length);
                prefs.putBoolean(SecurePrefs.K_DRIVE_DIRTY, false);
                prefs.putString(SecurePrefs.K_DRIVE_LAST_STATUS, "Drive Connected");
                prefs.putString(SecurePrefs.K_DRIVE_LAST_ERROR, "");
                return out.put("ok", true).put("fileId", savedId).put("compressedBytes", gzBytes.length)
                        .put("status", "Drive Connected").put("drive", getStatusJson());
            } finally {
                if (conn != null) conn.disconnect();
            }
        } catch (UnknownHostException | SocketTimeoutException | ConnectException net) {
            prefs.putString(SecurePrefs.K_DRIVE_LAST_STATUS, "Offline");
            prefs.putString(SecurePrefs.K_DRIVE_LAST_ERROR, "Offline — saved locally, will sync when online.");
            try { return out.put("ok", false).put("offline", true).put("localSaved", true).put("status", "Offline").put("error", "Offline — backup queued locally."); }
            catch (Exception ignored) { return out; }
        } catch (Throwable t) {
            prefs.putString(SecurePrefs.K_DRIVE_LAST_STATUS, "Sync Error");
            prefs.putString(SecurePrefs.K_DRIVE_LAST_ERROR, t.getMessage());
            try { return out.put("ok", false).put("localSaved", true).put("status", "Sync Error").put("error", t.getMessage()); }
            catch (Exception ignored) { return out; }
        }
    }

    public JSONObject restoreBackupFromDrive() {
        JSONObject out = new JSONObject();
        try {
            if (!isSignedIn()) return out.put("ok", false).put("status", "Local Only").put("error", "Sign in with Google first.");
            JSONObject tokRes = refreshAccessTokenIfNeeded();
            if (!tokRes.optBoolean("ok", false)) return out.put("ok", false).put("error", tokRes.optString("error"));
            String token = tokRes.optString("accessToken");

            JSONObject meta = findBackupFileId(token);
            String fileId = meta.optString("id", "");
            if (fileId.isEmpty()) {
                prefs.putString(SecurePrefs.K_DRIVE_LAST_STATUS, "Drive Connected");
                return out.put("ok", true).put("exists", false).put("message", "No previous Drive backup found yet.");
            }
            prefs.putString(SecurePrefs.K_DRIVE_FILE_ID, fileId);

            HttpsURLConnection conn = null;
            try {
                conn = (HttpsURLConnection) new URL("https://www.googleapis.com/drive/v3/files/" + fileId + "?alt=media").openConnection();
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(15000);
                conn.setRequestProperty("Authorization", "Bearer " + token);
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    String err = "Drive download HTTP " + code + ": " + readErr(conn);
                    prefs.putString(SecurePrefs.K_DRIVE_LAST_STATUS, "Sync Error");
                    prefs.putString(SecurePrefs.K_DRIVE_LAST_ERROR, err);
                    return out.put("ok", false).put("error", err);
                }
                byte[] bytes = readAllBytes(conn.getInputStream());
                String jsonStr = maybeGunzip(bytes);
                JSONObject payload = new JSONObject(jsonStr);
                prefs.putString(SecurePrefs.K_DRIVE_LAST_STATUS, "Drive Connected");
                prefs.putString(SecurePrefs.K_DRIVE_LAST_ERROR, "");
                return out.put("ok", true).put("exists", true).put("fileId", fileId)
                        .put("modifiedTime", meta.optString("modifiedTime", ""))
                        .put("sizeBytes", bytes.length)
                        .put("payload", payload);
            } finally {
                if (conn != null) conn.disconnect();
            }
        } catch (UnknownHostException | SocketTimeoutException | ConnectException net) {
            prefs.putString(SecurePrefs.K_DRIVE_LAST_STATUS, "Offline");
            try { return out.put("ok", false).put("offline", true).put("status", "Offline").put("error", "Offline — using local data."); }
            catch (Exception ignored) { return out; }
        } catch (Throwable t) {
            prefs.putString(SecurePrefs.K_DRIVE_LAST_STATUS, "Sync Error");
            try { return out.put("ok", false).put("error", "Restore error: " + t.getMessage()); }
            catch (Exception ignored) { return out; }
        }
    }

    private JSONObject findBackupFileId(String token) {
        HttpsURLConnection conn = null;
        try {
            String q = "(name='" + BACKUP_FILE_NAME + "' or name='" + LEGACY_BACKUP_NAME + "') and trashed=false";
            String url = "https://www.googleapis.com/drive/v3/files?spaces=appDataFolder&q="
                    + URLEncoder.encode(q, "UTF-8")
                    + "&orderBy=modifiedTime+desc&pageSize=1&fields=files(id,name,modifiedTime,size)";
            conn = (HttpsURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(7000);
            conn.setRequestProperty("Authorization", "Bearer " + token);
            if (conn.getResponseCode() >= 200 && conn.getResponseCode() < 300) {
                JSONObject res = new JSONObject(readAll(conn.getInputStream()));
                if (res.optJSONArray("files") != null && res.optJSONArray("files").length() > 0) {
                    return res.optJSONArray("files").getJSONObject(0);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return new JSONObject();
    }

    private JSONObject postForm(String urlStr, String formBody) {
        JSONObject out = new JSONObject();
        HttpsURLConnection conn = null;
        try {
            byte[] data = formBody.getBytes(StandardCharsets.UTF_8);
            conn = (HttpsURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(10000);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            conn.setFixedLengthStreamingMode(data.length);
            try (OutputStream os = conn.getOutputStream()) { os.write(data); }
            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                String txt = readAll(conn.getInputStream());
                return out.put("ok", true).put("data", txt.trim().isEmpty() ? new JSONObject() : new JSONObject(txt));
            }
            return out.put("ok", false).put("httpCode", code).put("error", "OAuth HTTP " + code + ": " + readErr(conn));
        } catch (UnknownHostException | SocketTimeoutException | ConnectException net) {
            try { return out.put("ok", false).put("offline", true).put("error", "Offline: " + net.getMessage()); }
            catch (Exception ignored) { return out; }
        } catch (Throwable t) {
            try { return out.put("ok", false).put("error", t.getMessage()); }
            catch (Exception ignored) { return out; }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static byte[] gzipBytes(byte[] raw) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(baos)) { gz.write(raw); }
        return baos.toByteArray();
    }

    private static String maybeGunzip(byte[] bytes) throws Exception {
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0x1F && (bytes[1] & 0xFF) == 0x8B) {
            try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
                return new String(readAllBytes(gis), StandardCharsets.UTF_8);
            }
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static byte[] readAllBytes(InputStream is) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) != -1) baos.write(buf, 0, n);
        return baos.toByteArray();
    }

    private static String readAll(InputStream is) throws Exception {
        return new String(readAllBytes(is), StandardCharsets.UTF_8);
    }

    private static String readErr(HttpsURLConnection conn) {
        try {
            InputStream es = conn.getErrorStream();
            if (es == null) return "";
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(es, StandardCharsets.UTF_8))) {
                String line; while ((line = br.readLine()) != null && sb.length() < 180) sb.append(line);
            }
            return sb.toString();
        } catch (Throwable ignored) { return ""; }
    }
}
