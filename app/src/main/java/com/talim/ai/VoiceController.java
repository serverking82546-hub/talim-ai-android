package com.talim.ai;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;

import java.util.ArrayList;
import java.util.Locale;
import java.util.UUID;

/**
 * Reliable native Android SpeechRecognizer + TextToSpeech controller with
 * Hindi/English/Hinglish voice selection and male/female pitch & rate tuning.
 */
public class VoiceController {
    private static final String TAG = "TalimVoice";

    public interface ListenCallback {
        void onReady();
        void onPartial(String text);
        void onResult(String text);
        void onError(String message);
    }

    private final Context context;
    private final SecurePrefs prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private TextToSpeech tts;
    private boolean ttsReady = false;
    private boolean speaking = false;
    private SpeechRecognizer recognizer;

    public VoiceController(Context context, SecurePrefs prefs) {
        this.context = context.getApplicationContext();
        this.prefs = prefs;
        initTts();
    }

    private void initTts() {
        try {
            tts = new TextToSpeech(context, status -> {
                if (status == TextToSpeech.SUCCESS) {
                    ttsReady = true;
                    Locale hiIn = new Locale("hi", "IN");
                    int res = tts.setLanguage(hiIn);
                    if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                        tts.setLanguage(new Locale("en", "IN"));
                    }
                    tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                        @Override public void onStart(String utteranceId) { speaking = true; }
                        @Override public void onDone(String utteranceId) { speaking = false; }
                        @Override public void onError(String utteranceId) { speaking = false; }
                    });
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "TTS init failed: " + t.getMessage());
        }
    }

    public boolean isSpeaking() {
        return speaking;
    }

    public void speak(String text) {
        if (text == null || text.trim().isEmpty()) return;
        String clean = text.replaceAll("[*#_`]", "").trim();
        mainHandler.post(() -> {
            if (!ttsReady || tts == null) return;
            String gender = prefs.getString(SecurePrefs.K_VOICE_GENDER, "male");
            if ("female".equalsIgnoreCase(gender)) {
                tts.setPitch(1.16f);
                tts.setSpeechRate(1.04f);
            } else {
                tts.setPitch(0.88f);
                tts.setSpeechRate(1.00f);
            }
            speaking = true;
            tts.speak(clean, TextToSpeech.QUEUE_FLUSH, null, UUID.randomUUID().toString());
        });
    }

    public void stopSpeaking() {
        speaking = false;
        mainHandler.post(() -> {
            if (tts != null) tts.stop();
        });
    }

    public void startListening(ListenCallback callback) {
        mainHandler.post(() -> {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                if (callback != null) callback.onError("Speech recognition available nahi hai.");
                return;
            }
            stopSpeaking();
            stopListeningInternal();
            try {
                recognizer = SpeechRecognizer.createSpeechRecognizer(context);
                recognizer.setRecognitionListener(new RecognitionListener() {
                    @Override public void onReadyForSpeech(Bundle params) {
                        if (callback != null) callback.onReady();
                    }
                    @Override public void onBeginningOfSpeech() {}
                    @Override public void onRmsChanged(float rmsdB) {}
                    @Override public void onBufferReceived(byte[] buffer) {}
                    @Override public void onEndOfSpeech() {}
                    @Override public void onError(int error) {
                        if (callback != null) callback.onError(mapError(error));
                    }
                    @Override public void onResults(Bundle results) {
                        ArrayList<String> list = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                        String best = (list != null && !list.isEmpty()) ? list.get(0) : "";
                        if (!best.trim().isEmpty()) {
                            if (callback != null) callback.onResult(best.trim());
                        } else if (callback != null) {
                            callback.onError("Kuch sunai nahi diya.");
                        }
                    }
                    @Override public void onPartialResults(Bundle partialResults) {
                        ArrayList<String> list = partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                        if (list != null && !list.isEmpty() && callback != null) {
                            callback.onPartial(list.get(0));
                        }
                    }
                    @Override public void onEvent(int eventType, Bundle params) {}
                });

                Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
                intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
                intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN");
                intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN");
                intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
                intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
                recognizer.startListening(intent);
            } catch (Throwable t) {
                if (callback != null) callback.onError("Mic start failed: " + t.getMessage());
            }
        });
    }

    public void stopListening() {
        mainHandler.post(this::stopListeningInternal);
    }

    private void stopListeningInternal() {
        if (recognizer != null) {
            try {
                recognizer.stopListening();
                recognizer.cancel();
                recognizer.destroy();
            } catch (Throwable ignored) {}
            recognizer = null;
        }
    }

    private static String mapError(int code) {
        switch (code) {
            case SpeechRecognizer.ERROR_AUDIO: return "Audio recording error";
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS: return "Microphone permission chahiye";
            case SpeechRecognizer.ERROR_NETWORK:
            case SpeechRecognizer.ERROR_NETWORK_TIMEOUT: return "Network error while listening";
            case SpeechRecognizer.ERROR_NO_MATCH: return "Samajh nahi aaya — phir bolo";
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT: return "Timeout — phir tap karo";
            default: return "Mic error (" + code + ")";
        }
    }

    public void release() {
        stopListening();
        if (tts != null) {
            try { tts.stop(); tts.shutdown(); } catch (Throwable ignored) {}
            tts = null;
        }
    }
}
