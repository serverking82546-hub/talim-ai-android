package com.talim.ai;

import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;

/**
 * Offline Speech Recognition helper for Talim AI v1.9.0:
 * - Detects real network connectivity (Wi-Fi / cellular / ethernet).
 * - On Android 12+ (API 31+), checks SpeechRecognizer.isOnDeviceRecognitionAvailable() and creates
 *   an on-device SpeechRecognizer when offline or preferred.
 * - Sets RecognizerIntent.EXTRA_PREFER_OFFLINE on offline sessions.
 * - Checks optional local Vosk model folders (filesDir/vosk-model-hi, filesDir/vosk-model-en)
 *   honestly without pretending an unbundled native library is embedded.
 */
public final class OfflineSpeechEngine {
    private static final String TAG = "TalimOfflineSpeech";

    private OfflineSpeechEngine() {}

    public static boolean isInternetAvailable(Context context) {
        if (context == null) return false;
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network net = cm.getActiveNetwork();
            if (net == null) return false;
            NetworkCapabilities nc = cm.getNetworkCapabilities(net);
            if (nc == null) return false;
            return nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    && (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                    || nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET));
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isOnDeviceRecognitionAvailable(Context context) {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false;
        try {
            return SpeechRecognizer.isOnDeviceRecognitionAvailable(context);
        } catch (Throwable t) {
            Log.w(TAG, "isOnDeviceRecognitionAvailable check failed: " + t.getMessage());
            return false;
        }
    }

    public static boolean isLocalVoskModelPresent(Context context) {
        if (context == null) return false;
        File dir = context.getFilesDir();
        if (dir == null) return false;
        File hi = new File(dir, "vosk-model-hi");
        File en = new File(dir, "vosk-model-en");
        return (hi.isDirectory() && hi.list() != null && hi.list().length > 0)
                || (en.isDirectory() && en.list() != null && en.list().length > 0);
    }

    /** Creates the best available SpeechRecognizer, preferring on-device recognition when offline. */
    public static SpeechRecognizer createBestRecognizer(Context context, boolean preferOffline) {
        boolean online = isInternetAvailable(context);
        boolean useOnDevice = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                && isOnDeviceRecognitionAvailable(context)
                && (preferOffline || !online);
        if (useOnDevice) {
            try {
                Log.i(TAG, "Using Android on-device SpeechRecognizer (offline-capable)");
                return SpeechRecognizer.createOnDeviceSpeechRecognizer(context);
            } catch (Throwable t) {
                Log.w(TAG, "createOnDeviceSpeechRecognizer failed, falling back: " + t.getMessage());
            }
        }
        return SpeechRecognizer.createSpeechRecognizer(context);
    }

    /** Configures speech intent for Hindi/Hinglish/English with EXTRA_PREFER_OFFLINE when offline. */
    public static void applyOfflineExtras(Context context, Intent intent, boolean preferOffline) {
        if (intent == null) return;
        boolean online = isInternetAvailable(context);
        if (preferOffline || !online) {
            intent.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true);
        }
    }

    public static JSONObject getStatusJson(Context context) {
        JSONObject j = new JSONObject();
        try {
            boolean online = isInternetAvailable(context);
            boolean srAvailable = SpeechRecognizer.isRecognitionAvailable(context);
            boolean onDevice = isOnDeviceRecognitionAvailable(context);
            boolean voskPresent = isLocalVoskModelPresent(context);
            String engineLabel;
            String note;
            if (onDevice) {
                engineLabel = "Android On-Device SpeechRecognizer";
                note = online
                        ? "Online + On-Device offline speech ready."
                        : "Offline mode active — using Android On-Device SpeechRecognizer.";
            } else if (voskPresent) {
                engineLabel = "Local Vosk Model Detected (external hook needed)";
                note = "Model files found in filesDir/, but embedded Vosk native .so is not bundled in this zero-dep APK.";
            } else if (srAvailable) {
                engineLabel = "Standard SpeechRecognizer (Cloud / Prefer-Offline)";
                note = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                        ? "On-device speech pack not installed yet. Download Hindi/English offline speech pack in Settings -> Voice Input."
                        : "Android 11 or lower: EXTRA_PREFER_OFFLINE enabled when offline; offline accuracy depends on installed Google speech pack.";
            } else {
                engineLabel = "Unavailable";
                note = "No SpeechRecognition service found on device.";
            }
            j.put("online", online)
             .put("speechRecognizerAvailable", srAvailable)
             .put("onDeviceAvailable", onDevice)
             .put("voskModelPresent", voskPresent)
             .put("engineLabel", engineLabel)
             .put("offlineNote", note);
        } catch (Exception ignored) {}
        return j;
    }
}
