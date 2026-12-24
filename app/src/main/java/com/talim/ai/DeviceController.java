package com.talim.ai;

import android.Manifest;
import android.app.AlarmManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.AlarmClock;
import android.provider.ContactsContract;
import android.provider.MediaStore;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.text.TextUtils;
import android.util.Log;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Hardware & OS controller: torch, deterministic app launcher (installed check -> intent/deep link -> clear error),
 * volume, alarms, contacts/calls, clipboard, real live permission auditing, and direct Settings/TTS intents.
 */
public class DeviceController {
    private static final String TAG = "TalimDeviceCtrl";
    private final Context context;
    private boolean torchOn = false;

    private static final Map<String, String[]> APP_ALIASES = new HashMap<>();
    private static final Map<String, String> DEEP_LINKS = new HashMap<>();
    static {
        APP_ALIASES.put("youtube", new String[]{"com.google.android.youtube"});
        APP_ALIASES.put("whatsapp", new String[]{"com.whatsapp", "com.whatsapp.w4b"});
        APP_ALIASES.put("instagram", new String[]{"com.instagram.android"});
        APP_ALIASES.put("chrome", new String[]{"com.android.chrome"});
        APP_ALIASES.put("telegram", new String[]{"org.telegram.messenger"});
        APP_ALIASES.put("maps", new String[]{"com.google.android.apps.maps"});
        APP_ALIASES.put("gmail", new String[]{"com.google.android.gm"});
        APP_ALIASES.put("spotify", new String[]{"com.spotify.music"});
        APP_ALIASES.put("facebook", new String[]{"com.facebook.katana"});
        APP_ALIASES.put("play store", new String[]{"com.android.vending"});
        APP_ALIASES.put("settings", new String[]{"com.android.settings"});
        APP_ALIASES.put("calculator", new String[]{"com.google.android.calculator", "com.android.calculator2"});
        APP_ALIASES.put("clock", new String[]{"com.google.android.deskclock", "com.android.deskclock"});
        APP_ALIASES.put("files", new String[]{"com.google.android.apps.nbu.files", "com.android.documentsui"});
        APP_ALIASES.put("paytm", new String[]{"net.one97.paytm"});
        APP_ALIASES.put("phonepe", new String[]{"com.phonepe.app"});
        APP_ALIASES.put("gpay", new String[]{"com.google.android.apps.nbu.paisa.user"});

        DEEP_LINKS.put("youtube", "https://m.youtube.com");
        DEEP_LINKS.put("whatsapp", "https://wa.me/");
        DEEP_LINKS.put("maps", "geo:0,0");
        DEEP_LINKS.put("instagram", "https://www.instagram.com");
    }

    public DeviceController(Context context) {
        this.context = context.getApplicationContext();
    }

    public boolean toggleTorch() {
        try {
            CameraManager cm = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) return false;
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics chars = cm.getCameraCharacteristics(id);
                Boolean hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
                if (Boolean.TRUE.equals(hasFlash) && facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    torchOn = !torchOn;
                    cm.setTorchMode(id, torchOn);
                    return true;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Torch toggle failed: " + t.getMessage());
        }
        return false;
    }

    public boolean isTorchOn() { return torchOn; }

    /**
     * Deterministic app launch pipeline:
     * 1. System explicit intents (camera/phone/sms/wifi/bluetooth/tts_settings)
     * 2. Installed package exact check (pm.getLaunchIntentForPackage)
     * 3. Known aliases & fuzzy installed launcher app match
     * 4. Deep-link fallback
     * 5. Clear structured error (never silent false)
     */
    public JSONObject openAppDetailed(String query) {
        JSONObject res = new JSONObject();
        try {
            String raw = query == null ? "" : query.trim();
            res.put("query", raw);
            if (raw.isEmpty()) {
                res.put("ok", false);
                res.put("error", "App name or package is empty.");
                return res;
            }
            String q = raw.toLowerCase(Locale.ROOT);
            PackageManager pm = context.getPackageManager();

            // 1. System explicit intents
            Intent sysIntent = null;
            if (q.equals("camera")) sysIntent = new Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA);
            else if (q.equals("phone") || q.equals("dialer")) sysIntent = new Intent(Intent.ACTION_DIAL);
            else if (q.equals("sms") || q.equals("messages")) sysIntent = new Intent(Intent.ACTION_VIEW, Uri.parse("sms:"));
            else if (q.equals("wifi")) sysIntent = new Intent(Settings.ACTION_WIFI_SETTINGS);
            else if (q.equals("bluetooth")) sysIntent = new Intent(Settings.ACTION_BLUETOOTH_SETTINGS);
            else if (q.equals("tts_settings")) sysIntent = new Intent("com.android.settings.TTS_SETTINGS");
            if (sysIntent != null) {
                boolean started = startActivitySafe(sysIntent);
                res.put("ok", started);
                res.put("method", "system_intent");
                if (!started) res.put("error", "System handler unavailable for '" + raw + "'");
                return res;
            }

            // 2. Direct package check
            if (q.contains(".")) {
                Intent direct = pm.getLaunchIntentForPackage(raw);
                if (direct != null) {
                    boolean ok = startActivitySafe(direct);
                    res.put("ok", ok);
                    res.put("packageName", raw);
                    res.put("method", "package_launch");
                    if (!ok) res.put("error", "Failed to start package " + raw);
                    return res;
                }
            }

            // 3. Known alias check
            String[] aliases = APP_ALIASES.get(q);
            if (aliases != null) {
                for (String pkg : aliases) {
                    Intent i = pm.getLaunchIntentForPackage(pkg);
                    if (i != null) {
                        boolean ok = startActivitySafe(i);
                        res.put("ok", ok);
                        res.put("packageName", pkg);
                        res.put("method", "alias_package");
                        if (!ok) res.put("error", "Installed package " + pkg + " failed to launch.");
                        return res;
                    }
                }
            }

            // 4. Fuzzy installed app label/package search
            Intent mainIntent = new Intent(Intent.ACTION_MAIN);
            mainIntent.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> apps = pm.queryIntentActivities(mainIntent, 0);
            ResolveInfo best = null;
            for (ResolveInfo ri : apps) {
                String label = ri.loadLabel(pm).toString().toLowerCase(Locale.ROOT);
                String pkg = ri.activityInfo.packageName.toLowerCase(Locale.ROOT);
                if (label.equals(q)) { best = ri; break; }
                if (best == null && (label.contains(q) || pkg.contains(q))) best = ri;
            }
            if (best != null) {
                String pkg = best.activityInfo.packageName;
                Intent launch = pm.getLaunchIntentForPackage(pkg);
                if (launch != null) {
                    boolean ok = startActivitySafe(launch);
                    res.put("ok", ok);
                    res.put("packageName", pkg);
                    res.put("appLabel", best.loadLabel(pm).toString());
                    res.put("method", "installed_label_match");
                    if (!ok) res.put("error", "Matched " + pkg + " but launch failed.");
                    return res;
                }
            }

            // 5. Deep link / browser fallback
            String deepLink = DEEP_LINKS.get(q);
            if (deepLink != null) {
                Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(deepLink));
                boolean ok = startActivitySafe(view);
                res.put("ok", ok);
                res.put("method", "deep_link_fallback");
                res.put("url", deepLink);
                if (!ok) res.put("error", "Neither app nor browser handler found for '" + raw + "'");
                return res;
            }

            res.put("ok", false);
            res.put("method", "none");
            res.put("error", "App '" + raw + "' is not installed on this phone and has no deep-link handler.");
        } catch (Throwable t) {
            try {
                res.put("ok", false);
                res.put("error", "App launch exception: " + t.getMessage());
            } catch (Exception ignored) {}
        }
        return res;
    }

    public boolean openApp(String query) {
        return openAppDetailed(query).optBoolean("ok", false);
    }

    public boolean adjustVolume(String mode) {
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return false;
        switch (mode == null ? "" : mode.toLowerCase(Locale.ROOT)) {
            case "up": am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI); return true;
            case "down": am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI); return true;
            case "mute": am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI); return true;
            case "unmute": am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI); return true;
            default:
                try {
                    int pct = Integer.parseInt(mode.replaceAll("[^0-9]", ""));
                    int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.max(0, Math.min(max, Math.round(max * (pct / 100f)))), AudioManager.FLAG_SHOW_UI);
                    return true;
                } catch (Exception ignored) { return false; }
        }
    }

    public boolean setAlarm(int hour, int minute, String label) {
        return startActivitySafe(new Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, Math.max(0, Math.min(23, hour)))
                .putExtra(AlarmClock.EXTRA_MINUTES, Math.max(0, Math.min(59, minute)))
                .putExtra(AlarmClock.EXTRA_MESSAGE, label == null || label.isEmpty() ? "Talim AI Alarm" : label)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, false));
    }

    public boolean setTimer(int seconds, String label) {
        return startActivitySafe(new Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, Math.max(1, seconds))
                .putExtra(AlarmClock.EXTRA_MESSAGE, label == null || label.isEmpty() ? "Talim AI Timer" : label)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, false));
    }

    public boolean dialOrCall(String nameOrNumber, boolean directCall) {
        if (nameOrNumber == null || nameOrNumber.trim().isEmpty()) return false;
        String target = nameOrNumber.trim();
        if (!target.matches("[+0-9\\-\\s()]+")) {
            String found = findContactPhone(target);
            if (found != null) target = found;
            else return false;
        }
        String action = (directCall && hasPermission(Manifest.permission.CALL_PHONE)) ? Intent.ACTION_CALL : Intent.ACTION_DIAL;
        return startActivitySafe(new Intent(action, Uri.parse("tel:" + Uri.encode(target))));
    }

    private String findContactPhone(String nameQuery) {
        if (!hasPermission(Manifest.permission.READ_CONTACTS)) return null;
        Cursor cursor = null;
        try {
            cursor = context.getContentResolver().query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    new String[]{ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER},
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ?",
                    new String[]{"%" + nameQuery + "%"}, null
            );
            if (cursor != null && cursor.moveToFirst()) return cursor.getString(1);
        } catch (Throwable t) {
            Log.w(TAG, "Contact lookup failed: " + t.getMessage());
        } finally {
            if (cursor != null) cursor.close();
        }
        return null;
    }

    public String readClipboard() {
        try {
            ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null && cm.getPrimaryClip().getItemCount() > 0) {
                CharSequence t = cm.getPrimaryClip().getItemAt(0).coerceToText(context);
                return t != null ? t.toString() : "";
            }
        } catch (Throwable ignored) {}
        return "";
    }

    public void copyClipboard(String text) {
        try {
            ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("talim", text == null ? "" : text));
        } catch (Throwable ignored) {}
    }

    public boolean executeAction(String action) {
        if (action == null) return false;
        String a = action.trim().toLowerCase(Locale.ROOT);
        TalimAccessibilityService acc = TalimAccessibilityService.getInstance();

        if (a.startsWith("open_app:")) return openApp(action.substring(action.indexOf(':') + 1));
        if (a.startsWith("call:")) return dialOrCall(action.substring(action.indexOf(':') + 1), false);
        if (a.startsWith("volume:")) return adjustVolume(action.substring(action.indexOf(':') + 1));
        switch (a) {
            case "open_youtube": return openApp("youtube");
            case "open_whatsapp": return openApp("whatsapp");
            case "open_camera": return openApp("camera");
            case "open_chrome": return openApp("chrome");
            case "open_instagram": return openApp("instagram");
            case "open_settings": return openApp("settings");
            case "open_wifi": return openApp("wifi");
            case "open_bluetooth": return openApp("bluetooth");
            case "toggle_torch": return toggleTorch();
            case "volume_up": return adjustVolume("up");
            case "volume_down": return adjustVolume("down");
            case "volume_mute": return adjustVolume("mute");
            case "scroll_down": return acc != null && acc.scrollNodeOrGestureDetailed("down").ok;
            case "scroll_up": return acc != null && acc.scrollNodeOrGestureDetailed("up").ok;
            case "scroll_left": return acc != null && acc.scrollNodeOrGestureDetailed("left").ok;
            case "scroll_right": return acc != null && acc.scrollNodeOrGestureDetailed("right").ok;
            case "go_home":
            case "home": return acc != null && acc.performGlobal("home");
            case "go_back":
            case "back": return acc != null && acc.performGlobal("back");
            case "recents": return acc != null && acc.performGlobal("recents");
            case "notifications": return acc != null && acc.performGlobal("notifications");
            case "quick_settings": return acc != null && acc.performGlobal("quick_settings");
            case "screenshot": return acc != null && acc.performGlobal("screenshot");
            case "lock_screen": return acc != null && acc.performGlobal("lock");
            default: return openApp(a);
        }
    }

    // =========================================================================
    // LIVE PERMISSION AUDIT (STRICT: NO MANIFEST/SETTING GUESSES FOR CONNECTED)
    // =========================================================================

    public boolean hasPermission(String perm) {
        return context.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
    }

    public boolean isOverlayGranted() { return Settings.canDrawOverlays(context); }

    public boolean isAccessibilityEnabledInSettings() {
        String enabled = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(enabled)) return false;
        String flat = new ComponentName(context, TalimAccessibilityService.class).flattenToString();
        return enabled.contains(flat) || enabled.contains(context.getPackageName() + "/.TalimAccessibilityService");
    }

    public boolean isAccessibilityLiveConnected() {
        return TalimAccessibilityService.isRunning();
    }

    public boolean isAccessibilityEnabled() {
        return isAccessibilityLiveConnected();
    }

    public boolean isNotificationListenerEnabledInSettings() {
        String enabled = Settings.Secure.getString(context.getContentResolver(), "enabled_notification_listeners");
        return !TextUtils.isEmpty(enabled) && enabled.contains(context.getPackageName());
    }

    public boolean isNotificationListenerLiveConnected() {
        return TalimNotificationListener.isConnected();
    }

    public boolean isBatteryUnrestricted() {
        PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(context.getPackageName());
    }

    public boolean isNotificationsGranted() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return hasPermission(Manifest.permission.POST_NOTIFICATIONS);
        }
        return true;
    }

    public boolean isExactAlarmGranted() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            return am != null && am.canScheduleExactAlarms();
        }
        return true;
    }

    public JSONObject getPermissionStatusJson() {
        JSONObject j = new JSONObject();
        try {
            boolean accSettings = isAccessibilityEnabledInSettings();
            boolean accLive = isAccessibilityLiveConnected();
            boolean nlSettings = isNotificationListenerEnabledInSettings();
            boolean nlLive = isNotificationListenerLiveConnected();

            j.put("overlay", isOverlayGranted());
            j.put("accessibility", accLive); // STRICT: true ONLY when live instance connected!
            j.put("accessibility_enabled", accSettings);
            j.put("accessibility_connected", accLive);
            j.put("microphone", hasPermission(Manifest.permission.RECORD_AUDIO));
            j.put("notifications", isNotificationsGranted());
            j.put("notif_listener", nlLive);
            j.put("notif_listener_enabled", nlSettings);
            j.put("notif_listener_connected", nlLive);
            j.put("battery", isBatteryUnrestricted());
            j.put("phone", hasPermission(Manifest.permission.CALL_PHONE));
            j.put("contacts", hasPermission(Manifest.permission.READ_CONTACTS));
            j.put("alarms", isExactAlarmGranted());
            j.put("orb_running", FloatingOrbService.isRunning());
            j.put("screenshot_capable", Build.VERSION.SDK_INT >= Build.VERSION_CODES.R);

            JSONObject caps = TalimAccessibilityService.getCapabilitiesReport(this);
            JSONObject r = caps.optJSONObject("reading");
            JSONObject c = caps.optJSONObject("control");
            j.put("screen_reading_ready", r != null && r.optBoolean("ready", false));
            j.put("screen_reading_status", r != null ? r.optString("status", "OFF") : "OFF");
            j.put("screen_reading_reason", r != null ? r.optString("reason", "") : "");
            j.put("screen_control_ready", c != null && c.optBoolean("ready", false));
            j.put("screen_control_status", c != null ? c.optString("status", "OFF") : "OFF");
            j.put("screen_control_reason", c != null ? c.optString("reason", "") : "");
            j.put("sensitive_screen", caps.optBoolean("sensitive", false));
            j.put("sensitive_reason", caps.optString("sensitiveReason", ""));
        } catch (Exception ignored) {}
        return j;
    }

    public void openOverlaySettings() {
        startActivitySafe(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + context.getPackageName())));
    }
    public void openAccessibilitySettings() {
        startActivitySafe(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
    }
    public void openNotificationSettings() {
        startActivitySafe(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.getPackageName()));
    }
    public void openNotificationListenerSettings() {
        startActivitySafe(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
    }
    public void openBatterySettings() {
        Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + context.getPackageName()));
        if (!startActivitySafe(i)) startActivitySafe(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
    }
    public void openAlarmSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            startActivitySafe(new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:" + context.getPackageName())));
        } else {
            openAppSettings();
        }
    }
    public void openAppSettings() {
        startActivitySafe(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + context.getPackageName())));
    }
    public void openTtsSettings() {
        if (!startActivitySafe(new Intent("com.android.settings.TTS_SETTINGS"))) {
            openAppSettings();
        }
    }
    public void openInstallTtsData() {
        if (!startActivitySafe(new Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA))) {
            openTtsSettings();
        }
    }

    private boolean startActivitySafe(Intent intent) {
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Cannot start intent " + intent + ": " + t.getMessage());
            return false;
        }
    }
}
