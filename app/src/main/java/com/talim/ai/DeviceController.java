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
import android.text.TextUtils;
import android.util.Log;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Hardware & OS controller: torch, fuzzy app launcher, volume, alarms, contacts/calls,
 * SMS intent, clipboard, real permission auditing, and direct Settings redirects.
 */
public class DeviceController {
    private static final String TAG = "TalimDeviceCtrl";
    private final Context context;
    private boolean torchOn = false;

    private static final Map<String, String[]> APP_ALIASES = new HashMap<>();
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

    public boolean isTorchOn() {
        return torchOn;
    }

    public boolean openApp(String query) {
        if (query == null || query.trim().isEmpty()) return false;
        String q = query.trim().toLowerCase(Locale.ROOT);
        PackageManager pm = context.getPackageManager();

        if (q.equals("camera")) {
            return startActivitySafe(new Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA));
        }
        if (q.equals("phone") || q.equals("dialer")) {
            return startActivitySafe(new Intent(Intent.ACTION_DIAL));
        }
        if (q.equals("sms") || q.equals("messages")) {
            Intent sms = new Intent(Intent.ACTION_VIEW, Uri.parse("sms:"));
            return startActivitySafe(sms);
        }
        if (q.equals("wifi")) {
            return startActivitySafe(new Intent(Settings.ACTION_WIFI_SETTINGS));
        }
        if (q.equals("bluetooth")) {
            return startActivitySafe(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
        }

        // Direct package name check
        if (q.contains(".")) {
            Intent direct = pm.getLaunchIntentForPackage(query.trim());
            if (direct != null) return startActivitySafe(direct);
        }

        // Known alias check
        String[] aliases = APP_ALIASES.get(q);
        if (aliases != null) {
            for (String pkg : aliases) {
                Intent i = pm.getLaunchIntentForPackage(pkg);
                if (i != null) return startActivitySafe(i);
            }
        }

        // Fuzzy search installed launcher apps
        Intent mainIntent = new Intent(Intent.ACTION_MAIN);
        mainIntent.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> apps = pm.queryIntentActivities(mainIntent, 0);
        ResolveInfo best = null;
        for (ResolveInfo ri : apps) {
            String label = ri.loadLabel(pm).toString().toLowerCase(Locale.ROOT);
            String pkg = ri.activityInfo.packageName.toLowerCase(Locale.ROOT);
            if (label.equals(q)) {
                best = ri;
                break;
            }
            if (best == null && (label.contains(q) || pkg.contains(q))) {
                best = ri;
            }
        }
        if (best != null) {
            Intent launch = pm.getLaunchIntentForPackage(best.activityInfo.packageName);
            if (launch != null) return startActivitySafe(launch);
        }
        return false;
    }

    public boolean adjustVolume(String mode) {
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return false;
        switch (mode == null ? "" : mode.toLowerCase(Locale.ROOT)) {
            case "up":
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI);
                return true;
            case "down":
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI);
                return true;
            case "mute":
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI);
                return true;
            case "unmute":
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI);
                return true;
            default:
                try {
                    int pct = Integer.parseInt(mode.replaceAll("[^0-9]", ""));
                    int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    int target = Math.max(0, Math.min(max, Math.round(max * (pct / 100f))));
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI);
                    return true;
                } catch (Exception ignored) {
                    return false;
                }
        }
    }

    public boolean setAlarm(int hour, int minute, String label) {
        Intent intent = new Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, Math.max(0, Math.min(23, hour)))
                .putExtra(AlarmClock.EXTRA_MINUTES, Math.max(0, Math.min(59, minute)))
                .putExtra(AlarmClock.EXTRA_MESSAGE, label == null || label.isEmpty() ? "Talim AI Alarm" : label)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, false);
        return startActivitySafe(intent);
    }

    public boolean setTimer(int seconds, String label) {
        Intent intent = new Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, Math.max(1, seconds))
                .putExtra(AlarmClock.EXTRA_MESSAGE, label == null || label.isEmpty() ? "Talim AI Timer" : label)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, false);
        return startActivitySafe(intent);
    }

    public boolean dialOrCall(String nameOrNumber, boolean directCall) {
        if (nameOrNumber == null || nameOrNumber.trim().isEmpty()) return false;
        String target = nameOrNumber.trim();
        if (!target.matches("[+0-9\\-\\s()]+")) {
            String found = findContactPhone(target);
            if (found != null) target = found;
            else return false;
        }
        String action = (directCall && hasPermission(Manifest.permission.CALL_PHONE))
                ? Intent.ACTION_CALL : Intent.ACTION_DIAL;
        return startActivitySafe(new Intent(action, Uri.parse("tel:" + Uri.encode(target))));
    }

    private String findContactPhone(String nameQuery) {
        if (!hasPermission(Manifest.permission.READ_CONTACTS)) return null;
        Cursor cursor = null;
        try {
            cursor = context.getContentResolver().query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    new String[]{
                            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                            ContactsContract.CommonDataKinds.Phone.NUMBER
                    },
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ?",
                    new String[]{"%" + nameQuery + "%"},
                    null
            );
            if (cursor != null && cursor.moveToFirst()) {
                return cursor.getString(1);
            }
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

        if (a.startsWith("open_app:")) {
            return openApp(action.substring(action.indexOf(':') + 1));
        }
        if (a.startsWith("call:")) {
            return dialOrCall(action.substring(action.indexOf(':') + 1), false);
        }
        if (a.startsWith("volume:")) {
            return adjustVolume(action.substring(action.indexOf(':') + 1));
        }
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
            case "scroll_down": return acc != null && acc.scrollDown();
            case "scroll_up": return acc != null && acc.scrollUp();
            case "scroll_left": return acc != null && acc.scrollLeft();
            case "scroll_right": return acc != null && acc.scrollRight();
            case "go_home":
            case "home": return acc != null && acc.performGlobal("home");
            case "go_back":
            case "back": return acc != null && acc.performGlobal("back");
            case "recents": return acc != null && acc.performGlobal("recents");
            case "notifications": return acc != null && acc.performGlobal("notifications");
            case "quick_settings": return acc != null && acc.performGlobal("quick_settings");
            case "screenshot": return acc != null && acc.performGlobal("screenshot");
            case "lock_screen": return acc != null && acc.performGlobal("lock");
            default:
                return openApp(a);
        }
    }

    // =========================================================================
    // REAL PERMISSION AUDIT & DIRECT SETTINGS INTENTS
    // =========================================================================

    public boolean hasPermission(String perm) {
        return context.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
    }

    public boolean isOverlayGranted() {
        return Settings.canDrawOverlays(context);
    }

    public boolean isAccessibilityEnabled() {
        if (TalimAccessibilityService.isRunning()) return true;
        String enabled = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(enabled)) return false;
        String flat = new ComponentName(context, TalimAccessibilityService.class).flattenToString();
        return enabled.contains(flat) || enabled.contains(context.getPackageName() + "/.TalimAccessibilityService");
    }

    public boolean isNotificationListenerEnabled() {
        String enabled = Settings.Secure.getString(context.getContentResolver(), "enabled_notification_listeners");
        return !TextUtils.isEmpty(enabled) && enabled.contains(context.getPackageName());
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
            j.put("overlay", isOverlayGranted());
            j.put("accessibility", isAccessibilityEnabled());
            j.put("accessibility_connected", TalimAccessibilityService.isRunning());
            j.put("microphone", hasPermission(Manifest.permission.RECORD_AUDIO));
            j.put("notifications", isNotificationsGranted());
            j.put("notif_listener", isNotificationListenerEnabled());
            j.put("battery", isBatteryUnrestricted());
            j.put("phone", hasPermission(Manifest.permission.CALL_PHONE));
            j.put("contacts", hasPermission(Manifest.permission.READ_CONTACTS));
            j.put("alarms", isExactAlarmGranted());
            j.put("orb_running", FloatingOrbService.isRunning());
            j.put("screenshot_capable", Build.VERSION.SDK_INT >= Build.VERSION_CODES.R);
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
        Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.getPackageName());
        startActivitySafe(i);
    }

    public void openNotificationListenerSettings() {
        startActivitySafe(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
    }

    public void openBatterySettings() {
        Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + context.getPackageName()));
        if (!startActivitySafe(i)) {
            startActivitySafe(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        }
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
