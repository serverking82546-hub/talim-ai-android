package com.talim.ai;

import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Upgraded native voice engine:
 * 1. Prefers verified local offline voice pack clip (MediaPlayer) when SHA-256 valid.
 * 2. Falls back to native Android TextToSpeech (Hindi hi-IN / English en-IN voices).
 * 3. Signals fallback_web_tts to WebView only if native playback/TTS is unavailable.
 * 4. Exposes synced Mute, Pause, Resume, Stop playback state across UI & notification bar.
 */
public class VoiceController {
    private static final String TAG = "TalimVoice";

    public interface ListenCallback {
        void onReady();
        void onPartial(String text);
        void onResult(String text);
        void onError(String message);
    }

    public interface PlaybackStateListener {
        void onPlaybackChanged(JSONObject stateJson);
    }

    private final Context context;
    private final SecurePrefs prefs;
    private final VoicePackManager voicePack;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private TextToSpeech tts;
    private volatile String ttsState = "INITIALIZING"; // INITIALIZING | READY | FAILED | UNSUPPORTED
    private volatile int hiVoiceCount = 0;
    private volatile int enVoiceCount = 0;
    private volatile String playbackState = "idle"; // idle | playing | paused | muted | fallback_web_tts
    private volatile String activeSource = "none"; // voice_pack | android_tts | none
    private volatile boolean muted = false;
    private volatile String lastText = "";
    private volatile boolean speaking = false;

    private MediaPlayer mediaPlayer;
    private SpeechRecognizer recognizer;
    private PlaybackStateListener stateListener;
    private final Map<String, CountDownLatch> synthLatches = new HashMap<>();
    private final Map<String, Boolean> synthResults = new HashMap<>();

    public VoiceController(Context context, SecurePrefs prefs, VoicePackManager voicePack) {
        this.context = context.getApplicationContext();
        this.prefs = prefs;
        this.voicePack = voicePack;
        this.muted = prefs.getBoolean(SecurePrefs.K_VOICE_MUTED, false);
        initTts();
    }

    public void setPlaybackStateListener(PlaybackStateListener listener) {
        this.stateListener = listener;
        emitPlaybackState();
    }

    private void initTts() {
        try {
            tts = new TextToSpeech(context, status -> {
                if (status == TextToSpeech.SUCCESS && tts != null) {
                    Locale hiIn = new Locale("hi", "IN");
                    int res = tts.setLanguage(hiIn);
                    if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                        int enRes = tts.setLanguage(new Locale("en", "IN"));
                        if (enRes == TextToSpeech.LANG_MISSING_DATA || enRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                            tts.setLanguage(Locale.US);
                        }
                    }
                    scanVoices();
                    ttsState = "READY";
                    tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                        @Override public void onStart(String utteranceId) {
                            if (synthLatches.containsKey(utteranceId)) return;
                            speaking = true;
                            activeSource = "android_tts";
                            playbackState = "playing";
                            emitPlaybackState();
                        }
                        @Override public void onDone(String utteranceId) {
                            CountDownLatch l = synthLatches.remove(utteranceId);
                            if (l != null) {
                                synthResults.put(utteranceId, true);
                                l.countDown();
                                return;
                            }
                            speaking = false;
                            if (!"paused".equals(playbackState)) {
                                playbackState = muted ? "muted" : "idle";
                                activeSource = "none";
                            }
                            emitPlaybackState();
                        }
                        @Override public void onError(String utteranceId) {
                            CountDownLatch l = synthLatches.remove(utteranceId);
                            if (l != null) {
                                synthResults.put(utteranceId, false);
                                l.countDown();
                                return;
                            }
                            speaking = false;
                            playbackState = muted ? "muted" : "idle";
                            activeSource = "none";
                            emitPlaybackState();
                        }
                    });
                } else {
                    ttsState = "FAILED";
                }
                emitPlaybackState();
            });
        } catch (Throwable t) {
            Log.w(TAG, "TTS init failed: " + t.getMessage());
            ttsState = "UNSUPPORTED";
        }
    }

    private void scanVoices() {
        int hi = 0, en = 0;
        try {
            if (tts != null) {
                Set<Voice> voices = tts.getVoices();
                if (voices != null) {
                    for (Voice v : voices) {
                        if (v.getLocale() == null) continue;
                        String lang = v.getLocale().getLanguage().toLowerCase(Locale.ROOT);
                        if (lang.equals("hi")) hi++;
                        if (lang.equals("en")) en++;
                    }
                }
            }
        } catch (Throwable ignored) {}
        hiVoiceCount = hi;
        enVoiceCount = en;
    }

    public boolean isSpeaking() { return speaking; }
    public boolean isMuted() { return muted; }
    public String getTtsState() { return ttsState; }

    public JSONObject getVoiceStatusJson() {
        JSONObject j = new JSONObject();
        try {
            if ("READY".equals(ttsState)) scanVoices();
            j.put("ttsState", ttsState);
            j.put("hiVoiceCount", hiVoiceCount);
            j.put("enVoiceCount", enVoiceCount);
            j.put("playbackState", muted ? "muted" : playbackState);
            j.put("muted", muted);
            j.put("speaking", speaking);
            j.put("activeSource", activeSource);
            j.put("gender", prefs.getString(SecurePrefs.K_VOICE_GENDER, "male"));
            if (voicePack != null) {
                j.put("pack", voicePack.verifyIntegrity());
            }
        } catch (Exception ignored) {}
        return j;
    }

    private void emitPlaybackState() {
        PlaybackStateListener l = stateListener;
        if (l != null) {
            l.onPlaybackChanged(getVoiceStatusJson());
        }
    }

    public void setMuted(boolean m) {
        muted = m;
        prefs.putBoolean(SecurePrefs.K_VOICE_MUTED, m);
        if (m) {
            stopSpeakingInternal();
            playbackState = "muted";
        } else if ("muted".equals(playbackState)) {
            playbackState = "idle";
        }
        emitPlaybackState();
    }

    public void pausePlayback() {
        mainHandler.post(() -> {
            if (mediaPlayer != null && mediaPlayer.isPlaying()) {
                mediaPlayer.pause();
                speaking = false;
                playbackState = "paused";
                emitPlaybackState();
                return;
            }
            if (tts != null && speaking) {
                tts.stop();
                speaking = false;
                playbackState = "paused";
                emitPlaybackState();
            }
        });
    }

    public void resumePlayback() {
        mainHandler.post(() -> {
            if (muted) {
                setMuted(false);
            }
            if (mediaPlayer != null && "paused".equals(playbackState)) {
                try {
                    mediaPlayer.start();
                    speaking = true;
                    activeSource = "voice_pack";
                    playbackState = "playing";
                    emitPlaybackState();
                    return;
                } catch (Throwable ignored) {}
            }
            if ("paused".equals(playbackState) && lastText != null && !lastText.isEmpty()) {
                speak(lastText);
            }
        });
    }

    public void speak(String text) {
        if (text == null || text.trim().isEmpty()) return;
        String clean = text.replaceAll("[*#_`]", "").trim();
        lastText = clean;
        if (muted) {
            playbackState = "muted";
            emitPlaybackState();
            return;
        }

        mainHandler.post(() -> {
            stopSpeakingInternal();

            // Priority 1: Verified downloaded / cached local voice pack clip
            if (voicePack != null) {
                File clip = voicePack.getVerifiedClipForText(clean);
                if (clip != null && playAudioFile(clip)) {
                    return;
                }
            }

            // Priority 2: Native Android TextToSpeech (Hindi/English)
            if ("READY".equals(ttsState) && tts != null) {
                String gender = prefs.getString(SecurePrefs.K_VOICE_GENDER, "male");
                tts.setPitch("female".equalsIgnoreCase(gender) ? 1.16f : 0.88f);
                tts.setSpeechRate("female".equalsIgnoreCase(gender) ? 1.04f : 1.00f);
                speaking = true;
                activeSource = "android_tts";
                playbackState = "playing";
                emitPlaybackState();
                tts.speak(clean, TextToSpeech.QUEUE_FLUSH, null, UUID.randomUUID().toString());
                return;
            }

            // Priority 3: Signal WebView fallback only when native pack + TTS are unavailable
            speaking = false;
            activeSource = "none";
            playbackState = "fallback_web_tts";
            emitPlaybackState();
        });
    }

    private boolean playAudioFile(File file) {
        try {
            releaseMediaPlayer();
            mediaPlayer = new MediaPlayer();
            mediaPlayer.setAudioAttributes(new AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .build());
            mediaPlayer.setDataSource(file.getAbsolutePath());
            mediaPlayer.setOnCompletionListener(mp -> {
                speaking = false;
                activeSource = "none";
                playbackState = muted ? "muted" : "idle";
                releaseMediaPlayer();
                emitPlaybackState();
            });
            mediaPlayer.setOnErrorListener((mp, what, extra) -> {
                Log.w(TAG, "MediaPlayer error " + what + "/" + extra);
                releaseMediaPlayer();
                return false;
            });
            mediaPlayer.prepare();
            mediaPlayer.start();
            speaking = true;
            activeSource = "voice_pack";
            playbackState = "playing";
            emitPlaybackState();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Offline clip playback failed, falling back to TTS: " + t.getMessage());
            releaseMediaPlayer();
            return false;
        }
    }

    /**
     * Synthesizes a phrase to a local WAV file via native Android TextToSpeech
     * so VoicePackManager can build a SHA-256 verified offline voice pack.
     */
    public boolean synthesizePhraseToFileSync(String phrase, File outFile, long timeoutMs) {
        if (!"READY".equals(ttsState) || tts == null) {
            // Wait up to 3s for TTS init
            long deadline = System.currentTimeMillis() + 3000;
            while (!"READY".equals(ttsState) && !"FAILED".equals(ttsState)
                    && !"UNSUPPORTED".equals(ttsState) && System.currentTimeMillis() < deadline) {
                try { Thread.sleep(150); } catch (InterruptedException ignored) { break; }
            }
        }
        if (!"READY".equals(ttsState) || tts == null) return false;

        String id = "pack_" + UUID.randomUUID();
        CountDownLatch latch = new CountDownLatch(1);
        synthLatches.put(id, latch);
        synthResults.remove(id);

        AtomicBoolean started = new AtomicBoolean(false);
        mainHandler.post(() -> {
            try {
                int r = tts.synthesizeToFile(phrase, new Bundle(), outFile, id);
                started.set(r == TextToSpeech.SUCCESS);
                if (!started.get()) {
                    synthLatches.remove(id);
                    latch.countDown();
                }
            } catch (Throwable t) {
                synthLatches.remove(id);
                latch.countDown();
            }
        });

        try {
            boolean done = latch.await(timeoutMs, TimeUnit.MILLISECONDS);
            Boolean ok = synthResults.remove(id);
            return done && started.get() && Boolean.TRUE.equals(ok) && outFile.exists() && outFile.length() > 0;
        } catch (InterruptedException ignored) {
            synthLatches.remove(id);
            return false;
        }
    }

    public void stopSpeaking() {
        mainHandler.post(() -> {
            stopSpeakingInternal();
            playbackState = muted ? "muted" : "idle";
            activeSource = "none";
            emitPlaybackState();
        });
    }

    private void stopSpeakingInternal() {
        speaking = false;
        releaseMediaPlayer();
        if (tts != null) {
            try { tts.stop(); } catch (Throwable ignored) {}
        }
    }

    private void releaseMediaPlayer() {
        if (mediaPlayer != null) {
            try {
                if (mediaPlayer.isPlaying()) mediaPlayer.stop();
                mediaPlayer.release();
            } catch (Throwable ignored) {}
            mediaPlayer = null;
        }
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
                    @Override public void onReadyForSpeech(Bundle params) { if (callback != null) callback.onReady(); }
                    @Override public void onBeginningOfSpeech() {}
                    @Override public void onRmsChanged(float rmsdB) {}
                    @Override public void onBufferReceived(byte[] buffer) {}
                    @Override public void onEndOfSpeech() {}
                    @Override public void onError(int error) { if (callback != null) callback.onError(mapError(error)); }
                    @Override public void onResults(Bundle results) {
                        ArrayList<String> list = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                        String best = (list != null && !list.isEmpty()) ? list.get(0) : "";
                        if (!best.trim().isEmpty()) {
                            if (callback != null) callback.onResult(best.trim());
                        } else if (callback != null) callback.onError("Kuch sunai nahi diya.");
                    }
                    @Override public void onPartialResults(Bundle partialResults) {
                        ArrayList<String> list = partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                        if (list != null && !list.isEmpty() && callback != null) callback.onPartial(list.get(0));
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

    public void stopListening() { mainHandler.post(this::stopListeningInternal); }

    private void stopListeningInternal() {
        if (recognizer != null) {
            try { recognizer.stopListening(); recognizer.cancel(); recognizer.destroy(); } catch (Throwable ignored) {}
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
        releaseMediaPlayer();
        if (tts != null) {
            try { tts.stop(); tts.shutdown(); } catch (Throwable ignored) {}
            tts = null;
        }
    }
}
