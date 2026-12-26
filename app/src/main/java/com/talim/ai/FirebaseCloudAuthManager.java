package com.talim.ai;

import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.util.Base64;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Zero-dependency Google Cloud / Firebase Auth & Firestore REST manager for Talim AI.
 * - Opens our live Cloud Run Sign Up / Sign In page in the system browser (Chrome),
 *   avoiding WebView's disallowed_useragent restriction for Google OAuth.
 * - Exchanges a single-use short-lived authorization code + CSPRNG state nonce via HTTPS POST
 *   (no raw tokens ever appear in Android intent URIs).
 * - Stores idToken/refreshToken encrypted in Android Keystore via SecurePrefs.
 * - Auto-refreshes Firebase ID tokens via securetoken.googleapis.com and syncs
 *   non-secret user profile + backup snapshots to Firestore (talim-ai-db) strictly per uid.
 */
public class FirebaseCloudAuthManager {
    private static final String TAG = "TalimFirebaseAuth";
    private static final int TIMEOUT_MS = 12_000;
    private static final int MAX_PAYLOAD_CHARS = 700_000;

    private final Context context;
    private final SecurePrefs prefs;
    private final SecureRandom rng = new SecureRandom();

    private final String projectId;
    private final String apiKey;
    private final String databaseId;
    private final String cloudAuthUrl;

    public FirebaseCloudAuthManager(Context context, SecurePrefs prefs) {
        this.context = context.getApplicationContext();
        this.prefs = prefs;

        String pId = "organic-gauge-p3zd3";
        String aKey = "";
        String dbId = "talim-ai-db";
        String cUrl = "https://talim-ai-auth-614096519254.asia-southeast1.run.app";

        try (InputStream is = this.context.getAssets().open("firebase-config.json")) {
            byte[] buf = readAllBytes(is);
            JSONObject cfg = new JSONObject(new String(buf, StandardCharsets.UTF_8));
            if (!cfg.optString("projectId").isEmpty()) pId = cfg.optString("projectId").trim();
            if (!cfg.optString("apiKey").isEmpty()) aKey = cfg.optString("apiKey").trim();
            if (!cfg.optString("firestoreDatabaseId").isEmpty()) dbId = cfg.optString("firestoreDatabaseId").trim();
            if (!cfg.optString("cloudAuthUrl").isEmpty()) cUrl = cfg.optString("cloudAuthUrl").trim().replaceAll("/+$", "");
        } catch (Throwable t) {
            Log.w(TAG, "firebase-config.json read warning: " + t.getMessage());
        }

        this.projectId = pId;
        this.apiKey = aKey;
        this.databaseId = dbId;
        this.cloudAuthUrl = cUrl;
    }

    public boolean isSignedIn() {
        String uid = prefs.getString(SecurePrefs.K_FB_UID, "").trim();
        String idTok = prefs.getSecret(SecurePrefs.K_FB_ID_TOKEN, "").trim();
        String refTok = prefs.getSecret(SecurePrefs.K_FB_REFRESH_TOKEN, "").trim();
        return !uid.isEmpty() && (!idTok.isEmpty() || !refTok.isEmpty());
    }

    public JSONObject startSignIn() {
        try {
            if (cloudAuthUrl.isEmpty() || !cloudAuthUrl.startsWith("https://")) {
                return err("Cloud Auth endpoint is not configured.");
            }
            byte[] raw = new byte[24];
            rng.nextBytes(raw);
            String state = Base64.encodeToString(raw, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
            prefs.putSecret(SecurePrefs.K_FB_AUTH_STATE, state);

            String url = cloudAuthUrl + "/?mode=android&state=" + URLEncoder.encode(state, "UTF-8");
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return new JSONObject().put("ok", true).put("launched", true).put("url", url);
        } catch (Throwable t) {
            return err("Could not open browser for Google Sign-In: " + t.getMessage());
        }
    }

    public JSONObject handleCallback(Uri uri) {
        try {
            if (uri == null) return err("Missing sign-in callback URI.");
            String code = safeParam(uri, "code");
            String state = safeParam(uri, "state");
            String expectedState = prefs.getSecret(SecurePrefs.K_FB_AUTH_STATE, "").trim();
            prefs.putSecret(SecurePrefs.K_FB_AUTH_STATE, ""); // single-use state

            if (code.isEmpty() || state.isEmpty()) {
                return err("Incomplete sign-in callback. Please tap Continue with Google again.");
            }
            if (expectedState.isEmpty() || !MessageDigest.isEqual(
                    expectedState.getBytes(StandardCharsets.UTF_8),
                    state.getBytes(StandardCharsets.UTF_8))) {
                return err("Sign-in security state mismatch. Please retry.");
            }

            JSONObject body = new JSONObject().put("code", code).put("state", state);
            HttpRes res = httpRequest("POST", cloudAuthUrl + "/api/auth/exchange", body.toString(),
                    "application/json", null);
            JSONObject json = parseJsonSafe(res.body);
            if (!res.ok() || !json.optBoolean("ok", false)) {
                String msg = json.optString("error", "Sign-in exchange failed (HTTP " + res.code + ").");
                prefs.putString(SecurePrefs.K_FB_LAST_STATUS, "Sync Error");
                prefs.putString(SecurePrefs.K_FB_LAST_ERROR, msg);
                return err(msg);
            }

            String uid = json.optString("uid", "").trim();
            String idToken = json.optString("idToken", "").trim();
            String refreshToken = json.optString("refreshToken", "").trim();
            long expiresIn = json.optLong("expiresIn", 3600L);
            if (uid.isEmpty() || idToken.isEmpty()) {
                return err("Server returned an incomplete Firebase session.");
            }

            String email = json.optString("email", "").trim();
            String name = json.optString("displayName", "").trim();
            String photo = json.optString("photoURL", "").trim();

            prefs.putString(SecurePrefs.K_FB_UID, uid);
            prefs.putString(SecurePrefs.K_FB_EMAIL, email);
            prefs.putString(SecurePrefs.K_FB_NAME, name);
            prefs.putString(SecurePrefs.K_FB_PHOTO_URL, photo);
            prefs.putSecret(SecurePrefs.K_FB_ID_TOKEN, idToken);
            if (!refreshToken.isEmpty()) prefs.putSecret(SecurePrefs.K_FB_REFRESH_TOKEN, refreshToken);
            prefs.putLong(SecurePrefs.K_FB_EXPIRES_AT_MS, System.currentTimeMillis() + (expiresIn * 1000L));
            if (prefs.getString(SecurePrefs.K_FB_CREATED_AT, "").isEmpty()) {
                prefs.putString(SecurePrefs.K_FB_CREATED_AT, nowIsoUtc());
            }
            if (!name.isEmpty() && prefs.getString(SecurePrefs.K_USER_NAME, "").isEmpty()) {
                prefs.putString(SecurePrefs.K_USER_NAME, name);
            }
            prefs.putBoolean(SecurePrefs.K_ONBOARD_GOOGLE_DONE, true);
            prefs.putString(SecurePrefs.K_FB_LAST_STATUS, "Cloud Connected");
            prefs.putString(SecurePrefs.K_FB_LAST_ERROR, "");

            return new JSONObject()
                    .put("ok", true)
                    .put("uid", uid)
                    .put("email", email)
                    .put("displayName", name)
                    .put("photoURL", photo)
                    .put("status", "Cloud Connected");
        } catch (Throwable t) {
            String msg = "Google Cloud sign-in error: " + t.getMessage();
            prefs.putString(SecurePrefs.K_FB_LAST_STATUS, "Sync Error");
            prefs.putString(SecurePrefs.K_FB_LAST_ERROR, msg);
            return err(msg);
        }
    }

    public String ensureValidIdToken() {
        String idTok = prefs.getSecret(SecurePrefs.K_FB_ID_TOKEN, "").trim();
        long expMs = prefs.getLong(SecurePrefs.K_FB_EXPIRES_AT_MS, 0L);
        if (!idTok.isEmpty() && System.currentTimeMillis() + 300_000L < expMs) {
            return idTok;
        }
        String refTok = prefs.getSecret(SecurePrefs.K_FB_REFRESH_TOKEN, "").trim();
        if (refTok.isEmpty() || apiKey.isEmpty() || !isOnline()) {
            return idTok; // Offline fallback keeps existing cached session usable
        }
        try {
            String form = "grant_type=refresh_token&refresh_token=" + URLEncoder.encode(refTok, "UTF-8");
            HttpRes res = httpRequest(
                    "POST",
                    "https://securetoken.googleapis.com/v1/token?key=" + URLEncoder.encode(apiKey, "UTF-8"),
                    form,
                    "application/x-www-form-urlencoded",
                    null
            );
            JSONObject j = parseJsonSafe(res.body);
            if (res.ok() && !j.optString("id_token").isEmpty()) {
                String newId = j.optString("id_token").trim();
                String newRef = j.optString("refresh_token", refTok).trim();
                long expSec = j.optLong("expires_in", 3600L);
                prefs.putSecret(SecurePrefs.K_FB_ID_TOKEN, newId);
                prefs.putSecret(SecurePrefs.K_FB_REFRESH_TOKEN, newRef);
                prefs.putLong(SecurePrefs.K_FB_EXPIRES_AT_MS, System.currentTimeMillis() + expSec * 1000L);
                return newId;
            }
        } catch (Throwable t) {
            Log.w(TAG, "Token refresh warning: " + t.getMessage());
        }
        return idTok;
    }

    public JSONObject syncBackupToFirestore(String rawJsonPayload, int itemCount, String appVersion) {
        if (!isSignedIn()) return err("Sign in with Google Cloud first.");
        if (!isOnline()) {
            prefs.putString(SecurePrefs.K_FB_LAST_STATUS, "Offline (Cached)");
            return err("Offline — backup saved locally on this phone.");
        }
        try {
            String safePayload = rawJsonPayload == null ? "{}" : rawJsonPayload;
            // Hard privacy guarantee: never upload Gemini API keys or tokens to Firestore.
            if (safePayload.contains("GEMINI_API_KEY") || safePayload.contains("AIzaSy")) {
                return err("Blocked backup upload: detected API key text in payload.");
            }
            if (safePayload.length() > MAX_PAYLOAD_CHARS) {
                return err("Backup payload exceeds cloud limit (700KB). Export JSON locally instead.");
            }

            String idToken = ensureValidIdToken();
            String uid = prefs.getString(SecurePrefs.K_FB_UID, "").trim();
            String now = nowIsoUtc();

            String docUrl = firestoreDocUrl("users/" + uid + "/backups/latest");
            JSONObject fields = new JSONObject()
                    .put("uid", strVal(uid))
                    .put("version", strVal(appVersion == null || appVersion.isEmpty() ? "1.7.0" : appVersion))
                    .put("compressedPayload", strVal(safePayload))
                    .put("summary", strVal("Talim AI backup (" + Math.max(0, itemCount) + " items)"))
                    .put("itemCount", intVal(Math.max(0, itemCount)))
                    .put("updatedAt", strVal(now));
            JSONObject reqBody = new JSONObject().put("fields", fields);

            HttpRes res = httpRequest("PATCH", docUrl, reqBody.toString(), "application/json", idToken);
            if (!res.ok()) {
                String msg = "Firestore sync failed (HTTP " + res.code + ")";
                prefs.putString(SecurePrefs.K_FB_LAST_STATUS, "Sync Error");
                prefs.putString(SecurePrefs.K_FB_LAST_ERROR, msg);
                return err(msg);
            }

            syncProfileNonSecret(uid, idToken, now);
            prefs.putLong(SecurePrefs.K_FB_LAST_SYNC_MS, System.currentTimeMillis());
            prefs.putString(SecurePrefs.K_FB_LAST_STATUS, "Cloud Synced");
            prefs.putString(SecurePrefs.K_FB_LAST_ERROR, "");
            return new JSONObject()
                    .put("ok", true)
                    .put("status", "Cloud Synced")
                    .put("updatedAt", now)
                    .put("bytes", safePayload.length())
                    .put("itemCount", Math.max(0, itemCount));
        } catch (Throwable t) {
            String msg = "Cloud sync error: " + t.getMessage();
            prefs.putString(SecurePrefs.K_FB_LAST_STATUS, "Sync Error");
            prefs.putString(SecurePrefs.K_FB_LAST_ERROR, msg);
            return err(msg);
        }
    }

    private void syncProfileNonSecret(String uid, String idToken, String nowIso) {
        try {
            String displayName = prefs.getString(SecurePrefs.K_USER_NAME, prefs.getString(SecurePrefs.K_FB_NAME, "Talim User")).trim();
            if (displayName.isEmpty()) displayName = "Talim User";
            if (displayName.length() > 100) displayName = displayName.substring(0, 100);
            String nick = prefs.getString(SecurePrefs.K_USER_NICKNAME, "").trim();
            if (nick.length() > 60) nick = nick.substring(0, 60);
            String voiceGender = prefs.getString(SecurePrefs.K_VOICE_GENDER, "male");
            if (!"female".equals(voiceGender)) voiceGender = "male";

            JSONObject fields = new JSONObject()
                    .put("uid", strVal(uid))
                    .put("displayName", strVal(displayName))
                    .put("nickname", strVal(nick))
                    .put("role", strVal("user"))
                    .put("onboardingComplete", boolVal(prefs.getBoolean(SecurePrefs.K_ONBOARDING_COMPLETE, false)))
                    .put("termsAccepted", boolVal(prefs.getBoolean(SecurePrefs.K_TERMS_ACCEPTED, false)))
                    .put("voiceGender", strVal(voiceGender))
                    .put("wakeModeEnabled", boolVal(prefs.getBoolean(SecurePrefs.K_WAKE_MODE_ENABLED, false)))
                    .put("updatedAt", strVal(nowIso));

            String url = firestoreDocUrl("users/" + uid)
                    + "?updateMask.fieldPaths=displayName"
                    + "&updateMask.fieldPaths=nickname"
                    + "&updateMask.fieldPaths=onboardingComplete"
                    + "&updateMask.fieldPaths=termsAccepted"
                    + "&updateMask.fieldPaths=voiceGender"
                    + "&updateMask.fieldPaths=wakeModeEnabled"
                    + "&updateMask.fieldPaths=updatedAt";
            httpRequest("PATCH", url, new JSONObject().put("fields", fields).toString(), "application/json", idToken);
        } catch (Throwable ignored) {}
    }

    public JSONObject restoreBackupFromFirestore() {
        if (!isSignedIn()) return err("Sign in with Google Cloud first.");
        if (!isOnline()) {
            prefs.putString(SecurePrefs.K_FB_LAST_STATUS, "Offline (Cached)");
            return err("Offline — using local data.");
        }
        try {
            String idToken = ensureValidIdToken();
            String uid = prefs.getString(SecurePrefs.K_FB_UID, "").trim();
            HttpRes res = httpRequest("GET", firestoreDocUrl("users/" + uid + "/backups/latest"),
                    null, "application/json", idToken);
            if (res.code == 404) {
                prefs.putString(SecurePrefs.K_FB_LAST_STATUS, "Cloud Connected");
                return new JSONObject().put("ok", true).put("found", false).put("status", "Cloud Connected");
            }
            if (!res.ok()) {
                String msg = "Cloud restore failed (HTTP " + res.code + ")";
                prefs.putString(SecurePrefs.K_FB_LAST_STATUS, "Sync Error");
                prefs.putString(SecurePrefs.K_FB_LAST_ERROR, msg);
                return err(msg);
            }
            JSONObject doc = parseJsonSafe(res.body);
            JSONObject fields = doc.optJSONObject("fields");
            if (fields == null) {
                return new JSONObject().put("ok", true).put("found", false);
            }
            String payload = readStrField(fields, "compressedPayload");
            String updatedAt = readStrField(fields, "updatedAt");
            String itemCountStr = fields.has("itemCount")
                    ? fields.optJSONObject("itemCount").optString("integerValue", "0") : "0";
            prefs.putLong(SecurePrefs.K_FB_LAST_SYNC_MS, System.currentTimeMillis());
            prefs.putString(SecurePrefs.K_FB_LAST_STATUS, "Cloud Synced");
            prefs.putString(SecurePrefs.K_FB_LAST_ERROR, "");
            return new JSONObject()
                    .put("ok", true)
                    .put("found", !payload.isEmpty())
                    .put("payload", payload)
                    .put("updatedAt", updatedAt)
                    .put("itemCount", Integer.parseInt(itemCountStr))
                    .put("status", "Cloud Synced");
        } catch (Throwable t) {
            String msg = "Cloud restore error: " + t.getMessage();
            prefs.putString(SecurePrefs.K_FB_LAST_STATUS, "Sync Error");
            prefs.putString(SecurePrefs.K_FB_LAST_ERROR, msg);
            return err(msg);
        }
    }

    public JSONObject signOut() {
        prefs.clearFirebaseSession();
        return getStatusJson();
    }

    public JSONObject getStatusJson() {
        JSONObject j = new JSONObject();
        try {
            boolean signedIn = isSignedIn();
            String status = signedIn
                    ? (isOnline() ? prefs.getString(SecurePrefs.K_FB_LAST_STATUS, "Cloud Connected") : "Offline (Cached)")
                    : "Signed Out";
            j.put("signedIn", signedIn);
            j.put("uid", prefs.getString(SecurePrefs.K_FB_UID, ""));
            j.put("email", prefs.getString(SecurePrefs.K_FB_EMAIL, ""));
            j.put("displayName", prefs.getString(SecurePrefs.K_FB_NAME, ""));
            j.put("photoURL", prefs.getString(SecurePrefs.K_FB_PHOTO_URL, ""));
            j.put("status", status);
            j.put("lastSyncMs", prefs.getLong(SecurePrefs.K_FB_LAST_SYNC_MS, 0L));
            j.put("lastError", prefs.getString(SecurePrefs.K_FB_LAST_ERROR, ""));
            j.put("online", isOnline());
            j.put("projectId", projectId);
            j.put("databaseId", databaseId);
            j.put("cloudAuthUrl", cloudAuthUrl);
        } catch (Exception ignored) {}
        return j;
    }

    private String firestoreDocUrl(String docPath) {
        return "https://firestore.googleapis.com/v1/projects/" + projectId
                + "/databases/" + databaseId + "/documents/" + docPath;
    }

    private boolean isOnline() {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network net = cm.getActiveNetwork();
            if (net == null) return false;
            NetworkCapabilities nc = cm.getNetworkCapabilities(net);
            return nc != null && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Throwable ignored) { return false; }
    }

    private static JSONObject strVal(String s) throws Exception {
        return new JSONObject().put("stringValue", s == null ? "" : s);
    }

    private static JSONObject intVal(int v) throws Exception {
        return new JSONObject().put("integerValue", String.valueOf(v));
    }

    private static JSONObject boolVal(boolean b) throws Exception {
        return new JSONObject().put("booleanValue", b);
    }

    private static String readStrField(JSONObject fields, String name) {
        JSONObject obj = fields.optJSONObject(name);
        return obj == null ? "" : obj.optString("stringValue", "");
    }

    private static String safeParam(Uri uri, String key) {
        String v = uri.getQueryParameter(key);
        return v == null ? "" : v.trim();
    }

    private static String nowIsoUtc() {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return sdf.format(new Date());
    }

    private static JSONObject parseJsonSafe(String s) {
        try { return new JSONObject(s == null || s.trim().isEmpty() ? "{}" : s); }
        catch (Throwable ignored) { return new JSONObject(); }
    }

    private static JSONObject err(String msg) {
        try { return new JSONObject().put("ok", false).put("error", msg == null ? "Unknown error" : msg); }
        catch (Exception e) { return new JSONObject(); }
    }

    private static byte[] readAllBytes(InputStream is) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] tmp = new byte[4096];
        int n;
        while ((n = is.read(tmp)) != -1) bos.write(tmp, 0, n);
        return bos.toByteArray();
    }

    private static final class HttpRes {
        final int code;
        final String body;
        HttpRes(int code, String body) { this.code = code; this.body = body; }
        boolean ok() { return code >= 200 && code < 300; }
    }

    private HttpRes httpRequest(String method, String urlStr, String body, String contentType, String bearerToken) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(TIMEOUT_MS);
        conn.setReadTimeout(TIMEOUT_MS);
        conn.setRequestProperty("Accept", "application/json");
        if (bearerToken != null && !bearerToken.isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + bearerToken);
        }
        if (body != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", contentType + "; charset=utf-8");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
        }
        int code = conn.getResponseCode();
        InputStream stream = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        StringBuilder sb = new StringBuilder();
        if (stream != null) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }
        }
        conn.disconnect();
        return new HttpRes(code, sb.toString());
    }
}
