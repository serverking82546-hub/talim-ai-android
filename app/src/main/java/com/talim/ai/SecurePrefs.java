package com.talim.ai;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Local-first encrypted storage using Android Keystore AES-256-GCM.
 * Holds the user's Gemini API key, Google Sign-In + Drive appDataFolder OAuth tokens,
 * consent flags, voice pack config, and assistant preferences. Zero Supabase required.
 */
public class SecurePrefs {
    private static final String TAG = "TalimSecurePrefs";
    private static final String PREFS_NAME = "talim_secure_store_v1";
    private static final String KEY_ALIAS = "talim_ai_master_key_v1";
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int GCM_TAG_BITS = 128;

    public static final String K_GEMINI_KEY = "gemini_api_key";
    public static final String K_GEMINI_MODEL = "gemini_model";

    // Google Sign-In + Drive appDataFolder OAuth 2.0 PKCE tokens
    public static final String K_GOOGLE_CLIENT_ID = "google_oauth_client_id";
    public static final String K_GOOGLE_ACCESS_TOKEN = "google_access_token";
    public static final String K_GOOGLE_REFRESH_TOKEN = "google_refresh_token";
    public static final String K_GOOGLE_EXPIRES_AT_MS = "google_expires_at_ms";
    public static final String K_GOOGLE_USER_ID = "google_user_id";
    public static final String K_GOOGLE_USER_EMAIL = "google_user_email";
    public static final String K_GOOGLE_USER_NAME = "google_user_name";
    public static final String K_GOOGLE_PKCE_VERIFIER = "google_pkce_verifier";

    // Google Cloud / Firebase Auth session & Firestore sync telemetry
    public static final String K_FB_UID = "fb_uid";
    public static final String K_FB_EMAIL = "fb_email";
    public static final String K_FB_NAME = "fb_display_name";
    public static final String K_FB_PHOTO_URL = "fb_photo_url";
    public static final String K_FB_ID_TOKEN = "fb_id_token";
    public static final String K_FB_REFRESH_TOKEN = "fb_refresh_token";
    public static final String K_FB_EXPIRES_AT_MS = "fb_expires_at_ms";
    public static final String K_FB_AUTH_STATE = "fb_auth_state_nonce";
    public static final String K_FB_CREATED_AT = "fb_created_at_iso";
    public static final String K_FB_LAST_SYNC_MS = "fb_last_sync_ms";
    public static final String K_FB_LAST_ERROR = "fb_last_error";
    public static final String K_FB_LAST_STATUS = "fb_last_status";

    // Real Drive backup telemetry
    public static final String K_DRIVE_FILE_ID = "drive_backup_file_id";
    public static final String K_DRIVE_LAST_BACKUP_MS = "drive_last_backup_ms";
    public static final String K_DRIVE_LAST_BACKUP_BYTES = "drive_last_backup_bytes";
    public static final String K_DRIVE_LAST_ERROR = "drive_last_error";
    public static final String K_DRIVE_LAST_STATUS = "drive_last_status"; // Drive Connected | Local Only | Offline | Sync Error
    public static final String K_DRIVE_DIRTY = "drive_backup_dirty";

    // User, voice, consent & UI preferences (100% local-only)
    public static final String K_USER_NAME = "user_name";
    public static final String K_USER_NICKNAME = "user_nickname";
    public static final String K_USER_MEMORIES = "user_memories";
    public static final String K_VOICE_GENDER = "voice_gender";
    public static final String K_VOICE_MUTED = "voice_muted";
    public static final String K_VOICE_PACK_URL = "voice_pack_url";
    public static final String K_VOICE_PACK_MALE_URL = "voice_pack_male_url";
    public static final String K_VOICE_PACK_FEMALE_URL = "voice_pack_female_url";
    public static final String K_ACTIVE_VOICE_PACK = "active_voice_pack";
    public static final String K_WAKE_MODE_ENABLED = "wake_mode_enabled";
    public static final String K_TERMS_ACCEPTED = "terms_accepted";
    public static final String K_TERMS_ACCEPTED_AT_MS = "terms_accepted_at_ms";
    public static final String K_ONBOARDING_COMPLETE = "onboarding_complete_v150";
    public static final String K_ONBOARD_GOOGLE_DONE = "onboard_google_done";
    public static final String K_CAMERA_PERM_REQUESTED = "camera_perm_requested";
    public static final String K_MIC_PERM_REQUESTED = "mic_perm_requested";
    public static final String K_USE_VISION_SCREEN = "use_vision_screen";
    public static final String K_WEB_GROUNDING_MODE = "web_grounding_mode";
    public static final String K_GITHUB_REPO = "github_repo";
    public static final String K_ORB_ACCENT = "orb_accent_hex";

    public static final String DEFAULT_MODEL = "gemini-3.5-flash-lite";

    private final SharedPreferences prefs;

    public SecurePrefs(Context context) {
        this.prefs = context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public void clearFirebaseSession() {
        prefs.edit()
                .remove(K_FB_UID)
                .remove(K_FB_EMAIL)
                .remove(K_FB_NAME)
                .remove(K_FB_PHOTO_URL)
                .remove(K_FB_ID_TOKEN)
                .remove(K_FB_REFRESH_TOKEN)
                .remove(K_FB_EXPIRES_AT_MS)
                .remove(K_FB_AUTH_STATE)
                .putString(K_FB_LAST_STATUS, "Signed Out")
                .putString(K_FB_LAST_ERROR, "")
                .apply();
    }

    public void clearGoogleSession() {
        prefs.edit()
                .remove(K_GOOGLE_ACCESS_TOKEN)
                .remove(K_GOOGLE_REFRESH_TOKEN)
                .remove(K_GOOGLE_EXPIRES_AT_MS)
                .remove(K_GOOGLE_USER_ID)
                .remove(K_GOOGLE_USER_EMAIL)
                .remove(K_GOOGLE_USER_NAME)
                .remove(K_GOOGLE_PKCE_VERIFIER)
                .remove(K_DRIVE_FILE_ID)
                .putString(K_DRIVE_LAST_STATUS, "Local Only")
                .putString(K_DRIVE_LAST_ERROR, "")
                .apply();
    }

    public void putSecret(String key, String value) {
        if (value == null || value.trim().isEmpty()) {
            prefs.edit().remove(key).apply();
            return;
        }
        String trimmed = value.trim();
        try {
            prefs.edit().putString(key, "ENC1:" + encrypt(trimmed)).apply();
        } catch (Exception e) {
            Log.w(TAG, "Keystore encryption fallback for " + key + ": " + e.getMessage());
            prefs.edit().putString(key, "RAW:" + trimmed).apply();
        }
    }

    public String getSecret(String key, String fallback) {
        String stored = prefs.getString(key, null);
        if (stored == null || stored.isEmpty()) return fallback;
        try {
            if (stored.startsWith("ENC1:")) return decrypt(stored.substring(5));
            if (stored.startsWith("RAW:")) return stored.substring(4);
            return stored;
        } catch (Exception e) {
            Log.w(TAG, "Decrypt failed for " + key + ": " + e.getMessage());
            return fallback;
        }
    }

    public void putString(String key, String value) { prefs.edit().putString(key, value == null ? "" : value).apply(); }
    public String getString(String key, String fallback) { return prefs.getString(key, fallback); }
    public void putLong(String key, long value) { prefs.edit().putLong(key, value).apply(); }
    public long getLong(String key, long fallback) { return prefs.getLong(key, fallback); }
    public void putBoolean(String key, boolean value) { prefs.edit().putBoolean(key, value).apply(); }
    public boolean getBoolean(String key, boolean fallback) { return prefs.getBoolean(key, fallback); }

    public String getGeminiApiKey() {
        return getSecret(K_GEMINI_KEY, BuildConfigSafe.DEFAULT_GEMINI_API_KEY).trim();
    }

    public String getGeminiModel() {
        String m = getString(K_GEMINI_MODEL, DEFAULT_MODEL);
        return (m == null || m.trim().isEmpty()) ? DEFAULT_MODEL : m.trim();
    }

    public String getGoogleOAuthClientId() {
        String saved = getSecret(K_GOOGLE_CLIENT_ID, "").trim();
        return saved.isEmpty() ? BuildConfigSafe.DEFAULT_GOOGLE_OAUTH_CLIENT_ID.trim() : saved;
    }

    private SecretKey getOrCreateKey() throws Exception {
        KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) {
            KeyStore.Entry entry = ks.getEntry(KEY_ALIAS, null);
            if (entry instanceof KeyStore.SecretKeyEntry) return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);
        kg.init(new KeyGenParameterSpec.Builder(
                KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build());
        return kg.generateKey();
    }

    private String encrypt(String plaintext) throws Exception {
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
        byte[] iv = cipher.getIV();
        byte[] ct = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        byte[] out = new byte[1 + iv.length + ct.length];
        out[0] = (byte) iv.length;
        System.arraycopy(iv, 0, out, 1, iv.length);
        System.arraycopy(ct, 0, out, 1 + iv.length, ct.length);
        return Base64.encodeToString(out, Base64.NO_WRAP);
    }

    private String decrypt(String encoded) throws Exception {
        byte[] combined = Base64.decode(encoded, Base64.NO_WRAP);
        int ivLen = combined[0] & 0xFF;
        byte[] iv = new byte[ivLen];
        byte[] ct = new byte[combined.length - 1 - ivLen];
        System.arraycopy(combined, 1, iv, 0, ivLen);
        System.arraycopy(combined, 1 + ivLen, ct, 0, ct.length);
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(GCM_TAG_BITS, iv));
        return new String(cipher.doFinal(ct), StandardCharsets.UTF_8);
    }

    static final class BuildConfigSafe {
        static final String DEFAULT_GOOGLE_OAUTH_CLIENT_ID = readField("DEFAULT_GOOGLE_OAUTH_CLIENT_ID");
        static final String DEFAULT_GEMINI_API_KEY = readField("DEFAULT_GEMINI_API_KEY");
        private static String readField(String name) {
            try {
                Object v = Class.forName("com.talim.ai.BuildConfig").getField(name).get(null);
                return v instanceof String ? (String) v : "";
            } catch (Throwable ignored) { return ""; }
        }
    }
}
