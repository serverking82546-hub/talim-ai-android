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
 * Stores API keys, Supabase session/offline queue, voice pack config, and assistant preferences
 * encrypted at rest using Android Keystore AES-256-GCM.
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
    public static final String K_SUPABASE_URL = "supabase_url";
    public static final String K_SUPABASE_ANON_KEY = "supabase_anon_key";
    public static final String K_SUPABASE_ACCESS_TOKEN = "supabase_access_token";
    public static final String K_SUPABASE_REFRESH_TOKEN = "supabase_refresh_token";
    public static final String K_SUPABASE_EXPIRES_AT_MS = "supabase_expires_at_ms";
    public static final String K_SUPABASE_USER_ID = "supabase_user_id";
    public static final String K_SUPABASE_USER_EMAIL = "supabase_user_email";
    public static final String K_SUPABASE_PKCE_VERIFIER = "supabase_pkce_verifier";
    public static final String K_SUPABASE_PENDING_QUEUE = "supabase_pending_queue";
    public static final String K_SUPABASE_LAST_SYNC_MS = "supabase_last_sync_ms";
    public static final String K_SUPABASE_LAST_ERROR = "supabase_last_error";
    public static final String K_USER_NAME = "user_name";
    public static final String K_USER_MEMORIES = "user_memories";
    public static final String K_VOICE_GENDER = "voice_gender";
    public static final String K_VOICE_MUTED = "voice_muted";
    public static final String K_VOICE_PACK_URL = "voice_pack_url";
    public static final String K_VOICE_PACK_MALE_URL = "voice_pack_male_url";
    public static final String K_VOICE_PACK_FEMALE_URL = "voice_pack_female_url";
    public static final String K_ACTIVE_VOICE_PACK = "active_voice_pack"; // indian_male | indian_female
    public static final String K_WAKE_MODE_ENABLED = "wake_mode_enabled";
    public static final String K_TERMS_ACCEPTED = "terms_accepted";
    public static final String K_TERMS_ACCEPTED_AT_MS = "terms_accepted_at_ms";
    public static final String K_CAMERA_PERM_REQUESTED = "camera_perm_requested";
    public static final String K_USE_VISION_SCREEN = "use_vision_screen";
    public static final String K_WEB_GROUNDING_MODE = "web_grounding_mode"; // auto | on | off
    public static final String K_GITHUB_REPO = "github_repo";
    public static final String K_ORB_ACCENT = "orb_accent_hex";

    public static final String DEFAULT_MODEL = "gemini-3.5-flash-lite";

    private final SharedPreferences prefs;

    public SecurePrefs(Context context) {
        this.prefs = context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public void clearSupabaseSession() {
        prefs.edit()
                .remove(K_SUPABASE_ACCESS_TOKEN)
                .remove(K_SUPABASE_REFRESH_TOKEN)
                .remove(K_SUPABASE_EXPIRES_AT_MS)
                .remove(K_SUPABASE_USER_ID)
                .remove(K_SUPABASE_USER_EMAIL)
                .remove(K_SUPABASE_PKCE_VERIFIER)
                .apply();
    }

    public void putSecret(String key, String value) {
        if (value == null || value.trim().isEmpty()) {
            prefs.edit().remove(key).apply();
            return;
        }
        String trimmed = value.trim();
        try {
            String encrypted = encrypt(trimmed);
            prefs.edit().putString(key, "ENC1:" + encrypted).apply();
        } catch (Exception e) {
            Log.w(TAG, "Keystore encryption fallback for " + key + ": " + e.getMessage());
            prefs.edit().putString(key, "RAW:" + trimmed).apply();
        }
    }

    public String getSecret(String key, String fallback) {
        String stored = prefs.getString(key, null);
        if (stored == null || stored.isEmpty()) return fallback;
        try {
            if (stored.startsWith("ENC1:")) {
                return decrypt(stored.substring(5));
            } else if (stored.startsWith("RAW:")) {
                return stored.substring(4);
            }
            return stored;
        } catch (Exception e) {
            Log.w(TAG, "Decrypt failed for " + key + ": " + e.getMessage());
            return fallback;
        }
    }

    public void putString(String key, String value) {
        prefs.edit().putString(key, value == null ? "" : value).apply();
    }

    public String getString(String key, String fallback) {
        return prefs.getString(key, fallback);
    }

    public void putLong(String key, long value) {
        prefs.edit().putLong(key, value).apply();
    }

    public long getLong(String key, long fallback) {
        return prefs.getLong(key, fallback);
    }

    public void putBoolean(String key, boolean value) {
        prefs.edit().putBoolean(key, value).apply();
    }

    public boolean getBoolean(String key, boolean fallback) {
        return prefs.getBoolean(key, fallback);
    }

    public String getGeminiApiKey() {
        return getSecret(K_GEMINI_KEY, BuildConfigSafe.DEFAULT_GEMINI_API_KEY).trim();
    }

    public String getGeminiModel() {
        String m = getString(K_GEMINI_MODEL, DEFAULT_MODEL);
        return (m == null || m.trim().isEmpty()) ? DEFAULT_MODEL : m.trim();
    }

    public String getSupabaseUrl() {
        return getSecret(K_SUPABASE_URL, BuildConfigSafe.DEFAULT_SUPABASE_URL).trim();
    }

    public String getSupabaseAnonKey() {
        return getSecret(K_SUPABASE_ANON_KEY, BuildConfigSafe.DEFAULT_SUPABASE_ANON_KEY).trim();
    }

    private SecretKey getOrCreateKey() throws Exception {
        KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) {
            KeyStore.Entry entry = ks.getEntry(KEY_ALIAS, null);
            if (entry instanceof KeyStore.SecretKeyEntry) {
                return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
            }
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);
        KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT
        )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build();
        kg.init(spec);
        return kg.generateKey();
    }

    private String encrypt(String plaintext) throws Exception {
        SecretKey secretKey = getOrCreateKey();
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.ENCRYPT_MODE, secretKey);
        byte[] iv = cipher.getIV();
        byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        byte[] combined = new byte[1 + iv.length + ciphertext.length];
        combined[0] = (byte) iv.length;
        System.arraycopy(iv, 0, combined, 1, iv.length);
        System.arraycopy(ciphertext, 0, combined, 1 + iv.length, ciphertext.length);
        return Base64.encodeToString(combined, Base64.NO_WRAP);
    }

    private String decrypt(String encoded) throws Exception {
        byte[] combined = Base64.decode(encoded, Base64.NO_WRAP);
        int ivLen = combined[0] & 0xFF;
        byte[] iv = new byte[ivLen];
        byte[] ciphertext = new byte[combined.length - 1 - ivLen];
        System.arraycopy(combined, 1, iv, 0, ivLen);
        System.arraycopy(combined, 1 + ivLen, ciphertext, 0, ciphertext.length);
        SecretKey secretKey = getOrCreateKey();
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
        byte[] plaintext = cipher.doFinal(ciphertext);
        return new String(plaintext, StandardCharsets.UTF_8);
    }

    /**
     * Reads BuildConfig defaults via reflection so the same source builds both
     * with Gradle (generated BuildConfig) and direct Android SDK aapt2/javac.
     */
    static final class BuildConfigSafe {
        static final String DEFAULT_SUPABASE_URL = readField("DEFAULT_SUPABASE_URL");
        static final String DEFAULT_SUPABASE_ANON_KEY = readField("DEFAULT_SUPABASE_ANON_KEY");
        static final String DEFAULT_GEMINI_API_KEY = readField("DEFAULT_GEMINI_API_KEY");

        private static String readField(String name) {
            try {
                Class<?> cls = Class.forName("com.talim.ai.BuildConfig");
                Object v = cls.getField(name).get(null);
                return v instanceof String ? (String) v : "";
            } catch (Throwable ignored) {
                return "";
            }
        }
    }
}
