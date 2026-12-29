package com.talim.ai;

import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Build;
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
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Hardened Voice & TTS Engine (v1.4.2):
 * 1. Reliable Android TextToSpeech playback:
 *    - Explicit USAGE_MEDIA + CONTENT_TYPE_SPEECH AudioAttributes + STREAM_MUSIC volume check.
 *    - Requests & releases AudioManager audio focus so speech is not silently ducked/dropped.
 *    - Retries with com.google.android.tts if the OEM default engine fails onInit.
 *    - Queues utterances emitted while TTS is INITIALIZING (with timeout fallback to WebView TTS).
 *    - Prefers offline hi-IN / en-IN voices, checks setVoice/setLanguage/speak return codes,
 *      handles API 21+ onError(utteranceId, errorCode), and records exact ttsLastError for diagnostics.
 * 2. Cross-component live sync bus (MainActivity <-> FloatingOrbService <-> Notification controls)
 *    so Mute, Pause, Resume, Stop, and Speaking indicators never drift out of sync.
 * 3. "Talim" wake-word & continuous ACTIVE_SESSION with echo ducking.
 */
public class VoiceController {
    private static final String TAG = "TalimVoice";
    private static final String GOOGLE_TTS_PKG = "com.google.android.tts";

    public static final String SESSION_STANDBY = "STANDBY";
    public static final String SESSION_ACTIVE = "ACTIVE_SESSION";

    private static final AudioAttributes SPEECH_AUDIO_ATTRS = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build();

    // Lightweight in-process sync bus (MainActivity & FloatingOrbService share the same process)
    private interface BusListener {
        void onBusCommand(String cmd, boolean boolArg, VoiceController origin);
    }
    private static final CopyOnWriteArraySet<BusListener> BUS_LISTENERS = new CopyOnWriteArraySet<>();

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
        default void onSessionPhaseChanged(String phase, String detail) {}
        default void onPartialText(String partialText) {}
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

    // Verified gender token patterns — ALWAYS check female BEFORE male so "female" never matches "male"!
    private static final Pattern FEMALE_WORD_PATTERN = Pattern.compile("(^|[^a-z])female([^a-z]|$)", Pattern.CASE_INSENSITIVE);
    private static final Pattern MALE_WORD_PATTERN = Pattern.compile("(^|[^a-z])male([^a-z]|$)", Pattern.CASE_INSENSITIVE);

    // Verified Google Android TTS & Cloud TTS voice IDs (corrected in v1.7.2: hi-in-x-hia is FEMALE, hid/hie are MALE!)
    private static final String[] FEMALE_VOICE_IDS = {
            "hi-in-x-hia", "hi-in-wavenet-a", "hi-in-wavenet-d", "hi-in-wavenet-e",
            "hi-in-standard-a", "hi-in-standard-d", "hi-in-standard-e",
            "hi-in-neural2-a", "hi-in-neural2-d",
            "en-in-wavenet-a", "en-in-wavenet-d", "en-in-standard-a", "en-in-standard-d",
            "en-in-neural2-a", "en-in-neural2-d",
            "en-us-x-sfg",
            "aditi", "swara", "heera", "neerja", "kavya", "lekha", "zira", "samantha", "veena", "kajal", "ananya"
    };

    private static final String[] MALE_VOICE_IDS = {
            "hi-in-x-hid", "hi-in-x-hie", "hi-in-wavenet-b", "hi-in-wavenet-c",
            "hi-in-standard-b", "hi-in-standard-c",
            "hi-in-neural2-b", "hi-in-neural2-c",
            "en-in-x-end", "en-in-x-ene",
            "en-in-wavenet-b", "en-in-wavenet-c", "en-in-standard-b", "en-in-standard-c",
            "en-in-neural2-b", "en-in-neural2-c",
            "en-gb-x-gbb", "en-gb-x-gbd", "en-gb-x-rjs",
            "en-au-x-aub", "en-au-x-aud",
            "en-us-x-iol", "en-us-x-iom", "en-us-x-tpd",
            "madhur", "prabhat", "ravi", "david", "mark", "rishi", "aman", "aarav", "kabir"
    };

    /**
     * Deterministic, unit-testable voice gender classifier checking Android Voice.getFeatures()
     * metadata first, then word-boundary tokens ("female" checked before "male"), then verified IDs.
     * Returns "female", "male", or "unknown".
     */
    public static String classifyVoiceGender(String voiceName, Set<String> features) {
        if (features != null) {
            for (String f : features) {
                if (f == null) continue;
                String fl = f.trim().toLowerCase(Locale.ROOT);
                if (fl.equals("female") || fl.equals("gender=female") || fl.contains("#female")) return "female";
                if (fl.equals("male") || fl.equals("gender=male") || fl.contains("#male")) return "male";
            }
        }
        String n = voiceName == null ? "" : voiceName.trim().toLowerCase(Locale.ROOT);
        if (n.isEmpty()) return "unknown";
        if (n.contains("#female") || FEMALE_WORD_PATTERN.matcher(n).find()) return "female";
        if (n.contains("#male") || MALE_WORD_PATTERN.matcher(n).find()) return "male";
        for (String fid : FEMALE_VOICE_IDS) {
            if (n.contains(fid)) return "female";
        }
        for (String mid : MALE_VOICE_IDS) {
            if (n.contains(mid)) return "male";
        }
        return "unknown";
    }

    private final Context context;
    private final SecurePrefs prefs;
    private final VoicePackManager voicePack;
    private final AudioManager audioManager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private AudioFocusRequest focusRequest;
    private boolean btScoActive = false;
    private final AudioManager.OnAudioFocusChangeListener focusListener = focusChange -> {
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS || focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            Log.w(TAG, "AudioFocus interrupted (code=" + focusChange + ") — pausing playback");
            stopSpeakingInternal();
            if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
                stopListeningInternal();
                setSessionPhase("Paused", "Audio focus lost (call or other media app)");
                if (this.wakeModeEnabled) scheduleWakeRestart(3500L);
            }
            onSpeechEnded();
        }
    };

    private TextToSpeech tts;
    private boolean triedGoogleEngineFallback = false;
    private volatile String ttsState = "INITIALIZING";
    private volatile String ttsEnginePkg = "";
    private volatile String ttsLastError = "";
    private volatile String activeVoiceLabel = "";
    private volatile String activeVoiceGender = "unknown";
    private volatile boolean voiceGenderMatched = false;
    private volatile String lastAppliedGender = "";
    private volatile int hiVoiceCount = 0;
    private volatile int enVoiceCount = 0;
    private volatile String playbackState = "idle";
    private volatile String activeSource = "none";
    private volatile boolean muted = false;
    private volatile String lastText = "";
    private volatile String pendingSpeakText = null;
    private volatile String activeUtteranceId = "";
    private volatile boolean speaking = false;

    private volatile boolean wakeModeEnabled = false;
    private volatile String sessionState = SESSION_STANDBY;
    private volatile String sessionPhase = "Idle";
    private volatile long sessionStartMs = 0L;
    private volatile boolean duckingForSpeech = false;
    private Runnable restartWakeRunnable;
    private Runnable pendingInitFallbackRunnable;
    private Runnable ttsWatchdogRunnable;
    private Runnable recognizerWatchdogRunnable;

    private MediaPlayer mediaPlayer;
    private SpeechRecognizer recognizer;
    private PlaybackStateListener stateListener;
    private SessionCommandListener sessionListener;
    private final Map<String, CountDownLatch> synthLatches = new HashMap<>();
    private final Map<String, Boolean> synthResults = new HashMap<>();

    private final BusListener busListener = (cmd, boolArg, origin) -> {
        if (origin == this) return;
        mainHandler.post(() -> {
            switch (cmd) {
                case "mute":
                    applyMuteLocal(boolArg, false);
                    break;
                case "stop":
                    stopSpeakingInternal();
                    pendingSpeakText = null;
                    onSpeechEnded();
                    break;
                case "pause":
                    pausePlaybackLocal(false);
                    break;
                case "resume":
                    resumePlaybackLocal(false);
                    break;
                case "external_playing":
                    playbackState = boolArg ? "playing" : (muted ? "muted" : "idle");
                    speaking = boolArg;
                    if (wakeModeEnabled) setSessionPhase(boolArg ? "Speaking" : (SESSION_ACTIVE.equals(sessionState) ? "Listening" : "Standby"), "");
                    emitPlaybackState();
                    break;
                case "voice_gender": {
                    String g = boolArg ? "female" : "male";
                    lastAppliedGender = "";
                    applyPreferredVoice(g);
                    emitPlaybackState();
                    break;
                }
                case "session_ended":
                    wakeModeEnabled = false;
                    sessionState = SESSION_STANDBY;
                    sessionStartMs = 0L;
                    setSessionPhase("Idle", "");
                    cancelPendingWakeRestart();
                    stopListeningInternal();
                    stopBluetoothScoSafe();
                    emitWakeState();
                    break;
                case "stop_wake":
                    wakeModeEnabled = false;
                    sessionState = SESSION_STANDBY;
                    cancelPendingWakeRestart();
                    stopListeningInternal();
                    stopBluetoothScoSafe();
                    emitWakeState();
                    break;
                default:
                    break;
            }
        });
    };

    public VoiceController(Context context, SecurePrefs prefs, VoicePackManager voicePack) {
        this.context = context.getApplicationContext();
        this.prefs = prefs;
        this.voicePack = voicePack;
        this.audioManager = (AudioManager) this.context.getSystemService(Context.AUDIO_SERVICE);
        this.muted = prefs.getBoolean(SecurePrefs.K_VOICE_MUTED, false);
        BUS_LISTENERS.add(busListener);
        initTts(null);
    }

    private void broadcastBus(String cmd, boolean boolArg) {
        for (BusListener bl : BUS_LISTENERS) {
            try { bl.onBusCommand(cmd, boolArg, this); } catch (Throwable ignored) {}
        }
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
    public String getSessionPhase() { return sessionPhase; }
    public long getSessionStartMs() { return sessionStartMs; }
    public boolean isWakeModeEnabled() { return wakeModeEnabled; }
    public String getTtsLastError() { return ttsLastError; }

    public void setSessionPhase(String phase, String detail) {
        String p = (phase == null || phase.trim().isEmpty()) ? "Idle" : phase.trim();
        this.sessionPhase = p;
        SessionCommandListener l = sessionListener;
        if (l != null) l.onSessionPhaseChanged(p, detail == null ? "" : detail);
    }

    public void applyGenderPreference(String gender) {
        String g = "female".equalsIgnoreCase(gender) ? "female" : "male";
        prefs.putString(SecurePrefs.K_VOICE_GENDER, g);
        lastAppliedGender = "";
        mainHandler.post(() -> {
            applyPreferredVoice(g);
            emitPlaybackState();
        });
        broadcastBus("voice_gender", "female".equals(g));
    }

    private boolean isInPhoneCall() {
        if (audioManager == null) return false;
        try {
            int mode = audioManager.getMode();
            return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void startBluetoothScoSafe() {
        if (audioManager == null || btScoActive) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && audioManager.isBluetoothScoAvailableOffCall()) {
                android.media.AudioDeviceInfo[] outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
                boolean hasBtHeadset = false;
                for (android.media.AudioDeviceInfo info : outputs) {
                    int t = info.getType();
                    if (t == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                            || t == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                        hasBtHeadset = true;
                        break;
                    }
                }
                if (hasBtHeadset && !audioManager.isBluetoothScoOn()) {
                    audioManager.startBluetoothSco();
                    audioManager.setBluetoothScoOn(true);
                    btScoActive = true;
                    Log.i(TAG, "Bluetooth headset SCO audio route enabled");
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Bluetooth SCO enable skipped: " + t.getMessage());
        }
    }

    private void stopBluetoothScoSafe() {
        if (audioManager == null || !btScoActive) return;
        try {
            audioManager.setBluetoothScoOn(false);
            audioManager.stopBluetoothSco();
        } catch (Throwable ignored) {}
        btScoActive = false;
    }

    public int getMediaVolume() {
        try { return audioManager != null ? audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) : -1; }
        catch (Throwable ignored) { return -1; }
    }

    public int getMediaMaxVolume() {
        try { return audioManager != null ? audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) : -1; }
        catch (Throwable ignored) { return -1; }
    }

    private boolean requestSpeechAudioFocus() {
        if (audioManager == null) return true;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (focusRequest == null) {
                    focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                            .setAudioAttributes(SPEECH_AUDIO_ATTRS)
                            .setAcceptsDelayedFocusGain(false)
                            .setOnAudioFocusChangeListener(focusListener)
                            .build();
                }
                int res = audioManager.requestAudioFocus(focusRequest);
                if (res != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    Log.w(TAG, "AudioFocus not granted (code=" + res + "), continuing TTS anyway");
                }
                return res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
            } else {
                int res = audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
                return res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
            }
        } catch (Throwable t) {
            Log.w(TAG, "AudioFocus request error: " + t.getMessage());
            return false;
        }
    }

    private void abandonSpeechAudioFocus() {
        if (audioManager == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && focusRequest != null) {
                audioManager.abandonAudioFocusRequest(focusRequest);
            } else {
                audioManager.abandonAudioFocus(focusListener);
            }
        } catch (Throwable ignored) {}
    }

    public void setWakeModeEnabled(boolean enabled) {
        setWakeModeEnabled(enabled, true);
    }

    public void setWakeModeEnabled(boolean enabled, boolean startActiveImmediately) {
        wakeModeEnabled = enabled;
        prefs.putBoolean(SecurePrefs.K_WAKE_MODE_ENABLED, enabled);
        if (!enabled) {
            sessionState = SESSION_STANDBY;
            sessionStartMs = 0L;
            setSessionPhase("Idle", "");
            cancelPendingWakeRestart();
            stopListening();
            stopBluetoothScoSafe();
            emitWakeState();
            return;
        }
        // Check RECORD_AUDIO right before activating continuous session
        if (context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            wakeModeEnabled = false;
            sessionState = SESSION_STANDBY;
            sessionStartMs = 0L;
            setSessionPhase("Permission Needed", "RECORD_AUDIO denied");
            emitWakeState();
            return;
        }
        // Release any duplicate mic listener in the other component (Activity <-> FloatingOrbService)
        broadcastBus("stop_wake", false);
        wakeBackoffStep = 0;
        if (sessionStartMs <= 0L) sessionStartMs = System.currentTimeMillis();
        sessionState = startActiveImmediately ? SESSION_ACTIVE : SESSION_STANDBY;
        startBluetoothScoSafe();
        setSessionPhase(startActiveImmediately ? "Listening" : "Standby", "");
        emitWakeState();
        startWakeLoopTick();
    }

    public void endLiveSession() {
        wakeModeEnabled = false;
        prefs.putBoolean(SecurePrefs.K_WAKE_MODE_ENABLED, false);
        sessionState = SESSION_STANDBY;
        sessionStartMs = 0L;
        pendingSpeakText = null;
        cancelPendingWakeRestart();
        stopSpeakingInternal();
        stopListeningInternal();
        abandonSpeechAudioFocus();
        stopBluetoothScoSafe();
        setSessionPhase("Idle", "Session ended");
        emitWakeState();
        broadcastBus("session_ended", false);
    }

    public void forceExitActiveSession() {
        sessionState = SESSION_STANDBY;
        setSessionPhase("Standby", "");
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
        long safeDelay = Math.max(900L, delayMs);
        restartWakeRunnable = this::startWakeLoopTick;
        mainHandler.postDelayed(restartWakeRunnable, safeDelay);
    }

    private int wakeBackoffStep = 0;
    private boolean recognizerBusy = false;

    private long nextWakeDelayMs(boolean fatalError) {
        if (fatalError) {
            wakeBackoffStep = Math.min(wakeBackoffStep + 1, 4);
        } else {
            wakeBackoffStep = Math.min(wakeBackoffStep + 1, 3);
        }
        long[] delays = { 1200L, 2000L, 3000L, 4200L, 5500L };
        return delays[Math.min(wakeBackoffStep, delays.length - 1)];
    }

    private void startWakeLoopTick() {
        if (!wakeModeEnabled || speaking || duckingForSpeech || recognizerBusy) return;
        if (isInPhoneCall()) {
            setSessionPhase("Paused", "Phone call active");
            scheduleWakeRestart(2800L);
            return;
        }
        if (context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "RECORD_AUDIO revoked mid-session — ending live voice session");
            endLiveSession();
            return;
        }
        startListeningInternal(new ListenCallback() {
            @Override public void onReady() {
                if (wakeModeEnabled && !speaking) {
                    setSessionPhase(SESSION_ACTIVE.equals(sessionState) ? "Listening" : "Standby", "");
                    emitPlaybackState();
                }
            }
            @Override public void onPartial(String text) {
                SessionCommandListener l = sessionListener;
                if (l != null && text != null && !text.trim().isEmpty()) l.onPartialText(text.trim());
            }
            @Override public void onError(String message) {
                if (wakeModeEnabled && !speaking && !duckingForSpeech) {
                    boolean fatal = message != null && (message.toLowerCase(Locale.ROOT).contains("error")
                            || message.toLowerCase(Locale.ROOT).contains("permission"));
                    if (message != null && message.contains("permission")) {
                        endLiveSession();
                        return;
                    }
                    scheduleWakeRestart(nextWakeDelayMs(fatal));
                }
            }
            @Override public void onResult(String text) {
                wakeBackoffStep = 0;
                if (speaking || duckingForSpeech) return; // Echo guard
                if (text == null || text.trim().isEmpty()) {
                    if (wakeModeEnabled) scheduleWakeRestart(1000L);
                    return;
                }
                if (isDismissCommand(text)) {
                    sessionState = SESSION_STANDBY;
                    setSessionPhase("Standby", "");
                    emitWakeState();
                    speak("Theek hai, zaroorat ho to Talim bol kar bula lena.");
                    if (sessionListener != null) sessionListener.onDismissed();
                    return;
                }
                if (SESSION_STANDBY.equals(sessionState)) {
                    WakeParseResult wp = parseWakeWord(text);
                    if (wp.matched) {
                        sessionState = SESSION_ACTIVE;
                        if (sessionStartMs <= 0L) sessionStartMs = System.currentTimeMillis();
                        setSessionPhase(wp.inlineCommand.isEmpty() ? "Listening" : "Processing", "");
                        emitWakeState();
                        if (!wp.inlineCommand.isEmpty()) {
                            if (sessionListener != null) sessionListener.onCommandReady(wp.inlineCommand, true);
                            scheduleWakeRestart(4500L);
                        } else {
                            speak("Haan boliye, main Talim AI sun raha hoon.");
                        }
                    } else {
                        scheduleWakeRestart(1200L);
                    }
                } else {
                    WakeParseResult wp = parseWakeWord(text);
                    String cmd = (wp.matched && !wp.inlineCommand.isEmpty()) ? wp.inlineCommand : text;
                    setSessionPhase("Processing", cmd);
                    emitPlaybackState();
                    if (sessionListener != null) sessionListener.onCommandReady(cmd, false);
                    // Safety net: keep ACTIVE_SESSION alive even if a command produces no TTS (canceled if TTS starts)
                    scheduleWakeRestart(4500L);
                }
            }
        }, false);
    }

    private void initTts(String enginePackage) {
        try {
            if (tts != null) {
                try { tts.shutdown(); } catch (Throwable ignored) {}
                tts = null;
            }
            ttsState = "INITIALIZING";
            ttsEnginePkg = enginePackage == null ? "default" : enginePackage;
            TextToSpeech.OnInitListener listener = status -> mainHandler.post(() -> onTtsInitialized(status));
            tts = (enginePackage == null || enginePackage.isEmpty())
                    ? new TextToSpeech(context, listener)
                    : new TextToSpeech(context, listener, enginePackage);
        } catch (Throwable t) {
            Log.e(TAG, "TTS init threw exception (" + ttsEnginePkg + "): " + t.getMessage());
            ttsLastError = "TTS init error: " + t.getMessage();
            if (!triedGoogleEngineFallback && !GOOGLE_TTS_PKG.equals(enginePackage)) {
                triedGoogleEngineFallback = true;
                initTts(GOOGLE_TTS_PKG);
                return;
            }
            ttsState = "UNSUPPORTED";
            flushPendingSpeakAsFallback();
            emitPlaybackState();
        }
    }

    private void onTtsInitialized(int status) {
        if (status == TextToSpeech.SUCCESS && tts != null) {
            try {
                tts.setAudioAttributes(SPEECH_AUDIO_ATTRS);
            } catch (Throwable t) {
                Log.w(TAG, "setAudioAttributes failed: " + t.getMessage());
            }
            String defEng = "";
            try { defEng = tts.getDefaultEngine(); } catch (Throwable ignored) {}
            if (defEng != null && !defEng.isEmpty()) ttsEnginePkg = defEng;

            applyPreferredVoice(prefs.getString(SecurePrefs.K_VOICE_GENDER, "male"));
            scanVoices();
            ttsLastError = (hiVoiceCount == 0 && enVoiceCount == 0)
                    ? "No Hindi/English TTS voices installed on device — install Google TTS voices."
                    : "";
            ttsState = "READY";
            Log.i(TAG, "TTS READY engine=" + ttsEnginePkg + " hi=" + hiVoiceCount + " en=" + enVoiceCount
                    + " activeVoice=" + activeVoiceLabel + " mediaVol=" + getMediaVolume() + "/" + getMediaMaxVolume());

            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String utteranceId) {
                    if (synthLatches.containsKey(utteranceId)) return;
                    mainHandler.post(() -> {
                        if (!utteranceId.equals(activeUtteranceId)) return;
                        onSpeechBegan();
                        activeSource = "android_tts";
                        playbackState = "playing";
                        emitPlaybackState();
                        broadcastBus("external_playing", true);
                    });
                }
                @Override public void onDone(String utteranceId) {
                    CountDownLatch l = synthLatches.remove(utteranceId);
                    if (l != null) { synthResults.put(utteranceId, true); l.countDown(); return; }
                    mainHandler.post(() -> {
                        if (!utteranceId.equals(activeUtteranceId)) return;
                        activeUtteranceId = "";
                        onSpeechEnded();
                    });
                }
                @Override public void onError(String utteranceId) {
                    onError(utteranceId, TextToSpeech.ERROR);
                }
                @Override public void onError(String utteranceId, int errorCode) {
                    CountDownLatch l = synthLatches.remove(utteranceId);
                    if (l != null) { synthResults.put(utteranceId, false); l.countDown(); return; }
                    String err = "TTS playback error: " + mapTtsError(errorCode);
                    Log.e(TAG, err + " (utterance=" + utteranceId + ")");
                    mainHandler.post(() -> {
                        if (!utteranceId.equals(activeUtteranceId)) return;
                        activeUtteranceId = "";
                        ttsLastError = err;
                        speaking = false;
                        duckingForSpeech = false;
                        abandonSpeechAudioFocus();
                        activeSource = "none";
                        playbackState = "fallback_web_tts";
                        emitPlaybackState();
                        if (wakeModeEnabled) scheduleWakeRestart(800);
                    });
                }
                @Override public void onStop(String utteranceId, boolean interrupted) {
                    if (synthLatches.containsKey(utteranceId)) return;
                    mainHandler.post(() -> {
                        if (!utteranceId.equals(activeUtteranceId)) return;
                        activeUtteranceId = "";
                        onSpeechEnded();
                    });
                }
            });

            if (pendingInitFallbackRunnable != null) {
                mainHandler.removeCallbacks(pendingInitFallbackRunnable);
                pendingInitFallbackRunnable = null;
            }
            String queued = pendingSpeakText;
            pendingSpeakText = null;
            if (queued != null && !queued.isEmpty() && !muted) {
                speak(queued);
                return;
            }
        } else {
            Log.e(TAG, "TTS onInit FAILED status=" + status + " engine=" + ttsEnginePkg);
            ttsLastError = "TTS engine init failed (status=" + status + ", engine=" + ttsEnginePkg + ")";
            if (!triedGoogleEngineFallback && !GOOGLE_TTS_PKG.equals(ttsEnginePkg)) {
                triedGoogleEngineFallback = true;
                Log.i(TAG, "Retrying TTS init with Google TTS: " + GOOGLE_TTS_PKG);
                initTts(GOOGLE_TTS_PKG);
                return;
            }
            ttsState = "FAILED";
            flushPendingSpeakAsFallback();
        }
        emitPlaybackState();
    }

    private void flushPendingSpeakAsFallback() {
        if (pendingInitFallbackRunnable != null) {
            mainHandler.removeCallbacks(pendingInitFallbackRunnable);
            pendingInitFallbackRunnable = null;
        }
        if (pendingSpeakText != null && !pendingSpeakText.isEmpty() && !muted) {
            pendingSpeakText = null;
            speaking = false;
            duckingForSpeech = false;
            activeSource = "none";
            playbackState = "fallback_web_tts";
            emitPlaybackState();
        }
    }

    private void cancelTtsWatchdog() {
        if (ttsWatchdogRunnable != null) {
            mainHandler.removeCallbacks(ttsWatchdogRunnable);
            ttsWatchdogRunnable = null;
        }
    }

    private void scheduleTtsWatchdog(String text) {
        cancelTtsWatchdog();
        int len = text == null ? 0 : text.length();
        long timeoutMs = Math.max(6000L, Math.min(45000L, len * 90L + 4000L));
        ttsWatchdogRunnable = () -> {
            if (speaking || duckingForSpeech) {
                Log.w(TAG, "TTS utterance callback timed out after " + timeoutMs + "ms — unlocking Talk Mode");
                activeUtteranceId = "";
                onSpeechEnded();
            }
        };
        mainHandler.postDelayed(ttsWatchdogRunnable, timeoutMs);
    }

    private void cancelRecognizerWatchdog() {
        if (recognizerWatchdogRunnable != null) {
            mainHandler.removeCallbacks(recognizerWatchdogRunnable);
            recognizerWatchdogRunnable = null;
        }
    }

    private void scheduleRecognizerWatchdog(boolean userInitiated) {
        cancelRecognizerWatchdog();
        recognizerWatchdogRunnable = () -> {
            if (recognizerBusy) {
                Log.w(TAG, "SpeechRecognizer stuck busy >18s — recreating cleanly");
                recognizerBusy = false;
                destroyRecognizerInternal();
                if (!userInitiated && wakeModeEnabled && !speaking && !duckingForSpeech) {
                    scheduleWakeRestart(1500L);
                }
            }
        };
        mainHandler.postDelayed(recognizerWatchdogRunnable, 18000L);
    }

    private void onSpeechBegan() {
        speaking = true;
        duckingForSpeech = true;
        cancelPendingWakeRestart();
        stopListening(); // Hard pause/duck wake recognizer while speaking to stop echo loops
        scheduleTtsWatchdog(lastText);
        if (wakeModeEnabled) setSessionPhase("Speaking", "");
    }

    private void onSpeechEnded() {
        cancelTtsWatchdog();
        speaking = false;
        duckingForSpeech = false;
        abandonSpeechAudioFocus();
        if (!"paused".equals(playbackState)) {
            playbackState = muted ? "muted" : "idle";
            activeSource = "none";
        }
        if (wakeModeEnabled) {
            setSessionPhase(SESSION_ACTIVE.equals(sessionState) ? "Listening" : "Standby", "");
        }
        emitPlaybackState();
        broadcastBus("external_playing", false);
        if (wakeModeEnabled) scheduleWakeRestart(950L);
    }

    private void applyPreferredVoice(String gender) {
        if (tts == null) return;
        String wantGender = "female".equalsIgnoreCase(gender) ? "female" : "male";
        boolean wantFemale = "female".equals(wantGender);
        boolean voiceSetOk = false;
        boolean matchedGender = false;
        String chosenGender = "unknown";
        try {
            Set<Voice> voices = tts.getVoices();
            if (voices != null && !voices.isEmpty()) {
                Voice best = null;
                int bestScore = Integer.MIN_VALUE;
                String bestClassified = "unknown";
                for (Voice v : voices) {
                    if (v == null || v.getLocale() == null) continue;
                    String lang = v.getLocale().getLanguage().toLowerCase(Locale.ROOT);
                    String country = v.getLocale().getCountry().toUpperCase(Locale.ROOT);
                    int score = 0;
                    if (lang.equals("hi") && country.equals("IN")) score += 45;
                    else if (lang.equals("en") && country.equals("IN")) score += 38;
                    else if (lang.equals("hi")) score += 28;
                    else if (lang.equals("en")) score += 16;
                    else continue;

                    // Strongly prefer offline-ready voices so TTS never fails silently offline
                    if (!v.isNetworkConnectionRequired()) score += 30;

                    String vGender = classifyVoiceGender(v.getName(), v.getFeatures());
                    if (wantGender.equals(vGender)) score += 100;
                    else if (!"unknown".equals(vGender)) score -= 100;

                    if (score > bestScore) {
                        bestScore = score;
                        best = v;
                        bestClassified = vGender;
                    }
                }
                if (best != null) {
                    int vr = tts.setVoice(best);
                    if (vr == TextToSpeech.SUCCESS) {
                        voiceSetOk = true;
                        chosenGender = bestClassified;
                        matchedGender = wantGender.equals(bestClassified);
                        activeVoiceGender = bestClassified;
                        voiceGenderMatched = matchedGender;
                        activeVoiceLabel = best.getName() + " (" + best.getLocale().toLanguageTag()
                                + (matchedGender ? ", " + wantGender : (", " + (bestClassified.equals("unknown") ? "pitch-adjusted " + wantGender : bestClassified + " fallback"))) + ")";
                        Log.i(TAG, "Voice selected want=" + wantGender + " actual=" + activeVoiceLabel + " score=" + bestScore);
                    } else {
                        Log.w(TAG, "setVoice failed code=" + vr + " for " + best.getName());
                    }
                }
            }
            if (!voiceSetOk) {
                Locale[] fallbacks = { new Locale("hi", "IN"), new Locale("en", "IN"), Locale.ENGLISH, Locale.getDefault() };
                for (Locale loc : fallbacks) {
                    int lr = tts.setLanguage(loc);
                    if (lr != TextToSpeech.LANG_MISSING_DATA && lr != TextToSpeech.LANG_NOT_SUPPORTED) {
                        activeVoiceLabel = loc.toLanguageTag() + " (locale, pitch-adjusted " + wantGender + ")";
                        activeVoiceGender = "unknown";
                        voiceGenderMatched = false;
                        voiceSetOk = true;
                        break;
                    }
                }
                if (!voiceSetOk) {
                    Log.w(TAG, "No supported hi-IN / en-IN / en TTS language found on device");
                    ttsLastError = "Hindi/English TTS voice data missing — tap Install Voices.";
                }
            }
            // Subtle natural pitch adjustment when exact native voice matches; stronger shift only if single-voice fallback
            float pitch = matchedGender
                    ? (wantFemale ? 1.03f : 0.96f)
                    : (wantFemale ? (chosenGender.equals("male") ? 1.24f : 1.10f) : (chosenGender.equals("female") ? 0.80f : 0.86f));
            float rate = wantFemale ? 1.02f : 0.98f;
            tts.setPitch(pitch);
            tts.setSpeechRate(rate);
            if (voiceSetOk) lastAppliedGender = wantGender;
        } catch (Throwable t) {
            Log.w(TAG, "applyPreferredVoice error: " + t.getMessage());
        }
    }

    private void scanVoices() {
        int hi = 0, en = 0;
        try {
            if (tts != null) {
                Set<Voice> voices = tts.getVoices();
                if (voices != null) {
                    for (Voice v : voices) {
                        if (v == null || v.getLocale() == null) continue;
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
            int vol = getMediaVolume();
            int maxVol = getMediaMaxVolume();
            String gender = prefs.getString(SecurePrefs.K_VOICE_GENDER, "male");
            j.put("ttsState", ttsState);
            j.put("ttsEngine", ttsEnginePkg);
            j.put("ttsLastError", ttsLastError);
            j.put("activeVoice", activeVoiceLabel);
            j.put("activeVoiceGender", activeVoiceGender);
            j.put("voiceGenderMatched", voiceGenderMatched);
            j.put("hiVoiceCount", hiVoiceCount);
            j.put("enVoiceCount", enVoiceCount);
            j.put("mediaVolume", vol);
            j.put("mediaMaxVolume", maxVol);
            j.put("volumeZero", vol == 0 && maxVol > 0);
            j.put("playbackState", muted ? "muted" : playbackState);
            j.put("muted", muted);
            j.put("speaking", speaking);
            j.put("activeSource", activeSource);
            j.put("gender", gender);
            j.put("sessionState", sessionState);
            j.put("sessionPhase", sessionPhase);
            j.put("sessionStartMs", sessionStartMs);
            j.put("wakeModeEnabled", wakeModeEnabled);
            j.put("offlineSpeech", OfflineSpeechEngine.getStatusJson(context));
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
        applyMuteLocal(m, true);
    }

    private void applyMuteLocal(boolean m, boolean broadcast) {
        muted = m;
        prefs.putBoolean(SecurePrefs.K_VOICE_MUTED, m);
        if (m) {
            pendingSpeakText = null;
            stopSpeakingInternal();
            abandonSpeechAudioFocus();
            playbackState = "muted";
            duckingForSpeech = false;
        } else if ("muted".equals(playbackState)) {
            playbackState = "idle";
        }
        emitPlaybackState();
        if (broadcast) broadcastBus("mute", m);
    }

    public void pausePlayback() {
        mainHandler.post(() -> pausePlaybackLocal(true));
    }

    private void pausePlaybackLocal(boolean broadcast) {
        if (mediaPlayer != null && mediaPlayer.isPlaying()) {
            try { mediaPlayer.pause(); } catch (Throwable ignored) {}
            speaking = false;
            duckingForSpeech = false;
            abandonSpeechAudioFocus();
            playbackState = "paused";
            emitPlaybackState();
            if (broadcast) broadcastBus("pause", false);
            return;
        }
        if (tts != null && speaking) {
            activeUtteranceId = "";
            try { tts.stop(); } catch (Throwable ignored) {}
            speaking = false;
            duckingForSpeech = false;
            abandonSpeechAudioFocus();
            playbackState = "paused";
            emitPlaybackState();
            if (broadcast) broadcastBus("pause", false);
        }
    }

    public void resumePlayback() {
        mainHandler.post(() -> resumePlaybackLocal(true));
    }

    private void resumePlaybackLocal(boolean broadcast) {
        if (muted) applyMuteLocal(false, broadcast);
        if (mediaPlayer != null && "paused".equals(playbackState)) {
            try {
                requestSpeechAudioFocus();
                onSpeechBegan();
                mediaPlayer.start();
                activeSource = "voice_pack";
                playbackState = "playing";
                emitPlaybackState();
                if (broadcast) broadcastBus("resume", false);
                return;
            } catch (Throwable ignored) {}
        }
        if ("paused".equals(playbackState) && lastText != null && !lastText.isEmpty()) {
            if (broadcast) broadcastBus("resume", false);
            speak(lastText);
        }
    }

    public void speak(String text) {
        if (text == null || text.trim().isEmpty()) return;
        // Strip markdown syntax & noisy emoji bullets so TTS sounds natural
        String clean = text.replaceAll("[*#_`~>|]", " ").replaceAll("\\s+", " ").trim();
        if (clean.isEmpty()) return;
        if (clean.length() > 1400) clean = clean.substring(0, 1400);
        lastText = clean;

        if (muted) {
            Log.i(TAG, "speak() skipped — user muted");
            playbackState = "muted";
            emitPlaybackState();
            return;
        }

        final String finalClean = clean;
        mainHandler.post(() -> {
            stopSpeakingInternal();

            int vol = getMediaVolume();
            int maxVol = getMediaMaxVolume();
            if (vol == 0 && maxVol > 0) {
                Log.w(TAG, "STREAM_MUSIC volume is 0/" + maxVol + " — user will not hear audio!");
            }

            // Priority 1: Active verified voice pack in filesDir/voices/<indian_male|indian_female>
            if (voicePack != null) {
                File clip = voicePack.getVerifiedClipForText(voicePack.getActivePackId(), finalClean);
                if (clip != null && playAudioFile(clip)) return;
            }

            // Priority 2: Wait briefly if TTS is still initializing (avoid premature silence!)
            if ("INITIALIZING".equals(ttsState)) {
                pendingSpeakText = finalClean;
                if (pendingInitFallbackRunnable != null) mainHandler.removeCallbacks(pendingInitFallbackRunnable);
                pendingInitFallbackRunnable = this::flushPendingSpeakAsFallback;
                mainHandler.postDelayed(pendingInitFallbackRunnable, 2800L);
                Log.i(TAG, "TTS still INITIALIZING — queued utterance (" + finalClean.length() + " chars)");
                return;
            }

            // Priority 3: Native Android TextToSpeech (STREAM_MUSIC + AudioFocus)
            if ("READY".equals(ttsState) && tts != null) {
                String wantedGender = prefs.getString(SecurePrefs.K_VOICE_GENDER, "male");
                if (!wantedGender.equalsIgnoreCase(lastAppliedGender)) {
                    applyPreferredVoice(wantedGender);
                }
                requestSpeechAudioFocus();
                onSpeechBegan();
                String uid = "talim_" + UUID.randomUUID();
                activeUtteranceId = uid;
                activeSource = "android_tts";
                playbackState = "playing";
                emitPlaybackState();
                broadcastBus("external_playing", true);

                Bundle params = new Bundle();
                params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC);
                params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f);
                int r = tts.speak(finalClean, TextToSpeech.QUEUE_FLUSH, params, uid);
                if (r != TextToSpeech.SUCCESS) {
                    ttsLastError = "tts.speak() returned ERROR (engine=" + ttsEnginePkg + ")";
                    Log.e(TAG, ttsLastError);
                    activeUtteranceId = "";
                    speaking = false;
                    duckingForSpeech = false;
                    abandonSpeechAudioFocus();
                    activeSource = "none";
                    playbackState = "fallback_web_tts";
                    emitPlaybackState();
                    if (wakeModeEnabled) scheduleWakeRestart(800);
                } else {
                    Log.i(TAG, "TTS speak queued OK (" + finalClean.length() + " chars, voice=" + activeVoiceLabel + ", vol=" + vol + "/" + maxVol + ")");
                }
                return;
            }

            // Priority 4: WebView speechSynthesis fallback signal
            Log.w(TAG, "TTS unavailable (state=" + ttsState + ", err=" + ttsLastError + ") — signaling WebView fallback");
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
            requestSpeechAudioFocus();
            mediaPlayer = new MediaPlayer();
            mediaPlayer.setAudioAttributes(SPEECH_AUDIO_ATTRS);
            mediaPlayer.setDataSource(file.getAbsolutePath());
            mediaPlayer.setOnCompletionListener(mp -> { releaseMediaPlayer(); onSpeechEnded(); });
            mediaPlayer.setOnErrorListener((mp, w, e) -> {
                Log.w(TAG, "MediaPlayer pack error what=" + w + " extra=" + e);
                releaseMediaPlayer();
                onSpeechEnded();
                return true;
            });
            mediaPlayer.prepare();
            onSpeechBegan();
            mediaPlayer.start();
            activeSource = "voice_pack";
            playbackState = "playing";
            emitPlaybackState();
            broadcastBus("external_playing", true);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Pack clip failed, fallback to TTS: " + t.getMessage());
            releaseMediaPlayer();
            abandonSpeechAudioFocus();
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
            pendingSpeakText = null;
            stopSpeakingInternal();
            onSpeechEnded();
            broadcastBus("stop", false);
        });
    }

    private void stopSpeakingInternal() {
        speaking = false;
        activeUtteranceId = "";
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
            abandonSpeechAudioFocus();
            duckingForSpeech = false;
            startListeningInternal(callback, true);
        });
    }

    private void startListeningInternal(ListenCallback callback, boolean userInitiated) {
        if (context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            recognizerBusy = false;
            wakeModeEnabled = false;
            if (callback != null) callback.onError("Microphone permission allow karo — phir Talk Mode start karo.");
            return;
        }
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            recognizerBusy = false;
            if (callback != null) callback.onError("Speech recognition available nahi hai.");
            return;
        }
        try {
            if (userInitiated) {
                stopListeningInternal();
            } else if (recognizer != null) {
                try { recognizer.cancel(); } catch (Throwable ignored) {}
            }
            if (recognizer == null) {
                recognizer = OfflineSpeechEngine.createBestRecognizer(context, false);
            }
            recognizerBusy = true;
            scheduleRecognizerWatchdog(userInitiated);
            recognizer.setRecognitionListener(new RecognitionListener() {
                @Override public void onReadyForSpeech(Bundle params) { if (callback != null) callback.onReady(); }
                @Override public void onBeginningOfSpeech() {}
                @Override public void onRmsChanged(float rmsdB) {}
                @Override public void onBufferReceived(byte[] buffer) {}
                @Override public void onEndOfSpeech() {
                    if (!userInitiated && wakeModeEnabled && !speaking && SESSION_ACTIVE.equals(sessionState)) {
                        setSessionPhase("Processing", "");
                        emitPlaybackState();
                    }
                }
                @Override public void onError(int error) {
                    cancelRecognizerWatchdog();
                    recognizerBusy = false;
                    // Recreate recognizer only on fatal engine/busy errors to prevent chime loops
                    if (error == SpeechRecognizer.ERROR_CLIENT
                            || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
                            || error == SpeechRecognizer.ERROR_SERVER) {
                        destroyRecognizerInternal();
                    }
                    if (callback != null) callback.onError(mapError(error));
                    if (!userInitiated && wakeModeEnabled && !speaking && !duckingForSpeech) {
                        boolean fatal = (error == SpeechRecognizer.ERROR_CLIENT
                                || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
                                || error == SpeechRecognizer.ERROR_SERVER
                                || error == SpeechRecognizer.ERROR_AUDIO
                                || error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS);
                        scheduleWakeRestart(nextWakeDelayMs(fatal));
                    }
                }
                @Override public void onResults(Bundle results) {
                    cancelRecognizerWatchdog();
                    recognizerBusy = false;
                    ArrayList<String> list = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    String best = (list != null && !list.isEmpty()) ? list.get(0) : "";
                    if (!best.trim().isEmpty()) {
                        if (callback != null) callback.onResult(best.trim());
                    } else {
                        if (callback != null) callback.onError("Kuch sunai nahi diya.");
                        if (!userInitiated && wakeModeEnabled && !speaking && !duckingForSpeech) {
                            scheduleWakeRestart(1000L);
                        }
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
            intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L);
            intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1400L);
            intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1200L);
            OfflineSpeechEngine.applyOfflineExtras(context, intent, false);
            recognizer.startListening(intent);
        } catch (Throwable t) {
            cancelRecognizerWatchdog();
            recognizerBusy = false;
            destroyRecognizerInternal();
            if (callback != null) callback.onError("Mic start failed: " + t.getMessage());
        }
    }

    public void stopListening() { mainHandler.post(this::stopListeningInternal); }

    private void stopListeningInternal() {
        cancelRecognizerWatchdog();
        recognizerBusy = false;
        destroyRecognizerInternal();
    }

    private void destroyRecognizerInternal() {
        if (recognizer != null) {
            try { recognizer.stopListening(); recognizer.cancel(); recognizer.destroy(); } catch (Throwable ignored) {}
            recognizer = null;
        }
    }

    private static String mapTtsError(int code) {
        switch (code) {
            case TextToSpeech.ERROR_SYNTHESIS: return "ERROR_SYNTHESIS";
            case TextToSpeech.ERROR_SERVICE: return "ERROR_SERVICE";
            case TextToSpeech.ERROR_OUTPUT: return "ERROR_OUTPUT";
            case TextToSpeech.ERROR_NETWORK: return "ERROR_NETWORK";
            case TextToSpeech.ERROR_NETWORK_TIMEOUT: return "ERROR_NETWORK_TIMEOUT";
            case TextToSpeech.ERROR_INVALID_REQUEST: return "ERROR_INVALID_REQUEST";
            case TextToSpeech.ERROR_NOT_INSTALLED_YET: return "ERROR_NOT_INSTALLED_YET";
            default: return "ERROR(" + code + ")";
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
        BUS_LISTENERS.remove(busListener);
        cancelPendingWakeRestart();
        cancelTtsWatchdog();
        cancelRecognizerWatchdog();
        if (pendingInitFallbackRunnable != null) {
            mainHandler.removeCallbacks(pendingInitFallbackRunnable);
            pendingInitFallbackRunnable = null;
        }
        stopListening();
        releaseMediaPlayer();
        abandonSpeechAudioFocus();
        stopBluetoothScoSafe();
        if (tts != null) { try { tts.stop(); tts.shutdown(); } catch (Throwable ignored) {} tts = null; }
    }
}
