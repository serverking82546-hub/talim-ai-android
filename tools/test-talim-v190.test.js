const assert = require("node:assert/strict");
const { execFileSync } = require("node:child_process");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const root = path.join(__dirname, "..");
const read = (rel) => fs.readFileSync(path.join(root, rel), "utf8");

test("v1.9.0 CommandIntentParser & ActionVerificationManager execute cleanly in JDK 11", () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "talim-v190-test-"));
  try {
    const parserSrc = path.join(root, "app/src/main/java/com/talim/ai/CommandIntentParser.java");
    const aimSrc = path.join(root, "app/src/main/java/com/talim/ai/AimGridMath.java");
    const verifSrc = path.join(root, "app/src/main/java/com/talim/ai/ActionVerificationManager.java");
    const driver = path.join(tmp, "V190Driver.java");
    fs.writeFileSync(driver, `
import com.talim.ai.ActionVerificationManager;
import com.talim.ai.CommandIntentParser;
import com.talim.ai.CommandIntentParser.IntentType;
import com.talim.ai.CommandIntentParser.ParsedCommand;
import java.util.List;

public class V190Driver {
  static void eq(boolean c, String m) {
    if (!c) throw new AssertionError(m);
  }
  public static void main(String[] args) {
    // 1. Strict camera vs screen separation (Root cause #1 fix!)
    eq(CommandIntentParser.parseSingle("camera se dekho").type == IntentType.CAMERA_VISION, "explicit camera opens camera");
    eq(CommandIntentParser.parseSingle("screen par kya dekh rahe ho").type != IntentType.CAMERA_VISION, "screen query must NOT open camera");
    eq(CommandIntentParser.parseSingle("is screen par kya hai?").type == IntentType.SCREEN_READ, "screen read intent");
    eq(CommandIntentParser.parseSingle("is photo ko open karo").type == IntentType.INSTAGRAM_ACTION, "photo tap not app launch");
    eq(CommandIntentParser.extractSafeAppLaunchTarget("is photo ko open karo") == null, "is photo ko never an app");
    eq(CommandIntentParser.extractSafeAppLaunchTarget("previous page kholo") == null, "previous page never an app");

    // 2. Hindi / Hinglish / English commands
    eq(CommandIntentParser.parseSingle("Talim, Instagram kholo.").type == IntentType.OPEN_APP, "open instagram");
    eq(CommandIntentParser.parseSingle("Instagram par home page kholo.").type == IntentType.INSTAGRAM_ACTION, "ig home feed");
    eq(CommandIntentParser.parseSingle("Neeche scroll karo.").type == IntentType.SCROLL, "scroll down");
    eq(CommandIntentParser.parseSingle("Thoda neeche scroll karo.").shortStep, "short scroll step");
    eq(CommandIntentParser.parseSingle("Upar scroll karo.").extra.equals("up"), "scroll up");
    eq(CommandIntentParser.parseSingle("Back jao.").type == IntentType.NAV_BACK, "back");
    eq(CommandIntentParser.parseSingle("Previous page kholo.").type == IntentType.NAV_BACK, "previous page -> back");
    eq(CommandIntentParser.parseSingle("Pichhle page par jao.").type == IntentType.NAV_BACK, "pichhle page -> back");
    eq(CommandIntentParser.parseSingle("Home screen par jao.").type == IntentType.NAV_HOME, "home");
    eq(CommandIntentParser.parseSingle("Recent apps kholo.").type == IntentType.NAV_RECENTS, "recents");
    eq(CommandIntentParser.parseSingle("Instagram band karo.").type == IntentType.CLOSE_APP, "close app");
    eq(CommandIntentParser.parseSingle("Right side swipe karo.").extra.equals("right"), "swipe right");
    eq(CommandIntentParser.parseSingle("Left side swipe karo.").extra.equals("left"), "swipe left");
    eq(CommandIntentParser.parseSingle("Search button dabao.").type == IntentType.TAP_TEXT, "tap search button");
    ParsedCommand sbt = CommandIntentParser.parseSingle("Search box mein Talim AI likho.");
    eq(sbt.type == IntentType.TYPE_TEXT && sbt.text.equals("Talim AI") && sbt.extra.equals("focus_search"), "search box type");
    eq(CommandIntentParser.parseSingle("Enter dabao.").type == IntentType.KEY_ENTER, "enter");
    eq(CommandIntentParser.parseSingle("Saare buttons batao").type == IntentType.LIST_BUTTONS, "list buttons");
    eq(CommandIntentParser.parseSingle("Abhi kaunsa app open hai?").type == IntentType.CURRENT_APP, "current app");
    eq(CommandIntentParser.parseSingle("Is page ka summary batao").type == IntentType.SCREEN_SUMMARIZE, "summarize");
    eq(CommandIntentParser.parseSingle("Search field kahan hai?").type == IntentType.FIND_SEARCH_FIELD, "find search");

    // 3. Typing modes
    eq(CommandIntentParser.parseSingle("append welcome").type == IntentType.TYPE_APPEND, "append");
    eq(CommandIntentParser.parseSingle("clear field").type == IntentType.TYPE_CLEAR, "clear");
    eq(CommandIntentParser.parseSingle("select all").type == IntentType.TYPE_SELECT_ALL, "select all");
    eq(CommandIntentParser.parseSingle("new line").type == IntentType.KEY_NEWLINE, "newline");
    eq(CommandIntentParser.parseSingle("delete text").type == IntentType.TYPE_DELETE, "delete");

    // 4. Aim grid commands
    ParsedCommand a3 = CommandIntentParser.parseSingle("A3 par click karo.");
    eq(a3.type == IntentType.TAP_AIM_CELL && a3.extra.equals("A3"), "A3 aim tap");
    ParsedCommand b4 = CommandIntentParser.parseSingle("B4 ke lower-right mein click karo.");
    eq(b4.type == IntentType.TAP_AIM_CELL && b4.extra.equals("B4") && b4.part.equals("lower-right"), "B4 lower-right: " + b4.part);
    eq(CommandIntentParser.parseSingle("Screen ke center mein tap karo.").type == IntentType.TAP_CENTER, "center tap");
    eq(CommandIntentParser.parseSingle("Is area ko zoom karo.").type == IntentType.ZOOM_AIM, "zoom aim");

    // 5. Multi-step natural Instagram plan
    List<ParsedCommand> plan = CommandIntentParser.parsePlan(
      "Instagram kholo, search mein Talim AI likho, search karo, aur jo pehla matching profile visible ho use kholo"
    );
    eq(plan.size() >= 4, "multi-step plan split >=4: got " + plan.size());
    eq(plan.get(0).type == IntentType.OPEN_APP && plan.get(0).target.equalsIgnoreCase("Instagram"), "step 1 open Instagram");

    // 6. Confirmation gates & Emergency Stop
    eq(CommandIntentParser.parseSingle("Is post ko like karo").requiresConfirmation, "like requires confirm");
    eq(CommandIntentParser.parseSingle("Follow karo").requiresConfirmation, "follow requires confirm");
    eq(CommandIntentParser.parseSingle("Post karo").requiresConfirmation, "post requires confirm");
    eq(CommandIntentParser.parseSingle("Send message").requiresConfirmation, "send message requires confirm");
    eq(CommandIntentParser.parseSingle("Emergency stop").type == IntentType.EMERGENCY_STOP, "emergency stop");
    eq(CommandIntentParser.parseSingle("Stop listening").type == IntentType.STOP_LISTENING, "stop listening");

    // 7. ActionVerificationManager honest checks (prevents fake verified=true!)
    eq(!ActionVerificationManager.verifyScreenTransition("com.a", "com.a", "sig1", "sig1", null, null).verified, "unchanged tree MUST be unverified");
    eq(ActionVerificationManager.verifyScreenTransition("com.a", "com.a", "sig1", "sig2", null, null).verified, "changed tree verified");
    eq(ActionVerificationManager.verifyScreenTransition("com.a", "com.b", "sig1", "sig1", null, null).verified, "pkg change verified");
    eq(ActionVerificationManager.verifyTextInsertion("Talim AI", "Talim AI", false).verified, "exact text verified");
    eq(!ActionVerificationManager.verifyTextInsertion("Talim AI", "Talim", false).verified, "partial text rejected");
    eq(ActionVerificationManager.verifyTextInsertion("AI", "Talim AI", true).verified, "append verified");
    eq(ActionVerificationManager.isDuplicateWithinWindow("scroll down", 1000L, "scroll down", 1500L, 1200L), "duplicate blocked");
    eq(!ActionVerificationManager.isDuplicateWithinWindow("scroll down", 1000L, "scroll down", 2500L, 1200L), "after window allowed");

    // 8. Offline capability flags
    eq(CommandIntentParser.parseSingle("Volume badhao").isOfflineCapable(), "volume offline");
    eq(CommandIntentParser.parseSingle("Back jao").isOfflineCapable(), "back offline");
    eq(CommandIntentParser.parseSingle("Instagram kholo").isOfflineCapable(), "instagram offline");
    System.out.println("V190_CORE_TESTS_OK");
  }
}
`);
    execFileSync("javac", ["--release", "11", "-d", tmp, aimSrc, parserSrc, verifSrc, driver], { stdio: "pipe" });
    const out = execFileSync("java", ["-cp", tmp, "V190Driver"], { encoding: "utf8" });
    assert.match(out, /V190_CORE_TESTS_OK/);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test("v1.9.0 modular architecture, offline SpeechRecognizer, real signature fix, and UI preservation", () => {
  const requiredFiles = [
    "VoiceCommandEngine.java",
    "OfflineSpeechEngine.java",
    "CommandIntentParser.java",
    "ScreenControlManager.java",
    "AccessibilityNodeManager.java",
    "GestureController.java",
    "ScreenReader.java",
    "OfflineOCRManager.java",
    "InstagramAutomation.java",
    "CommandExecutionQueue.java",
    "ActionVerificationManager.java",
    "ScreenStateManager.java",
    "TalimDiagnostics.java"
  ];
  for (const f of requiredFiles) {
    assert.ok(fs.existsSync(path.join(root, "app/src/main/java/com/talim/ai", f)), `Missing ${f}`);
  }

  const acc = read("app/src/main/java/com/talim/ai/TalimAccessibilityService.java");
  assert.match(acc, /lastSnapshotStateSignature = snap\.stateSignature\(\)/);
  assert.match(acc, /ActionVerificationManager\.verifyScreenTransition/);
  assert.doesNotMatch(acc, /lastSnapshotPkg \+ ":" \+ snap\.size\(\) \+ ":" \+ \(el\.bestLabel\(\)\.hashCode\(\)\)/);

  const stt = read("app/src/main/java/com/talim/ai/OfflineSpeechEngine.java");
  assert.match(stt, /isOnDeviceRecognitionAvailable/);
  assert.match(stt, /createOnDeviceSpeechRecognizer/);
  assert.match(stt, /EXTRA_PREFER_OFFLINE/);

  const voice = read("app/src/main/java/com/talim/ai/VoiceController.java");
  assert.match(voice, /OfflineSpeechEngine\.createBestRecognizer/);
  assert.match(voice, /OfflineSpeechEngine\.applyOfflineExtras/);

  const html = read("app/src/main/assets/index.html");
  assert.match(html, /<section id="screen-auth" class="screen active">/);
  assert.match(html, /emergencyStopUI\(\)/);
  assert.match(html, /getTalimDiagnosticsJson/);
  assert.match(html, /openVoiceInputSettings/);
  for (const m of html.matchAll(/<script[^>]*>([\s\S]*?)<\/script>/gi)) {
    new vm.Script(m[1]);
  }
});
