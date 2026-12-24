package com.talim.ai;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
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
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Draggable Floating Talim AI Orb overlay that stays above ANY app:
 * - Tap orb to toggle compact quick-control bar: Read Screen, Voice Cmd, Stop, Open App.
 * - Live floating status pill displays Gemini fast replies & screen-agent steps.
 * - Instant Stop button halts autonomous screen actions immediately.
 */
public class FloatingOrbService extends Service {
    private static final int NOTIF_ID = 4201;
    private static volatile boolean running = false;

    private WindowManager wm;
    private LinearLayout rootPanel;
    private LinearLayout actionBar;
    private TextView orbButton;
    private TextView statusPill;
    private WindowManager.LayoutParams params;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private SecurePrefs prefs;
    private GeminiClient gemini;
    private DeviceController device;
    private VoiceController voice;
    private SupabaseSyncClient supabase;
    private ScreenAgentController agent;

    private boolean expanded = false;
    private float startTouchX, startTouchY;
    private int startX, startY;
    private boolean moved = false;

    public static boolean isRunning() {
        return running;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = new SecurePrefs(this);
        gemini = new GeminiClient(prefs);
        device = new DeviceController(this);
        voice = new VoiceController(this, prefs);
        supabase = new SupabaseSyncClient(prefs);
        agent = new ScreenAgentController(gemini, device, prefs, supabase);

        startAsForeground();
        if (!Settings.canDrawOverlays(this)) {
            stopSelf();
            return;
        }
        running = true;
        buildOverlay();
        gemini.warmUpAsync();
    }

    private void startAsForeground() {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        Notification notif = new Notification.Builder(this, TalimApp.CHANNEL_ORB)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Talim AI Active")
                .setContentText("Floating orb ready for voice & screen control")
                .setContentIntent(pi)
                .setOngoing(true)
                .build();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIF_ID, notif);
        }
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()
        ));
    }

    private void buildOverlay() {
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (wm == null) return;

        rootPanel = new LinearLayout(this);
        rootPanel.setOrientation(LinearLayout.VERTICAL);
        rootPanel.setGravity(Gravity.END);

        // Main row: optional quick-action bar + glowing draggable orb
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
        actionBar.addView(makeChip("Voice", "#FF424E", v -> listenAndAct()));
        actionBar.addView(makeChip("Stop", "#EF4444", v -> {
            agent.stop();
            voice.stopSpeaking();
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

        orbButton = new TextView(this);
        orbButton.setText("T");
        orbButton.setTextColor(Color.WHITE);
        orbButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        orbButton.setTypeface(Typeface.DEFAULT_BOLD);
        orbButton.setGravity(Gravity.CENTER);
        GradientDrawable orbBg = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{Color.parseColor("#FF424E"), Color.parseColor("#3B82F6")}
        );
        orbBg.setShape(GradientDrawable.OVAL);
        orbBg.setStroke(dp(2), Color.parseColor("#BFFFFFFF"));
        orbButton.setBackground(orbBg);
        orbButton.setElevation(dp(8));

        LinearLayout.LayoutParams orbLp = new LinearLayout.LayoutParams(dp(52), dp(52));
        topRow.addView(orbButton, orbLp);
        rootPanel.addView(topRow);

        statusPill = new TextView(this);
        statusPill.setVisibility(View.GONE);
        statusPill.setTextColor(Color.WHITE);
        statusPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        statusPill.setMaxWidth(dp(250));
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
        params.x = dm.widthPixels - dp(66);
        params.y = dm.heightPixels / 3;

        attachDragAndTap();
        try {
            wm.addView(rootPanel, params);
        } catch (Throwable ignored) {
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
        orbButton.setOnTouchListener((v, event) -> {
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
                    if (!moved) {
                        toggleBar(!expanded);
                    }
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
            voice.speak("Accessibility service on karo.");
            return;
        }
        showStatus("Reading screen with Gemini...");
        new Thread(() -> {
            TalimAccessibilityService.ScreenSnapshot snap = acc.captureScreenSnapshot();
            String jpeg = null;
            if (snap.elements.size() < 5 && prefs.getBoolean(SecurePrefs.K_USE_VISION_SCREEN, true)) {
                jpeg = acc.captureScreenshotBase64(720, 62);
            }
            GeminiClient.GeminiReply reply = gemini.readAndExplainScreen(null, snap, jpeg);
            if (reply.ok) {
                showStatus(reply.text + " (" + reply.latencyMs + "ms)");
                voice.speak(reply.text);
                supabase.logHistoryAsync("Read screen: " + snap.packageName, "orb");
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
        supabase.logHistoryAsync(text, "orb");

        if (q.contains("screen") && (q.contains("padh") || q.contains("read") || q.contains("kya hai") || q.contains("explain"))) {
            readCurrentScreen();
            return;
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
        if (q.contains("home") && q.length() < 18) {
            device.executeAction("go_home");
            showStatus("Home");
            return;
        }
        if (q.contains("back") && q.length() < 18) {
            device.executeAction("go_back");
            showStatus("Back");
            return;
        }
        if (q.contains("scroll down") || q.contains("neeche scroll")) {
            device.executeAction("scroll_down");
            showStatus("Scrolled down");
            return;
        }
        if (q.contains("scroll up") || q.contains("upar scroll")) {
            device.executeAction("scroll_up");
            showStatus("Scrolled up");
            return;
        }
        // Trigger autonomous screen agent when user gives a multi-step device/screen task
        if (q.contains("khol") || q.contains("open ") || q.contains("tap ") || q.contains("click ")
                || q.contains("search ") || q.contains("type ") || q.contains("likh") || q.contains("bhejo")) {
            agent.runGoalAsync(text, false, new ScreenAgentController.AgentCallback() {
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

        // Default: ultra-fast Gemini chat reply with current screen context
        new Thread(() -> {
            TalimAccessibilityService acc = TalimAccessibilityService.getInstance();
            String screenCtx = acc != null ? acc.captureScreenSnapshot().compactText : "";
            String sys = "You are Talim AI floating assistant. Reply ultra-concisely (1-3 sentences) in Hinglish/Hindi/English.";
            String prompt = screenCtx.isEmpty() ? text : ("User asked: " + text + "\nCurrent screen:\n" + screenCtx);
            GeminiClient.GeminiReply r = gemini.generateFast(sys, prompt, null, "MINIMAL", 260, false);
            String out = r.ok ? r.text : r.error;
            showStatus(out + (r.ok ? " (" + r.latencyMs + "ms)" : ""));
            voice.speak(out);
        }, "TalimOrbAsk").start();
    }

    @Override
    public void onDestroy() {
        running = false;
        if (agent != null) agent.stop();
        if (voice != null) voice.release();
        if (wm != null && rootPanel != null) {
            try { wm.removeView(rootPanel); } catch (Throwable ignored) {}
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
