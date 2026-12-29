package com.talim.ai;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Draggable Floating Talim AI Orb overlay & continuous cross-app Live Voice Session service:
 * - Uses bundled ic_talim_logo drawable (NO "T" monogram circle).
 * - Executes voice/screen-control commands on a dedicated background ExecutorService (never Main UI Thread).
 * - Displays a persistent phone-call-style Android notification (CHANNEL_LIVE_CALL) with
 *   LIVE VOICE SESSION status, continuously updating HH:MM:SS duration timer, active phase
 *   (Listening / Processing / Speaking), Mute/Unmute, and End Conversation action.
 * - Promotes to FOREGROUND_SERVICE_TYPE_MICROPHONE on Android 14/15 (when RECORD_AUDIO granted).
 * - Syncs Mute/Pause/Stop/Gender with WebView via VoiceController bus.
 */
public class FloatingOrbService extends Service {
    public static final String ACTION_START_TALK_MODE = "com.talim.ai.orb.START_TALK_MODE";
    public static final String ACTION_STOP_TALK_MODE = "com.talim.ai.orb.STOP_TALK_MODE";
    public static final String ACTION_END_CONVERSATION = "com.talim.ai.orb.END_CONVERSATION";
    public static final String ACTION_TOGGLE_TALK_MODE = "com.talim.ai.orb.TOGGLE_TALK_MODE";
    public static final String ACTION_TOGGLE_MUTE = "com.talim.ai.orb.TOGGLE_MUTE";
    public static final String ACTION_TOGGLE_PAUSE = "com.talim.ai.orb.TOGGLE_PAUSE";
    public static final String ACTION_STOP_PLAYBACK = "com.talim.ai.orb.STOP_PLAYBACK";
    public static final String ACTION_UPDATE_THEME = "com.talim.ai.orb.UPDATE_THEME";
    public static final String EXTRA_ACCENT = "accent_hex";

    private static final int NOTIF_ID = 4201;
    private static volatile boolean running = false;
    private static volatile boolean talkModeActive = false;
    private static volatile long sessionStartMs = 0L;
    private static volatile String currentSessionPhase = "Idle";
    private static volatile String lastOrbError = "";
    private volatile String lastHandledCmd = "";
    private volatile long lastHandledCmdMs = 0L;
    private volatile long followUpToken = 0L;

    private WindowManager wm;
    private LinearLayout rootPanel;
    private LinearLayout actionBar;
    private TextView talkChip;
    private FrameLayout orbFrame;
    private GradientDrawable orbRingBg;
    private TextView statusPill;
    private WindowManager.LayoutParams params;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService commandExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "TalimOrbCommand");
        t.setDaemon(true);
        return t;
    });
    private Runnable hidePillRunnable;
    private Runnable callTimerRunnable;
    private Bitmap appLargeIcon;

    private SecurePrefs prefs;
    private GeminiClient gemini;
    private DeviceController device;
    private VoicePackManager voicePack;
    private VoiceController voice;
    private CameraVisionController cameraVision;
    private DriveBackupManager drive;
    private ScreenAgentController agent;

    private boolean expanded = false;
    private float startTouchX, startTouchY;
    private int startX, startY;
    private boolean moved = false;

    public static boolean isRunning() { return running; }
    public static boolean isTalkModeActive() { return running && talkModeActive; }
    public static long getSessionStartMs() { return isTalkModeActive() ? sessionStartMs : 0L; }
    public static String getCurrentSessionPhase() { return isTalkModeActive() ? currentSessionPhase : "Idle"; }
    public static String getLastOrbError() { return lastOrbError; }

    public static String formatCallDuration(long elapsedMs) {
        long totalSec = Math.max(0L, elapsedMs / 1000L);
        long hrs = totalSec / 3600L;
        long mins = (totalSec % 3600L) / 60L;
        long secs = totalSec % 60L;
        return String.format(Locale.US, "%02d:%02d:%02d", hrs, mins, secs);
    }

    private final TalimAccessibilityService.OverlayVisibilityBridge overlayVisibilityBridge =
            new TalimAccessibilityService.OverlayVisibilityBridge() {
                @Override
                public android.graphics.Rect getOverlayBoundsOnScreen() {
                    if (rootPanel == null || rootPanel.getVisibility() != View.VISIBLE) return new android.graphics.Rect();
                    if (Looper.myLooper() == Looper.getMainLooper()) {
                        int[] loc = new int[2];
                        rootPanel.getLocationOnScreen(loc);
                        return new android.graphics.Rect(loc[0], loc[1], loc[0] + rootPanel.getWidth(), loc[1] + rootPanel.getHeight());
                    }
                    final android.graphics.Rect rect = new android.graphics.Rect();
                    final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                    mainHandler.post(() -> {
                        try {
                            if (rootPanel != null && rootPanel.getVisibility() == View.VISIBLE && rootPanel.isAttachedToWindow()) {
                                int[] loc = new int[2];
                                rootPanel.getLocationOnScreen(loc);
                                rect.set(loc[0], loc[1], loc[0] + rootPanel.getWidth(), loc[1] + rootPanel.getHeight());
                            }
                        } catch (Throwable ignored) {
                        } finally {
                            latch.countDown();
                        }
                    });
                    try { latch.await(150L, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
                    return rect;
                }

                @Override
                public void setOverlayTemporarilyHidden(boolean hidden) {
                    final Runnable task = () -> {
                        try {
                            if (rootPanel != null && rootPanel.isAttachedToWindow()) {
                                rootPanel.setVisibility(hidden ? View.INVISIBLE : View.VISIBLE);
                            }
                        } catch (Throwable ignored) {}
                    };
                    if (Looper.myLooper() == Looper.getMainLooper()) {
                        task.run();
                        return;
                    }
                    final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                    mainHandler.post(() -> {
                        try { task.run(); } finally { latch.countDown(); }
                    });
                    try { latch.await(200L, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
                }
            };

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = new SecurePrefs(this);
        gemini = new GeminiClient(prefs);
        device = new DeviceController(this);
        voicePack = new VoicePackManager(this, prefs);
        voice = new VoiceController(this, prefs, voicePack);
        cameraVision = new CameraVisionController(this);
        drive = new DriveBackupManager(this, prefs);
        agent = new ScreenAgentController(gemini, device, prefs, drive);
        OfflineCommandBrain.ensureSeeded(this);
        TalimAccessibilityService.setOverlayVisibilityBridge(overlayVisibilityBridge);
        try {
            appLargeIcon = BitmapFactory.decodeResource(getResources(), R.mipmap.ic_launcher);
        } catch (Throwable ignored) {}

        voice.setPlaybackStateListener(state -> mainHandler.post(() -> {
            if (state != null) {
                String ph = state.optString("sessionPhase", "");
                if (!ph.isEmpty()) currentSessionPhase = ph;
            }
            updateNotification(state);
            updateOrbStateRing();
        }));

        voice.setSessionCommandListener(new VoiceController.SessionCommandListener() {
            @Override public void onWakeStateChanged(String sessionState, boolean wakeEnabled) {
                talkModeActive = wakeEnabled;
                if (!wakeEnabled) {
                    sessionStartMs = 0L;
                    currentSessionPhase = "Idle";
                    mainHandler.post(() -> stopCallTimer());
                } else if (sessionStartMs <= 0L) {
                    sessionStartMs = System.currentTimeMillis();
                    mainHandler.post(() -> startCallTimer());
                }
                mainHandler.post(() -> {
                    updateTalkChipUI();
                    updateOrbStateRing();
                    updateNotification(voice.getVoiceStatusJson());
                });
            }
            @Override public void onSessionPhaseChanged(String phase, String detail) {
                currentSessionPhase = (phase == null || phase.isEmpty()) ? "Idle" : phase;
                mainHandler.post(() -> {
                    updateOrbStateRing();
                    updateNotification(voice.getVoiceStatusJson());
                });
            }
            @Override public void onPartialText(String partialText) {
                showStatus("… " + partialText, 2200L);
            }
            @Override public void onCommandReady(String commandText, boolean fromWakeInline) {
                currentSessionPhase = "Processing";
                mainHandler.post(() -> {
                    updateOrbStateRing();
                    updateNotification(voice.getVoiceStatusJson());
                    showStatus("Heard: " + commandText, 4000L);
                });
                commandExecutor.execute(() -> handleVoiceIntent(commandText));
            }
            @Override public void onDismissed() {
                currentSessionPhase = "Standby";
                mainHandler.post(() -> {
                    updateOrbStateRing();
                    updateNotification(voice.getVoiceStatusJson());
                    showStatus("Standby — 'Talim' bol kar bulao", 4500L);
                });
            }
        });

        startAsForeground(voice.getVoiceStatusJson());
        running = true;
        if (Settings.canDrawOverlays(this)) {
            buildOverlay();
        }
        gemini.warmUpAsync();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            // Process was restarted by OS (START_STICKY on ColorOS): do NOT silently start mic from background.
            if (talkModeActive || prefs.getBoolean(SecurePrefs.K_WAKE_MODE_ENABLED, false)) {
                talkModeActive = false;
                sessionStartMs = 0L;
                currentSessionPhase = "Paused (OS restart)";
                prefs.putBoolean(SecurePrefs.K_WAKE_MODE_ENABLED, false);
                lastOrbError = "OS restarted FloatingOrbService — tap Talk ON to resume mic.";
                updateNotification(voice != null ? voice.getVoiceStatusJson() : null);
            }
            return START_STICKY;
        }
        if (intent.getAction() != null) {
            switch (intent.getAction()) {
                case ACTION_START_TALK_MODE:
                    enableTalkMode(true);
                    break;
                case ACTION_STOP_TALK_MODE:
                case ACTION_END_CONVERSATION:
                    endConversationAndRelease();
                    break;
                case ACTION_TOGGLE_TALK_MODE:
                    if (talkModeActive) endConversationAndRelease();
                    else enableTalkMode(true);
                    break;
                case ACTION_TOGGLE_MUTE:
                    voice.setMuted(!voice.isMuted());
                    showStatus(voice.isMuted() ? "Voice muted" : "Voice unmuted", 2800L);
                    break;
                case ACTION_TOGGLE_PAUSE:
                    JSONObject st = voice.getVoiceStatusJson();
                    if ("paused".equals(st.optString("playbackState"))) voice.resumePlayback();
                    else voice.pausePlayback();
                    break;
                case ACTION_STOP_PLAYBACK:
                    followUpToken++;
                    agent.stop();
                    voice.stopSpeaking();
                    showStatus("Stopped", 2500L);
                    break;
                case ACTION_UPDATE_THEME:
                    applyOrbAccent(intent.getStringExtra(EXTRA_ACCENT));
                    break;
                default:
                    break;
            }
        }
        return START_STICKY;
    }

    private void startCallTimer() {
        stopCallTimer();
        callTimerRunnable = new Runnable() {
            @Override public void run() {
                if (!talkModeActive) return;
                updateNotification(voice != null ? voice.getVoiceStatusJson() : null);
                mainHandler.postDelayed(this, 1000L);
            }
        };
        mainHandler.postDelayed(callTimerRunnable, 1000L);
    }

    private void stopCallTimer() {
        if (callTimerRunnable != null) {
            mainHandler.removeCallbacks(callTimerRunnable);
            callTimerRunnable = null;
        }
    }

    private void endConversationAndRelease() {
        followUpToken++;
        talkModeActive = false;
        sessionStartMs = 0L;
        currentSessionPhase = "Idle";
        stopCallTimer();
        if (agent != null) agent.stop();
        if (voice != null) voice.endLiveSession();
        updateTalkChipUI();
        updateOrbStateRing();
        startAsForeground(voice != null ? voice.getVoiceStatusJson() : null);
        showStatus("Conversation ended", 2500L);
        // If no overlay permission exists, stop the service completely once live session ends
        if (!Settings.canDrawOverlays(this)) {
            stopSelf();
        }
    }

    private void enableTalkMode(boolean enable) {
        if (enable) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                talkModeActive = false;
                sessionStartMs = 0L;
                currentSessionPhase = "Permission Needed";
                lastOrbError = "Microphone permission denied.";
                stopCallTimer();
                showStatus("Microphone permission allow karo!", 6500L);
                voice.speak("Talk mode ke liye microphone permission allow karo.");
                updateTalkChipUI();
                updateOrbStateRing();
                updateNotification(voice.getVoiceStatusJson());
                return;
            }
            if (talkModeActive && voice.isWakeModeEnabled()) {
                return; // Prevent duplicate mic sessions
            }
            talkModeActive = true;
            sessionStartMs = System.currentTimeMillis();
            currentSessionPhase = "Listening";
            boolean micFgsOk = startAsForeground(voice.getVoiceStatusJson());
            if (!micFgsOk) {
                talkModeActive = false;
                sessionStartMs = 0L;
                currentSessionPhase = "Blocked (Background)";
                lastOrbError = "Android 14-17 blocked background microphone start. Open Talim AI and tap Talk ON.";
                stopCallTimer();
                updateTalkChipUI();
                updateOrbStateRing();
                updateNotification(voice.getVoiceStatusJson());
                showStatus("Open Talim AI app to start Live Voice Session", 5500L);
                return;
            }
            lastOrbError = "";
            voice.setWakeModeEnabled(true, true); // Directly enters ACTIVE_SESSION — hands-free continuous listening!
            startCallTimer();
            updateTalkChipUI();
            updateOrbStateRing();
            showStatus("🎙️ Sun raha hoon! Bolo 'YouTube kholo', 'scroll down', 'type hello'...", 6000L);
            // IMPORTANT: Do NOT call voice.speak() here — it would trigger onSpeechBegan() -> stopListening()
            // and cancel the SpeechRecognizer 5ms after starting Talk Mode!
        } else {
            endConversationAndRelease();
        }
    }

    private Notification buildNotification(JSONObject voiceState) {
        boolean muted = voiceState != null && voiceState.optBoolean("muted", false);
        String pb = voiceState != null ? voiceState.optString("playbackState", "idle") : "idle";
        boolean volZero = voiceState != null && voiceState.optBoolean("volumeZero", false);

        Intent openIntent = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPi = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
        PendingIntent mutePi = serviceActionPi(ACTION_TOGGLE_MUTE, 1);

        if (talkModeActive) {
            long start = sessionStartMs > 0L ? sessionStartMs : System.currentTimeMillis();
            String durationStr = formatCallDuration(System.currentTimeMillis() - start);
            String micStatus = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                    ? "Mic Active" : "Mic Revoked";
            String phaseText = muted ? "Muted"
                    : ("playing".equals(pb) ? (volZero ? "Speaking (vol 0!)" : "Speaking")
                    : ("Processing".equalsIgnoreCase(currentSessionPhase) ? "Processing…"
                    : ("Paused".equalsIgnoreCase(currentSessionPhase) ? "Paused (call/focus)"
                    : (VoiceController.SESSION_ACTIVE.equals(voice.getSessionState()) ? "Listening" : "Standby ('Talim')"))));

            PendingIntent endPi = serviceActionPi(ACTION_END_CONVERSATION, 5);
            Notification.Builder b = new Notification.Builder(this, TalimApp.CHANNEL_LIVE_CALL)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle("Talim AI · LIVE VOICE SESSION")
                    .setContentText(durationStr + " · " + phaseText + " · " + micStatus)
                    .setSubText("LIVE")
                    .setWhen(start)
                    .setShowWhen(true)
                    .setUsesChronometer(true)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setCategory(Notification.CATEGORY_CALL)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setContentIntent(openPi)
                    .addAction(new Notification.Action.Builder(null, muted ? "Unmute" : "Mute", mutePi).build())
                    .addAction(new Notification.Action.Builder(null, "End Conversation", endPi).build());
            if (appLargeIcon != null) b.setLargeIcon(appLargeIcon);
            return b.build();
        }

        PendingIntent talkPi = serviceActionPi(ACTION_TOGGLE_TALK_MODE, 4);
        PendingIntent stopPi = serviceActionPi(ACTION_STOP_PLAYBACK, 3);
        String subtitle = "muted".equals(pb) ? "Muted — tap Unmute to speak"
                : ("paused".equals(pb) ? "Speech paused"
                : ("playing".equals(pb) ? (volZero ? "Speaking (volume is 0!)" : "Speaking (" + voiceState.optString("activeSource", "tts") + ")")
                : (lastOrbError.isEmpty() ? "Floating orb ready — tap Talk for live voice session" : lastOrbError)));

        Notification.Builder b = new Notification.Builder(this, TalimApp.CHANNEL_ORB)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Talim AI Active")
                .setContentText(subtitle)
                .setContentIntent(openPi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(null, "Talk ON", talkPi).build())
                .addAction(new Notification.Action.Builder(null, muted ? "Unmute" : "Mute", mutePi).build())
                .addAction(new Notification.Action.Builder(null, "Stop", stopPi).build());
        if (appLargeIcon != null) b.setLargeIcon(appLargeIcon);
        return b.build();
    }

    private PendingIntent serviceActionPi(String action, int reqCode) {
        Intent i = new Intent(this, FloatingOrbService.class).setAction(action);
        return PendingIntent.getService(
                this, reqCode, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    /** Returns true if requested FGS type (including MICROPHONE when talkModeActive) was granted by Android. */
    private boolean startAsForeground(JSONObject voiceState) {
        Notification notif = buildNotification(voiceState);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            boolean wantMic = talkModeActive && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
            int fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
            if (wantMic) fgsType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            try {
                startForeground(NOTIF_ID, notif, fgsType);
                return true;
            } catch (Throwable t) {
                lastOrbError = "Microphone FGS denied: " + t.getMessage();
                try {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                } catch (Throwable ignored) {}
                return !wantMic;
            }
        } else {
            try {
                startForeground(NOTIF_ID, notif);
                return true;
            } catch (Throwable t) {
                lastOrbError = "Foreground service start failed: " + t.getMessage();
                return false;
            }
        }
    }

    private void updateNotification(JSONObject voiceState) {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.notify(NOTIF_ID, buildNotification(voiceState));
        } catch (Throwable ignored) {}
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()
        ));
    }

    private void applyOrbAccent(String hex) {
        if (orbRingBg == null) return;
        updateOrbStateRing(hex);
    }

    private void updateOrbStateRing() {
        updateOrbStateRing(null);
    }

    private void updateOrbStateRing(String accentOverride) {
        if (orbRingBg == null) return;
        int ringColor;
        if (voice != null && voice.isSpeaking()) {
            ringColor = Color.parseColor("#38BDF8"); // Blue = speaking reply
        } else if (talkModeActive && "Processing".equalsIgnoreCase(currentSessionPhase)) {
            ringColor = Color.parseColor("#A855F7"); // Purple = processing command
        } else if (talkModeActive && voice != null && VoiceController.SESSION_ACTIVE.equals(voice.getSessionState())) {
            ringColor = Color.parseColor("#22C55E"); // Green = live hands-free Talk Mode listening!
        } else if (talkModeActive) {
            ringColor = Color.parseColor("#F59E0B"); // Amber = standby ("Talim" wake word)
        } else {
            try {
                String hex = (accentOverride != null && !accentOverride.isEmpty())
                        ? accentOverride : prefs.getString(SecurePrefs.K_ORB_ACCENT, "#FF424E");
                ringColor = Color.parseColor(hex);
            } catch (Throwable ignored) {
                ringColor = Color.parseColor("#FF424E");
            }
        }
        orbRingBg.setStroke(dp(talkModeActive ? 3 : 2), ringColor);
    }

    private void updateTalkChipUI() {
        if (talkChip == null) return;
        talkChip.setText(talkModeActive ? "Talk ON" : "Talk");
        GradientDrawable d = new GradientDrawable();
        d.setColor(Color.parseColor(talkModeActive ? "#16A34A" : "#3B82F6"));
        d.setCornerRadius(dp(99));
        talkChip.setBackground(d);
    }

    private void buildOverlay() {
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (wm == null) return;

        rootPanel = new LinearLayout(this);
        rootPanel.setOrientation(LinearLayout.VERTICAL);
        rootPanel.setGravity(Gravity.END);

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        actionBar = new LinearLayout(this);
        actionBar.setOrientation(LinearLayout.HORIZONTAL);
        actionBar.setVisibility(View.GONE);
        actionBar.setPadding(dp(8), dp(6), dp(8), dp(6));
        GradientDrawable barBg = new GradientDrawable();
        barBg.setColor(Color.parseColor("#E0100A14"));
        barBg.setCornerRadius(dp(99));
        barBg.setStroke(dp(1), Color.parseColor("#55FFFFFF"));
        actionBar.setBackground(barBg);

        talkChip = makeChip(talkModeActive ? "Talk ON" : "Talk", talkModeActive ? "#16A34A" : "#3B82F6", v -> {
            toggleBar(false);
            enableTalkMode(!talkModeActive);
        });
        actionBar.addView(talkChip);
        actionBar.addView(makeChip("Read", "#2563EB", v -> readCurrentScreen()));
        actionBar.addView(makeChip("Stop", "#EF4444", v -> {
            agent.stop();
            voice.stopSpeaking();
            if (talkModeActive) enableTalkMode(false);
            showStatus("Stopped", 2200L);
        }));
        actionBar.addView(makeChip("App", "#334155", v -> {
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(i);
            toggleBar(false);
        }));
        actionBar.addView(makeChip("✕", "#475569", v -> stopSelf()));

        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        );
        barLp.rightMargin = dp(8);
        topRow.addView(actionBar, barLp);

        // Bundled brand logo inside circular live-status ring (NO "T" monogram!)
        orbFrame = new FrameLayout(this);
        orbRingBg = new GradientDrawable();
        orbRingBg.setShape(GradientDrawable.OVAL);
        orbRingBg.setColor(Color.parseColor("#E6140D18"));
        updateOrbStateRing();
        orbFrame.setBackground(orbRingBg);
        orbFrame.setElevation(dp(8));
        orbFrame.setPadding(dp(8), dp(8), dp(8), dp(8));

        ImageView logoView = new ImageView(this);
        logoView.setImageResource(R.drawable.ic_talim_logo);
        logoView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        logoView.setAdjustViewBounds(true);
        logoView.setContentDescription("Talim AI");
        FrameLayout.LayoutParams logoLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER
        );
        orbFrame.addView(logoView, logoLp);

        LinearLayout.LayoutParams orbLp = new LinearLayout.LayoutParams(dp(56), dp(56));
        topRow.addView(orbFrame, orbLp);
        rootPanel.addView(topRow);

        statusPill = new TextView(this);
        statusPill.setVisibility(View.GONE);
        statusPill.setTextColor(Color.WHITE);
        statusPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        statusPill.setMaxWidth(dp(260));
        statusPill.setPadding(dp(12), dp(7), dp(12), dp(7));
        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setColor(Color.parseColor("#EB0F0B16"));
        pillBg.setCornerRadius(dp(14));
        pillBg.setStroke(dp(1), Color.parseColor("#55FFFFFF"));
        statusPill.setBackground(pillBg);
        statusPill.setOnClickListener(v -> statusPill.setVisibility(View.GONE));

        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        );
        pillLp.topMargin = dp(6);
        rootPanel.addView(statusPill, pillLp);

        DisplayMetrics dm = getResources().getDisplayMetrics();
        params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
        );
        params.gravity = Gravity.TOP | Gravity.START;
        params.x = dm.widthPixels - dp(70);
        params.y = dm.heightPixels / 3;

        attachDragAndTap();
        try {
            wm.addView(rootPanel, params);
        } catch (Throwable t) {
            lastOrbError = "Overlay addView failed: " + t.getMessage();
            stopSelf();
        }
    }

    private TextView makeChip(String label, String bgHex, View.OnClickListener click) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(10), dp(6), dp(10), dp(6));
        GradientDrawable d = new GradientDrawable();
        d.setColor(Color.parseColor(bgHex));
        d.setCornerRadius(dp(99));
        tv.setBackground(d);
        tv.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        );
        lp.leftMargin = dp(4);
        tv.setLayoutParams(lp);
        return tv;
    }

    private void attachDragAndTap() {
        orbFrame.setOnTouchListener((v, event) -> {
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    startTouchX = event.getRawX();
                    startTouchY = event.getRawY();
                    startX = params.x;
                    startY = params.y;
                    moved = false;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    int dx = Math.round(event.getRawX() - startTouchX);
                    int dy = Math.round(event.getRawY() - startTouchY);
                    if (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6)) moved = true;
                    if (moved) {
                        params.x = startX + dx;
                        params.y = startY + dy;
                        try { wm.updateViewLayout(rootPanel, params); } catch (Throwable ignored) {}
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (!moved) toggleBar(!expanded);
                    return true;
                default:
                    return false;
            }
        });
    }

    private void toggleBar(boolean show) {
        expanded = show;
        if (actionBar != null) actionBar.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    private void showStatus(String msg) {
        showStatus(msg, 4500L);
    }

    private void showStatus(String msg, long autoHideMs) {
        mainHandler.post(() -> {
            if (statusPill == null) return;
            statusPill.setText(msg);
            statusPill.setVisibility(View.VISIBLE);
            if (hidePillRunnable != null) mainHandler.removeCallbacks(hidePillRunnable);
            if (autoHideMs > 0) {
                hidePillRunnable = () -> { if (statusPill != null) statusPill.setVisibility(View.GONE); };
                mainHandler.postDelayed(hidePillRunnable, autoHideMs);
            }
        });
    }

    private void readCurrentScreen() {
        toggleBar(false);
        TalimAccessibilityService acc = TalimAccessibilityService.getInstance();
        if (acc == null) {
            showStatus("Accessibility OFF — enable Screen Control in Talim AI", 6000L);
            voice.speak("Accessibility screen control on karo.");
            return;
        }
        showStatus("Reading screen...", 5000L);
        commandExecutor.execute(() -> {
            TalimAccessibilityService.ScreenSnapshot probe = acc.captureScreenSnapshot(false);
            boolean wantVision = probe.elements.size() < 5 && prefs.getBoolean(SecurePrefs.K_USE_VISION_SCREEN, true);
            TalimAccessibilityService.SynchronizedFrame frame = acc.captureSynchronizedFrame(720, 62, wantVision);
            TalimAccessibilityService.ScreenSnapshot snap = frame.snapshot;
            GeminiClient.GeminiReply reply = gemini.readAndExplainScreen(null, snap, frame.jpegBase64);
            if (reply.ok) {
                showStatus(reply.text + " (" + reply.latencyMs + "ms)", 8000L);
                voice.speak(reply.text);
                drive.appendOrbLog("Read screen: " + snap.packageName, "orb");
            } else {
                String offlineSummary = OfflineCommandBrain.summarizeSnapshotOffline(snap);
                showStatus(offlineSummary, 8000L);
                voice.speak(offlineSummary);
                drive.appendOrbLog("Offline read screen: " + snap.packageName, "orb");
            }
        });
    }

    private void handleVoiceIntent(String text) {
        if (text == null || text.trim().isEmpty()) return;
        String cleanCmd = text.trim();
        long now = System.currentTimeMillis();
        if (cleanCmd.equalsIgnoreCase(lastHandledCmd) && (now - lastHandledCmdMs) < 1200L) {
            return; // Ignore duplicate rapid STT callback
        }
        lastHandledCmd = cleanCmd;
        lastHandledCmdMs = now;
        text = cleanCmd;
        String q = text.toLowerCase(Locale.ROOT);
        drive.appendOrbLog(text, "orb");

        if (q.matches(".*(talk\\s+mode\\s+(off|band|stop)|mic\\s+band\\s+karo|stop\\s+listening|end\\s+conversation).*")) {
            mainHandler.post(this::endConversationAndRelease);
            voice.speak("Talk mode band kar diya.");
            return;
        }
        if (VoiceController.isDismissCommand(text)) {
            voice.forceExitActiveSession();
            mainHandler.post(this::updateOrbStateRing);
            showStatus("Standby — 'Talim' bol kar bulao.", 4500L);
            voice.speak("Theek hai, zaroorat ho to Talim bol kar bula lena.");
            return;
        }
        VoiceController.WakeParseResult wp = VoiceController.parseWakeWord(text);
        if (wp.matched && wp.inlineCommand.isEmpty()) {
            showStatus("Active — boliye...", 3500L);
            voice.speak("Haan boliye, main Talim AI sun raha hoon.");
            return;
        }
        if (wp.matched && !wp.inlineCommand.isEmpty()) {
            text = wp.inlineCommand;
            q = text.toLowerCase(Locale.ROOT);
        }

        // Unified v1.9.0 Read -> Act command engine (handles Emergency Stop, Confirmation Yes/No,
        // strict Camera Vision separation, Instagram semantics, Aim Grid, Typing, Navigation, Multi-Step, & Offline!)
        JSONObject direct = VoiceCommandEngine.processCommand(device, text);
        if (direct.optBoolean("needsCameraVision", false)) {
            boolean useFront = direct.optBoolean("useFront", CameraVisionController.wantsFrontCamera(text));
            final String qFinal = direct.optString("goal", text);
            cameraVision.captureSingleFrameAsync(useFront, new CameraVisionController.CaptureListener() {
                @Override public void onCameraState(boolean active, String facing) {
                    if (active) showStatus("📷 Camera active (" + facing + ") — 1 frame...", 4000L);
                }
                @Override public void onResult(boolean ok, boolean needsPerm, String b64, String facing, String err) {
                    if (!ok) {
                        String msg = needsPerm ? "Camera permission Talim AI app me allow karo." : ("Camera error: " + err);
                        showStatus(msg, 6000L);
                        voice.speak(msg);
                        return;
                    }
                    GeminiClient.GeminiReply r = gemini.analyzeCameraFrame(qFinal, b64);
                    String out = r.ok ? r.text : r.error;
                    showStatus("📷 " + out, 7500L);
                    voice.speak(out);
                }
            });
            return;
        }
        if (direct.optBoolean("needsReadScreen", false)) {
            String spoken = direct.optString("spoken", "");
            if (!spoken.isEmpty() && !OfflineSpeechEngine.isInternetAvailable(this)) {
                showStatus(spoken, 7500L);
                voice.speak(spoken);
                return;
            }
            readCurrentScreen();
            return;
        }
        if (direct.optBoolean("handled", false)) {
            String act = direct.optString("action", "");
            if ("stop_listening".equals(act)) {
                mainHandler.post(this::endConversationAndRelease);
                voice.speak("Talk mode band kar diya.");
                return;
            }
            if ("dismiss_wake".equals(act)) {
                voice.forceExitActiveSession();
                mainHandler.post(this::updateOrbStateRing);
                showStatus("Standby — 'Talim' bol kar bulao.", 4500L);
                voice.speak("Theek hai, zaroorat ho to Talim bol kar bula lena.");
                return;
            }
            boolean ok = direct.optBoolean("ok", false);
            String spoken = direct.optString("spoken", ok ? "Done." : direct.optString("reason", direct.optString("error", "Action blocked.")));
            showStatus(ok ? ("✓ " + spoken) : direct.optString("reason", direct.optString("error", spoken)), 5000L);
            if (!spoken.isEmpty()) voice.speak(spoken);
            return;
        }

        if (q.contains("notification") && (q.contains("padh") || q.contains("read") || q.contains("batao"))) {
            String summary = TalimNotificationListener.getRecentReadableSummary(5);
            showStatus(summary, 7000L);
            voice.speak(summary);
            return;
        }

        // Fallback to ScreenAgentController for remaining compound/app-launch macros
        JSONObject legacyDirect = ScreenAgentController.tryDirectAction(device, text);
        if (legacyDirect.optBoolean("needsReadScreen", false)) {
            readCurrentScreen();
            return;
        }
        if (legacyDirect.optBoolean("handled", false)) {
            boolean ok = legacyDirect.optBoolean("ok", false);
            String spoken = legacyDirect.optString("spoken", ok ? "Done." : legacyDirect.optString("reason", legacyDirect.optString("error", "Action blocked.")));
            showStatus(ok ? spoken : legacyDirect.optString("reason", legacyDirect.optString("error", spoken)), 4500L);
            voice.speak(spoken);
            String followUp = legacyDirect.optString("followUpGoal", "").trim();
            if (ok && !followUp.isEmpty()) {
                final long token = ++followUpToken;
                mainHandler.postDelayed(() -> {
                    if (!running || token != followUpToken) return;
                    agent.runGoalAsync(followUp, false, new ScreenAgentController.AgentCallback() {
                        @Override public void onStep(int step, String action, String message, long latencyMs) {
                            showStatus("Step " + step + ": " + message + " (" + latencyMs + "ms)", 4000L);
                        }
                        @Override public void onFinished(boolean success, String summary) {
                            showStatus(summary, 6000L);
                            voice.speak(summary);
                        }
                    });
                }, 1400);
            }
            return;
        }
        if (legacyDirect.optBoolean("needsAgent", false)) {
            String goal = legacyDirect.optString("goal", text);
            showStatus("Running: " + goal, 4500L);
            voice.speak("Screen par kar raha hoon: " + goal);
            agent.runGoalAsync(goal, false, new ScreenAgentController.AgentCallback() {
                @Override public void onStep(int step, String action, String message, long latencyMs) {
                    showStatus("Step " + step + ": " + message + " (" + latencyMs + "ms)", 4000L);
                }
                @Override public void onFinished(boolean success, String summary) {
                    showStatus(summary, 6000L);
                    voice.speak(summary);
                }
            });
            return;
        }

        // Fast Gemini Q&A with automatic live Google Search grounding on time-sensitive queries
        final String cmdText = text;
        final String cmdQ = q;
        TalimAccessibilityService acc = TalimAccessibilityService.getInstance();
        String screenCtx = (acc != null && cmdQ.contains("screen")) ? acc.captureScreenSnapshot(false).compactText : "";
        String sys = "You are Talim AI floating assistant. Reply ultra-concisely (1-3 sentences) in Hinglish/Hindi/English.";
        String prompt = screenCtx.isEmpty() ? cmdText : ("User asked: " + cmdText + "\nCurrent screen:\n" + screenCtx);
        GeminiClient.GeminiReply r = gemini.generateFast(sys, prompt, null, "MINIMAL", 260, false, true);
        String out = r.ok ? r.text : r.error;
        String badge = r.ok ? (" (" + r.latencyMs + "ms" + (r.grounded ? " · Live" : "") + ")") : "";
        showStatus(out + badge, 7000L);
        voice.speak(out);
    }

    @Override
    public void onDestroy() {
        running = false;
        talkModeActive = false;
        sessionStartMs = 0L;
        currentSessionPhase = "Idle";
        followUpToken++;
        stopCallTimer();
        TalimAccessibilityService.clearOverlayVisibilityBridge(overlayVisibilityBridge);
        if (hidePillRunnable != null) mainHandler.removeCallbacks(hidePillRunnable);
        commandExecutor.shutdownNow();
        if (agent != null) agent.stop();
        if (voice != null) voice.release();
        if (wm != null && rootPanel != null) {
            try { wm.removeView(rootPanel); } catch (Throwable ignored) {}
        }
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
