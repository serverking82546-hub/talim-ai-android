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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Upgraded Voice Engine:
 * 1. Dual Indian Male / Indian Female voice selection (verified pack in filesDir/voices/ first,
 *    then best matching hi-IN / en-IN Android TextToSpeech voice, then WebView fallback signal).
 * 2. Full "Talim" wake-word & continuous session state machine:
 *    - STANDBY -> phonetic/Hinglish/Devanagari "Talim" -> ACTIVE_SESSION (handles inline commands too!)
 *    - Stays active across multi-turn commands without repeated mic taps.
 *    - Exits back to STANDBY only on explicit dismiss ("ab tum ja sakte ho" / "tum ja sakte ho").
 *    - Automatically pauses/ducks SpeechRecognizer while TTS/voice-pack is speaking to prevent echo loops.
 */
public class VoiceController {
    private static final String TAG = "TalimVoice";

    public static final String SESSION_STANDBY = "STANDBY";
    public static final String SESSION_ACTIVE = "ACTIVE_SESSION";

    private static final Pattern WAKE_PATTERN = Pattern.compile(
            "(?:^|\\s)(?:hey\\s+|ok\\s+|hello\\s+|sun\\s+|suno\\s+|हे\\s+|ओके\\s+|सुनो\\s+)?"
                    + "(talim|taleem|taalim|taaleem|talem|taliem|talin|tarim|talimm|तालीम|तलीम|तालम)"
                    + "(?:\\s+ai)?(?:[\\s,.:!?।]+(.*))?$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final String[] DISMISS_PHRASES = {
            "ab tum ja sakte ho", "tum ja sakte ho", "ab ja sakte ho", "ja sakte ho",
            "bye talim", "goodbye talim", "so jao", "sleep mode", "standby mode",
            "band ho jao", "ab band ho", "अब तुम जा सकते हो", "तुम जा सकते हो", "अब जा सकते हो"
    };

    public interface ListenCallback {
        void onReady();
        void onPartial(String text);
        void onResult(String text);
        void onError(String message);
    }

    public interface SessionCommandListener {
        void onWakeStateChanged(String sessionState, boolean wakeEnabled);
        void onCommandReady(String commandText, boolean fromWakeInline);
        void onDismissed();
    }

    public interface PlaybackStateListener {
        void onPlaybackChanged(JSONObject stateJson);
    }

    public static class WakeParseResult {
        public final boolean matched;
        public final String inlineCommand;
        WakeParseResult(boolean matched, String inlineCommand) {
            this.matched = matched;
            this.inlineCommand = inlineCommand == null ? "" : inlineCommand.trim();
        }
    }

    private final Context context;
    private final SecurePrefs prefs;
    private final VoicePackManager voicePack;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private TextToSpeech tts;
    private volatile String ttsState = "INITIALIZING";
    private volatile int hiVoiceCount = 0;
    private volatile int enVoiceCount = 0;
    private volatile String playbackState = "idle";
    private volatile String activeSource = "none";
    private volatile boolean muted = false;
    private volatile String lastText = "";
    private volatile boolean speaking = false;

    private volatile boolean wakeModeEnabled = false;
    private volatile String sessionState = SESSION_STANDBY;
    private volatile boolean duckingForSpeech = false;
    private Runnable restartWakeRunnable;

    private MediaPlayer mediaPlayer;
    private SpeechRecognizer recognizer;
    private PlaybackStateListener stateListener;
    private SessionCommandListener sessionListener;
    private final Map<String, CountDownLatch> synthLatches = new HashMap<>();
    private final Map<String, Boolean> synthResults = new HashMap<>();

    public VoiceController(Context context, SecurePrefs prefs, VoicePackManager voicePack) {
        this.context = context.getApplicationContext();
        this.prefs = prefs;
        this.voicePack = voicePack;
        this.muted = prefs.getBoolean(SecurePrefs.K_VOICE_MUTED, false);
        initTts();
    }

    public static WakeParseResult parseWakeWord(String raw) {
        if (raw == null || raw.trim().isEmpty()) return new WakeParseResult(false, "");
        Matcher m = WAKE_PATTERN.matcher(raw.trim());
        if (m.find()) {
            String trailing = m.group(2);
            return new WakeParseResult(true, trailing == null ? "" : trailing.trim());
        }
        return new WakeParseResult(false, "");
    }

    public static boolean isDismissCommand(String raw) {
        if (raw == null || raw.trim().isEmpty()) return false;
        String low = raw.toLowerCase(Locale.ROOT).replaceAll("[.!?।,]+", " ").replaceAll("\\s+", " ").trim();
        for (String d : DISMISS_PHRASES) {
            if (low.contains(d)) return true;
        }
        return false;
    }

    public void setPlaybackStateListener(PlaybackStateListener listener) {
        this.stateListener = listener;
        emitPlaybackState();
    }

    public void setSessionCommandListener(SessionCommandListener listener) {
        this.sessionListener = listener;
    }

    public String getSessionState() { return sessionState; }
    public boolean isWakeModeEnabled() { return wakeModeEnabled; }

    public void setWakeModeEnabled(boolean enabled) {
        wakeModeEnabled = enabled;
        prefs.putBoolean(SecurePrefs.K_WAKE_MODE_ENABLED, enabled);
        if (!enabled) {
            sessionState = SESSION_STANDBY;
            cancelPendingWakeRestart();
            stopListening();
            emitWakeState();
            return;
        }
        sessionState = SESSION_STANDBY;
        emitWakeState();
        startWakeLoopTick();
    }

    public void forceExitActiveSession() {
        sessionState = SESSION_STANDBY;
        emitWakeState();
    }

    private void emitWakeState() {
        SessionCommandListener l = sessionListener;
        if (l != null) l.onWakeStateChanged(sessionState, wakeModeEnabled);
        emitPlaybackState();
    }

    private void cancelPendingWakeRestart() {
        if (restartWakeRunnable != null) {
            mainHandler.removeCallbacks(restartWakeRunnable);
            restartWakeRunnable = null;
        }
    }

    private void scheduleWakeRestart(long delayMs) {
        cancelPendingWakeRestart();
        if (!wakeModeEnabled || duckingForSpeech || speaking) return;
        restartWakeRunnable = this::startWakeLoopTick;
        mainHandler.postDelayed(restartWakeRunnable, delayMs);
    }

    private void startWakeLoopTick() {
        if (!wakeModeEnabled || speaking || duckingForSpeech) return;
        startListeningInternal(new ListenCallback() {
            @Override public void onReady() {}
            @Override public void onPartial(String text) {}
            @Override public void onError(String message) {
                if (wakeModeEnabled && !speaking && !duckingForSpeech) {
                    scheduleWakeRestart(900);
                }
            }
            @Override public void onResult(String text) {
                if (speaking || duckingForSpeech) return; // Echo guard
                if (isDismissCommand(text)) {
                    sessionState = SESSION_STANDBY;
                    emitWakeState();
                    speak("Theek hai, zaroorat ho to Talim bol kar bula lena.");
                    if (sessionListener != null) sessionListener.onDismissed();
                    return;
                }
                if (SESSION_STANDBY.equals(sessionState)) {
                    WakeParseResult wp = parseWakeWord(text);
                    if (wp.matched) {
                        sessionState = SESSION_ACTIVE;
                        emitWakeState();
                        if (!wp.inlineCommand.isEmpty()) {
                            if (sessionListener != null) sessionListener.onCommandReady(wp.inlineCommand, true);
                        } else {
                            speak("Haan boliye, main Talim AI sun raha hoon.");
                        }
                    } else {
                        scheduleWakeRestart(450);
                    }
                } else {
                    // Already in ACTIVE_SESSION: execute turn directly without repeated mic taps!
                    WakeParseResult wp = parseWakeWord(text);
                    String cmd = (wp.matched && !wp.inlineCommand.isEmpty()) ? wp.inlineCommand : text;
                    if (sessionListener != null) sessionListener.onCommandReady(cmd, false);
                }
            }
        }, false);
    }

    private void initTts() {
        try {
            tts = new TextToSpeech(context, status -> {
                if (status == TextToSpeech.SUCCESS && tts != null) {
                    applyPreferredVoice(prefs.getString(SecurePrefs.K_VOICE_GENDER, "male"));
                    scanVoices();
                    ttsState = "READY";
                    tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                        @Override public void onStart(String utteranceId) {
                            if (synthLatches.containsKey(utteranceId)) return;
                            onSpeechBegan();
                            activeSource = "android_tts";
                            playbackState = "playing";
                            emitPlaybackState();
                        }
                        @Override public void onDone(String utteranceId) {
                            CountDownLatch l = synthLatches.remove(utteranceId);
                            if (l != null) { synthResults.put(utteranceId, true); l.countDown(); return; }
                            onSpeechEnded();
                        }
                        @Override public void onError(String utteranceId) {
                            CountDownLatch l = synthLatches.remove(utteranceId);
                            if (l != null) { synthResults.put(utteranceId, false); l.countDown(); return; }
                            onSpeechEnded();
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

    private void onSpeechBegan() {
        speaking = true;
        duckingForSpeech = true;
        cancelPendingWakeRestart();
        stopListening(); // Hard pause/duck wake recognizer while speaking to stop echo loops
    }

    private void onSpeechEnded() {
        speaking = false;
        duckingForSpeech = false;
        if (!"paused".equals(playbackState)) {
            playbackState = muted ? "muted" : "idle";
            activeSource = "none";
        }
        emitPlaybackState();
        if (wakeModeEnabled) scheduleWakeRestart(550);
    }

    private void applyPreferredVoice(String gender) {
        if (tts == null) return;
        boolean wantFemale = "female".equalsIgnoreCase(gender);
        try {
            Set<Voice> voices = tts.getVoices();
            if (voices != null && !voices.isEmpty()) {
                Voice best = null;
                int bestScore = -1;
                for (Voice v : voices) {
                    if (v.getLocale() == null) continue;
                    String lang = v.getLocale().getLanguage().toLowerCase(Locale.ROOT);
                    String country = v.getLocale().getCountry().toUpperCase(Locale.ROOT);
                    String name = v.getName().toLowerCase(Locale.ROOT);
                    int score = 0;
                    if (lang.equals("hi") && country.equals("IN")) score += 40;
                    else if (lang.equals("en") && country.equals("IN")) score += 32;
                    else if (lang.equals("hi")) score += 25;
                    else if (lang.equals("en")) score += 10;
                    else continue;

                    boolean looksFemale = name.contains("female") || name.contains("hid") || name.contains("hie")
                            || name.contains("aditi") || name.contains("swara") || name.contains("heera")
                            || name.contains("neerja") || name.contains("kavya") || name.contains("-c-") || name.contains("-a-");
                    boolean looksMale = name.contains("male") || name.contains("hia") || name.contains("hib")
                            || name.contains("madhur") || name.contains("prabhat") || name.contains("ravi")
                            || name.contains("-d-") || name.contains("-b-");
                    if (wantFemale && looksFemale) score += 25;
                    if (!wantFemale && looksMale) score += 25;
                    if (!v.isNetworkConnectionRequired()) score += 8;
                    if (score > bestScore) { bestScore = score; best = v; }
                }
                if (best != null) tts.setVoice(best);
            } else {
                int res = tts.setLanguage(new Locale("hi", "IN"));
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.setLanguage(new Locale("en", "IN"));
                }
            }
            tts.setPitch(wantFemale ? 1.12f : 0.88f);
            tts.setSpeechRate(wantFemale ? 1.03f : 0.99f);
        } catch (Throwable ignored) {}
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
            j.put("sessionState", sessionState);
            j.put("wakeModeEnabled", wakeModeEnabled);
            if (voicePack != null) {
                j.put("activePack", voicePack.getActivePackId());
                j.put("pack", voicePack.verifyAllPacksJson());
            }
        } catch (Exception ignored) {}
        return j;
    }

    private void emitPlaybackState() {
        PlaybackStateListener l = stateListener;
        if (l != null) l.onPlaybackChanged(getVoiceStatusJson());
    }

    public void setMuted(boolean m) {
        muted = m;
        prefs.putBoolean(SecurePrefs.K_VOICE_MUTED, m);
        if (m) { stopSpeakingInternal(); playbackState = "muted"; duckingForSpeech = false; }
        else if ("muted".equals(playbackState)) playbackState = "idle";
        emitPlaybackState();
    }

    public void pausePlayback() {
        mainHandler.post(() -> {
            if (mediaPlayer != null && mediaPlayer.isPlaying()) {
                mediaPlayer.pause();
                onSpeechEnded();
                playbackState = "paused";
                emitPlaybackState();
                return;
            }
            if (tts != null && speaking) {
                tts.stop();
                onSpeechEnded();
                playbackState = "paused";
                emitPlaybackState();
            }
        });
    }

    public void resumePlayback() {
        mainHandler.post(() -> {
            if (muted) setMuted(false);
            if (mediaPlayer != null && "paused".equals(playbackState)) {
                try {
                    onSpeechBegan();
                    mediaPlayer.start();
                    activeSource = "voice_pack";
                    playbackState = "playing";
                    emitPlaybackState();
                    return;
                } catch (Throwable ignored) {}
            }
            if ("paused".equals(playbackState) && lastText != null && !lastText.isEmpty()) speak(lastText);
        });
    }

    public void speak(String text) {
        if (text == null || text.trim().isEmpty()) return;
        String clean = text.replaceAll("[*#_`]", "").trim();
        lastText = clean;
        if (muted) { playbackState = "muted"; emitPlaybackState(); return; }

        mainHandler.post(() -> {
            stopSpeakingInternal();

            // Priority 1: Active verified voice pack in filesDir/voices/<indian_male|indian_female>
            if (voicePack != null) {
                File clip = voicePack.getVerifiedClipForText(voicePack.getActivePackId(), clean);
                if (clip != null && playAudioFile(clip)) return;
            }

            // Priority 2: Native Android TTS matching active Indian Male/Female voice
            if ("READY".equals(ttsState) && tts != null) {
                applyPreferredVoice(prefs.getString(SecurePrefs.K_VOICE_GENDER, "male"));
                onSpeechBegan();
                activeSource = "android_tts";
                playbackState = "playing";
                emitPlaybackState();
                tts.speak(clean, TextToSpeech.QUEUE_FLUSH, null, UUID.randomUUID().toString());
                return;
            }

            // Priority 3: WebView fallback signal
            speaking = false;
            duckingForSpeech = false;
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
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY).build());
            mediaPlayer.setDataSource(file.getAbsolutePath());
            mediaPlayer.setOnCompletionListener(mp -> { releaseMediaPlayer(); onSpeechEnded(); });
            mediaPlayer.setOnErrorListener((mp, w, e) -> { releaseMediaPlayer(); onSpeechEnded(); return false; });
            mediaPlayer.prepare();
            onSpeechBegan();
            mediaPlayer.start();
            activeSource = "voice_pack";
            playbackState = "playing";
            emitPlaybackState();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Pack clip failed, fallback to TTS: " + t.getMessage());
            releaseMediaPlayer();
            duckingForSpeech = false;
            return false;
        }
    }

    public boolean synthesizePhraseWithGenderSync(String phrase, String gender, File outFile, long timeoutMs) {
        if (!"READY".equals(ttsState) || tts == null) {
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
                applyPreferredVoice(gender);
                int r = tts.synthesizeToFile(phrase, new Bundle(), outFile, id);
                started.set(r == TextToSpeech.SUCCESS);
                if (!started.get()) { synthLatches.remove(id); latch.countDown(); }
            } catch (Throwable t) { synthLatches.remove(id); latch.countDown(); }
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
            onSpeechEnded();
        });
    }

    private void stopSpeakingInternal() {
        speaking = false;
        releaseMediaPlayer();
        if (tts != null) { try { tts.stop(); } catch (Throwable ignored) {} }
    }

    private void releaseMediaPlayer() {
        if (mediaPlayer != null) {
            try { if (mediaPlayer.isPlaying()) mediaPlayer.stop(); mediaPlayer.release(); } catch (Throwable ignored) {}
            mediaPlayer = null;
        }
    }

    public void startListening(ListenCallback callback) {
        cancelPendingWakeRestart();
        mainHandler.post(() -> {
            stopSpeakingInternal();
            duckingForSpeech = false;
            startListeningInternal(callback, true);
        });
    }

    private void startListeningInternal(ListenCallback callback, boolean userInitiated) {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            if (callback != null) callback.onError("Speech recognition available nahi hai.");
            return;
        }
        stopListeningInternal();
        try {
            recognizer = SpeechRecognizer.createSpeechRecognizer(context);
            recognizer.setRecognitionListener(new RecognitionListener() {
                @Override public void onReadyForSpeech(Bundle params) { if (callback != null) callback.onReady(); }
                @Override public void onBeginningOfSpeech() {}
                @Override public void onRmsChanged(float rmsdB) {}
                @Override public void onBufferReceived(byte[] buffer) {}
                @Override public void onEndOfSpeech() {}
                @Override public void onError(int error) {
                    if (callback != null) callback.onError(mapError(error));
                    if (!userInitiated && wakeModeEnabled && !speaking && !duckingForSpeech) scheduleWakeRestart(900);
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
        cancelPendingWakeRestart();
        stopListening();
        releaseMediaPlayer();
        if (tts != null) { try { tts.stop(); tts.shutdown(); } catch (Throwable ignored) {} tts = null; }
    }
}
