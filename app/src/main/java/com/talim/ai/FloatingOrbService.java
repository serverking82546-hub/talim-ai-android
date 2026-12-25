package com.talim.ai;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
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
import android.util.Log;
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

/**
 * Draggable Floating Talim AI Orb overlay using the bundled app brand logo drawable
 * (NO "T" monogram circle), subtle theme ring, quick-action bar, and notification
 * playback controls (Mute/Unmute, Pause/Resume, Stop) synced with VoiceController.
 */
public class FloatingOrbService extends Service {
    public static final String ACTION_TOGGLE_MUTE = "com.talim.ai.orb.TOGGLE_MUTE";
    public static final String ACTION_TOGGLE_PAUSE = "com.talim.ai.orb.TOGGLE_PAUSE";
    public static final String ACTION_STOP_PLAYBACK = "com.talim.ai.orb.STOP_PLAYBACK";
    public static final String ACTION_START_VOICE_CONTROL = "com.talim.ai.orb.START_VOICE_CONTROL";
    public static final String ACTION_TOGGLE_VOICE_CONTROL = "com.talim.ai.orb.TOGGLE_VOICE_CONTROL";
    public static final String ACTION_STOP_VOICE_CONTROL = "com.talim.ai.orb.STOP_VOICE_CONTROL";
    public static final String ACTION_UPDATE_THEME = "com.talim.ai.orb.UPDATE_THEME";
    public static final String EXTRA_ACCENT = "accent_hex";

    private static final int NOTIF_ID = 4201;
    private static volatile boolean running = false;
    private static volatile boolean voiceControlEnabled = false;

    private WindowManager wm;
    private LinearLayout rootPanel;
    private LinearLayout actionBar;
    private FrameLayout orbFrame;
    private GradientDrawable orbRingBg;
    private TextView statusPill;
    private WindowManager.LayoutParams params;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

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
    public static boolean isVoiceControlEnabled() { return voiceControlEnabled; }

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

        voice.setPlaybackStateListener(state -> mainHandler.post(() -> updateNotification(state)));
        voice.setSessionCommandListener(new VoiceController.SessionCommandListener() {
            @Override public void onWakeStateChanged(String sessionState, boolean wakeEnabled) {
                voiceControlEnabled = wakeEnabled;
                updateNotification(voice.getVoiceStatusJson());
                showStatus(wakeEnabled
                        ? ("ACTIVE_SESSION".equals(sessionState) ? "Hands-free active — say a command" : "Listening for Talim")
                        : "Hands-free voice paused");
            }
            @Override public void onCommandReady(String commandText, boolean fromWakeInline) {
                handleVoiceIntent(commandText);
            }
            @Override public void onDismissed() {
                showStatus("Standby — say “Talim” to resume");
            }
            @Override public void onWakeStatusChanged(String message) {
                showStatus(message);
            }
        });

        startAsForeground(voice.getVoiceStatusJson());
        if (!Settings.canDrawOverlays(this)) {
            stopSelf();
            return;
        }
        running = true;
        buildOverlay();
        gemini.warmUpAsync();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            switch (intent.getAction()) {
                case ACTION_TOGGLE_MUTE:
                    voice.setMuted(!voice.isMuted());
                    showStatus(voice.isMuted() ? "Voice muted" : "Voice unmuted");
                    break;
                case ACTION_TOGGLE_PAUSE:
                    JSONObject st = voice.getVoiceStatusJson();
                    if ("paused".equals(st.optString("playbackState"))) voice.resumePlayback();
                    else voice.pausePlayback();
                    break;
                case ACTION_STOP_PLAYBACK:
                    agent.stop();
                    voice.stopSpeaking();
                    setVoiceControlEnabled(false);
                    showStatus("Hands-free voice stopped");
                    break;
                case ACTION_START_VOICE_CONTROL:
                    setVoiceControlEnabled(true);
                    break;
                case ACTION_TOGGLE_VOICE_CONTROL:
                    setVoiceControlEnabled(!voice.isWakeModeEnabled());
                    break;
                case ACTION_STOP_VOICE_CONTROL:
                    setVoiceControlEnabled(false);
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

    private void setVoiceControlEnabled(boolean enabled) {
        if (!enabled) {
            voice.setWakeModeEnabled(false);
            voiceControlEnabled = false;
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(NOTIF_ID, buildNotification(voice.getVoiceStatusJson()),
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIF_ID, buildNotification(voice.getVoiceStatusJson()), 0);
                }
            } catch (RuntimeException e) {
                Log.e("TalimOrb", "Could not remove microphone foreground-service type", e);
            }
            showStatus("Hands-free voice paused");
            updateNotification(voice.getVoiceStatusJson());
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            voice.setWakeModeEnabled(false);
            voiceControlEnabled = false;
            showStatus("Microphone permission is not granted — open Talim permissions");
            updateNotification(voice.getVoiceStatusJson());
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_ID, buildNotification(voice.getVoiceStatusJson()),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                                | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, buildNotification(voice.getVoiceStatusJson()),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            }
            voice.setWakeModeEnabled(true);
            voiceControlEnabled = voice.isWakeModeEnabled();
            showStatus("Hands-free on — say “Talim” to give a command");
            updateNotification(voice.getVoiceStatusJson());
        } catch (RuntimeException e) {
            voice.setWakeModeEnabled(false);
            voiceControlEnabled = false;
            Log.e("TalimOrb", "Could not start microphone foreground service", e);
            showStatus("Microphone service blocked: " + e.getMessage());
            updateNotification(voice.getVoiceStatusJson());
        }
    }

    private Notification buildNotification(JSONObject voiceState) {
        boolean muted = voiceState != null && voiceState.optBoolean("muted", false);
        String pb = voiceState != null ? voiceState.optString("playbackState", "idle") : "idle";
        boolean wakeEnabled = voiceState != null && voiceState.optBoolean("wakeModeEnabled", false);

        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
        PendingIntent mutePi = serviceActionPi(ACTION_TOGGLE_MUTE, 1);
        PendingIntent pausePi = serviceActionPi(ACTION_TOGGLE_PAUSE, 2);
        PendingIntent stopPi = serviceActionPi(ACTION_STOP_PLAYBACK, 3);
        PendingIntent micPi = serviceActionPi(ACTION_TOGGLE_VOICE_CONTROL, 4);

        boolean volZero = voiceState != null && voiceState.optBoolean("volumeZero", false);
        String subtitle = "muted".equals(pb) ? "Muted — tap Unmute to speak"
                : ("paused".equals(pb) ? "Speech paused"
                : ("playing".equals(pb) ? (volZero ? "Speaking (volume is 0!)" : "Speaking (" + voiceState.optString("activeSource", "tts") + ")")
                : (wakeEnabled ? "Hands-free listening for Talim" : "Floating orb ready — hands-free paused")));

        return new Notification.Builder(this, TalimApp.CHANNEL_ORB)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Talim AI Active")
                .setContentText(subtitle)
                .setContentIntent(openPi)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, muted ? "Unmute" : "Mute", mutePi).build())
                .addAction(new Notification.Action.Builder(null, "paused".equals(pb) ? "Resume" : "Pause", pausePi).build())
                .addAction(new Notification.Action.Builder(null, wakeEnabled ? "Pause mic" : "Resume mic", micPi).build())
                .addAction(new Notification.Action.Builder(null, "Stop voice", stopPi).build())
                .build();
    }

    private PendingIntent serviceActionPi(String action, int reqCode) {
        Intent i = new Intent(this, FloatingOrbService.class).setAction(action);
        return PendingIntent.getService(
                this, reqCode, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    private void startAsForeground(JSONObject voiceState) {
        Notification notif = buildNotification(voiceState);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIF_ID, notif);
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
        int ringColor;
        try {
            ringColor = Color.parseColor(hex != null && !hex.isEmpty() ? hex : prefs.getString(SecurePrefs.K_ORB_ACCENT, "#FF424E"));
        } catch (Throwable ignored) {
            ringColor = Color.parseColor("#FF424E");
        }
        orbRingBg.setStroke(dp(2), ringColor);
    }

    private void buildOverlay() {
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (wm == null) {
            Log.e("TalimOrb", "Overlay unavailable: WindowManager is null");
            stopSelf();
            return;
        }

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
        barBg.setColor(Color.parseColor("#D9100A14"));
        barBg.setCornerRadius(dp(99));
        barBg.setStroke(dp(1), Color.parseColor("#55FFFFFF"));
        actionBar.setBackground(barBg);

        actionBar.addView(makeChip("Read", "#3B82F6", v -> readCurrentScreen()));
        actionBar.addView(makeChip("Mic", "#7C3AED", v -> setVoiceControlEnabled(!voice.isWakeModeEnabled())));
        actionBar.addView(makeChip("Voice", "#FF424E", v -> listenAndAct()));
        actionBar.addView(makeChip("Stop", "#EF4444", v -> {
            agent.stop();
            voice.stopSpeaking();
            setVoiceControlEnabled(false);
            showStatus("Stopped");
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

        // Bundled brand logo inside circular theme ring (NO "T" monogram!)
        orbFrame = new FrameLayout(this);
        orbRingBg = new GradientDrawable();
        orbRingBg.setShape(GradientDrawable.OVAL);
        orbRingBg.setColor(Color.parseColor("#E6140D18"));
        applyOrbAccent(prefs.getString(SecurePrefs.K_ORB_ACCENT, "#FF424E"));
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
        pillBg.setColor(Color.parseColor("#E60F0B16"));
        pillBg.setCornerRadius(dp(14));
        pillBg.setStroke(dp(1), Color.parseColor("#44FFFFFF"));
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
            Log.e("TalimOrb", "Could not add floating overlay", t);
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
        actionBar.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    private void showStatus(String msg) {
        mainHandler.post(() -> {
            if (statusPill == null) return;
            statusPill.setText(msg);
            statusPill.setVisibility(View.VISIBLE);
        });
    }

    private void readCurrentScreen() {
        toggleBar(false);
        TalimAccessibilityService acc = TalimAccessibilityService.getInstance();
        if (acc == null) {
            showStatus("Accessibility OFF — enable Screen Control in Talim AI");
            voice.speak("Accessibility screen control on karo.");
            return;
        }
        showStatus("Reading screen with Gemini...");
        voice.speak("Screen padh raha hoon.");
        new Thread(() -> {
            TalimAccessibilityService.ScreenSnapshot snap = acc.captureScreenSnapshot();
            String jpeg = (snap.elements.size() < 5 && prefs.getBoolean(SecurePrefs.K_USE_VISION_SCREEN, true))
                    ? acc.captureScreenshotBase64(720, 62) : null;
            GeminiClient.GeminiReply reply = gemini.readAndExplainScreen(null, snap, jpeg);
            if (reply.ok) {
                showStatus(reply.text + " (" + reply.latencyMs + "ms)");
                voice.speak(reply.text);
                drive.appendOrbLog("Read screen: " + snap.packageName, "orb");
            } else {
                showStatus(reply.error);
                voice.speak(reply.error);
            }
        }, "TalimOrbRead").start();
    }

    private void listenAndAct() {
        toggleBar(false);
        showStatus("Listening...");
        voice.startListening(new VoiceController.ListenCallback() {
            @Override public void onReady() { showStatus("Bolne ke liye ready..."); }
            @Override public void onPartial(String text) { showStatus("\"" + text + "\""); }
            @Override public void onError(String message) { showStatus(message); }
            @Override public void onResult(String text) {
                showStatus("Thinking: " + text);
                handleVoiceIntent(text);
            }
        });
    }

    private void handleVoiceIntent(String text) {
        String q = text.toLowerCase();
        drive.appendOrbLog(text, "orb");

        if (VoiceController.isDismissCommand(text)) {
            voice.forceExitActiveSession();
            showStatus("Standby — 'Talim' bol kar bulao.");
            voice.speak("Theek hai, zaroorat ho to Talim bol kar bula lena.");
            return;
        }
        VoiceController.WakeParseResult wp = VoiceController.parseWakeWord(text);
        if (wp.matched && wp.inlineCommand.isEmpty()) {
            showStatus("Active — boliye...");
            voice.speak("Haan boliye, main Talim AI sun raha hoon.");
            return;
        }
        if (wp.matched && !wp.inlineCommand.isEmpty()) {
            text = wp.inlineCommand;
            q = text.toLowerCase();
        }

        if (CameraVisionController.isCameraVisionCommand(text)) {
            boolean useFront = CameraVisionController.wantsFrontCamera(text);
            final String qFinal = text;
            cameraVision.captureSingleFrameAsync(useFront, new CameraVisionController.CaptureListener() {
                @Override public void onCameraState(boolean active, String facing) {
                    if (active) showStatus("📷 Camera active (" + facing + ") — 1 frame...");
                }
                @Override public void onResult(boolean ok, boolean needsPerm, String b64, String facing, String err) {
                    if (!ok) {
                        String msg = needsPerm ? "Camera permission Talim AI app me allow karo." : ("Camera error: " + err);
                        showStatus(msg);
                        voice.speak(msg);
                        return;
                    }
                    GeminiClient.GeminiReply r = gemini.analyzeCameraFrame(qFinal, b64);
                    String out = r.ok ? r.text : r.error;
                    showStatus("📷 " + out);
                    voice.speak(out);
                }
            });
            return;
        }

        if (q.matches(".*(screen.*(padh|read|kya\\s+hai|kya\\s+likha|explain|batao|sunao)|kya\\s+likha\\s+hai|read\\s+(this|screen)|स्क्रीन.*(पढ़|क्या\\s+लिखा|बताओ|सुनाओ)).*")) {
            readCurrentScreen(); return;
        }
        if (q.contains("notification") && (q.contains("padh") || q.contains("read") || q.contains("batao"))) {
            String summary = TalimNotificationListener.getRecentReadableSummary(5);
            showStatus(summary);
            voice.speak(summary);
            return;
        }
        if (q.contains("torch") || q.contains("flashlight")) {
            device.toggleTorch();
            showStatus("Flashlight toggled");
            voice.speak("Flashlight toggle kar di.");
            return;
        }
        // Unified Read -> Act direct screen control & instant voice app launch (always speaks confirmation/error!)
        JSONObject direct = ScreenAgentController.tryDirectAction(device, text);
        if (direct.optBoolean("handled", false)) {
            boolean ok = direct.optBoolean("ok", false);
            String spoken = direct.optString("spoken", ok ? "Done." : direct.optString("reason", direct.optString("error", "Action blocked.")));
            showStatus(ok ? spoken : direct.optString("reason", direct.optString("error", spoken)));
            voice.speak(spoken);
            String followUp = direct.optString("followUpGoal", "").trim();
            if (ok && !followUp.isEmpty()) {
                mainHandler.postDelayed(() -> agent.runGoalAsync(followUp, false, new ScreenAgentController.AgentCallback() {
                    @Override public void onStep(int step, String action, String message, long latencyMs) {
                        showStatus("Step " + step + ": " + message + " (" + latencyMs + "ms)");
                    }
                    @Override public void onFinished(boolean success, String summary) {
                        showStatus(summary);
                        voice.speak(summary);
                    }
                }), 1400);
            }
            return;
        }
        if (direct.optBoolean("needsAgent", false)) {
            String goal = direct.optString("goal", text);
            showStatus("Running: " + goal);
            voice.speak("Screen par kar raha hoon: " + goal);
            agent.runGoalAsync(goal, false, new ScreenAgentController.AgentCallback() {
                @Override public void onStep(int step, String action, String message, long latencyMs) {
                    showStatus("Step " + step + ": " + message + " (" + latencyMs + "ms)");
                }
                @Override public void onFinished(boolean success, String summary) {
                    showStatus(summary);
                    voice.speak(summary);
                }
            });
            return;
        }

        // Fast Gemini Q&A with automatic live Google Search grounding on time-sensitive queries
        final String cmdText = text;
        final String cmdQ = q;
        new Thread(() -> {
            TalimAccessibilityService acc = TalimAccessibilityService.getInstance();
            String screenCtx = (acc != null && cmdQ.contains("screen")) ? acc.captureScreenSnapshot().compactText : "";
            String sys = "You are Talim AI floating assistant. Reply ultra-concisely (1-3 sentences) in Hinglish/Hindi/English.";
            String prompt = screenCtx.isEmpty() ? cmdText : ("User asked: " + cmdText + "\nCurrent screen:\n" + screenCtx);
            GeminiClient.GeminiReply r = gemini.generateFast(sys, prompt, null, "MINIMAL", 260, false, true);
            String out = r.ok ? r.text : r.error;
            String badge = r.ok ? (" (" + r.latencyMs + "ms" + (r.grounded ? " · Live" : "") + ")") : "";
            showStatus(out + badge);
            voice.speak(out);
        }, "TalimOrbAsk").start();
    }

    @Override
    public void onDestroy() {
        running = false;
        voiceControlEnabled = false;
        if (agent != null) agent.stop();
        if (voice != null) {
            voice.setWakeModeEnabled(false);
            voice.release();
        }
        if (wm != null && rootPanel != null) {
            try { wm.removeView(rootPanel); } catch (Throwable ignored) {}
        }
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
