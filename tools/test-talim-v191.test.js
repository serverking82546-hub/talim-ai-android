const assert = require("node:assert/strict");
const { execFileSync } = require("node:child_process");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const root = path.join(__dirname, "..");
const read = (rel) => fs.readFileSync(path.join(root, rel), "utf8");

test("v1.9.1 Devanagari hi-IN STT, search mein typing, touch, and short scroll phrases parse in JDK 11", () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "talim-v191-"));
  try {
    const parserSrc = path.join(root, "app/src/main/java/com/talim/ai/CommandIntentParser.java");
    const driver = path.join(tmp, "Driver.java");
    fs.writeFileSync(driver, `
import com.talim.ai.CommandIntentParser;
import com.talim.ai.CommandIntentParser.IntentType;
import com.talim.ai.CommandIntentParser.ParsedCommand;
import java.util.List;

public class Driver {
  static void eq(boolean cond, String msg) {
    if (!cond) throw new AssertionError("FAIL: " + msg);
  }
  public static void main(String[] args) {
    ParsedCommand c;

    // 1. Devanagari Google hi-IN STT app launch, navigation, scroll
    c = CommandIntentParser.parseSingle("यूट्यूब खोलो");
    eq(c.type == IntentType.OPEN_APP && c.target.equalsIgnoreCase("youtube"), "Devanagari YouTube open: " + c.type + "/" + c.target);

    c = CommandIntentParser.parseSingle("इंस्टाग्राम खोलो");
    eq(c.type == IntentType.OPEN_APP && c.target.equalsIgnoreCase("instagram"), "Devanagari Instagram open: " + c.type + "/" + c.target);

    c = CommandIntentParser.parseSingle("नीचे स्क्रोल करो");
    eq(c.type == IntentType.SCROLL && "down".equals(c.extra), "Devanagari scroll down (स्क्रोल): " + c.type + "/" + c.extra);

    c = CommandIntentParser.parseSingle("ऊपर स्क्रॉल करो");
    eq(c.type == IntentType.SCROLL && "up".equals(c.extra), "Devanagari scroll up (स्क्रॉल): " + c.type + "/" + c.extra);

    c = CommandIntentParser.parseSingle("थोड़ा नीचे स्क्रॉल करो");
    eq(c.type == IntentType.SCROLL && "down".equals(c.extra) && c.shortStep, "Devanagari short scroll down: " + c.type + "/" + c.extra + "/" + c.shortStep);

    c = CommandIntentParser.parseSingle("नीचे");
    eq(c.type == IntentType.SCROLL && "down".equals(c.extra), "Short neeche: " + c.type + "/" + c.extra);

    c = CommandIntentParser.parseSingle("ऊपर");
    eq(c.type == IntentType.SCROLL && "up".equals(c.extra), "Short upar: " + c.type + "/" + c.extra);

    c = CommandIntentParser.parseSingle("scroll down karo");
    eq(c.type == IntentType.SCROLL && "down".equals(c.extra), "Hinglish scroll down karo: " + c.type + "/" + c.extra);

    c = CommandIntentParser.parseSingle("बैक");
    eq(c.type == IntentType.NAV_BACK, "Devanagari back: " + c.type);

    c = CommandIntentParser.parseSingle("होम");
    eq(c.type == IntentType.NAV_HOME, "Devanagari home: " + c.type);

    // 2. Typing preserving Unicode Devanagari payload + "search mein X likho" without "box"
    c = CommandIntentParser.parseSingle("सर्च बॉक्स में नमस्ते लिखो");
    eq(c.type == IntentType.TYPE_TEXT && "focus_search".equals(c.extra) && c.text.equals("नमस्ते"),
       "Devanagari search box typing: " + c.type + "/" + c.extra + "/" + c.text);

    c = CommandIntentParser.parseSingle("search mein Talim AI likho");
    eq(c.type == IntentType.TYPE_TEXT && "focus_search".equals(c.extra) && c.text.equals("Talim AI"),
       "search mein X likho without box: " + c.type + "/" + c.extra + "/" + c.text);

    c = CommandIntentParser.parseSingle("लिखो नमस्ते दुनिया");
    eq(c.type == IntentType.TYPE_TEXT && c.text.equals("नमस्ते दुनिया"),
       "Unicode direct typing prefix: " + c.type + "/" + c.text);

    // 3. Touch / tap commands in English, Hinglish, and Devanagari
    c = CommandIntentParser.parseSingle("touch search");
    eq(c.type == IntentType.TAP_TEXT && c.target.equalsIgnoreCase("search"), "touch search: " + c.type + "/" + c.target);

    c = CommandIntentParser.parseSingle("ok touch karo");
    eq(c.type == IntentType.TAP_TEXT && c.target.equalsIgnoreCase("ok"), "ok touch karo: " + c.type + "/" + c.target);

    c = CommandIntentParser.parseSingle("टच करो लाइक");
    eq(c.type == IntentType.TAP_TEXT && c.target.equals("लाइक"), "Devanagari touch karo target: " + c.type + "/" + c.target);

    c = CommandIntentParser.parseSingle("जरा यूट्यूब खोलो");
    eq(c.type == IntentType.OPEN_APP && c.target.equalsIgnoreCase("youtube"), "Devanagari filler stripped: " + c.type + "/" + c.target);

    List<ParsedCommand> chain = CommandIntentParser.parsePlan("यूट्यूब खोलो, नीचे स्क्रोल करो");
    eq(chain.size() == 2 && chain.get(0).type == IntentType.OPEN_APP && chain.get(1).type == IntentType.SCROLL,
       "Chained Devanagari plan: size=" + chain.size());

    System.out.println("TALIM_V191_PARSER_OK");
  }
}
`);
    execFileSync("javac", ["--release", "11", "-encoding", "UTF-8", "-d", tmp, parserSrc, driver], { stdio: "pipe" });
    const out = execFileSync("java", ["-Dfile.encoding=UTF-8", "-cp", tmp, "Driver"], { encoding: "utf8" });
    assert.match(out, /TALIM_V191_PARSER_OK/);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test("v1.9.1 fixes Talk Mode mic self-kill, ACTION_CLICK gesture fallback, waitForEditableAndType, and A11yIme empty-buffer fallback", () => {
  const orb = read("app/src/main/java/com/talim/ai/FloatingOrbService.java");
  const enableStart = orb.indexOf("private void enableTalkMode(");
  const enableTalkBlock = orb.slice(enableStart, orb.indexOf("private Notification buildNotification("));
  assert.ok(enableStart >= 0 && enableTalkBlock.length > 200, "enableTalkMode block located");
  const activeBranch = enableTalkBlock.slice(enableTalkBlock.indexOf('lastOrbError = "";'));
  assert.ok(activeBranch.length > 50, "active Talk Mode branch located");
  const activeCode = activeBranch.replace(/\/\/.*$/gm, "");
  assert.doesNotMatch(activeCode, /voice\.speak\s*\(/, "Talk Mode startup must NOT speak and kill SpeechRecognizer");
  assert.match(activeBranch, /voice\.setWakeModeEnabled\(true,\s*true\)/);

  const acc = read("app/src/main/java/com/talim/ai/TalimAccessibilityService.java");
  assert.match(acc, /waitForEditableAndType\(String text, long maxWaitMs\)/);
  assert.match(acc, /if\s*\(\s*readBack\s*!=\s*null\s*&&\s*!readBack\.isEmpty\(\)\s*\)/);
  assert.match(acc, /tap\(r\.centerX\(\),\s*r\.centerY\(\)\)/);
  assert.match(acc, /gestureThread\s*!=\s*null\s*&&\s*gestureThread\.isAlive\(\)/);
  assert.match(acc, /float safeX = Math\.max\(24f/);

  const scm = read("app/src/main/java/com/talim/ai/ScreenControlManager.java");
  assert.match(scm, /waitForEditableAndType\(/);

  const ig = read("app/src/main/java/com/talim/ai/InstagramAutomation.java");
  assert.match(ig, /waitForEditableAndType\(/);
});

test("v1.9.1 version alignment and strict UI/auth preservation", () => {
  assert.match(read("app/src/main/AndroidManifest.xml"), /android:versionCode="17"/);
  assert.match(read("app/src/main/AndroidManifest.xml"), /android:versionName="1\.9\.1"/);
  assert.match(read("app/build.gradle"), /versionCode 17/);
  assert.match(read("app/build.gradle"), /versionName '1\.9\.1'/);
  assert.match(read("build-apk-local.sh"), /VERSION_CODE="17"/);
  assert.match(read("build-apk-local.sh"), /VERSION_NAME="1\.9\.1"/);
  assert.match(read(".github/workflows/build-apk.yml"), /name:\s*Talim-AI-v1\.9\.1/);
  assert.match(read("app/src/main/java/com/talim/ai/AndroidBridge.java"), /\.put\("version",\s*"1\.9\.1"\)/);

  const html = read("app/src/main/assets/index.html");
  assert.match(html, /<section id="screen-auth" class="screen active">/);
  assert.match(html, /startFirebaseSignInUI\(\)/);
  for (const m of html.matchAll(/<script[^>]*>([\s\S]*?)<\/script>/gi)) {
    new vm.Script(m[1]);
  }
});
