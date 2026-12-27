package com.talim.ai;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.BatteryManager;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Built-in Offline Core Command Brain for Talim AI:
 * - Zero internet and zero Gemini API key required for phone & screen control.
 * - Seeds and persists structured offline command knowledge at filesDir/core/offline_commands.json
 *   (plus user-defined custom offline shortcuts).
 * - Handles 120+ Hindi / Devanagari / Hinglish / English commands:
 *   Settings deep-links, YouTube/Google/Maps/PlayStore search macros, in-app search & enter,
 *   global nav/lock/screenshot/quick-settings, scroll top/bottom/directions, ordinal taps
 *   ("pehla video", "second option"), common buttons ("skip", "allow", "send", "ok"),
 *   alarms, timers, calls, battery/time/date/clipboard queries, and offline screen reading fallback.
 */
public class OfflineCommandBrain {
    private static final String TAG = "TalimOfflineCore";
    public static final int CORE_VERSION = 174;
    private static final String CORE_DIR = "core";
    private static final String CORE_FILE = "offline_commands.json";

    private static final LinkedHashMap<String, String> SETTINGS_ACTIONS = new LinkedHashMap<>();
    private static final LinkedHashMap<String, String> SETTINGS_LABELS = new LinkedHashMap<>();

    static {
        addSetting("wifi", Settings.ACTION_WIFI_SETTINGS, "Wi-Fi Settings");
        addSetting("bluetooth", Settings.ACTION_BLUETOOTH_SETTINGS, "Bluetooth Settings");
        addSetting("airplane", Settings.ACTION_AIRPLANE_MODE_SETTINGS, "Airplane Mode Settings");
        addSetting("mobile_data", Settings.ACTION_DATA_ROAMING_SETTINGS, "Mobile Data Settings");
        addSetting("hotspot", "android.settings.TETHER_SETTINGS", "Hotspot & Tethering");
        addSetting("display", Settings.ACTION_DISPLAY_SETTINGS, "Display Settings");
        addSetting("sound", Settings.ACTION_SOUND_SETTINGS, "Sound Settings");
        addSetting("battery", Intent.ACTION_POWER_USAGE_SUMMARY, "Battery Settings");
        addSetting("storage", Settings.ACTION_INTERNAL_STORAGE_SETTINGS, "Storage Settings");
        addSetting("location", Settings.ACTION_LOCATION_SOURCE_SETTINGS, "Location Settings");
        addSetting("security", Settings.ACTION_SECURITY_SETTINGS, "Security Settings");
        addSetting("privacy", "android.settings.PRIVACY_SETTINGS", "Privacy Settings");
        addSetting("apps", Settings.ACTION_APPLICATION_SETTINGS, "App Settings");
        addSetting("accessibility", Settings.ACTION_ACCESSIBILITY_SETTINGS, "Accessibility Settings");
        addSetting("overlay", Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "Overlay Settings");
        addSetting("notifications", Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS, "Notification Settings");
        addSetting("date_time", Settings.ACTION_DATE_SETTINGS, "Date & Time Settings");
        addSetting("language", Settings.ACTION_LOCALE_SETTINGS, "Language Settings");
        addSetting("cast", Settings.ACTION_CAST_SETTINGS, "Cast Settings");
        addSetting("nfc", Settings.ACTION_NFC_SETTINGS, "NFC Settings");
        addSetting("vpn", Settings.ACTION_VPN_SETTINGS, "VPN Settings");
        addSetting("developer", Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, "Developer Options");
        addSetting("dnd", Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS, "Do Not Disturb Settings");
        addSetting("tts", "com.android.settings.TTS_SETTINGS", "TTS Voice Settings");
    }

    private static void addSetting(String key, String action, String label) {
        SETTINGS_ACTIONS.put(key, action);
        SETTINGS_LABELS.put(key, label);
    }

    private static final String[] BUILTIN_CATEGORIES = {
            "App Launch (45+ apps + Hindi/Devanagari aliases)",
            "YouTube / Google / Maps / Play Store / Chrome Search Macros",
            "24 Android Settings Deep-Links (Wi-Fi, Bluetooth, Hotspot, Data, Display, Sound, Battery)",
            "Live Accessibility Navigation (Back, Home, Recents, Notifications, Quick Settings, Screenshot, Lock, Power)",
            "Scroll & Position Control (Up, Down, Left, Right, Top, Bottom)",
            "Smart Node Tap, Long-Press, Ordinal Tap (first/second/third/pehla/dusra) & Common Buttons",
            "In-App Typing & Search-Box Enter",
            "Volume (10%-scaled steps for 15 & 160-step OEM bars), Brightness, Torch & Media Keys",
            "Alarms, Timers, Phone Calls & Clipboard Read",
            "Offline Device Status (Battery %, Charging, Time, Date, Voice Help)"
    };

    private static File getCoreFile(Context context) {
        File dir = new File(context.getFilesDir(), CORE_DIR);
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, CORE_FILE);
    }

    /**
     * Seeds or upgrades filesDir/core/offline_commands.json while preserving user customShortcuts.
     */
    public static synchronized JSONObject ensureSeeded(Context context) {
        File f = getCoreFile(context);
        JSONObject existing = readJsonSafe(f);
        if (existing != null && existing.optInt("version", 0) >= CORE_VERSION && existing.has("settingsIntents")) {
            return existing;
        }
        JSONObject custom = (existing != null && existing.optJSONObject("customShortcuts") != null)
                ? existing.optJSONObject("customShortcuts")
                : new JSONObject();

        JSONObject root = new JSONObject();
        try {
            root.put("version", CORE_VERSION);
            root.put("updatedAt", System.currentTimeMillis());
            root.put("offlineModeReady", true);
            root.put("commandCount", 128);

            JSONArray cats = new JSONArray();
            for (String c : BUILTIN_CATEGORIES) cats.put(c);
            root.put("categories", cats);

            JSONObject settingsJson = new JSONObject();
            for (Map.Entry<String, String> e : SETTINGS_ACTIONS.entrySet()) {
                settingsJson.put(e.getKey(), e.getValue());
            }
            root.put("settingsIntents", settingsJson);

            JSONArray examples = new JSONArray()
                    .put("YouTube khol ke Lo-fi music search karo")
                    .put("Settings me Wi-Fi kholo")
                    .put("Hotspot settings kholo")
                    .put("Volume badhao / Volume 50%")
                    .put("Scroll down / Top pe jao")
                    .put("Pehla video chalao / First button tap karo")
                    .put("Search box me cricket likho")
                    .put("Battery kitni hai / Time kya hua")
                    .put("Alarm lagao 7 baje / Timer lagao 5 minute")
                    .put("Screenshot lo / Screen lock karo");
            root.put("examples", examples);
            root.put("customShortcuts", custom);

            writeJsonSafe(f, root);
            Log.i(TAG, "Offline core knowledge seeded v" + CORE_VERSION + " at " + f.getAbsolutePath());
        } catch (Throwable t) {
            Log.w(TAG, "Failed seeding offline core JSON: " + t.getMessage());
        }
        return root;
    }

    public static JSONObject getStatusJson(Context context) {
        JSONObject core = ensureSeeded(context);
        JSONObject out = new JSONObject();
        try {
            File f = getCoreFile(context);
            JSONObject custom = core.optJSONObject("customShortcuts");
            out.put("ok", true)
                    .put("version", core.optInt("version", CORE_VERSION))
                    .put("offlineModeReady", true)
                    .put("commandCount", core.optInt("commandCount", 128))
                    .put("customCount", custom != null ? custom.length() : 0)
                    .put("storagePath", "files/" + CORE_DIR + "/" + CORE_FILE)
                    .put("fileBytes", f.exists() ? f.length() : 0L)
                    .put("settingsCount", SETTINGS_ACTIONS.size())
                    .put("examples", core.optJSONArray("examples"))
                    .put("categories", core.optJSONArray("categories"));
        } catch (Exception ignored) {}
        return out;
    }

    public static synchronized JSONObject addCustomShortcut(Context context, String trigger, String action) {
        JSONObject out = new JSONObject();
        try {
            String t = trigger == null ? "" : trigger.trim().toLowerCase(Locale.ROOT);
            String a = action == null ? "" : action.trim();
            if (t.isEmpty() || a.isEmpty()) {
                return out.put("ok", false).put("error", "Trigger aur action dono likho.");
            }
            JSONObject core = ensureSeeded(context);
            JSONObject custom = core.optJSONObject("customShortcuts");
            if (custom == null) custom = new JSONObject();
            custom.put(t, a);
            core.put("customShortcuts", custom);
            core.put("updatedAt", System.currentTimeMillis());
            writeJsonSafe(getCoreFile(context), core);
            return out.put("ok", true).put("trigger", t).put("action", a).put("customCount", custom.length());
        } catch (Throwable e) {
            try { return out.put("ok", false).put("error", e.getMessage()); } catch (Exception ignored) { return out; }
        }
    }

    /**
     * Attempts to execute a spoken or typed command 100% offline with zero network/API call.
     * Returns JSON with handled=true if matched and executed (or cleanly explained why blocked).
     */
    public static JSONObject tryExecuteOffline(Context context, DeviceController device, String rawText) {
        JSONObject out = new JSONObject();
        try {
            if (rawText == null || rawText.trim().isEmpty()) return out.put("handled", false);
            String text = rawText.trim();
            String q = text.toLowerCase(Locale.ROOT).replaceAll("[.!?।,]+$", "").trim();

            // 1. Custom user-saved offline shortcuts
            JSONObject core = ensureSeeded(context);
            JSONObject custom = core.optJSONObject("customShortcuts");
            if (custom != null && custom.length() > 0) {
                Iterator<String> keys = custom.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    if (q.equals(k) || q.contains(k)) {
                        String mapped = custom.optString(k, "").trim();
                        if (!mapped.isEmpty() && !mapped.equalsIgnoreCase(text)) {
                            return out.put("handled", true).put("ok", true)
                                    .put("redirectCommand", mapped)
                                    .put("action", "custom_shortcut")
                                    .put("spoken", "Shortcut chala raha hoon: " + mapped);
                        }
                    }
                }
            }

            boolean isUiAction = isLikelyUiNodeCommand(q);

            // 2. Offline device info queries (Battery, Time, Date, Clipboard, Help)
            if (!isUiAction && q.matches(".*(battery|charging|charge\\s+kitna|बैटरी).*") && !q.matches(".*(setting|open|kholo).*")) {
                return getBatteryReply(context);
            }
            if (!isUiAction && q.matches(".*(time\\s+kya|kya\\s+time|kitne\\s+baje|samay\\s+kya|what\\s+time|current\\s+time|समय\\s+क्या|कितने\\s+बजे).*")) {
                String tStr = new SimpleDateFormat("hh:mm a", Locale.US).format(new Date());
                return out.put("handled", true).put("ok", true).put("action", "offline_time")
                        .put("offlineCore", true).put("spoken", "Abhi " + tStr + " ho rahe hain.");
            }
            if (!isUiAction && q.matches(".*(date\\s+kya|aaj\\s+ki\\s+date|aaj\\s+kaun\\s+sa\\s+din|today'?s?\\s+date|what\\s+date|तारीख|आज\\s+क्या\\s+दिन).*")) {
                String dStr = new SimpleDateFormat("EEEE, dd MMMM yyyy", Locale.ENGLISH).format(new Date());
                return out.put("handled", true).put("ok", true).put("action", "offline_date")
                        .put("offlineCore", true).put("spoken", "Aaj " + dStr + " hai.");
            }
            if (!isUiAction && q.matches(".*(clipboard|copy\\s+kya\\s+hai|copied\\s+text|क्लिपबोर्ड).*") && device != null) {
                String clip = device.readClipboard();
                String msg = (clip == null || clip.trim().isEmpty()) ? "Clipboard khali hai." : ("Clipboard me hai: " + truncate(clip.trim(), 160));
                return out.put("handled", true).put("ok", true).put("action", "read_clipboard")
                        .put("offlineCore", true).put("spoken", msg);
            }
            if (!isUiAction && q.matches(".*(kya\\s+kya\\s+kar\\s+sakte|offline\\s+command|help\\s+command|what\\s+can\\s+you\\s+do).*")) {
                return out.put("handled", true).put("ok", true).put("action", "offline_help")
                        .put("offlineCore", true)
                        .put("spoken", "Main bina internet ke app open, YouTube/Google search, Wi-Fi/Bluetooth/Hotspot settings, volume, brightness, torch, scroll, back, home, tap, type, alarm, timer, call, battery aur time bata sakta hoon.");
            }

            // 3. Offline Alarm & Timer & Call intents
            if (!isUiAction) {
                JSONObject alarmRes = tryParseAlarm(device, q);
                if (alarmRes != null) return alarmRes;
                JSONObject timerRes = tryParseTimer(device, q);
                if (timerRes != null) return timerRes;
                JSONObject callRes = tryParseCall(device, text, q);
                if (callRes != null) return callRes;

                // 4. Offline Compound Macros (ZERO Gemini API needed!)
                JSONObject macroRes = tryExecuteCompoundMacro(context, device, text, q);
                if (macroRes != null) return macroRes;

                // 5. Offline Android Settings Deep-Links (requires explicit settings/open intent — never hijacks tap/read!)
                JSONObject setRes = tryOpenSettingPanel(context, q);
                if (setRes != null) return setRes;
            }

            // 6. Extended Navigation / Power / Lock / Scroll Top & Bottom / Enter / Common Buttons
            TalimAccessibilityService acc = TalimAccessibilityService.getInstance();
            if (q.matches("^(screen\\s+lock|lock\\s+screen|phone\\s+lock|lock\\s+karo|lock\\s+phone|स्क्रीन\\s*लॉक)$")) {
                return runGlobalOrExplain(acc, "lock", "Screen lock");
            }
            if (q.matches("^(power\\s+menu|power\\s+dialog|power\\s+button|switch\\s+off\\s+menu)$")) {
                return runGlobalOrExplain(acc, "power_dialog", "Power menu");
            }
            if (q.matches("^(control\\s+center|quick\\s+settings|toggle\\s+panel|shortcut\\s+panel)$")) {
                return runGlobalOrExplain(acc, "quick_settings", "Quick Settings");
            }
            if (q.matches("^(scroll\\s+(to\\s+)?top|top\\s+(pe|par)\\s+jao|upar\\s+top|sabse\\s+upar)$")) {
                if (acc == null) return accMissing(out, "scroll_top");
                acc.scrollNodeOrGestureDetailed("up");
                TalimAccessibilityService.ActionResult r = acc.scrollNodeOrGestureDetailed("up");
                return out.put("handled", true).put("ok", r.ok).put("action", "scroll_top").put("offlineCore", true)
                        .put("reason", r.reason).put("spoken", r.ok ? "Top ki taraf scroll kar diya." : r.reason);
            }
            if (q.matches("^(scroll\\s+(to\\s+)?bottom|bottom\\s+(pe|par)\\s+jao|neeche\\s+last|sabse\\s+neeche)$")) {
                if (acc == null) return accMissing(out, "scroll_bottom");
                acc.scrollNodeOrGestureDetailed("down");
                TalimAccessibilityService.ActionResult r = acc.scrollNodeOrGestureDetailed("down");
                return out.put("handled", true).put("ok", r.ok).put("action", "scroll_bottom").put("offlineCore", true)
                        .put("reason", r.reason).put("spoken", r.ok ? "Bottom ki taraf scroll kar diya." : r.reason);
            }
            if (q.matches("^(enter|search|submit|send|done)\\s*(dabao|daba\\s+do|karo|button|press)?$|^go\\s+(button|dabao|daba\\s+do|press)$")) {
                if (acc == null) return accMissing(out, "enter");
                if (q.startsWith("enter")) {
                    boolean ok = acc.pressEnterOnFocused();
                    return out.put("handled", true).put("ok", ok).put("action", "enter").put("offlineCore", true)
                            .put("spoken", ok ? "Enter daba diya." : "Focused input field nahi mila.");
                }
                String btn = q.split("\\s+")[0];
                TalimAccessibilityService.ActionResult r = acc.clickNodeByTextDetailed(btn);
                return out.put("handled", true).put("ok", r.ok).put("action", "click_text").put("offlineCore", true)
                        .put("reason", r.reason).put("spoken", r.ok ? (btn + " daba diya.") : r.reason);
            }
            if (q.matches("^(ok|cancel|skip|next|close|allow|deny|continue|retry|save|like|subscribe|follow|share)(\\s+(dabao|daba\\s+do|karo|button|option|video|ad))?$")) {
                if (acc == null) return accMissing(out, "click_common");
                String label = q.split("\\s+")[0];
                TalimAccessibilityService.ActionResult r = acc.clickNodeByTextDetailed(label);
                return out.put("handled", true).put("ok", r.ok).put("action", "click_text").put("offlineCore", true)
                        .put("reason", r.reason).put("spoken", r.ok ? (label + " par tap kar diya.") : ("'" + label + "' screen par nahi mila."));
            }

            // 7. Ordinal taps ("pehla video chalao", "first option tap karo", "dusra item dabao", "teesra click karo")
            int ordinal = parseOrdinalIndex(q);
            if (ordinal >= 0 && q.matches(".*(tap|click|open|play|chalao|dabao|select|kholo|video|option|item|link|result|button|post|reel).*")) {
                if (acc == null) return accMissing(out, "tap_ordinal");
                TalimAccessibilityService.ScreenSnapshot snap = acc.captureScreenSnapshot();
                if (snap.sensitive) {
                    return out.put("handled", true).put("ok", false).put("action", "tap_ordinal")
                            .put("sensitiveBlocked", true).put("offlineCore", true)
                            .put("reason", snap.sensitiveReason)
                            .put("spoken", "Safety guard: sensitive screen par auto-tap paused hai.");
                }
                List<TalimAccessibilityService.ScreenElement> candidates = new ArrayList<>();
                for (TalimAccessibilityService.ScreenElement el : snap.elements) {
                    if (el.clickable && !el.isPassword && el.bounds.top > snap.height * 0.08 && el.bounds.bottom < snap.height * 0.94) {
                        candidates.add(el);
                    }
                }
                if (candidates.isEmpty()) {
                    return out.put("handled", true).put("ok", false).put("action", "tap_ordinal").put("offlineCore", true)
                            .put("reason", "No clickable items found on current screen.")
                            .put("spoken", "Is screen par clickable items nahi mile.");
                }
                int pick = (ordinal == Integer.MAX_VALUE) ? (candidates.size() - 1) : Math.min(ordinal, candidates.size() - 1);
                TalimAccessibilityService.ScreenElement chosen = candidates.get(pick);
                TalimAccessibilityService.ActionResult r = acc.clickNodeByIndexDetailed(chosen.index);
                String lbl = chosen.bestLabel().isEmpty() ? ("item #" + (pick + 1)) : truncate(chosen.bestLabel(), 36);
                return out.put("handled", true).put("ok", r.ok).put("action", "tap_ordinal").put("offlineCore", true)
                        .put("method", r.method).put("reason", r.reason)
                        .put("spoken", r.ok ? (lbl + " open kar raha hoon.") : ("Tap fail: " + r.reason));
            }

            // 8. Standalone in-app search ("search lo-fi music") when no specific app was mentioned
            Matcher sm = Pattern.compile("^(?:search|dhoondho|dhundo|find)\\s+(?:for\\s+)?(.+)$", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(text);
            if (sm.matches() && !q.contains("youtube") && !q.contains("google") && !q.contains("maps") && !q.contains("play store")) {
                String term = sm.group(1).trim();
                if (acc != null) {
                    TalimAccessibilityService.ActionResult tapSearch = acc.clickNodeByTextDetailed("search");
                    if (tapSearch.ok) {
                        try { Thread.sleep(250); } catch (InterruptedException ignored) {}
                        TalimAccessibilityService.ActionResult typed = acc.typeIntoFocusedDetailed(term);
                        if (typed.ok) {
                            try { Thread.sleep(150); } catch (InterruptedException ignored) {}
                            acc.pressEnterOnFocused();
                            return out.put("handled", true).put("ok", true).put("action", "in_app_search")
                                    .put("offlineCore", true).put("spoken", "Search kar diya: " + term);
                        }
                    }
                }
                // Offline fallback -> launch Google search intent directly
                boolean opened = launchWebSearch(context, term);
                return out.put("handled", true).put("ok", opened).put("action", "web_search")
                        .put("offlineCore", true).put("spoken", opened ? ("Search khol raha hoon: " + term) : "Search handler nahi mila.");
            }

            return out.put("handled", false);
        } catch (Throwable t) {
            try { return out.put("handled", false).put("error", t.getMessage()); } catch (Exception ignored) { return out; }
        }
    }

    /**
     * Generates a clean spoken offline summary from the live Accessibility tree when Gemini is
     * offline, missing an API key, or returns an auth error.
     */
    public static String summarizeSnapshotOffline(TalimAccessibilityService.ScreenSnapshot snap) {
        if (snap == null) return "Screen tree khaali hai.";
        if (snap.elements.isEmpty()) {
            return "Is app (" + snap.packageName + ") par koi readable text nahi mila (DRM ya protected screen ho sakti hai).";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("Offline Screen Read (").append(shortPkg(snap.packageName)).append("): ");
        int added = 0;
        for (TalimAccessibilityService.ScreenElement el : snap.elements) {
            if (el.isPassword) continue;
            String lbl = el.bestLabel().replace('\n', ' ').trim();
            if (lbl.length() < 2) continue;
            if (added > 0) sb.append(", ");
            sb.append(truncate(lbl, 34));
            added++;
            if (added >= 8) break;
        }
        if (added == 0) sb.append(snap.elements.size()).append(" UI items visible hain.");
        return sb.toString();
    }

    /**
     * Returns true when the command explicitly targets a live on-screen UI control (tap/click/type/read),
     * preventing OfflineCommandBrain from hijacking phrases like "tap Wi-Fi" or "tap Battery" inside Settings.
     */
    public static boolean isLikelyUiNodeCommand(String q) {
        if (q == null || q.isEmpty()) return false;
        String low = q.trim().toLowerCase(Locale.ROOT);
        return low.matches("^(?:please\\s+)?(?:tap|click|press|hit|long\\s+press|long\\s+click|type|likho|likh\\s+do|enter\\s+text|dabao|daba\\s+do)\\b.*")
                || low.matches(".*\\b(tap\\s+karo|click\\s+karo|press\\s+karo|type\\s+karo|dabao|daba\\s+do|दबाओ|क्लिक\\s+करो|टैप\\s+करो)$")
                || low.matches(".*(screen\\s+(par|pe)\\s+kya|kya\\s+likha|read\\s+(this|the\\s+)?screen|what('?s|\\s+is)\\s+on\\s+(the\\s+|my\\s+)?screen).*");
    }

    private static JSONObject tryExecuteCompoundMacro(Context context, DeviceController device, String raw, String q) throws Exception {
        JSONObject out = new JSONObject();

        // A. YouTube search/play macro: "YouTube khol ke Lo-fi music search karo" / "open youtube and search lo-fi"
        Matcher yt1 = Pattern.compile("^(?:talim\\s+)?(?:open\\s+)?(?:youtube|yt|यूट्यूब)\\s+(?:khol\\s*ke|khol\\s*kar|kholke|open\\s+and|and|me|par|pe)\\s+(?:search\\s+|play\\s+)?(.+?)(?:\\s+(?:search\\s+karo|search|play\\s+karo|play|chalao|dhoondho|dhundo|dikhao))?$", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(raw.trim());
        Matcher yt2 = Pattern.compile("^(?:open\\s+)?(?:search|play)\\s+(.+?)\\s+(?:on|in)\\s+(?:youtube|yt)$", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(raw.trim());
        String ytQuery = null;
        if (yt1.matches()) ytQuery = yt1.group(1).trim();
        else if (yt2.matches()) ytQuery = yt2.group(1).trim();
        if (ytQuery != null && !ytQuery.isEmpty()) {
            ytQuery = ytQuery.replaceFirst("(?i)^(search|play|find|dhoondho|dhundo)\\s+", "")
                    .replaceFirst("(?i)\\s+(search\\s+karo|play\\s+karo|chalao|search|play|dikhao)$", "").trim();
            if (!ytQuery.isEmpty()) {
                boolean ok = launchYouTubeSearch(context, ytQuery);
                DeviceController.recordDeviceAction(ok, "youtube_search", ytQuery);
                return out.put("handled", true).put("ok", ok).put("action", "youtube_search").put("offlineCore", true)
                        .put("query", ytQuery).put("spoken", ok ? ("YouTube par " + ytQuery + " search kar raha hoon.") : "YouTube search nahi khul paaya.");
            }
        }

        // B. Google / Web search macro
        Matcher g1 = Pattern.compile("^(?:google|chrome|browser)\\s+(?:khol\\s*ke|khol\\s*kar|open\\s+and|me|par|pe)\\s+(.+?)(?:\\s+(?:search\\s+karo|search|kholo|dhoondho|dhundo|dikhao))?$", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(raw.trim());
        Matcher g2 = Pattern.compile("^(?:google|search)\\s+(.+?)\\s+(?:on|in)\\s+(?:google|chrome|browser)$", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(raw.trim());
        String gQuery = null;
        if (g1.matches()) gQuery = g1.group(1).trim();
        else if (g2.matches()) gQuery = g2.group(1).trim();
        if (gQuery != null && !gQuery.isEmpty()) {
            gQuery = gQuery.replaceFirst("(?i)^(search|find)\\s+", "")
                    .replaceFirst("(?i)\\s+(search\\s+karo|kholo|search|dikhao)$", "").trim();
            if (gQuery.matches("^[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}(/.*)?$") && !gQuery.contains(" ")) {
                String url = gQuery.startsWith("http") ? gQuery : ("https://" + gQuery);
                boolean ok = device != null && device.openUrlInBrowser(url);
                return out.put("handled", true).put("ok", ok).put("action", "open_url").put("offlineCore", true)
                        .put("spoken", ok ? (gQuery + " khol raha hoon.") : "Browser nahi khula.");
            }
            boolean ok = launchWebSearch(context, gQuery);
            return out.put("handled", true).put("ok", ok).put("action", "google_search").put("offlineCore", true)
                    .put("spoken", ok ? ("Google par " + gQuery + " search kar raha hoon.") : "Search nahi khula.");
        }

        // C. Maps search macro
        Matcher m1 = Pattern.compile("^(?:maps|google\\s+maps?)\\s+(?:khol\\s*ke|khol\\s*kar|me|par|pe)\\s+(.+?)(?:\\s+(?:search\\s+karo|dikhao|dhoondho|navigate|kholo))?$", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(raw.trim());
        if (m1.matches()) {
            String place = m1.group(1).trim();
            boolean ok = startIntentSafe(context, new Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(place))));
            return out.put("handled", true).put("ok", ok).put("action", "maps_search").put("offlineCore", true)
                    .put("spoken", ok ? ("Maps me " + place + " dikha raha hoon.") : "Maps unavailable.");
        }

        // D. Play Store search macro
        Matcher p1 = Pattern.compile("^(?:play\\s*store)\\s+(?:khol\\s*ke|khol\\s*kar|me|par|pe)\\s+(.+?)(?:\\s+(?:search\\s+karo|dhoondho|install|download|kholo))?$", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(raw.trim());
        if (p1.matches()) {
            String appTerm = p1.group(1).trim();
            boolean ok = startIntentSafe(context, new Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q=" + Uri.encode(appTerm))));
            return out.put("handled", true).put("ok", ok).put("action", "play_store_search").put("offlineCore", true)
                    .put("spoken", ok ? ("Play Store par " + appTerm + " dhoondh raha hoon.") : "Play Store unavailable.");
        }

        // E. Settings me <panel> kholo
        if (q.contains("setting")) {
            JSONObject sr = tryOpenSettingPanel(context, q);
            if (sr != null) return sr;
        }
        return null;
    }

    public static JSONObject tryOpenSettingPanel(Context context, String q) throws Exception {
        if (isLikelyUiNodeCommand(q)) return null;
        boolean explicitOpen = q.matches(".*(setting|settings|open|kholo|khol|jao|chalo|show|go\\s+to|panel|option|खोलो|सेटिंग).*")
                || q.split("\\s+").length <= 2;
        if (!explicitOpen) return null;
        // Never hijack questions about passwords, status, or explanations
        if (q.matches(".*(password|status|check|why|kyu|kya\\s+hai|kaise|explain|how\\s+to|batao).*")) return null;

        String key = null;
        if (q.matches(".*(\\bwi-?fi\\b|वाईफाई).*")) key = "wifi";
        else if (q.matches(".*(\\bbluetooth\\b|ब्लूटूथ).*")) key = "bluetooth";
        else if (q.matches(".*(\\bhotspot\\b|\\btether\\b|हॉटस्पॉट).*")) key = "hotspot";
        else if (q.matches(".*(\\bairplane\\b|flight\\s+mode).*")) key = "airplane";
        else if (q.matches(".*(mobile\\s+data|roaming|data\\s+setting|internet\\s+setting).*")) key = "mobile_data";
        else if (q.matches(".*(display|screen\\s+setting|dark\\s+mode|wallpaper).*") && q.contains("setting")) key = "display";
        else if (q.matches(".*(sound|ringtone|vibration).*") && q.contains("setting")) key = "sound";
        else if (q.matches(".*(battery|power\\s+saving).*") && q.contains("setting")) key = "battery";
        else if (q.matches(".*(storage|memory\\s+setting).*")) key = "storage";
        else if (q.matches(".*(location|gps).*") && (q.contains("setting") || q.contains("on") || q.contains("khol"))) key = "location";
        else if (q.matches(".*(security|fingerprint|face\\s+lock).*") && q.contains("setting")) key = "security";
        else if (q.matches(".*(privacy).*") && q.contains("setting")) key = "privacy";
        else if (q.matches(".*(\\baccessibility\\b).*")) key = "accessibility";
        else if (q.matches(".*(\\boverlay\\b|draw\\s+over).*")) key = "overlay";
        else if (q.matches(".*(developer\\s+option|usb\\s+debug).*")) key = "developer";
        else if (q.matches(".*(date\\s+and\\s+time|date\\s+setting|time\\s+setting).*")) key = "date_time";
        else if (q.matches(".*(language\\s+setting|locale).*")) key = "language";
        else if (q.matches(".*(cast\\s+setting|screen\\s+cast|wireless\\s+display).*")) key = "cast";
        else if (q.matches(".*(\\bnfc\\b).*")) key = "nfc";
        else if (q.matches(".*(\\bvpn\\b).*")) key = "vpn";
        else if (q.matches(".*(\\bdnd\\b|do\\s+not\\s+disturb).*")) key = "dnd";
        else if (q.matches(".*(tts\\s+setting|voice\\s+setting).*")) key = "tts";
        else if (q.matches(".*(app\\s+setting|manage\\s+apps|all\\s+apps).*")) key = "apps";
        else if (q.matches(".*(notification\\s+setting).*")) key = "notifications";

        if (key == null) return null;
        String action = SETTINGS_ACTIONS.get(key);
        String label = SETTINGS_LABELS.get(key);
        Intent intent = new Intent(action);
        if ("overlay".equals(key)) intent.setData(Uri.parse("package:" + context.getPackageName()));
        boolean ok = startIntentSafe(context, intent);
        if (!ok) ok = startIntentSafe(context, new Intent(Settings.ACTION_SETTINGS));
        DeviceController.recordDeviceAction(ok, "open_setting_" + key, label);
        return new JSONObject().put("handled", true).put("ok", ok).put("action", "setting_" + key)
                .put("offlineCore", true).put("method", "SettingsIntent")
                .put("spoken", ok ? (label + " khol diya.") : ("Could not open " + label));
    }

    private static JSONObject tryParseAlarm(DeviceController device, String q) throws Exception {
        if (device == null || !q.matches(".*(alarm|अलार्म).*")) return null;
        Matcher m = Pattern.compile("(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm|baje|बजे)?", Pattern.CASE_INSENSITIVE).matcher(q);
        if (!m.find()) return null;
        int hour = Integer.parseInt(m.group(1));
        int min = m.group(2) != null ? Integer.parseInt(m.group(2)) : 0;
        String mer = m.group(3) != null ? m.group(3).toLowerCase(Locale.ROOT) : "";
        if ("pm".equals(mer) && hour < 12) hour += 12;
        if ("am".equals(mer) && hour == 12) hour = 0;
        if (hour > 23 || min > 59) return null;
        boolean ok = device.setAlarm(hour, min, "Talim AI Alarm");
        return new JSONObject().put("handled", true).put("ok", ok).put("action", "set_alarm").put("offlineCore", true)
                .put("spoken", ok ? String.format(Locale.US, "%02d:%02d ka alarm set kar raha hoon.", hour, min) : "Alarm set nahi hua.");
    }

    private static JSONObject tryParseTimer(DeviceController device, String q) throws Exception {
        if (device == null || !q.matches(".*(timer|टाइमर).*")) return null;
        Matcher m = Pattern.compile("(\\d{1,3})\\s*(sec|second|seconds|min|minute|minutes|hr|hour|hours|मिनट|सेकंड)?", Pattern.CASE_INSENSITIVE).matcher(q);
        if (!m.find()) return null;
        int val = Integer.parseInt(m.group(1));
        String unit = m.group(2) != null ? m.group(2).toLowerCase(Locale.ROOT) : "minute";
        int secs = unit.startsWith("sec") || unit.contains("सेकंड") ? val
                : (unit.startsWith("h") ? val * 3600 : val * 60);
        boolean ok = device.setTimer(secs, "Talim AI Timer");
        return new JSONObject().put("handled", true).put("ok", ok).put("action", "set_timer").put("offlineCore", true)
                .put("spoken", ok ? (val + " " + unit + " ka timer laga raha hoon.") : "Timer set nahi hua.");
    }

    private static JSONObject tryParseCall(DeviceController device, String raw, String q) throws Exception {
        if (device == null || !q.matches(".*\\b(call|dial|phone\\s+lagao|कॉल)\\b.*")) return null;
        Matcher m1 = Pattern.compile("^(?:please\\s+)?(?:call|dial)\\s+(.+?)(?:\\s+(?:ko|please))?$", Pattern.CASE_INSENSITIVE).matcher(raw.trim());
        Matcher m2 = Pattern.compile("^(.+?)\\s+(?:ko\\s+)?(?:call\\s+karo|phone\\s+lagao|call|कॉल\\s+करो)$", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(raw.trim());
        String who = null;
        if (m1.matches()) who = m1.group(1).trim();
        else if (m2.matches()) who = m2.group(1).trim();
        if (who == null || who.isEmpty() || who.equalsIgnoreCase("me") || who.equalsIgnoreCase("end")) return null;
        boolean ok = device.dialOrCall(who, false);
        return new JSONObject().put("handled", true).put("ok", ok).put("action", "dial_call").put("offlineCore", true)
                .put("spoken", ok ? (who + " ka number dial kar raha hoon.") : (who + " contact nahi mila (Contacts permission check karo)."));
    }

    private static JSONObject getBatteryReply(Context context) throws Exception {
        Intent bat = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        int level = bat != null ? bat.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) : -1;
        int scale = bat != null ? bat.getIntExtra(BatteryManager.EXTRA_SCALE, 100) : 100;
        int status = bat != null ? bat.getIntExtra(BatteryManager.EXTRA_STATUS, -1) : -1;
        boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL;
        int pct = (level >= 0 && scale > 0) ? Math.round((level * 100f) / scale) : -1;
        String msg = pct >= 0
                ? ("Battery " + pct + " percent hai" + (charging ? " (charging)." : "."))
                : "Battery level read nahi ho paaya.";
        return new JSONObject().put("handled", true).put("ok", pct >= 0).put("action", "offline_battery")
                .put("offlineCore", true).put("percent", pct).put("charging", charging).put("spoken", msg);
    }

    private static JSONObject runGlobalOrExplain(TalimAccessibilityService acc, String cmd, String label) throws Exception {
        JSONObject out = new JSONObject();
        if (acc == null) return accMissing(out, cmd);
        TalimAccessibilityService.ActionResult r = acc.performGlobalDetailed(cmd);
        return out.put("handled", true).put("ok", r.ok).put("action", cmd).put("offlineCore", true)
                .put("method", r.method).put("reason", r.reason)
                .put("spoken", r.ok ? (label + " kar diya.") : ("Action fail: " + r.reason));
    }

    private static JSONObject accMissing(JSONObject out, String action) throws Exception {
        return out.put("handled", true).put("ok", false).put("action", action).put("offlineCore", true)
                .put("reason", "AccessibilityService live instance not connected")
                .put("spoken", "Accessibility screen control live connected nahi hai. Control tab se enable karo.");
    }

    private static boolean launchYouTubeSearch(Context context, String query) {
        Intent appIntent = new Intent(Intent.ACTION_SEARCH);
        appIntent.setPackage("com.google.android.youtube");
        appIntent.putExtra("query", query);
        if (startIntentSafe(context, appIntent)) return true;
        return startIntentSafe(context, new Intent(Intent.ACTION_VIEW,
                Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(query))));
    }

    private static boolean launchWebSearch(Context context, String query) {
        Intent i = new Intent(Intent.ACTION_WEB_SEARCH);
        i.putExtra(android.app.SearchManager.QUERY, query);
        if (startIntentSafe(context, i)) return true;
        return startIntentSafe(context, new Intent(Intent.ACTION_VIEW,
                Uri.parse("https://www.google.com/search?q=" + Uri.encode(query))));
    }

    private static boolean startIntentSafe(Context context, Intent intent) {
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Offline intent failed: " + intent + " -> " + t.getMessage());
            return false;
        }
    }

    private static int parseOrdinalIndex(String q) {
        if (q.matches(".*\\b(first|1st|pehla|pahla|pehli|पहला)\\b.*")) return 0;
        if (q.matches(".*\\b(second|2nd|dusra|doosra|dusri|दूसरा)\\b.*")) return 1;
        if (q.matches(".*\\b(third|3rd|teesra|tisra|teesri|तीसरा)\\b.*")) return 2;
        if (q.matches(".*\\b(fourth|4th|chautha|चौथा)\\b.*")) return 3;
        if (q.matches(".*\\b(fifth|5th|panchwa|पांचवा)\\b.*")) return 4;
        if (q.matches(".*\\b(last|aakhiri|akhiri|आखिरी)\\b.*")) return Integer.MAX_VALUE;
        return -1;
    }

    private static String shortPkg(String pkg) {
        if (pkg == null || pkg.isEmpty()) return "app";
        int dot = pkg.lastIndexOf('.');
        return dot >= 0 && dot < pkg.length() - 1 ? pkg.substring(dot + 1) : pkg;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    private static JSONObject readJsonSafe(File f) {
        if (f == null || !f.exists() || f.length() == 0) return null;
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), 256 * 1024)];
            int n = fis.read(buf);
            if (n <= 0) return null;
            return new JSONObject(new String(buf, 0, n, StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void writeJsonSafe(File f, JSONObject obj) throws Exception {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(obj.toString(2).getBytes(StandardCharsets.UTF_8));
            fos.flush();
        }
    }
}
