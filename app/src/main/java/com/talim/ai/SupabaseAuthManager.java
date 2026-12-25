package com.talim.ai;

import android.net.Uri;
import android.util.Base64;
import android.util.Patterns;
import android.text.TextUtils;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;

/**
 * Supabase Auth REST client. Only the public anon key is sent to Supabase;
 * session tokens and the PKCE verifier are stored with SecurePrefs encryption.
 */
public final class SupabaseAuthManager {
    public static final String REDIRECT_URI = "com.talim.ai://auth/callback";

    public static final class Credentials {
        public final String email;
        public final String password;
        public final String error;

        private Credentials(String email, String password, String error) {
            this.email = email;
            this.password = password;
            this.error = error;
        }
    }

    private static final class ApiFailure extends Exception {
        final int statusCode;
        final String code;

        ApiFailure(int statusCode, String code, String message) {
            super(message);
            this.statusCode = statusCode;
            this.code = code;
        }
    }

    private final SecurePrefs prefs;

    public SupabaseAuthManager(SecurePrefs prefs) {
        this.prefs = prefs;
    }

    public static Credentials validateCredentials(String rawEmail, String rawPassword, boolean creatingAccount) {
        String email = rawEmail == null ? "" : rawEmail.trim().toLowerCase(Locale.ROOT);
        String password = rawPassword == null ? "" : rawPassword;
        if (email.isEmpty() || !Patterns.EMAIL_ADDRESS.matcher(email).matches()) {
            return new Credentials(email, password, "Enter a valid email address.");
        }
        if (password.isEmpty()) return new Credentials(email, password, "Enter your password.");
        if (creatingAccount && password.length() < 8) {
            return new Credentials(email, password, "Use a password with at least 8 characters.");
        }
        return new Credentials(email, password, "");
    }

    public JSONObject getStatusJson() {
        JSONObject status = new JSONObject();
        try {
            String access = prefs.getSecret(SecurePrefs.K_SUPABASE_ACCESS_TOKEN, "");
            status.put("configured", isConfigured());
            status.put("signedIn", !access.isEmpty());
            status.put("email", prefs.getString(SecurePrefs.K_SUPABASE_USER_EMAIL, ""));
            status.put("userId", prefs.getString(SecurePrefs.K_SUPABASE_USER_ID, ""));
        } catch (Exception e) {
            try { status.put("configured", false).put("signedIn", false).put("error", e.getMessage()); }
            catch (Exception ignored) {}
        }
        return status;
    }

    public JSONObject configure(String rawUrl, String rawAnonKey) {
        JSONObject result = new JSONObject();
        String url = rawUrl == null ? "" : rawUrl.trim();
        String key = rawAnonKey == null ? "" : rawAnonKey.trim();
        if (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        if (!isValidProjectUrl(url)) {
            return error(result, "Enter a valid HTTPS Supabase Project URL.");
        }
        if (key.isEmpty()) return error(result, "Enter the Supabase anon/publishable key. Never use service_role.");
        if (isPrivilegedKey(key)) {
            return error(result, "A service_role/secret key cannot be used in the Android app. Use the public anon/publishable key.");
        }
        String oldUrl = getProjectUrl();
        String oldKey = getAnonKey();
        if ((!oldUrl.isEmpty() && !oldUrl.equals(url)) || (!oldKey.isEmpty() && !oldKey.equals(key))) clearSession();
        prefs.putSecret(SecurePrefs.K_SUPABASE_URL, url);
        prefs.putSecret(SecurePrefs.K_SUPABASE_ANON_KEY, key);
        try {
            result.put("ok", true).put("status", getStatusJson());
            return result;
        } catch (Exception e) {
            return error(result, e.getMessage());
        }
    }

    public JSONObject signUp(String rawEmail, String rawPassword, String displayName) {
        Credentials credentials = validateCredentials(rawEmail, rawPassword, true);
        if (!credentials.error.isEmpty()) return error(new JSONObject(), credentials.error);
        if (!isConfigured()) return error(new JSONObject(), "Configure the Supabase Project URL and anon key in Profile → Account first.");
        try {
            String verifier = randomUrlSafe(48);
            String challenge = Base64.encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)),
                    Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP
            );
            prefs.putSecret(SecurePrefs.K_SUPABASE_PKCE_VERIFIER, verifier);
            JSONObject body = new JSONObject()
                    .put("email", credentials.email)
                    .put("password", credentials.password)
                    .put("code_challenge", challenge)
                    .put("code_challenge_method", "s256");
            if (displayName != null && !displayName.trim().isEmpty()) {
                body.put("data", new JSONObject().put("full_name", displayName.trim()));
            }
            JSONObject response = request("/auth/v1/signup", body, REDIRECT_URI);
            JSONObject user = response.optJSONObject("user");
            if (user == null) user = response;
            org.json.JSONArray identities = user.optJSONArray("identities");
            if (identities != null && identities.length() == 0) {
                prefs.putSecret(SecurePrefs.K_SUPABASE_PKCE_VERIFIER, "");
                return error(new JSONObject(), "An account with this email already exists. Sign in instead.");
            }
            boolean hasSession = saveSession(response);
            if (hasSession) prefs.putSecret(SecurePrefs.K_SUPABASE_PKCE_VERIFIER, "");
            JSONObject result = new JSONObject()
                    .put("ok", true)
                    .put("requiresEmailConfirmation", !hasSession)
                    .put("message", hasSession ? "Account created and signed in." : "Check your email to confirm your account, then sign in.")
                    .put("auth", getStatusJson());
            return result;
        } catch (ApiFailure e) {
            prefs.putSecret(SecurePrefs.K_SUPABASE_PKCE_VERIFIER, "");
            return error(new JSONObject(), mapApiError(e));
        } catch (Exception e) {
            prefs.putSecret(SecurePrefs.K_SUPABASE_PKCE_VERIFIER, "");
            return error(new JSONObject(), "Sign-up failed: " + usefulMessage(e));
        }
    }

    public JSONObject signIn(String rawEmail, String rawPassword) {
        Credentials credentials = validateCredentials(rawEmail, rawPassword, false);
        if (!credentials.error.isEmpty()) return error(new JSONObject(), credentials.error);
        if (!isConfigured()) return error(new JSONObject(), "Configure the Supabase Project URL and anon key in Profile → Account first.");
        try {
            JSONObject response = request("/auth/v1/token?grant_type=password",
                    new JSONObject().put("email", credentials.email).put("password", credentials.password), null);
            if (!saveSession(response)) return error(new JSONObject(), "Supabase sign-in returned no session. Please retry.");
            return new JSONObject().put("ok", true).put("auth", getStatusJson());
        } catch (ApiFailure e) {
            return error(new JSONObject(), mapApiError(e));
        } catch (Exception e) {
            return error(new JSONObject(), "Sign-in failed: " + usefulMessage(e));
        }
    }

    public JSONObject buildGoogleOAuthUrl() {
        try {
            if (!isConfigured()) return error(new JSONObject(), "Configure Supabase Project URL and anon key first.");
            String verifier = randomUrlSafe(48);
            String challenge = Base64.encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)),
                    Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP
            );
            prefs.putSecret(SecurePrefs.K_SUPABASE_PKCE_VERIFIER, verifier);
            Uri authUri = Uri.parse(getProjectUrl() + "/auth/v1/authorize").buildUpon()
                    .appendQueryParameter("provider", "google")
                    .appendQueryParameter("redirect_to", REDIRECT_URI)
                    .appendQueryParameter("code_challenge", challenge)
                    .appendQueryParameter("code_challenge_method", "s256")
                    .build();
            return new JSONObject().put("ok", true).put("authUrl", authUri.toString());
        } catch (Exception e) {
            return error(new JSONObject(), "Could not start Google account sign-in: " + usefulMessage(e));
        }
    }

    public JSONObject handleCallback(Uri uri) {
        if (uri == null) return error(new JSONObject(), "Account callback was empty. Try signing in again.");
        String description = uri.getQueryParameter("error_description");
        if (TextUtils.isEmpty(description)) description = uri.getQueryParameter("error");
        if (!TextUtils.isEmpty(description)) {
            prefs.putSecret(SecurePrefs.K_SUPABASE_PKCE_VERIFIER, "");
            return error(new JSONObject(), "Account sign-in failed: " + description);
        }
        try {
            String tokenHash = uri.getQueryParameter("token_hash");
            if (!TextUtils.isEmpty(tokenHash)) {
                prefs.putSecret(SecurePrefs.K_SUPABASE_PKCE_VERIFIER, "");
                String type = uri.getQueryParameter("type");
                if (TextUtils.isEmpty(type)) type = "signup";
                JSONObject verified = request("/auth/v1/verify",
                        new JSONObject().put("token_hash", tokenHash).put("type", type), null);
                if (!saveSession(verified)) return error(new JSONObject(), "Email verification returned no session. Please sign in.");
                return new JSONObject().put("ok", true).put("message", "Email confirmed. You are signed in.")
                        .put("auth", getStatusJson());
            }

            String code = uri.getQueryParameter("code");
            String verifier = prefs.getSecret(SecurePrefs.K_SUPABASE_PKCE_VERIFIER, "");
            prefs.putSecret(SecurePrefs.K_SUPABASE_PKCE_VERIFIER, "");
            if (TextUtils.isEmpty(code) || TextUtils.isEmpty(verifier)) {
                return error(new JSONObject(), "Account callback did not match the sign-in request. Please retry.");
            }
            JSONObject session = request("/auth/v1/token?grant_type=pkce",
                    new JSONObject().put("auth_code", code).put("code_verifier", verifier), null);
            if (!saveSession(session)) return error(new JSONObject(), "Account sign-in returned no session. Please retry.");
            return new JSONObject().put("ok", true).put("message", "Google account connected.")
                    .put("auth", getStatusJson());
        } catch (ApiFailure e) {
            return error(new JSONObject(), mapApiError(e));
        } catch (Exception e) {
            return error(new JSONObject(), "Account callback failed: " + usefulMessage(e));
        }
    }

    public JSONObject restoreSession() {
        String refreshToken = prefs.getSecret(SecurePrefs.K_SUPABASE_REFRESH_TOKEN, "");
        String accessToken = prefs.getSecret(SecurePrefs.K_SUPABASE_ACCESS_TOKEN, "");
        if (refreshToken.isEmpty() || accessToken.isEmpty()) return getStatusJson();
        if (prefs.getLong(SecurePrefs.K_SUPABASE_EXPIRES_AT_MS, 0L) > System.currentTimeMillis() + 120_000L) {
            return getStatusJson();
        }
        try {
            JSONObject response = request("/auth/v1/token?grant_type=refresh_token",
                    new JSONObject().put("refresh_token", refreshToken), null);
            if (!saveSession(response)) return error(getStatusJson(), "Session refresh returned no session. Please sign in again.");
            return getStatusJson();
        } catch (ApiFailure e) {
            if (e.statusCode == 400 || e.statusCode == 401) clearSession();
            return error(getStatusJson(), mapApiError(e));
        } catch (Exception e) {
            return error(getStatusJson(), "Session refresh failed: " + usefulMessage(e));
        }
    }

    public JSONObject signOut() {
        String accessToken = prefs.getSecret(SecurePrefs.K_SUPABASE_ACCESS_TOKEN, "");
        JSONObject result = new JSONObject();
        String failure = "";
        if (!accessToken.isEmpty() && isConfigured()) {
            try {
                request("/auth/v1/logout", new JSONObject(), null, accessToken);
            } catch (Exception e) {
                failure = "Signed out on this device; remote session revocation failed: " + usefulMessage(e);
            }
        }
        clearSession();
        try {
            result.put("ok", failure.isEmpty()).put("signedOut", true).put("message", failure)
                    .put("auth", getStatusJson());
        } catch (Exception ignored) {}
        return result;
    }

    private boolean saveSession(JSONObject response) {
        String access = response.optString("access_token", "");
        if (access.isEmpty()) return false;
        prefs.putSecret(SecurePrefs.K_SUPABASE_ACCESS_TOKEN, access);
        String refresh = response.optString("refresh_token", "");
        if (!refresh.isEmpty()) prefs.putSecret(SecurePrefs.K_SUPABASE_REFRESH_TOKEN, refresh);
        long expiresIn = response.optLong("expires_in", 3600L);
        prefs.putLong(SecurePrefs.K_SUPABASE_EXPIRES_AT_MS, System.currentTimeMillis() + expiresIn * 1000L);
        JSONObject user = response.optJSONObject("user");
        if (user != null) {
            prefs.putString(SecurePrefs.K_SUPABASE_USER_ID, user.optString("id", ""));
            prefs.putString(SecurePrefs.K_SUPABASE_USER_EMAIL, user.optString("email", ""));
        }
        return true;
    }

    private JSONObject request(String path, JSONObject body, String redirectTo) throws Exception {
        return request(path, body, redirectTo, "");
    }

    private JSONObject request(String path, JSONObject body, String redirectTo, String bearer) throws Exception {
        String baseUrl = getProjectUrl();
        String anonKey = getAnonKey();
        if (baseUrl.isEmpty() || anonKey.isEmpty()) throw new IllegalStateException("Supabase account service is not configured.");
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(baseUrl + path).openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(10_000);
            connection.setReadTimeout(15_000);
            connection.setRequestProperty("apikey", anonKey);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("Accept", "application/json");
            if (redirectTo != null) connection.setRequestProperty("redirect_to", redirectTo);
            if (!bearer.isEmpty()) connection.setRequestProperty("Authorization", "Bearer " + bearer);
            connection.setDoOutput(true);
            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(payload);
            }
            int status = connection.getResponseCode();
            InputStream stream = status >= 200 && status < 300 ? connection.getInputStream() : connection.getErrorStream();
            String responsePayload = readAll(stream);
            JSONObject response = responsePayload.trim().isEmpty() ? new JSONObject() : new JSONObject(responsePayload);
            if (status < 200 || status >= 300) {
                throw new ApiFailure(status, response.optString("code", ""),
                        firstNonEmpty(response.optString("msg", ""), response.optString("message", ""),
                                response.optString("error_description", response.optString("error", "Request failed (" + status + ")"))));
            }
            return response;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private boolean isConfigured() {
        return isValidProjectUrl(getProjectUrl()) && !getAnonKey().isEmpty() && !isPrivilegedKey(getAnonKey());
    }

    private static boolean isValidProjectUrl(String value) {
        Uri uri = Uri.parse(value == null ? "" : value);
        return "https".equalsIgnoreCase(uri.getScheme()) && !TextUtils.isEmpty(uri.getHost())
                && TextUtils.isEmpty(uri.getUserInfo()) && TextUtils.isEmpty(uri.getQuery())
                && TextUtils.isEmpty(uri.getFragment())
                && (TextUtils.isEmpty(uri.getPath()) || "/".equals(uri.getPath()));
    }

    private static boolean isPrivilegedKey(String key) {
        if (key.startsWith("sb_secret_") || key.toLowerCase(Locale.ROOT).contains("service_role")) return true;
        String[] parts = key.split("\\.");
        if (parts.length < 2) return false;
        try {
            String claims = new String(Base64.decode(parts[1], Base64.URL_SAFE), StandardCharsets.UTF_8);
            return claims.replaceAll("\\s", "").contains("\"role\":\"service_role\"");
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private String getProjectUrl() {
        String configured = prefs.getSecret(SecurePrefs.K_SUPABASE_URL, "").trim();
        if (configured.isEmpty()) configured = SecurePrefs.BuildConfigSafe.DEFAULT_SUPABASE_URL.trim();
        return configured.endsWith("/") ? configured.substring(0, configured.length() - 1) : configured;
    }

    private String getAnonKey() {
        String configured = prefs.getSecret(SecurePrefs.K_SUPABASE_ANON_KEY, "").trim();
        return configured.isEmpty() ? SecurePrefs.BuildConfigSafe.DEFAULT_SUPABASE_ANON_KEY.trim() : configured;
    }

    private void clearSession() {
        prefs.putSecret(SecurePrefs.K_SUPABASE_ACCESS_TOKEN, "");
        prefs.putSecret(SecurePrefs.K_SUPABASE_REFRESH_TOKEN, "");
        prefs.putSecret(SecurePrefs.K_SUPABASE_PKCE_VERIFIER, "");
        prefs.putLong(SecurePrefs.K_SUPABASE_EXPIRES_AT_MS, 0L);
        prefs.putString(SecurePrefs.K_SUPABASE_USER_ID, "");
        prefs.putString(SecurePrefs.K_SUPABASE_USER_EMAIL, "");
    }

    private static String mapApiError(ApiFailure error) {
        String message = error.getMessage() == null ? "" : error.getMessage().trim();
        String lower = message.toLowerCase(Locale.ROOT);
        if (lower.contains("already registered") || lower.contains("already been registered")
                || lower.contains("user exists") || "user_already_exists".equals(error.code)) {
            return "An account with this email already exists. Sign in instead.";
        }
        if (lower.contains("email not confirmed")) return "Confirm your email from the message we sent, then sign in.";
        if (lower.contains("invalid login credentials")) return "Email or password is incorrect.";
        if (lower.contains("password") && (lower.contains("weak") || lower.contains("short"))) {
            return "Choose a stronger password that meets your Supabase password policy.";
        }
        return message.isEmpty() ? "Supabase request failed (" + error.statusCode + ")." : message;
    }

    private static String usefulMessage(Exception error) {
        String message = error.getMessage();
        if (message == null || message.trim().isEmpty()) return error.getClass().getSimpleName();
        return message;
    }

    private static JSONObject error(JSONObject result, String message) {
        try { result.put("ok", false).put("error", message == null ? "Unknown account error." : message); }
        catch (Exception ignored) {}
        return result;
    }

    private static String firstNonEmpty(String... values) {
        for (String value : values) if (value != null && !value.trim().isEmpty()) return value;
        return "";
    }

    private static String randomUrlSafe(int bytes) {
        byte[] value = new byte[bytes];
        new SecureRandom().nextBytes(value);
        return Base64.encodeToString(value, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
    }

    private static String readAll(InputStream input) throws Exception {
        if (input == null) return "{}";
        try (InputStream stream = input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = stream.read(buffer)) != -1) output.write(buffer, 0, count);
            return output.toString(StandardCharsets.UTF_8.name());
        }
    }
}
