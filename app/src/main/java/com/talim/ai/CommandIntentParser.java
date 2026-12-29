package com.talim.ai;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java (JDK 11, zero Android imports) centralized Hindi / Devanagari / Hinglish / English
 * voice command intent parser and multi-step plan splitter for Talim AI v1.9.0.
 *
 * Strictly separates CAMERA intents from SCREEN_READ / SCREEN_CONTROL / AIM_GRID / INSTAGRAM
 * / TYPING / NAVIGATION / DEVICE intents so screen queries never accidentally launch the camera
 * and UI actions ("is photo ko open karo", "previous page kholo") are never hijacked as app names.
 */
public final class CommandIntentParser {
    public enum IntentType {
        EMERGENCY_STOP,
        RESUME_AUTOMATION,
        STOP_LISTENING,
        DISMISS_WAKE,
        CONFIRM_YES,
        CONFIRM_NO,
        CAMERA_VISION,
        SCREEN_READ,
        SCREEN_SUMMARIZE,
        LIST_BUTTONS,
        CURRENT_APP,
        LIST_OPTIONS,
        FIND_SEARCH_FIELD,
        NAV_HOME,
        NAV_BACK,
        NAV_RECENTS,
        NAV_NOTIFICATIONS,
        NAV_QUICK_SETTINGS,
        NAV_POWER_DIALOG,
        NAV_LOCK,
        NAV_PREVIOUS_APP,
        CLOSE_APP,
        OPEN_APP_SETTINGS,
        OPEN_SETTING_PANEL,
        SCREENSHOT,
        OPEN_APP,
        TAP_TEXT,
        DOUBLE_TAP_TEXT,
        LONG_PRESS_TEXT,
        TAP_AIM_CELL,
        TAP_CENTER,
        ZOOM_AIM,
        SWIPE,
        SCROLL,
        SCROLL_TO_TARGET,
        TYPE_TEXT,
        TYPE_APPEND,
        TYPE_REPLACE,
        TYPE_CLEAR,
        TYPE_SELECT_ALL,
        TYPE_DELETE,
        KEY_ENTER,
        KEY_NEWLINE,
        SEARCH_IN_APP,
        INSTAGRAM_ACTION,
        VOLUME,
        BRIGHTNESS,
        TORCH,
        MEDIA_KEY,
        BATTERY_STATUS,
        TIME_STATUS,
        DATE_STATUS,
        UNKNOWN
    }

    public static final class ParsedCommand {
        public final IntentType type;
        public final String raw;
        public final String target;
        public final String text;
        public final String extra; // direction / cell / mode / setting key
        public final String part;  // grid cell part or secondary arg
        public final boolean shortStep;
        public final boolean requiresConfirmation;
        public final String confirmationPrompt;

        public ParsedCommand(
                IntentType type, String raw, String target, String text,
                String extra, String part, boolean shortStep,
                boolean requiresConfirmation, String confirmationPrompt
        ) {
            this.type = type;
            this.raw = raw == null ? "" : raw;
            this.target = target == null ? "" : target;
            this.text = text == null ? "" : text;
            this.extra = extra == null ? "" : extra;
            this.part = part == null ? "" : part;
            this.shortStep = shortStep;
            this.requiresConfirmation = requiresConfirmation;
            this.confirmationPrompt = confirmationPrompt == null ? "" : confirmationPrompt;
        }

        public boolean isOfflineCapable() {
            return type != IntentType.UNKNOWN && type != IntentType.CAMERA_VISION;
        }

        public static ParsedCommand simple(IntentType type, String raw) {
            return new ParsedCommand(type, raw, "", "", "", "", false, false, "");
        }

        public static ParsedCommand withTarget(IntentType type, String raw, String target) {
            return new ParsedCommand(type, raw, target, "", "", "", false, false, "");
        }

        public static ParsedCommand withExtra(IntentType type, String raw, String extra, boolean shortStep) {
            return new ParsedCommand(type, raw, "", "", extra, "", shortStep, false, "");
        }

        public static ParsedCommand confirm(IntentType type, String raw, String target, String text, String extra, String prompt) {
            return new ParsedCommand(type, raw, target, text, extra, "", false, true, prompt);
        }
    }

    private static final Set<String> NON_APP_TARGETS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "this", "it", "ye", "yeh", "is", "mera", "my", "photo", "this photo", "is photo", "is photo ko",
            "image", "video", "post", "reel", "reels", "profile", "first profile", "pehla profile",
            "previous page", "pichhle page", "pichla page", "last page", "next page",
            "home page", "home screen", "feed", "home feed", "search", "search box", "search bar",
            "search button", "comments", "comment", "notifications", "notification", "button", "option",
            "menu", "page", "screen", "tab", "story", "caption", "volume", "sound", "torch",
            "flashlight", "brightness", "talk mode", "listening", "automation", "recent apps", "recents",
            "settings", "app settings", "quick settings"
    )));

    private static final Pattern WAKE_PREFIX = Pattern.compile(
            "^(?:hey\\s+|ok\\s+|hello\\s+|sun\\s+|suno\\s+|bhai\\s+|yaar\\s+|please\\s+|हे\\s+|ओके\\s+|सुनो\\s+)?"
                    + "(?:talim|taleem|taalim|taaleem|talem|talin|तालीम|तलीम)(?:\\s+ai)?[\\s,.:!?।]+",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern AIM_CELL_PATTERN = Pattern.compile(
            "(?:\\b(?:tap|click|press|hit|dabao|daba\\s+do)\\b.*?)?\\b([A-Ha-h](?:1[0-2]|[1-9]))\\b(?:\\s+(?:ke|of|in|ka|ki|par|pe|at))?(?:\\s+(top[-\\s]?left|top[-\\s]?right|upper[-\\s]?left|upper[-\\s]?right|center[-\\s]?left|center[-\\s]?right|lower[-\\s]?left|lower[-\\s]?right|bottom[-\\s]?left|bottom[-\\s]?right|top|upper|center|centre|middle|lower|bottom|left|right|upar|neeche|niche|beech))?",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern SEARCH_BOX_TYPE_1 = Pattern.compile(
            "^(?:search\\s*(?:box|bar|field)?|input\\s*(?:box|field)?|text\\s*(?:box|field)?|message\\s*(?:box|field)?|सर्च\\s*(?:बॉक्स|बार)?|मैसेज\\s*(?:बॉक्स)?)\\s*(?:mein|me|mai|pe|par|in|में|पर|पे)\\s+[\"']?(.+?)[\"']?\\s+(?:likho|likh\\s+do|type\\s+karo|type|enter\\s+karo|daalo|dalo|likh|search\\s+karo|लिखो|लिख\\s+दो|टाइप\\s+करो|डालो|लिख)$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );
    private static final Pattern SEARCH_BOX_TYPE_2 = Pattern.compile(
            "^(?:type|write|likho|enter|लिखो|टाइप\\s+करो)\\s+[\"']?(.+?)[\"']?\\s+(?:in|into|mein|me|mai|में)\\s+(?:the\\s+)?(search\\s*(?:box|bar|field)?|input\\s*(?:box|field)?|message\\s*(?:box|field)?|caption|comment|सर्च\\s*(?:बॉक्स|बार)?)$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern STEP_SPLIT = Pattern.compile(
            "\\s*(?:,\\s*(?:aur\\s+|and\\s+|then\\s+|phir\\s+|fir\\s+)?|\\b(?:and\\s+then|then|phir|fir|aur\\s+phir|aur\\s+fir|khol\\s+ke|khol\\s+kar|kholke|open\\s+karke|open\\s+and|खोल\\s+के|खोल\\s+कर|और\\s+फिर)\\b)\\s*",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private CommandIntentParser() {}

    /**
     * Normalizes Google hi-IN SpeechRecognizer Devanagari keywords into Hinglish intent tokens
     * so real spoken commands ("यूट्यूब खोलो", "नीचे स्क्रोल करो", "टच करो", "सर्च बॉक्स में हेलो लिखो")
     * match reliably. Preserves original Unicode payload text separately for typing commands.
     */
    public static String normalizeHindiSttKeywords(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        s = s.replace("यूट्यूब", "youtube").replace("यू ट्यूब", "youtube")
             .replace("इंस्टाग्राम", "instagram").replace("इंस्टा", "instagram")
             .replace("व्हाट्सएप", "whatsapp").replace("वाट्सएप", "whatsapp").replace("व्हाट्स ऐप", "whatsapp")
             .replace("फेसबुक", "facebook").replace("टेलीग्राम", "telegram").replace("क्रोम", "chrome")
             .replace("कैमरा", "camera").replace("केमरा", "camera").replace("गैलरी", "gallery")
             .replace("प्ले स्टोर", "play store").replace("सेटिंग्स", "settings").replace("सेटिंग", "settings")
             .replace("स्क्रॉल", "scroll").replace("स्क्रोल", "scroll")
             .replace("स्वाइप", "swipe").replace("डाउन", "down").replace("अप", "up")
             .replace("नीचे", "neeche").replace("ऊपर", "upar")
             .replace("बाईं तरफ", "left").replace("दाईं तरफ", "right").replace("बाएं", "left").replace("दाएं", "right")
             .replace("लेफ्ट", "left").replace("राइट", "right")
             .replace("बैक", "back").replace("पीछे", "back").replace("वापस", "back")
             .replace("होम स्क्रीन", "home screen").replace("होम", "home")
             .replace("रीसेंट", "recents").replace("रिसेंट", "recents")
             .replace("स्क्रीनशॉट", "screenshot").replace("स्क्रीन", "screen")
             .replace("सर्च बॉक्स", "search box").replace("सर्च बार", "search bar").replace("सर्च", "search")
             .replace("बॉक्स", "box").replace("बटन", "button").replace("फ़ोटो", "photo").replace("फोटो", "photo")
             .replace("खोल दो", "kholo").replace("खोलो", "kholo").replace("ओपन करो", "open karo").replace("ओपन", "open")
             .replace("चलाओ", "chalao").replace("बंद करो", "band karo")
             .replace("टाइप करो", "type karo").replace("टाइप", "type")
             .replace("लिख दो", "likho").replace("लिखो", "likho")
             .replace("टच करो", "tap karo").replace("टच", "tap")
             .replace("टैप करो", "tap karo").replace("टैप", "tap")
             .replace("क्लिक करो", "click karo").replace("क्लिक", "click")
             .replace("दबा दो", "dabao").replace("दबाओ", "dabao")
             .replace("एंटर", "enter").replace("में", "mein").replace("पर", "par").replace("पे", "pe")
             .replace("करो", "karo").replace("जाओ", "jao").replace("थोड़ा", "thoda").replace("थोडा", "thoda")
             .replace("वॉल्यूम", "volume").replace("आवाज़", "volume").replace("आवाज", "volume")
             .replace("बढ़ाओ", "badhao").replace("बढ़ा", "badha").replace("कम", "kam")
             .replace("टॉर्च", "torch").replace("फ्लैशलाइट", "flashlight").replace("जलाओ", "on")
             .replace("रील्स", "reels").replace("प्रोफाइल", "profile").replace("कमेंट्स", "comments");
        return s.replaceAll("^(?:zara|jara|ek\\s+baar|bhai|yaar|arey|please|जरा|भाई|यार)\\s+", "")
                .replaceAll("\\s+", " ").trim();
    }

    public static String stripWakePrefix(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        Matcher m = WAKE_PREFIX.matcher(s);
        if (m.find()) {
            String rest = s.substring(m.end()).trim();
            if (!rest.isEmpty()) return rest;
        }
        return s;
    }

    /**
     * Splits natural chained commands like:
     * "Instagram kholo, search mein Talim AI likho, search karo, aur jo pehla matching profile visible ho use kholo"
     */
    public static List<ParsedCommand> parsePlan(String rawInput) {
        String stripped = stripWakePrefix(rawInput).replaceAll("[.!?।]+$", "").trim();
        if (stripped.isEmpty()) return Collections.emptyList();

        // Keep single sentences with "kholo" + comma chains, but preserve direct typing payloads verbatim
        String low = normalizeHindiSttKeywords(stripped).toLowerCase(Locale.ROOT);
        boolean isSimpleType = low.matches("^(?:type|likho|insert|append|replace)\\s+.*") && !low.contains(",") && !low.contains(" aur ");
        if (isSimpleType) {
            return Collections.singletonList(parseSingle(stripped));
        }

        // Preserve "<app> khol ke <task>" by normalizing to "<app> kholo" + "<task>"
        String normalized = stripped.replaceAll(
                "(?i)\\b(instagram|insta|youtube|yt|whatsapp|chrome|settings|maps|gmail|spotify|telegram)\\s+(?:khol\\s*ke|khol\\s*kar|kholke|open\\s+karke|open\\s+and|खोल\\s*के|खोल\\s*कर)\\s+",
                "$1 kholo, "
        );

        String[] rawParts = STEP_SPLIT.split(normalized);
        List<ParsedCommand> plan = new ArrayList<>();
        if (rawParts.length <= 1) {
            plan.add(parseSingle(stripped));
            return plan;
        }

        String contextApp = "";
        for (String p : rawParts) {
            String part = p == null ? "" : p.trim();
            if (part.isEmpty()) continue;
            // Remove leading filler "jo " from "aur jo pehla matching profile visible ho use kholo"
            part = part.replaceFirst("(?i)^(?:aur\\s+|and\\s+)?(?:jo\\s+)", "").trim();
            ParsedCommand cmd = parseSingle(part);
            if (cmd.type == IntentType.OPEN_APP) {
                contextApp = cmd.target.toLowerCase(Locale.ROOT);
            } else if ("instagram".equals(contextApp) && cmd.type == IntentType.TAP_TEXT) {
                String t = cmd.target.toLowerCase(Locale.ROOT);
                if (t.contains("profile")) {
                    cmd = ParsedCommand.withTarget(IntentType.INSTAGRAM_ACTION, part, "open_visible_profile");
                } else if (t.contains("photo") || t.contains("post")) {
                    cmd = ParsedCommand.withTarget(IntentType.INSTAGRAM_ACTION, part, "open_visible_post");
                }
            }
            if (cmd.type != IntentType.UNKNOWN || rawParts.length == 1) {
                plan.add(cmd);
            } else {
                // Keep unrecognized clause as explicit step so queue reports honest failure instead of skipping silently!
                plan.add(cmd);
            }
        }
        return plan.isEmpty() ? Collections.singletonList(parseSingle(stripped)) : plan;
    }

    /** Parses a single atomic natural command in Hindi, Devanagari, Hinglish, or English. */
    public static ParsedCommand parseSingle(String rawInput) {
        String rawOrig = stripWakePrefix(rawInput).replaceAll("[.!?।]+$", "").trim();
        if (rawOrig.isEmpty()) return ParsedCommand.simple(IntentType.UNKNOWN, "");
        // Preserve original Unicode typing payload on rawOrig while matching intents against normalized Hinglish/ASCII tokens
        Matcher origSbt1 = SEARCH_BOX_TYPE_1.matcher(rawOrig);
        if (origSbt1.matches()) {
            return new ParsedCommand(IntentType.TYPE_TEXT, rawOrig, "search", origSbt1.group(1).trim(), "focus_search", "", false, false, "");
        }
        Matcher origSbt2 = SEARCH_BOX_TYPE_2.matcher(rawOrig);
        if (origSbt2.matches()) {
            String field = origSbt2.group(2).toLowerCase(Locale.ROOT);
            String focus = (field.contains("search") || field.contains("सर्च")) ? "focus_search" : (field.contains("message") ? "focus_message" : "");
            return new ParsedCommand(IntentType.TYPE_TEXT, rawOrig, field, origSbt2.group(1).trim(), focus, "", false, false, "");
        }
        Matcher origTypePre = Pattern.compile("^(?:टाइप\\s+करो|लिखो|लिख\\s+दो)\\s+[\"']?(.+?)[\"']?$", Pattern.UNICODE_CASE).matcher(rawOrig);
        if (origTypePre.matches()) {
            return new ParsedCommand(IntentType.TYPE_TEXT, rawOrig, "", origTypePre.group(1).trim(), "", "", false, false, "");
        }
        Matcher origTypeSfx = Pattern.compile("^[\"']?(.+?)[\"']?\\s+(?:टाइप\\s+करो|लिखो|लिख\\s+दो)$", Pattern.UNICODE_CASE).matcher(rawOrig);
        if (origTypeSfx.matches() && !origTypeSfx.group(1).matches(".*(सर्च\\s*बॉक्स|में|पर).*")) {
            return new ParsedCommand(IntentType.TYPE_TEXT, rawOrig, "", origTypeSfx.group(1).trim(), "", "", false, false, "");
        }

        String raw = normalizeHindiSttKeywords(rawOrig);
        String q = raw.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();

        // 0. Emergency Stop & Automation Resume & Confirmation & Listening controls
        if (q.matches("^(?:emergency\\s+stop|stop\\s+automation|automation\\s+(?:stop|band|off)(\\s+karo)?|disable\\s+automation|sab\\s+rok\\s+do|turant\\s+ruko|सब\\s+रोक\\s+दो)$")) {
            return ParsedCommand.simple(IntentType.EMERGENCY_STOP, raw);
        }
        if (q.matches("^(?:enable\\s+automation|resume\\s+automation|automation\\s+(?:on|chalu|start)(\\s+karo)?)$")) {
            return ParsedCommand.simple(IntentType.RESUME_AUTOMATION, raw);
        }
        if (q.matches(".*(stop\\s+listening|mic\\s+band|talk\\s+mode\\s+(?:off|band|stop)|sunna\\s+band|listening\\s+band|end\\s+conversation|माइक\\s+बंद).*")) {
            return ParsedCommand.simple(IntentType.STOP_LISTENING, raw);
        }
        if (q.matches("^(?:yes|haan|ha|confirm|proceed|theek\\s+hai\\s+karo|kar\\s+do|allow\\s+karo|हाँ|हां|कन्फर्म)$")) {
            return ParsedCommand.simple(IntentType.CONFIRM_YES, raw);
        }
        if (q.matches("^(?:no|nahi|nahin|cancel|abort|mat\\s+karo|rahne\\s+do|rehne\\s+do|नहीं|मत\\s+करो|रद्द)$")) {
            return ParsedCommand.simple(IntentType.CONFIRM_NO, raw);
        }
        if (q.matches(".*((ab\\s+)?tum\\s+ja\\s+sakte\\s+ho|ab\\s+ja\\s+sakte\\s+ho|bye\\s+talim|so\\s+jao|sleep\\s+mode|अब\\s+तुम\\s+जा\\s+सकते\\s+हो).*")) {
            return ParsedCommand.simple(IntentType.DISMISS_WAKE, raw);
        }

        // 1. Strict Hardware Camera Vision (NEVER matches screen/page/app/button/photo-tap phrases!)
        if (isStrictCameraVisionIntent(q)) {
            boolean front = q.contains("front") || q.contains("selfie") || q.contains("mujhe dekho")
                    || q.contains("aage wala") || q.contains("फ्रंट") || q.contains("सेल्फी");
            return new ParsedCommand(IntentType.CAMERA_VISION, raw, front ? "front" : "rear", raw, "", "", false, false, "");
        }

        // 2. Intelligent Screen Reading commands (checked BEFORE camera & app-launch!)
        if (q.matches(".*(abhi\\s+kaun\\s*sa\\s+app|kaun\\s*sa\\s+app\\s+(open|khula|chal\\s+raha)|which\\s+app\\s+is\\s+open|current\\s+app|foreground\\s+app|कौन\\s*सा\\s+ऐप).*")) {
            return ParsedCommand.simple(IntentType.CURRENT_APP, raw);
        }
        if (q.matches(".*(saare\\s+buttons?|all\\s+buttons?|list\\s+buttons?|buttons?\\s+(batao|dikhao|list)|सारे\\s+बटन).*")) {
            return ParsedCommand.simple(IntentType.LIST_BUTTONS, raw);
        }
        if (q.matches(".*(kya\\s+options?|all\\s+options?|list\\s+options?|is\\s+screen\\s+(?:par|pe)\\s+kya\\s+options?|options?\\s+batao|क्या\\s+ऑप्शन).*")) {
            return ParsedCommand.simple(IntentType.LIST_OPTIONS, raw);
        }
        if (q.matches(".*(search\\s+(?:field|box|bar|button)\\s+(?:kahan|kidhar|where)|where\\s+is\\s+(?:the\\s+)?search|सर्च\\s+कहाँ).*")) {
            return ParsedCommand.simple(IntentType.FIND_SEARCH_FIELD, raw);
        }
        if (q.matches(".*((?:is\\s+)?page\\s+ka\\s+summary|screen\\s+summary|summarize\\s+(?:this\\s+)?(?:screen|page)|summary\\s+batao|समरी\\s+बताओ).*")) {
            return ParsedCommand.simple(IntentType.SCREEN_SUMMARIZE, raw);
        }
        if (q.matches(".*((?:is\\s+)?screen\\s+(?:par|pe)\\s+kya\\s+(?:hai|likha|dikh)|screen\\s+(?:padh|read)|read\\s+(?:this|the\\s+)?screen|what(?:'s|\\s+is)\\s+on\\s+(?:the\\s+|my\\s+)?screen|screen\\s+par\\s+jo\\s+likha|स्क्रीन\\s*(?:पर\\s*क्या|पढ़|रीड)).*")) {
            return ParsedCommand.simple(IntentType.SCREEN_READ, raw);
        }

        // 3. Explicit Aim Grid commands ("A3 par click karo", "H12 par tap karo", "B4 ke lower-right mein click karo", "screen ke center mein tap karo", "is area ko zoom karo")
        if (q.matches(".*\\b(zoom\\s+karo|zoom\\s+in|is\\s+area\\s+ko\\s+zoom|zoom\\s+region|ज़ूम\\s+करो)\\b.*")) {
            Matcher zm = AIM_CELL_PATTERN.matcher(raw);
            if (zm.find()) {
                return new ParsedCommand(IntentType.ZOOM_AIM, raw, "", "", zm.group(1).toUpperCase(Locale.ROOT),
                        zm.group(2) == null ? "center" : normalizePartWord(zm.group(2)), false, false, "");
            }
            return new ParsedCommand(IntentType.ZOOM_AIM, raw, "", "", "CENTER", "center", false, false, "");
        }
        if (q.matches(".*(screen\\s+ke\\s+(?:center|centre|beech|middle)|center\\s+of\\s+(?:the\\s+)?screen).*")
                && q.matches(".*(tap|click|touch|press|dabao|daba|क्लिक|टैप).*")) {
            return ParsedCommand.simple(IntentType.TAP_CENTER, raw);
        }
        if (q.matches(".*\\b[A-Ha-h](?:1[0-2]|[1-9])\\b.*")
                && q.matches(".*\\b(tap|click|touch|press|hit|dabao|daba\\s+do|टैप|क्लिक|दबाओ)\\b.*")) {
            Matcher am = AIM_CELL_PATTERN.matcher(raw);
            if (am.find()) {
                String cell = am.group(1).toUpperCase(Locale.ROOT);
                String part = am.group(2) == null ? "center" : normalizePartWord(am.group(2));
                return new ParsedCommand(IntentType.TAP_AIM_CELL, raw, "", "", cell, part, false, false, "");
            }
        }

        // 4. Explicit Navigation (prevents "previous page kholo" / "home screen" from ever launching apps!)
        if (q.matches("^(?:go\\s+back|back|back\\s+(?:jao|karo|chalo|button)|previous\\s+page(?:\\s+kholo|\\s+par\\s+jao)?|pich[hl]{1,2}e\\s+page(?:\\s+par\\s+jao|\\s+kholo)?|peeche\\s*(?:jao|karo|chalo)?|piche\\s*(?:jao|karo|chalo)?|wapas\\s*(?:jao|karo|chalo)?|navigate\\s+back|वापस(\\s*जाओ)?|पीछे(\\s*जाओ)?|पिछले\\s+पेज)$")) {
            return ParsedCommand.simple(IntentType.NAV_BACK, raw);
        }
        if (q.matches("^(?:go\\s+home|home|home\\s+screen(?:\\s+par\\s+jao|\\s+jao|\\s+kholo)?|home\\s+(?:jao|karo|chalo)|होम(\\s*स्क्रीन|\\s*जाओ)?)$")) {
            return ParsedCommand.simple(IntentType.NAV_HOME, raw);
        }
        if (q.matches("^(?:open\\s+)?(?:recents?|recent\\s+apps?|overview)(?:\\s+(?:kholo|dikhao|open))?$|^रीसेंट(\\s+ऐप्स)?$")) {
            return ParsedCommand.simple(IntentType.NAV_RECENTS, raw);
        }
        if (q.matches("^(?:previous\\s+app|last\\s+app|return\\s+to\\s+previous\\s+app|pich[hl]{1,2}e\\s+app(?:\\s+par\\s+jao)?|पिछला\\s+ऐप)$")) {
            return ParsedCommand.simple(IntentType.NAV_PREVIOUS_APP, raw);
        }
        if (q.matches("^(?:open\\s+notifications?(?:\\s+shade|\\s+panel)?|show\\s+notifications?|pull\\s+notifications?|notification\\s+(?:shade|panel)(?:\\s+kholo)?|नोटिफिकेशन\\s*(?:पैनल|शेड)?)$")) {
            return ParsedCommand.simple(IntentType.NAV_NOTIFICATIONS, raw);
        }
        if (q.matches("^(?:(?:open\\s+)?quick\\s+settings|control\\s+center|toggle\\s+panel|shortcut\\s+panel|क्विक\\s+सेटिंग्स)$")) {
            return ParsedCommand.simple(IntentType.NAV_QUICK_SETTINGS, raw);
        }
        if (q.matches("^(?:power\\s+menu|power\\s+dialog|power\\s+button|switch\\s+off\\s+menu)$")) {
            return ParsedCommand.simple(IntentType.NAV_POWER_DIALOG, raw);
        }
        if (q.matches("^(?:lock\\s+screen|screen\\s+lock|lock\\s+phone|phone\\s+lock|lock\\s+karo|स्क्रीन\\s*लॉक)$")) {
            return ParsedCommand.simple(IntentType.NAV_LOCK, raw);
        }
        if (q.matches("^(?:take\\s+(?:a\\s+)?)?screenshot(?:\\s+lo|\\s+le\\s+lo|\\s+click|\\s+capture)?$|^स्क्रीनशॉट(\\s*लो)?$")) {
            return ParsedCommand.simple(IntentType.SCREENSHOT, raw);
        }
        if (q.matches("^(?:open\\s+)?app\\s+settings$|^is\\s+app\\s+ki\\s+settings(?:\\s+kholo)?$")) {
            return ParsedCommand.simple(IntentType.OPEN_APP_SETTINGS, raw);
        }
        Matcher closeM = Pattern.compile("^(?:close|band\\s+karo|exit)\\s+(.+?)$|^(.+?)\\s+(?:band\\s+karo|close\\s+karo|close|बंद\\s+करो)$",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(raw);
        if (closeM.matches()) {
            String app = (closeM.group(1) != null ? closeM.group(1) : closeM.group(2)).trim();
            if (!app.isEmpty() && !app.toLowerCase(Locale.ROOT).matches("(mic|torch|flashlight|listening|automation|volume|sound|talk mode)")) {
                return ParsedCommand.withTarget(IntentType.CLOSE_APP, raw, app);
            }
        }

        // 5. Complete Typing Control (before generic tap/open!)
        if (q.matches("^(?:clear\\s+(?:text|field|box|input)|text\\s+clear\\s+karo|saaf\\s+karo|मिटाओ|टेक्स्ट\\s+हटाओ)$")) {
            return ParsedCommand.simple(IntentType.TYPE_CLEAR, raw);
        }
        if (q.matches("^(?:select\\s+all|sab\\s+select\\s+karo|पूरा\\s+सेलेक्ट)$")) {
            return ParsedCommand.simple(IntentType.TYPE_SELECT_ALL, raw);
        }
        if (q.matches("^(?:delete\\s+text|delete\\s+karo|backspace|ek\\s+word\\s+hatao|मिटा\\s+दो)$")) {
            return ParsedCommand.simple(IntentType.TYPE_DELETE, raw);
        }
        if (q.matches("^(?:new\\s*line|next\\s+line|nayi\\s+line|नई\\s+लाइन)$")) {
            return ParsedCommand.simple(IntentType.KEY_NEWLINE, raw);
        }
        if (q.matches("^(?:press\\s+)?enter(?:\\s+dabao|\\s+daba\\s+do|\\s+karo|\\s+key|\\s+button)?$|^एंटर\\s*(?:दबाओ|करो)?$")) {
            return ParsedCommand.simple(IntentType.KEY_ENTER, raw);
        }
        Matcher sbt1 = SEARCH_BOX_TYPE_1.matcher(raw);
        if (sbt1.matches()) {
            return new ParsedCommand(IntentType.TYPE_TEXT, raw, "search", sbt1.group(1).trim(), "focus_search", "", false, false, "");
        }
        Matcher sbt2 = SEARCH_BOX_TYPE_2.matcher(raw);
        if (sbt2.matches()) {
            String field = sbt2.group(2).toLowerCase(Locale.ROOT);
            String focus = field.contains("search") ? "focus_search" : (field.contains("message") ? "focus_message" : "");
            return new ParsedCommand(IntentType.TYPE_TEXT, raw, field, sbt2.group(1).trim(), focus, "", false, false, "");
        }
        Matcher appM = Pattern.compile("^(?:append|aage\\s+likho|add\\s+text)\\s+[\"']?(.+?)[\"']?$", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(raw);
        if (appM.matches()) {
            return new ParsedCommand(IntentType.TYPE_APPEND, raw, "", appM.group(1).trim(), "", "", false, false, "");
        }
        Matcher repM = Pattern.compile("^(?:replace\\s+(?:with|text)|badal\\s+kar\\s+likho)\\s+[\"']?(.+?)[\"']?$", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(raw);
        if (repM.matches()) {
            return new ParsedCommand(IntentType.TYPE_REPLACE, raw, "", repM.group(1).trim(), "", "", false, false, "");
        }
        Matcher typeM1 = Pattern.compile("^(?:please\\s+)?(?:type|insert|write|likho|likh\\s+do|enter\\s+text|dictate)\\s+[\"']?(.+?)[\"']?$",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(raw);
        if (typeM1.matches()) {
            return new ParsedCommand(IntentType.TYPE_TEXT, raw, "", typeM1.group(1).trim(), "", "", false, false, "");
        }
        Matcher typeM2 = Pattern.compile("^[\"']?(.+?)[\"']?\\s+(?:type\\s+karo|likh\\s+do|likho|टाइप\\s+करो|लिखो)$",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(raw);
        if (typeM2.matches()) {
            return new ParsedCommand(IntentType.TYPE_TEXT, raw, "", typeM2.group(1).trim(), "", "", false, false, "");
        }
        if (q.matches("^(?:search\\s+karo|search\\s+submit|submit\\s+search|सर्च\\s+करो)$")) {
            return ParsedCommand.simple(IntentType.KEY_ENTER, raw);
        }

        // 6. Sensitive / Externally Visible Social Actions — REQUIRE explicit confirmation!
        if (q.matches(".*\\b(post\\s+karo|publish\\s+karo|share\\s+post|upload\\s+post|reel\\s+post|पोस्ट\\s+करो)\\b.*")) {
            return ParsedCommand.confirm(IntentType.INSTAGRAM_ACTION, raw, "post", "", "post",
                    "Confirmation required: kya main ye post/content publish kar doon? 'Yes' ya 'No' bolo.");
        }
        if (q.matches(".*\\b(send\\s+message|message\\s+bhejo|dm\\s+bhejo|send\\s+dm|reply\\s+bhejo|मैसेज\\s+भेजो)\\b.*")) {
            return ParsedCommand.confirm(IntentType.INSTAGRAM_ACTION, raw, "send_message", raw, "send_message",
                    "Confirmation required: message bhejna external action hai. Confirm ke liye 'Yes' bolo.");
        }
        if (q.matches(".*\\b(follow\\s+(?:karo|this|profile|account)|is\\s+account\\s+ko\\s+follow|फॉलो\\s+करो)\\b.*")) {
            return ParsedCommand.confirm(IntentType.INSTAGRAM_ACTION, raw, "follow", "", "follow",
                    "Confirmation required: kya main is account ko Follow kar doon? 'Yes' ya 'No' bolo.");
        }
        if (q.matches(".*\\b(like\\s+(?:karo|this|post|photo|reel|video)|is\\s+post\\s+ko\\s+like|लाइक\\s+करो)\\b.*")) {
            return ParsedCommand.confirm(IntentType.INSTAGRAM_ACTION, raw, "like", "", "like",
                    "Confirmation required: kya main is content ko Like kar doon? 'Yes' ya 'No' bolo.");
        }

        // 7. Dynamic Instagram semantic commands (never hardcoded coordinates!)
        ParsedCommand igCmd = parseInstagramCommand(raw, q);
        if (igCmd != null) return igCmd;

        // 8. Scroll & Directional Swipes (supports "thoda neeche scroll karo", "right side swipe karo", "scroll to <target>")
        boolean shortStep = q.matches(".*\\b(thoda|slightly|a\\s+little|little|halka|थोड़ा|थोडा)\\b.*");
        Matcher scrollToM = Pattern.compile("^(?:scroll\\s+(?:to|until|find)|dhoondh\\s+kar\\s+scroll)\\s+(.+)$",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(raw);
        if (scrollToM.matches()) {
            return new ParsedCommand(IntentType.SCROLL_TO_TARGET, raw, scrollToM.group(1).trim(), "", "down", "", false, false, "");
        }
        if (q.matches(".*(swipe\\s+left|left\\s+(?:side\\s+)?swipe|baayein\\s+swipe|left\\s+me\\s+swipe|बाईं\\s+तरफ\\s+स्वाइप).*")) {
            return ParsedCommand.withExtra(IntentType.SWIPE, raw, "left", shortStep);
        }
        if (q.matches(".*(swipe\\s+right|right\\s+(?:side\\s+)?swipe|daayein\\s+swipe|right\\s+me\\s+swipe|दाईं\\s+तरफ\\s+स्वाइप).*")) {
            return ParsedCommand.withExtra(IntentType.SWIPE, raw, "right", shortStep);
        }
        if (q.matches(".*(swipe\\s+up|upar\\s+swipe|ऊपर\\s+स्वाइप).*")) {
            return ParsedCommand.withExtra(IntentType.SWIPE, raw, "up", shortStep);
        }
        if (q.matches(".*(swipe\\s+down|neeche\\s+swipe|niche\\s+swipe|नीचे\\s+स्वाइप).*")) {
            return ParsedCommand.withExtra(IntentType.SWIPE, raw, "down", shortStep);
        }
        if (q.matches(".*(scroll\\s+(?:to\\s+)?top|top\\s+(?:pe|par)\\s+jao|sabse\\s+upar).*")) {
            return ParsedCommand.withExtra(IntentType.SCROLL, raw, "top", false);
        }
        if (q.matches(".*(scroll\\s+(?:to\\s+)?bottom|bottom\\s+(?:pe|par)\\s+jao|sabse\\s+neeche).*")) {
            return ParsedCommand.withExtra(IntentType.SCROLL, raw, "bottom", false);
        }
        if (q.matches("^(?:thoda\\s+)?(?:scroll\\s+up|upar\\s+scroll|scroll\\s+upar|upar)(?:\\s+(?:karo|kar\\s+do|jao|please|zyada|aur))?$|^up$")) {
            return ParsedCommand.withExtra(IntentType.SCROLL, raw, "up", shortStep);
        }
        if (q.matches("^(?:thoda\\s+)?(?:scroll\\s+down|(?:neeche|niche)\\s+scroll|scroll\\s+(?:neeche|niche)|(?:neeche|niche))(?:\\s+(?:karo|kar\\s+do|jao|please|zyada|aur))?$|^down$")) {
            return ParsedCommand.withExtra(IntentType.SCROLL, raw, "down", shortStep);
        }
        if (q.matches(".*(scroll\\s+left|left\\s+scroll).*")) {
            return ParsedCommand.withExtra(IntentType.SCROLL, raw, "left", shortStep);
        }
        if (q.matches(".*(scroll\\s+right|right\\s+scroll).*")) {
            return ParsedCommand.withExtra(IntentType.SCROLL, raw, "right", shortStep);
        }

        // 9. Explicit Tap / Double-Tap / Long-Press ("is photo ko open karo", "search button dabao", "is button par click karo")
        if (q.matches(".*\\b(pehla\\s+(?:matching\\s+)?profile|first\\s+(?:matching\\s+)?profile|top\\s+profile)\\b.*")
                && q.matches(".*(open|khol|tap|click|select|खोल).*")) {
            return ParsedCommand.withTarget(IntentType.INSTAGRAM_ACTION, raw, "open_visible_profile");
        }
        if (q.matches(".*\\b(is\\s+photo|this\\s+photo|is\\s+post|this\\s+post|photo\\s+ko|post\\s+ko)\\b.*")
                && q.matches(".*(open|khol|tap|click|view|dekho|खोल).*")) {
            return ParsedCommand.withTarget(IntentType.INSTAGRAM_ACTION, raw, "open_visible_post");
        }
        if (q.matches("^(?:double\\s+tap|double\\s+click)\\s+(?:on\\s+)?(.+)$")) {
            Matcher dm = Pattern.compile("^(?:double\\s+tap|double\\s+click)\\s+(?:on\\s+)?(.+)$", Pattern.CASE_INSENSITIVE).matcher(raw);
            if (dm.matches()) return ParsedCommand.withTarget(IntentType.DOUBLE_TAP_TEXT, raw, dm.group(1).trim());
        }
        if (q.matches("^(?:long\\s+press|long\\s+click)\\s+(?:on\\s+)?(.+)$")) {
            Matcher lm = Pattern.compile("^(?:long\\s+press|long\\s+click)\\s+(?:on\\s+)?(.+)$", Pattern.CASE_INSENSITIVE).matcher(raw);
            if (lm.matches()) return ParsedCommand.withTarget(IntentType.LONG_PRESS_TEXT, raw, lm.group(1).trim());
        }
        String tapTarget = extractSemanticTapTarget(raw);
        if (tapTarget != null && !tapTarget.isEmpty()) {
            return ParsedCommand.withTarget(IntentType.TAP_TEXT, raw, tapTarget);
        }

        // 10. Device controls (Volume, Brightness, Torch, Media, Battery, Time, Date)
        if (q.matches(".*(\\b(volume|vol|awaz|awaaz|sound)\\b|आवाज़|आवाज|वॉल्यूम|silent\\s+karo).*") && !q.contains("setting")) {
            String vMode = parseVolumeMode(q);
            if (vMode != null) {
                String stream = q.contains("ring") ? "ring" : (q.contains("alarm") ? "alarm" : (q.contains("notification") ? "notification" : "music"));
                return new ParsedCommand(IntentType.VOLUME, raw, stream, "", vMode, "", false, false, "");
            }
        }
        if (q.matches(".*(\\bbrightness\\b|रोशनी|ब्राइटनेस).*") && !q.contains("setting")) {
            String bMode = parseBrightnessMode(q);
            if (bMode != null) return ParsedCommand.withExtra(IntentType.BRIGHTNESS, raw, bMode, false);
        }
        if (q.matches(".*(torch|flashlight|flash\\s+light|टॉर्च|फ्लैशलाइट).*")) {
            String tMode = q.matches(".*(on|jalao|chalu|start|जलाओ).*") ? "on" : (q.matches(".*(off|band|bujhao|stop|बंद).*") ? "off" : "toggle");
            return ParsedCommand.withExtra(IntentType.TORCH, raw, tMode, false);
        }
        if (q.matches("^(?:pause|stop)\\s+(?:video|song|music|audio|reel|gaana|gana)$|^(?:video|song|music|reel|gaana|gana)\\s+(?:pause|stop|roko|band\\s+karo)$")) {
            return ParsedCommand.withExtra(IntentType.MEDIA_KEY, raw, "pause", false);
        }
        if (q.matches("^(?:play|resume)\\s+(?:video|song|music|audio|reel|gaana|gana)$|^(?:video|song|music|reel|gaana|gana)\\s+(?:play|resume|chalao)$")) {
            return ParsedCommand.withExtra(IntentType.MEDIA_KEY, raw, "play", false);
        }
        if (q.matches(".*(next\\s+(?:song|video|track|reel)|agla\\s+(?:gaana|gana|video|reel)|अगला\\s+गाना).*")) {
            return ParsedCommand.withExtra(IntentType.MEDIA_KEY, raw, "next", false);
        }
        if (q.matches(".*(previous\\s+(?:song|video|track|reel)|pichla\\s+(?:gaana|gana|video|reel)|पिछला\\s+गाना).*")) {
            return ParsedCommand.withExtra(IntentType.MEDIA_KEY, raw, "previous", false);
        }
        if (q.matches(".*(battery|charging|charge\\s+kitna|बैटरी).*") && !q.matches(".*(setting|open|kholo).*")) {
            return ParsedCommand.simple(IntentType.BATTERY_STATUS, raw);
        }
        if (q.matches(".*(time\\s+kya|kya\\s+time|kitne\\s+baje|samay\\s+kya|what\\s+time|current\\s+time|समय\\s+क्या|कितने\\s+बजे).*")) {
            return ParsedCommand.simple(IntentType.TIME_STATUS, raw);
        }
        if (q.matches(".*(date\\s+kya|aaj\\s+ki\\s+date|today'?s?\\s+date|what\\s+date|तारीख).*")) {
            return ParsedCommand.simple(IntentType.DATE_STATUS, raw);
        }

        // 11. Settings panels (explicit intent)
        if (q.contains("setting") || q.matches(".*\\b(wi-?fi|bluetooth|hotspot|airplane|developer\\s+option|accessibility|overlay)\\s+(?:settings?|kholo|open).*")) {
            return ParsedCommand.withTarget(IntentType.OPEN_SETTING_PANEL, raw, raw);
        }

        // 12. In-app search ("search Talim AI", "search for music")
        Matcher searchM = Pattern.compile("^(?:search|dhoondho|dhundo|find)\\s+(?:for\\s+)?(.+?)(?:\\s+(?:search\\s+karo|karo|dhoondho|dhundo))?$",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(raw);
        if (searchM.matches() && !q.contains("youtube") && !q.contains("google") && !q.contains("maps") && !q.contains("play store")) {
            String term = searchM.group(1).trim();
            if (!term.isEmpty() && !term.equalsIgnoreCase("button") && !term.equalsIgnoreCase("box") && !term.equalsIgnoreCase("bar")) {
                return ParsedCommand.withTarget(IntentType.SEARCH_IN_APP, raw, term);
            }
        }

        // 13. Safe App Launch (filters out UI phrases so "is photo ko open karo" never launches an app!)
        String appTarget = extractSafeAppLaunchTarget(raw);
        if (appTarget != null && !appTarget.isEmpty()) {
            return ParsedCommand.withTarget(IntentType.OPEN_APP, raw, appTarget);
        }

        return ParsedCommand.simple(IntentType.UNKNOWN, raw);
    }

    /** True ONLY for explicit hardware-camera vision queries, never screen/page/app/photo-tap requests. */
    public static boolean isStrictCameraVisionIntent(String rawLow) {
        if (rawLow == null || rawLow.isEmpty()) return false;
        String q = rawLow.trim().toLowerCase(Locale.ROOT);
        // Never open camera if user is asking about phone screen, page, app, Instagram, or tapping a photo
        if (q.matches(".*\\b(screen|display|page|instagram|insta|youtube|whatsapp|button|post|reel|photo\\s+ko|this\\s+photo|is\\s+photo)\\b.*")
                && !q.contains("camera se") && !q.contains("camere se") && !q.contains("with camera") && !q.contains("कैमरे से") && !q.contains("कैमरा से")) {
            return false;
        }
        String[] explicitCameraHints = {
                "camera se dekho", "camera se batao", "camere se dekho", "camere se batao",
                "see with camera", "read this with camera", "look through camera", "with camera",
                "batao tum kya dekh rahe ho", "tum kya dekh rahe ho", "what do you see", "what are you seeing",
                "front camera se", "कैमरे से देखो", "कैमरा से देखो", "सामने क्या है", "क्या देख रहे हो"
        };
        for (String h : explicitCameraHints) {
            if (q.contains(h)) return true;
        }
        return false;
    }

    private static ParsedCommand parseInstagramCommand(String raw, String q) {
        boolean mentionsIg = q.contains("instagram") || q.contains("insta") || q.contains("इंस्टाग्राम");
        if (mentionsIg && q.matches(".*(home\\s+(?:page|feed)|feed\\s+kholo|होम\\s+पेज).*")) {
            return ParsedCommand.withTarget(IntentType.INSTAGRAM_ACTION, raw, "home_feed");
        }
        if (mentionsIg && q.matches(".*(search\\s+(?:tab|page|kholo|open)|open\\s+search).*")) {
            return ParsedCommand.withTarget(IntentType.INSTAGRAM_ACTION, raw, "open_search");
        }
        if (q.matches("^(?:open\\s+|kholo\\s+)?(?:instagram\\s+|insta\\s+)?reels?(?:\\s+kholo|\\s+open|\\s+chalao|\\s+dikhao)?$|^रील्स(\\s+खोलो)?$")) {
            return ParsedCommand.withTarget(IntentType.INSTAGRAM_ACTION, raw, "open_reels");
        }
        if (q.matches(".*\\b(open\\s+comments?|comments?\\s+(?:kholo|open|dikhao)|कमेंट्स?\\s+खोलो)\\b.*")) {
            return ParsedCommand.withTarget(IntentType.INSTAGRAM_ACTION, raw, "open_comments");
        }
        if (q.matches(".*\\b(open\\s+profile|profile\\s+(?:kholo|open|dikhao)|mera\\s+profile|प्रोफाइल\\s+खोलो)\\b.*")) {
            return ParsedCommand.withTarget(IntentType.INSTAGRAM_ACTION, raw, "open_profile");
        }
        if (q.matches(".*\\b(open\\s+feed|home\\s+feed|home\\s+page\\s+kholo|feed\\s+kholo)\\b.*")) {
            return ParsedCommand.withTarget(IntentType.INSTAGRAM_ACTION, raw, "home_feed");
        }
        if (q.matches(".*\\b(caption\\s+(?:padho|read|batao)|read\\s+captions?)\\b.*")) {
            return ParsedCommand.withTarget(IntentType.INSTAGRAM_ACTION, raw, "read_captions");
        }
        Matcher capM = Pattern.compile("^(?:draft\\s+caption|caption\\s+likho)\\s+[\"']?(.+?)[\"']?$",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(raw);
        if (capM.matches()) {
            return new ParsedCommand(IntentType.INSTAGRAM_ACTION, raw, "draft_caption", capM.group(1).trim(), "", "", false, false, "");
        }
        if (mentionsIg && q.matches(".*\\b(notifications?|activity)\\b.*") && q.matches(".*(kholo|open|dikhao).*")) {
            return ParsedCommand.withTarget(IntentType.INSTAGRAM_ACTION, raw, "open_notifications");
        }
        if (mentionsIg && q.matches(".*\\bsettings?\\b.*") && q.matches(".*(kholo|open|dikhao).*")) {
            return ParsedCommand.withTarget(IntentType.INSTAGRAM_ACTION, raw, "open_settings");
        }
        Matcher acctM = Pattern.compile("^(?:instagram\\s+(?:par|me|pe)\\s+)?(?:search|account\\s+search|dhoondho)\\s+(?:account\\s+|for\\s+)?(.+?)(?:\\s+(?:account|profile))?$",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(raw);
        if (mentionsIg && acctM.matches()) {
            return new ParsedCommand(IntentType.INSTAGRAM_ACTION, raw, "search_account", acctM.group(1).trim(), "", "", false, false, "");
        }
        return null;
    }

    private static String extractSemanticTapTarget(String raw) {
        String s = raw.trim().replaceAll("[.!?।]+$", "");
        Matcher m1 = Pattern.compile(
                "^(?:please\\s+)?(?:tap|click|touch|press|hit|dabao|daba\\s+do)(?:\\s+(?:karo|kar\\s+do))?\\s+(?:on\\s+|par\\s+|pe\\s+)?(?:the\\s+)?[\"']?(.+?)[\"']?(?:\\s+(?:button|option|icon|tab|par|pe))?$",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
        ).matcher(s);
        if (m1.matches()) {
            String t = m1.group(1).trim();
            if (t.matches("(?i)(?:is\\s+)?(?:button|is\\s+button)")) return "button";
            return t;
        }
        Matcher m2 = Pattern.compile(
                "^[\"']?(.+?)[\"']?\\s+(?:par|pe|ko)?\\s*(?:tap\\s+karo|click\\s+karo|touch\\s+karo|touch|press\\s+karo|dabao|daba\\s+do|दबाओ|क्लिक\\s+करो|टैप\\s+करो|टच\\s+करो)$",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
        ).matcher(s);
        if (m2.matches()) {
            String t = m2.group(1).replaceFirst("(?i)\\s+(?:button|option|icon|tab)$", "").trim();
            if (t.matches("(?i)^(?:is|this)\\s+button$")) return "button";
            return t;
        }
        return null;
    }

    public static String extractSafeAppLaunchTarget(String raw) {
        String s = raw.trim().replaceAll("[.!?।]+$", "").trim();
        Matcher pfx = Pattern.compile(
                "^(?:please\\s+|bhai\\s+|yaar\\s+)?(?:open|launch|start|run|kholo|khol\\s+do|khol|chalo|chalao|ओपन|खोलो)\\s+(?:the\\s+|mera\\s+|my\\s+)?(.+?)(?:\\s+(?:app|ऐप|please|प्लीज|now|jaldi))?$",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
        ).matcher(s);
        Matcher sfx = Pattern.compile(
                "^(?:please\\s+|bhai\\s+|yaar\\s+)?(.+?)\\s+(?:kholo|khol\\s+do|khol\\s+dena|khol|open\\s+karo|open\\s+kar\\s+do|open|chalao|chala\\s+do|launch\\s+karo|launch|खोलो|खोल\\s+दो|चलाओ|ओपन\\s+करो)$",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
        ).matcher(s);

        String cand = null;
        if (sfx.matches()) cand = sfx.group(1);
        else if (pfx.matches()) cand = pfx.group(1);
        if (cand == null) return null;

        String clean = cand.trim().replaceAll("\\s+", " ");
        String low = clean.toLowerCase(Locale.ROOT);
        if (clean.isEmpty() || NON_APP_TARGETS.contains(low)) return null;
        // Reject UI-target phrases containing "par ", "pe ", "ko ", "page", "button", "photo", "visible"
        if (low.matches(".*\\b(par|pe|mein|me|ko|page|button|photo|post|reel|profile|search|comment|option|screen|area|visible|matching)\\b.*")) {
            return null;
        }
        return clean;
    }

    private static String normalizePartWord(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "center";
        return raw.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", "-");
    }

    private static String parseVolumeMode(String q) {
        Matcher pctM = Pattern.compile("(\\d{1,3})\\s*(?:%|percent|प्रतिशत)?").matcher(q);
        if (q.matches(".*(\\bunmute\\b|chalu|on\\s+karo).*")) return "unmute";
        if (q.matches(".*(\\bmute\\b|\\bsilent\\b|band\\s+karo|\\bband\\b).*")) return "mute";
        if (q.matches(".*(\\bfull\\b|\\bmax\\b|\\b100\\b).*")) return "full";
        if (q.matches(".*(\\bhalf\\b|aadha|adha).*")) return "half";
        if (q.matches(".*(\\bzero\\b|\\bmin\\b|minimum).*")) return "zero";
        if (pctM.find()) return pctM.group(1);
        if (q.matches(".*(\\bup\\b|\\braise\\b|\\bincrease\\b|badha|\\btez\\b|\\btej\\b|zyada|jyada|\\bhigh\\b|\\bhigher\\b|\\blouder\\b|बढ़ा|तेज|ज्यादा).*")) return "up";
        if (q.matches(".*(\\bdown\\b|\\blower\\b|\\bdecrease\\b|\\bkam\\b|dheere|dhire|\\blow\\b|\\bquieter\\b|घटा|कम|धीरे).*")) return "down";
        return null;
    }

    private static String parseBrightnessMode(String q) {
        Matcher pctM = Pattern.compile("(\\d{1,3})\\s*(?:%|percent)?").matcher(q);
        if (q.matches(".*(\\bfull\\b|\\bmax\\b|\\b100\\b).*")) return "full";
        if (q.matches(".*(\\bhalf\\b|aadha|\\b50\\b).*")) return "half";
        if (q.matches(".*(\\blow\\b|\\bmin\\b|\\bdim\\b|minimum).*")) return "low";
        if (pctM.find()) return pctM.group(1);
        if (q.matches(".*(\\bup\\b|\\bincrease\\b|badha|\\btez\\b|\\bhigh\\b|brighter|बढ़ा).*")) return "up";
        if (q.matches(".*(\\bdown\\b|\\bdecrease\\b|\\bkam\\b|dheere|\\blower\\b|कम).*")) return "down";
        return null;
    }
}
