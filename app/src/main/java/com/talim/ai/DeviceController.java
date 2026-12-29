package com.talim.ai;

import android.Manifest;
import android.app.AlarmManager;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.AlarmClock;
import android.provider.ContactsContract;
import android.provider.MediaStore;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.text.TextUtils;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Hardware & OS controller featuring:
 * - Instant Hindi / Devanagari / Hinglish / English voice app-launch parser (zero manual taps).
 * - Fuzzy installed-package matching via PackageManager + FLAG_ACTIVITY_NEW_TASK + disambiguation.
 * - Camera2 TorchCallback state tracking + cached rear cameraId + CameraAccessException diagnostics.
 * - AudioManager.adjustStreamVolume() with stream selection & DND policy safety checks.
 * - Live AccessibilityService / NotificationListener status checking (never static guesses).
 */
public class DeviceController {
    private static final String TAG = "TalimDeviceCtrl";
    private final Context context;
    private volatile boolean torchOn = false;
    private volatile String cachedTorchCameraId = null;
    private volatile boolean torchCallbackRegistered = false;

    private static volatile String lastDeviceActionStatus = "Idle";
    private static volatile String lastDeviceError = "";
    private static volatile long lastDeviceActionMs = 0L;

    public static void recordDeviceAction(boolean ok, String action, String detail) {
        String lbl = (action == null || action.trim().isEmpty()) ? "device_action" : action.trim();
        String msg = detail == null ? "" : detail.trim();
        lastDeviceActionMs = System.currentTimeMillis();
        if (ok) {
            lastDeviceActionStatus = "OK: " + lbl + (msg.isEmpty() ? "" : " — " + msg);
            lastDeviceError = "";
        } else {
            lastDeviceActionStatus = "Failed: " + lbl;
            lastDeviceError = msg.isEmpty() ? (lbl + " failed") : msg;
            Log.w(TAG, "Device action failed [" + lbl + "]: " + lastDeviceError);
        }
    }

    private static final Map<String, String> HINDI_SYNONYMS = new HashMap<>();
    private static final Map<String, String[]> APP_ALIASES = new HashMap<>();
    private static final Map<String, String> DEEP_LINKS = new HashMap<>();

    static {
        // Devanagari & STT phonetic aliases -> canonical lowercase name
        HINDI_SYNONYMS.put("यूट्यूब", "youtube");
        HINDI_SYNONYMS.put("यू ट्यूब", "youtube");
        HINDI_SYNONYMS.put("you tube", "youtube");
        HINDI_SYNONYMS.put("yt", "youtube");
        HINDI_SYNONYMS.put("व्हाट्सएप", "whatsapp");
        HINDI_SYNONYMS.put("व्हाट्स ऐप", "whatsapp");
        HINDI_SYNONYMS.put("वाट्सएप", "whatsapp");
        HINDI_SYNONYMS.put("what's app", "whatsapp");
        HINDI_SYNONYMS.put("whats app", "whatsapp");
        HINDI_SYNONYMS.put("wa", "whatsapp");
        HINDI_SYNONYMS.put("कैमरा", "camera");
        HINDI_SYNONYMS.put("केमरा", "camera");
        HINDI_SYNONYMS.put("इंस्टाग्राम", "instagram");
        HINDI_SYNONYMS.put("insta", "instagram");
        HINDI_SYNONYMS.put("insta gram", "instagram");
        HINDI_SYNONYMS.put("क्रोम", "chrome");
        HINDI_SYNONYMS.put("ब्राउज़र", "chrome");
        HINDI_SYNONYMS.put("browser", "chrome");
        HINDI_SYNONYMS.put("सेटिंग्स", "settings");
        HINDI_SYNONYMS.put("सेटिंग", "settings");
        HINDI_SYNONYMS.put("गैलरी", "gallery");
        HINDI_SYNONYMS.put("फोटो", "gallery");
        HINDI_SYNONYMS.put("photos", "gallery");
        HINDI_SYNONYMS.put("google photos", "gallery");
        HINDI_SYNONYMS.put("कैलकुलेटर", "calculator");
        HINDI_SYNONYMS.put("घड़ी", "clock");
        HINDI_SYNONYMS.put("अलार्म", "clock");
        HINDI_SYNONYMS.put("alarm", "clock");
        HINDI_SYNONYMS.put("मैप्स", "maps");
        HINDI_SYNONYMS.put("गूगल मैप", "maps");
        HINDI_SYNONYMS.put("google maps", "maps");
        HINDI_SYNONYMS.put("जीमेल", "gmail");
        HINDI_SYNONYMS.put("स्पॉटिफाई", "spotify");
        HINDI_SYNONYMS.put("टेलीग्राम", "telegram");
        HINDI_SYNONYMS.put("प्ले स्टोर", "play store");
        HINDI_SYNONYMS.put("playstore", "play store");
        HINDI_SYNONYMS.put("फोन", "phone");
        HINDI_SYNONYMS.put("डायलर", "phone");
        HINDI_SYNONYMS.put("मैसेज", "messages");
        HINDI_SYNONYMS.put("sms", "messages");
        HINDI_SYNONYMS.put("वाईफाई", "wifi");
        HINDI_SYNONYMS.put("wi-fi", "wifi");
        HINDI_SYNONYMS.put("ब्लूटूथ", "bluetooth");
        HINDI_SYNONYMS.put("फाइल", "files");
        HINDI_SYNONYMS.put("my files", "files");
        HINDI_SYNONYMS.put("file manager", "files");
        HINDI_SYNONYMS.put("फेसबुक", "facebook");
        HINDI_SYNONYMS.put("fb", "facebook");
        HINDI_SYNONYMS.put("पेटीएम", "paytm");
        HINDI_SYNONYMS.put("फोनपे", "phonepe");
        HINDI_SYNONYMS.put("phone pe", "phonepe");
        HINDI_SYNONYMS.put("जीपे", "gpay");
        HINDI_SYNONYMS.put("google pay", "gpay");
        HINDI_SYNONYMS.put("jio cinema", "jiocinema");
        HINDI_SYNONYMS.put("jio saavn", "jiosaavn");

        APP_ALIASES.put("youtube", new String[]{"com.google.android.youtube"});
        APP_ALIASES.put("youtube studio", new String[]{"com.google.android.apps.youtube.creator"});
        APP_ALIASES.put("whatsapp", new String[]{"com.whatsapp", "com.whatsapp.w4b"});
        APP_ALIASES.put("instagram", new String[]{"com.instagram.android"});
        APP_ALIASES.put("chrome", new String[]{"com.android.chrome"});
        APP_ALIASES.put("telegram", new String[]{"org.telegram.messenger"});
        APP_ALIASES.put("maps", new String[]{"com.google.android.apps.maps"});
        APP_ALIASES.put("gmail", new String[]{"com.google.android.gm"});
        APP_ALIASES.put("spotify", new String[]{"com.spotify.music"});
        APP_ALIASES.put("jiosaavn", new String[]{"com.jio.media.jiobeats"});
        APP_ALIASES.put("jiocinema", new String[]{"com.jio.media.ondemand"});
        APP_ALIASES.put("facebook", new String[]{"com.facebook.katana"});
        APP_ALIASES.put("play store", new String[]{"com.android.vending"});
        APP_ALIASES.put("settings", new String[]{"com.android.settings"});
        APP_ALIASES.put("calculator", new String[]{"com.google.android.calculator", "com.coloros.calculator", "com.android.calculator2"});
        APP_ALIASES.put("clock", new String[]{"com.google.android.deskclock", "com.coloros.alarmclock", "com.android.deskclock"});
        APP_ALIASES.put("gallery", new String[]{"com.google.android.apps.photos", "com.coloros.gallery3d", "com.sec.android.gallery3d", "com.miui.gallery", "com.android.gallery3d"});
        APP_ALIASES.put("files", new String[]{"com.coloros.filemanager", "com.google.android.apps.nbu.files", "com.android.documentsui"});
        APP_ALIASES.put("notes", new String[]{"com.coloros.note", "com.google.android.keep", "com.oneplus.note"});
        APP_ALIASES.put("recorder", new String[]{"com.coloros.soundrecorder", "com.google.android.apps.recorder"});
        APP_ALIASES.put("paytm", new String[]{"net.one97.paytm"});
        APP_ALIASES.put("phonepe", new String[]{"com.phonepe.app"});
        APP_ALIASES.put("gpay", new String[]{"com.google.android.apps.nbu.paisa.user"});
        APP_ALIASES.put("amazon", new String[]{"in.amazon.mShop.android.shopping", "com.amazon.mShop.android.shopping"});
        APP_ALIASES.put("flipkart", new String[]{"com.flipkart.android"});
        APP_ALIASES.put("meesho", new String[]{"com.meesho.supply"});
        APP_ALIASES.put("swiggy", new String[]{"in.swiggy.android"});
        APP_ALIASES.put("zomato", new String[]{"com.application.zomato"});
        APP_ALIASES.put("netflix", new String[]{"com.netflix.mediaclient"});
        APP_ALIASES.put("hotstar", new String[]{"in.startv.hotstar"});
        APP_ALIASES.put("uber", new String[]{"com.ubercab"});
        APP_ALIASES.put("ola", new String[]{"com.olacabs.customer"});
        APP_ALIASES.put("twitter", new String[]{"com.twitter.android"});
        APP_ALIASES.put("x", new String[]{"com.twitter.android"});
        APP_ALIASES.put("linkedin", new String[]{"com.linkedin.android"});
        APP_ALIASES.put("contacts", new String[]{"com.google.android.contacts", "com.android.contacts"});
        APP_ALIASES.put("calendar", new String[]{"com.google.android.calendar", "com.android.calendar"});

        DEEP_LINKS.put("youtube", "https://m.youtube.com");
        DEEP_LINKS.put("whatsapp", "https://wa.me/");
        DEEP_LINKS.put("maps", "geo:0,0");
        DEEP_LINKS.put("instagram", "https://www.instagram.com");
    }

    private static final Pattern PREFIX_OPEN = Pattern.compile(
            "^(?:please\\s+|bhai\\s+|yaar\\s+|arey\\s+|sun\\s+|suno\\s+|ok\\s+talim\\s+|hey\\s+talim\\s+|talim\\s+)?(?:open|launch|start|run|kholo|khol\\s+do|khol|chalo|chalao|ओपन|खोलो)\\s+(?:the\\s+|mera\\s+|my\\s+)?(.+?)(?:\\s+(?:app|ऐप|प्लीज|please|now|jaldi|bhai|yaar|fast))?$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );
    private static final Pattern SUFFIX_OPEN = Pattern.compile(
            "^(?:please\\s+|bhai\\s+|yaar\\s+|arey\\s+|sun\\s+|suno\\s+|ok\\s+talim\\s+|hey\\s+talim\\s+|talim\\s+)?(.+?)\\s+(?:kholo|khol\\s+do|khol\\s+dena|kholna|khole|khol|open\\s+karo|open\\s+kar\\s+do|open|on\\s+karo|chalao|chala\\s+do|start\\s+karo|launch\\s+karo|launch|खोलो|खोल\\s+दो|चलाओ|ओपन\\s+करो|ओपन)(?:\\s+(?:please|now|jaldi|bhai|yaar|प्लीज))?$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    public DeviceController(Context context) {
        this.context = context.getApplicationContext();
        initTorchCallbackSafe();
    }

    public Context getContext() { return context; }

    private void initTorchCallbackSafe() {
        if (torchCallbackRegistered) return;
        try {
            CameraManager cm = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) return;
            cachedTorchCameraId = resolveTorchCameraId(cm);
            cm.registerTorchCallback(new CameraManager.TorchCallback() {
                @Override
                public void onTorchModeChanged(String cameraId, boolean enabled) {
                    if (cachedTorchCameraId == null || cachedTorchCameraId.equals(cameraId)) {
                        torchOn = enabled;
                    }
                }
                @Override
                public void onTorchModeUnavailable(String cameraId) {
                    if (cachedTorchCameraId != null && cachedTorchCameraId.equals(cameraId)) {
                        torchOn = false;
                    }
                }
            }, new Handler(Looper.getMainLooper()));
            torchCallbackRegistered = true;
        } catch (Throwable t) {
            Log.w(TAG, "TorchCallback registration skipped: " + t.getMessage());
        }
    }

    private String resolveTorchCameraId(CameraManager cm) {
        if (cachedTorchCameraId != null) return cachedTorchCameraId;
        String fallbackFlashId = null;
        try {
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics chars = cm.getCameraCharacteristics(id);
                Boolean hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
                if (Boolean.TRUE.equals(hasFlash)) {
                    if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                        cachedTorchCameraId = id;
                        return id;
                    }
                    if (fallbackFlashId == null) fallbackFlashId = id;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "resolveTorchCameraId error: " + t.getMessage());
        }
        cachedTorchCameraId = fallbackFlashId;
        return fallbackFlashId;
    }

    public static class VoiceLaunchIntent {
        public final boolean isLaunch;
        public final String appQuery;
        public final String followUpGoal;

        VoiceLaunchIntent(boolean isLaunch, String appQuery, String followUpGoal) {
            this.isLaunch = isLaunch;
            this.appQuery = appQuery;
            this.followUpGoal = followUpGoal;
        }
    }

    /**
     * Parses spoken Hindi/Hinglish/English commands like "YouTube kholo", "open youtube please",
     * "Camera chalao", "यूट्यूब खोलो", or compound "YouTube khol ke lo-fi search karo".
     */
    public static VoiceLaunchIntent extractAppLaunchIntent(String rawText) {
        if (rawText == null || rawText.trim().isEmpty()) return new VoiceLaunchIntent(false, "", "");
        String cleaned = rawText.trim().replaceAll("[.!?।,]+$", "").trim();

        // Check compound pattern: "<app> khol ke <task>" / "open <app> and <task>"
        String[] splitters = {" khol ke ", " khol kar ", " kholke ", " open karke ", " open and ", " खोल के ", " खोल कर "};
        String low = cleaned.toLowerCase(Locale.ROOT);
        for (String sp : splitters) {
            int pos = low.indexOf(sp);
            if (pos > 0) {
                String appPart = cleaned.substring(0, pos)
                        .replaceFirst("(?i)^(ok\\s+talim|hey\\s+talim|talim|open|launch|please|bhai|yaar)\\s+", "").trim();
                String taskPart = cleaned.substring(pos + sp.length()).trim();
                if (!appPart.isEmpty()) {
                    return new VoiceLaunchIntent(true, normalizeAppAlias(appPart), taskPart);
                }
            }
        }

        Matcher sfx = SUFFIX_OPEN.matcher(cleaned);
        if (sfx.matches()) {
            String app = sfx.group(1).replaceAll("(?i)\\s+(app|ऐप|please|now|jaldi|bhai|yaar|प्लीज)$", "").trim();
            if (!app.isEmpty() && !app.equalsIgnoreCase("ye") && !app.equalsIgnoreCase("mera")
                    && !app.equalsIgnoreCase("volume") && !app.equalsIgnoreCase("sound")
                    && !app.equalsIgnoreCase("torch") && !app.equalsIgnoreCase("flashlight")
                    && !app.equalsIgnoreCase("brightness") && !app.equalsIgnoreCase("talk mode")) {
                return new VoiceLaunchIntent(true, normalizeAppAlias(app), "");
            }
        }
        Matcher pfx = PREFIX_OPEN.matcher(cleaned);
        if (pfx.matches()) {
            String app = pfx.group(1).replaceAll("(?i)\\s+(app|ऐप|please|now|jaldi|bhai|yaar|प्लीज)$", "").trim();
            if (!app.isEmpty() && !app.equalsIgnoreCase("this") && !app.equalsIgnoreCase("it")) {
                return new VoiceLaunchIntent(true, normalizeAppAlias(app), "");
            }
        }
        return new VoiceLaunchIntent(false, "", "");
    }

    private static String normalizeAppAlias(String raw) {
        String s = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        String mapped = HINDI_SYNONYMS.get(s);
        return mapped != null ? mapped : s;
    }

    /**
     * One-shot voice app launch returning structured JSON with exact spoken message & follow-up task.
     */
    public JSONObject launchAppByVoice(String spokenText) {
        JSONObject out = new JSONObject();
        try {
            VoiceLaunchIntent vi = extractAppLaunchIntent(spokenText);
            if (!vi.isLaunch) {
                return out.put("isLaunch", false).put("ok", false);
            }
            JSONObject res = openAppDetailed(vi.appQuery);
            res.put("isLaunch", true);
            res.put("appQuery", vi.appQuery);
            res.put("followUpGoal", vi.followUpGoal);
            if (res.optBoolean("ok", false)) {
                String label = res.optString("appLabel", vi.appQuery);
                res.put("spoken", label + " khol raha hoon.");
            } else {
                res.put("spoken", "Maaf karna, " + vi.appQuery + " app is phone me nahi mila.");
            }
            return res;
        } catch (Throwable t) {
            try { return out.put("isLaunch", false).put("ok", false).put("error", t.getMessage()); }
            catch (Exception ignored) { return out; }
        }
    }

    public boolean openUrlInBrowser(String url) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(i);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Cannot open URL: " + t.getMessage());
            return false;
        }
    }

    public JSONObject setTorchDetailed(String mode) {
        JSONObject out = new JSONObject();
        try {
            if (!context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)) {
                String msg = "This device has no camera flash / torch hardware.";
                recordDeviceAction(false, "torch", msg);
                return out.put("ok", false).put("torchOn", false).put("reason", msg).put("spoken", msg);
            }
            CameraManager cm = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) {
                String msg = "CameraManager unavailable.";
                recordDeviceAction(false, "torch", msg);
                return out.put("ok", false).put("torchOn", torchOn).put("reason", msg).put("spoken", msg);
            }
            initTorchCallbackSafe();
            String camId = resolveTorchCameraId(cm);
            if (camId == null) {
                String msg = "No flash-capable camera found.";
                recordDeviceAction(false, "torch", msg);
                return out.put("ok", false).put("torchOn", false).put("reason", msg).put("spoken", msg);
            }
            String m = mode == null ? "toggle" : mode.trim().toLowerCase(Locale.ROOT);
            boolean target = "on".equals(m) ? true : ("off".equals(m) ? false : !torchOn);
            cm.setTorchMode(camId, target);
            torchOn = target;
            String spoken = target ? "Flashlight on kar di." : "Flashlight off kar di.";
            recordDeviceAction(true, target ? "torch_on" : "torch_off", "Camera " + camId);
            return out.put("ok", true).put("torchOn", target).put("cameraId", camId)
                    .put("method", "CameraManager.setTorchMode").put("spoken", spoken);
        } catch (CameraAccessException cae) {
            String msg;
            switch (cae.getReason()) {
                case CameraAccessException.CAMERA_IN_USE:
                case CameraAccessException.MAX_CAMERAS_IN_USE:
                    msg = "Flashlight busy — camera is currently in use by another app.";
                    break;
                case CameraAccessException.CAMERA_DISABLED:
                    msg = "Camera disabled by device policy.";
                    break;
                case CameraAccessException.CAMERA_DISCONNECTED:
                    msg = "Camera disconnected or unavailable.";
                    break;
                default:
                    msg = "Camera torch access error (code " + cae.getReason() + "): " + cae.getMessage();
                    break;
            }
            recordDeviceAction(false, "torch", msg);
            try { return out.put("ok", false).put("torchOn", torchOn).put("reason", msg).put("spoken", msg); }
            catch (Exception ignored) { return out; }
        } catch (SecurityException se) {
            String msg = "Camera permission/policy blocked flashlight: " + se.getMessage();
            recordDeviceAction(false, "torch", msg);
            try { return out.put("ok", false).put("torchOn", torchOn).put("reason", msg).put("needsCameraPermission", true).put("spoken", "Flashlight ke liye Camera permission allow karo."); }
            catch (Exception ignored) { return out; }
        } catch (Throwable t) {
            String msg = "Torch toggle failed: " + t.getMessage();
            recordDeviceAction(false, "torch", msg);
            try { return out.put("ok", false).put("torchOn", torchOn).put("reason", msg).put("spoken", msg); }
            catch (Exception ignored) { return out; }
        }
    }

    public boolean toggleTorch() {
        return setTorchDetailed("toggle").optBoolean("ok", false);
    }

    public boolean isTorchOn() { return torchOn; }

    public JSONObject openAppDetailed(String query) {
        JSONObject res = new JSONObject();
        try {
            String raw = query == null ? "" : query.trim();
            String q = normalizeAppAlias(raw);
            res.put("query", raw);
            if (q.isEmpty()) {
                recordDeviceAction(false, "open_app", "App name or package is empty.");
                return res.put("ok", false).put("error", "App name or package is empty.");
            }
            PackageManager pm = context.getPackageManager();

            // 1. System explicit intents
            Intent sysIntent = null;
            String sysLabel = raw;
            if (q.equals("camera")) { sysIntent = new Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA); sysLabel = "Camera"; }
            else if (q.equals("phone") || q.equals("dialer")) { sysIntent = new Intent(Intent.ACTION_DIAL); sysLabel = "Phone"; }
            else if (q.equals("messages")) { sysIntent = new Intent(Intent.ACTION_VIEW, Uri.parse("sms:")); sysLabel = "Messages"; }
            else if (q.equals("wifi")) { sysIntent = new Intent(Settings.ACTION_WIFI_SETTINGS); sysLabel = "Wi-Fi Settings"; }
            else if (q.equals("bluetooth")) { sysIntent = new Intent(Settings.ACTION_BLUETOOTH_SETTINGS); sysLabel = "Bluetooth Settings"; }
            else if (q.equals("tts_settings")) { sysIntent = new Intent("com.android.settings.TTS_SETTINGS"); sysLabel = "TTS Settings"; }
            if (sysIntent != null) {
                boolean started = startActivitySafe(sysIntent);
                recordDeviceAction(started, "open_app", started ? sysLabel : ("System handler unavailable for " + raw));
                res.put("ok", started).put("appLabel", sysLabel).put("method", "system_intent");
                if (!started) res.put("error", "System handler unavailable for '" + raw + "'");
                return res;
            }

            // 2. Direct package launch
            if (q.contains(".")) {
                Intent direct = pm.getLaunchIntentForPackage(raw);
                if (direct != null) {
                    direct.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                    boolean ok = startActivitySafe(direct);
                    recordDeviceAction(ok, "open_app", raw);
                    return res.put("ok", ok).put("packageName", raw).put("appLabel", raw)
                            .put("method", "package_launch").put("error", ok ? "" : "Launch failed for " + raw);
                }
            }

            // 3. Known alias packages
            String[] aliases = APP_ALIASES.get(q);
            if (aliases != null) {
                for (String pkg : aliases) {
                    Intent i = pm.getLaunchIntentForPackage(pkg);
                    if (i != null) {
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                        boolean ok = startActivitySafe(i);
                        recordDeviceAction(ok, "open_app", q + " (" + pkg + ")");
                        return res.put("ok", ok).put("packageName", pkg).put("appLabel", q)
                                .put("method", "alias_package").put("error", ok ? "" : "Installed package " + pkg + " failed to launch.");
                    }
                }
            }

            // 4. Fuzzy installed launcher apps scan (exact -> prefix -> contains -> Levenshtein) with disambiguation candidates
            Intent mainIntent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> apps = pm.queryIntentActivities(mainIntent, 0);
            ResolveInfo best = null;
            int bestScore = Integer.MAX_VALUE;
            List<String> tiedLabels = new ArrayList<>();
            String qCompact = q.replaceAll("[^a-z0-9\\u0900-\\u097f]", "");
            for (ResolveInfo ri : apps) {
                String origLabel = ri.loadLabel(pm).toString();
                String label = origLabel.toLowerCase(Locale.ROOT);
                String labelCompact = label.replaceAll("[^a-z0-9\\u0900-\\u097f]", "");
                String pkg = ri.activityInfo.packageName.toLowerCase(Locale.ROOT);
                if (label.equals(q) || labelCompact.equals(qCompact)) {
                    best = ri; bestScore = 0; tiedLabels.clear(); tiedLabels.add(origLabel); break;
                }
                int score = Integer.MAX_VALUE;
                if (label.startsWith(q)) score = 1;
                else if (label.contains(q) || (!qCompact.isEmpty() && pkg.contains(qCompact))) score = 2;
                else if (qCompact.length() >= 3 && labelCompact.length() >= 3) {
                    int dist = levenshtein(qCompact, labelCompact);
                    int maxAllowed = Math.max(1, Math.min(2, qCompact.length() / 3));
                    if (dist <= maxAllowed) score = 3 + dist;
                }
                if (score < bestScore) {
                    bestScore = score;
                    best = ri;
                    tiedLabels.clear();
                    tiedLabels.add(origLabel);
                } else if (score == bestScore && score < Integer.MAX_VALUE && tiedLabels.size() < 4 && !tiedLabels.contains(origLabel)) {
                    tiedLabels.add(origLabel);
                }
            }
            if (best != null) {
                String pkg = best.activityInfo.packageName;
                String lbl = best.loadLabel(pm).toString();
                Intent launch = pm.getLaunchIntentForPackage(pkg);
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                    boolean ok = startActivitySafe(launch);
                    JSONArray cands = new JSONArray();
                    for (String c : tiedLabels) cands.put(c);
                    recordDeviceAction(ok, "open_app", lbl + " (" + pkg + ")");
                    return res.put("ok", ok).put("packageName", pkg).put("appLabel", lbl)
                            .put("candidates", cands)
                            .put("method", "installed_fuzzy_match").put("error", ok ? "" : "Matched " + pkg + " but launch failed.");
                }
            }

            // 5. Safe web deep-link fallback when app isn't installed
            String deepLink = DEEP_LINKS.get(q);
            if (deepLink != null) {
                boolean ok = openUrlInBrowser(deepLink);
                recordDeviceAction(ok, "open_app_deeplink", deepLink);
                return res.put("ok", ok).put("method", "deep_link_fallback").put("appLabel", q)
                        .put("url", deepLink).put("error", ok ? "" : "No browser/handler found for '" + raw + "'");
            }

            String storeUrl = (aliases != null && aliases.length > 0) ? ("market://details?id=" + aliases[0]) : "";
            String errMsg = "App '" + raw + "' is not installed on this phone.";
            recordDeviceAction(false, "open_app", errMsg);
            res.put("ok", false).put("method", "none").put("error", errMsg);
            if (!storeUrl.isEmpty()) res.put("storeUrl", storeUrl);
            return res;
        } catch (Throwable t) {
            String msg = "App launch exception: " + t.getMessage();
            recordDeviceAction(false, "open_app", msg);
            try { return res.put("ok", false).put("error", msg); }
            catch (Exception ignored) { return res; }
        }
    }

    private static int levenshtein(String a, String b) {
        int[][] dp = new int[a.length() + 1][b.length() + 1];
        for (int i = 0; i <= a.length(); i++) dp[i][0] = i;
        for (int j = 0; j <= b.length(); j++) dp[0][j] = j;
        for (int i = 1; i <= a.length(); i++) {
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                dp[i][j] = Math.min(Math.min(dp[i - 1][j] + 1, dp[i][j - 1] + 1), dp[i - 1][j - 1] + cost);
            }
        }
        return dp[a.length()][b.length()];
    }

    public boolean openApp(String query) {
        return openAppDetailed(query).optBoolean("ok", false);
    }

    public JSONObject adjustVolumeDetailed(String mode, int streamType) {
        JSONObject out = new JSONObject();
        try {
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) {
                recordDeviceAction(false, "volume", "AudioManager unavailable");
                return out.put("ok", false).put("reason", "AudioManager unavailable");
            }
            if (am.isVolumeFixed()) {
                String msg = "Device output uses fixed volume (cannot be adjusted in software).";
                recordDeviceAction(false, "volume", msg);
                return out.put("ok", false).put("reason", msg).put("spoken", msg);
            }
            int stream = streamType >= 0 ? streamType : AudioManager.STREAM_MUSIC;
            String sName = stream == AudioManager.STREAM_RING ? "Ring"
                    : (stream == AudioManager.STREAM_ALARM ? "Alarm"
                    : (stream == AudioManager.STREAM_NOTIFICATION ? "Notification" : "Media"));
            int max = Math.max(1, am.getStreamMaxVolume(stream));
            int cur = am.getStreamVolume(stream);
            String m = mode == null ? "" : mode.trim().toLowerCase(Locale.ROOT);
            int target = cur;
            String spoken;

            // Check Do Not Disturb policy access safely before muting Ring/Notification streams on Android 7+
            boolean isRingOrNotif = (stream == AudioManager.STREAM_RING || stream == AudioManager.STREAM_NOTIFICATION);
            if (isRingOrNotif && (m.equals("mute") || m.equals("zero") || m.equals("min"))) {
                NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null && !nm.isNotificationPolicyAccessGranted()) {
                    String msg = "Do Not Disturb access needed to mute " + sName + " volume.";
                    recordDeviceAction(false, "volume_mute", msg);
                    return out.put("ok", false).put("needsDndPolicy", true).put("reason", msg)
                            .put("spoken", sName + " mute karne ke liye Do Not Disturb access allow karo.");
                }
            }

            if (m.equals("up") || m.equals("raise")) {
                if (max >= 30) {
                    int delta = Math.max(1, Math.round(max * 0.10f));
                    target = Math.min(max, cur + delta);
                    am.setStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI);
                } else {
                    am.adjustStreamVolume(stream, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI);
                    if (max >= 12) am.adjustStreamVolume(stream, AudioManager.ADJUST_RAISE, 0);
                }
                int actual = am.getStreamVolume(stream);
                if (cur < max && actual == cur) {
                    String msg = "OS ignored volume raise (Android 17 background audio hardening or locked volume). Open Talim AI or keep Live Session notification active.";
                    recordDeviceAction(false, "volume_up", msg);
                    return out.put("ok", false).put("verified", false).put("stream", sName)
                            .put("current", actual).put("max", max).put("reason", msg).put("spoken", "Volume change block ho gaya — app ya Talk Mode notification active rakho.");
                }
                target = actual;
                int pct = Math.round((target * 100f) / max);
                spoken = sName + " volume badha kar " + pct + " percent kar diya.";
            } else if (m.equals("down") || m.equals("lower")) {
                if (max >= 30) {
                    int delta = Math.max(1, Math.round(max * 0.10f));
                    target = Math.max(0, cur - delta);
                    am.setStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI);
                } else {
                    am.adjustStreamVolume(stream, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI);
                    if (max >= 12) am.adjustStreamVolume(stream, AudioManager.ADJUST_LOWER, 0);
                }
                int actual = am.getStreamVolume(stream);
                if (cur > 0 && actual == cur) {
                    String msg = "OS ignored volume lower (Android 17 background audio hardening or locked volume).";
                    recordDeviceAction(false, "volume_down", msg);
                    return out.put("ok", false).put("verified", false).put("stream", sName)
                            .put("current", actual).put("max", max).put("reason", msg).put("spoken", "Volume change block ho gaya — app ya Talk Mode notification active rakho.");
                }
                target = actual;
                int pct = Math.round((target * 100f) / max);
                spoken = sName + " volume kam kar ke " + pct + " percent kar diya.";
            } else if (m.equals("full") || m.equals("max")) {
                target = max;
                am.setStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI);
                target = am.getStreamVolume(stream);
                spoken = sName + " volume full kar diya.";
            } else if (m.equals("half")) {
                target = Math.round(max * 0.5f);
                am.setStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI);
                target = am.getStreamVolume(stream);
                spoken = sName + " volume 50 percent kar diya.";
            } else if (m.equals("min") || m.equals("zero")) {
                target = 0;
                am.setStreamVolume(stream, 0, AudioManager.FLAG_SHOW_UI);
                target = am.getStreamVolume(stream);
                spoken = sName + " volume zero kar diya.";
            } else if (m.equals("mute")) {
                am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI);
                target = am.getStreamVolume(stream);
                spoken = sName + " volume mute kar diya.";
            } else if (m.equals("unmute")) {
                am.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI);
                if (am.getStreamVolume(stream) == 0) {
                    target = Math.max(1, Math.round(max * 0.4f));
                    am.setStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI);
                }
                target = am.getStreamVolume(stream);
                spoken = sName + " volume unmute kar diya.";
            } else {
                String digits = m.replaceAll("[^0-9]", "");
                if (digits.isEmpty()) {
                    recordDeviceAction(false, "volume", "Unknown volume command: " + mode);
                    return out.put("ok", false).put("reason", "Unknown volume command: " + mode);
                }
                int pct = Math.max(0, Math.min(100, Integer.parseInt(digits)));
                int desired = Math.max(0, Math.min(max, Math.round(max * (pct / 100f))));
                am.setStreamVolume(stream, desired, AudioManager.FLAG_SHOW_UI);
                target = am.getStreamVolume(stream);
                int actualPct = Math.round((target * 100f) / max);
                spoken = sName + " volume " + actualPct + " percent kar diya.";
            }
            int finalPct = Math.round((target * 100f) / max);
            boolean verifiedChange = (target != cur) || (m.equals("up") && cur == max) || (m.equals("down") && cur == 0)
                    || (m.equals("full") && cur == max) || (m.equals("zero") && cur == 0) || (m.equals("min") && cur == 0)
                    || (m.equals("mute") && cur == 0) || (m.equals("unmute") && cur > 0);
            if (!verifiedChange && !m.matches("\\d+") && !m.equals("half")) {
                String msg = "Volume stayed at " + finalPct + "% (OS audio restriction may be active).";
                recordDeviceAction(false, "volume_" + m, msg);
                return out.put("ok", false).put("verified", false).put("stream", sName)
                        .put("current", target).put("max", max).put("percent", finalPct)
                        .put("reason", msg).put("spoken", "Volume change nahi ho paya — phone restriction check karo.");
            }
            recordDeviceAction(true, "volume_" + m, sName + " -> " + finalPct + "%");
            return out.put("ok", true).put("verified", verifiedChange).put("stream", sName).put("current", target)
                    .put("max", max).put("percent", finalPct).put("spoken", spoken);
        } catch (SecurityException se) {
            String msg = "Permission/DND policy blocked volume change: " + se.getMessage();
            recordDeviceAction(false, "volume", msg);
            try { return out.put("ok", false).put("needsDndPolicy", true).put("reason", msg).put("spoken", "Do Not Disturb access chahiye ring/notification mute karne ke liye."); }
            catch (Exception ignored) { return out; }
        } catch (Throwable t) {
            String msg = "Volume change failed: " + t.getMessage();
            recordDeviceAction(false, "volume", msg);
            try { return out.put("ok", false).put("reason", msg).put("spoken", "Volume change nahi ho paya: " + t.getMessage()); }
            catch (Exception ignored) { return out; }
        }
    }

    public boolean adjustVolume(String mode) {
        return adjustVolumeDetailed(mode, AudioManager.STREAM_MUSIC).optBoolean("ok", false);
    }

    public JSONObject adjustBrightnessDetailed(String mode) {
        JSONObject out = new JSONObject();
        try {
            if (!Settings.System.canWrite(context)) {
                Intent i = new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + context.getPackageName()));
                startActivitySafe(i);
                return out.put("ok", false).put("needsPermission", true)
                        .put("reason", "Modify System Settings permission required for brightness.")
                        .put("spoken", "Brightness change karne ke liye Modify System Settings allow karo.");
            }
            int cur = Settings.System.getInt(context.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, 128);
            String m = mode == null ? "" : mode.trim().toLowerCase(Locale.ROOT);
            int target = cur;
            if (m.equals("up")) target = Math.min(255, cur + 52);
            else if (m.equals("down")) target = Math.max(15, cur - 52);
            else if (m.equals("full") || m.equals("max")) target = 255;
            else if (m.equals("low") || m.equals("min")) target = 25;
            else if (m.equals("half")) target = 128;
            else {
                String digits = m.replaceAll("[^0-9]", "");
                if (!digits.isEmpty()) target = Math.max(10, Math.min(255, Math.round(Integer.parseInt(digits) * 2.55f)));
            }
            Settings.System.putInt(context.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            Settings.System.putInt(context.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, target);
            int pct = Math.round((target * 100f) / 255f);
            return out.put("ok", true).put("percent", pct).put("spoken", "Brightness " + pct + " percent kar di.");
        } catch (Throwable t) {
            try { return out.put("ok", false).put("reason", t.getMessage()).put("spoken", "Brightness change fail: " + t.getMessage()); }
            catch (Exception ignored) { return out; }
        }
    }

    public JSONObject dispatchMediaKey(String command) {
        JSONObject out = new JSONObject();
        try {
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return out.put("ok", false).put("reason", "AudioManager unavailable");
            int keyCode;
            String spoken;
            switch (command == null ? "" : command.toLowerCase(Locale.ROOT)) {
                case "next": keyCode = android.view.KeyEvent.KEYCODE_MEDIA_NEXT; spoken = "Next track chalaya."; break;
                case "previous":
                case "prev": keyCode = android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS; spoken = "Previous track chalaya."; break;
                case "pause": keyCode = android.view.KeyEvent.KEYCODE_MEDIA_PAUSE; spoken = "Media pause kar diya."; break;
                case "play": keyCode = android.view.KeyEvent.KEYCODE_MEDIA_PLAY; spoken = "Media play kar diya."; break;
                case "stop": keyCode = android.view.KeyEvent.KEYCODE_MEDIA_STOP; spoken = "Media stop kar diya."; break;
                default: keyCode = android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE; spoken = "Play pause toggle kar diya."; break;
            }
            long now = android.os.SystemClock.uptimeMillis();
            am.dispatchMediaKeyEvent(new android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, keyCode, 0));
            am.dispatchMediaKeyEvent(new android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_UP, keyCode, 0));
            return out.put("ok", true).put("command", command).put("spoken", spoken);
        } catch (Throwable t) {
            try { return out.put("ok", false).put("reason", t.getMessage()).put("spoken", "Media control fail: " + t.getMessage()); }
            catch (Exception ignored) { return out; }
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

    public boolean hasPermission(String perm) { return context.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED; }
    public boolean isOverlayGranted() { return Settings.canDrawOverlays(context); }

    public boolean isAccessibilityEnabledInSettings() {
        String enabled = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(enabled)) return false;
        String flat = new ComponentName(context, TalimAccessibilityService.class).flattenToString();
        return enabled.contains(flat) || enabled.contains(context.getPackageName() + "/.TalimAccessibilityService");
    }

    public boolean isAccessibilityLiveConnected() { return TalimAccessibilityService.isServiceConnected(); }
    public boolean isAccessibilityEnabled() { return isAccessibilityLiveConnected(); }

    public boolean isNotificationListenerEnabledInSettings() {
        String enabled = Settings.Secure.getString(context.getContentResolver(), "enabled_notification_listeners");
        return !TextUtils.isEmpty(enabled) && enabled.contains(context.getPackageName());
    }

    public boolean isNotificationListenerLiveConnected() { return TalimNotificationListener.isConnected(); }

    public boolean isBatteryUnrestricted() {
        PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(context.getPackageName());
    }

    public boolean isNotificationsGranted() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || hasPermission(Manifest.permission.POST_NOTIFICATIONS);
    }

    public boolean isDndPolicyGranted() {
        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            return nm != null && nm.isNotificationPolicyAccessGranted();
        } catch (Throwable ignored) { return false; }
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

            long accMs = TalimAccessibilityService.getLastActionMs();
            long devMs = lastDeviceActionMs;
            String lastStatus = (accMs >= devMs && accMs > 0)
                    ? TalimAccessibilityService.getLastActionStatus()
                    : (devMs > 0 ? lastDeviceActionStatus : TalimAccessibilityService.getLastActionStatus());
            String lastErr = (accMs >= devMs && accMs > 0)
                    ? TalimAccessibilityService.getLastError()
                    : (devMs > 0 ? lastDeviceError : TalimAccessibilityService.getLastError());

            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            int mediaVol = am != null ? am.getStreamVolume(AudioManager.STREAM_MUSIC) : -1;
            int mediaMax = am != null ? am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) : -1;

            boolean micGranted = hasPermission(Manifest.permission.RECORD_AUDIO);
            boolean micAvailable = context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_MICROPHONE)
                    || android.speech.SpeechRecognizer.isRecognitionAvailable(context);
            boolean srAvailable = android.speech.SpeechRecognizer.isRecognitionAvailable(context);
            String connNote = TalimAccessibilityService.getConnectionDiagnostic(accSettings);
            String lastShotErr = TalimAccessibilityService.getLastScreenshotError();

            j.put("overlay", isOverlayGranted());
            j.put("accessibility", accLive);
            j.put("service_connected", accLive);
            j.put("accessibility_enabled", accSettings);
            j.put("accessibility_connected", accLive);
            j.put("accessibility_connection_note", connNote);
            j.put("microphone", micGranted);
            j.put("mic_granted", micGranted);
            j.put("mic_available", micAvailable);
            j.put("speech_recognizer_available", srAvailable);
            j.put("camera", hasPermission(Manifest.permission.CAMERA));
            j.put("notifications", isNotificationsGranted());
            j.put("dnd_policy_granted", isDndPolicyGranted());
            j.put("notif_listener", nlLive);
            j.put("notif_listener_enabled", nlSettings);
            j.put("notif_listener_connected", nlLive);
            j.put("battery", isBatteryUnrestricted());
            j.put("phone", hasPermission(Manifest.permission.CALL_PHONE));
            j.put("contacts", hasPermission(Manifest.permission.READ_CONTACTS));
            j.put("alarms", isExactAlarmGranted());
            j.put("orb_running", FloatingOrbService.isRunning());
            j.put("orb_last_error", FloatingOrbService.getLastOrbError());
            j.put("voice_control_enabled", FloatingOrbService.isTalkModeActive());
            j.put("voice_session_start_ms", FloatingOrbService.getSessionStartMs());
            j.put("voice_session_phase", FloatingOrbService.getCurrentSessionPhase());
            j.put("foreground_package", TalimAccessibilityService.getCurrentForegroundPackage());
            j.put("last_action_status", lastStatus);
            j.put("last_error", lastErr);
            j.put("last_screenshot_error", lastShotErr);
            j.put("last_action_ms", Math.max(accMs, devMs));
            long shotAt = TalimAccessibilityService.getLastScreenshotAtMs();
            j.put("last_screenshot_age_ms", shotAt > 0 ? Math.max(0L, System.currentTimeMillis() - shotAt) : -1L);
            j.put("torch_on", torchOn);
            j.put("torch_available", context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH));
            j.put("media_volume", mediaVol);
            j.put("media_max_volume", mediaMax);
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
            j.put("a11y_ime_ready", caps.optBoolean("a11yImeReady", false));
            j.put("a11y_ime_editing", caps.optBoolean("a11yImeEditing", false));
            j.put("popup_open", caps.optBoolean("popupOpen", false));
            j.put("tree_blind", caps.optBoolean("treeBlind", false));
            j.put("sensitive_screen", caps.optBoolean("sensitive", false));
            j.put("sensitive_reason", caps.optString("sensitiveReason", ""));
        } catch (Exception ignored) {}
        return j;
    }

    public void openOverlaySettings() { startActivitySafe(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + context.getPackageName()))); }
    public void openAccessibilitySettings() { startActivitySafe(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); }
    public void openNotificationSettings() { startActivitySafe(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.getPackageName())); }
    public void openNotificationListenerSettings() { startActivitySafe(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)); }
    public void openDndPolicySettings() {
        if (!startActivitySafe(new Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))) openNotificationSettings();
    }
    public void openBatterySettings() {
        Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + context.getPackageName()));
        if (!startActivitySafe(i)) startActivitySafe(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
    }
    /**
     * Legitimate OEM settings shortcut for ColorOS / Realme UI / OnePlus background auto-launch & battery screens.
     * Falls back cleanly to standard Android App Info when unavailable.
     */
    public void openOemBackgroundSettings() {
        String[][] oemTargets = {
                {"com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"},
                {"com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"},
                {"com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"},
                {"com.coloros.oppoguardelf", "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity"}
        };
        PackageManager pm = context.getPackageManager();
        for (String[] pair : oemTargets) {
            Intent i = new Intent().setComponent(new ComponentName(pair[0], pair[1]));
            if (pm.resolveActivity(i, 0) != null && startActivitySafe(i)) return;
        }
        openAppSettings();
    }
    public void openAlarmSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) startActivitySafe(new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:" + context.getPackageName())));
        else openAppSettings();
    }
    public void openAppSettings() { startActivitySafe(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + context.getPackageName()))); }
    public void openTtsSettings() { if (!startActivitySafe(new Intent("com.android.settings.TTS_SETTINGS"))) openAppSettings(); }
    public void openInstallTtsData() { if (!startActivitySafe(new Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA))) openTtsSettings(); }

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
