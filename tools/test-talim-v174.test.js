const assert = require("node:assert/strict");
const { execSync } = require("node:child_process");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const root = path.join(__dirname, "..");
const read = (rel) => fs.readFileSync(path.join(root, rel), "utf8");

test("v1.7.4 Accessibility fixes: IME window filter, typeWindowsChanged, passive diagnostics snapshot isolation, code-5 retry, edge-tap accuracy & verification", () => {
  const xml = read("app/src/main/res/xml/accessibility_service_config.xml");
  assert.match(xml, /typeWindowsChanged/);

  const acc = read("app/src/main/java/com/talim/ai/TalimAccessibilityService.java");
  assert.match(acc, /TYPE_INPUT_METHOD/);
  assert.match(acc, /TYPE_MAGNIFICATION_OVERLAY/);
  assert.match(acc, /isNoiseWindowPackage/);
  assert.match(acc, /getCurrentWindowMetrics\(\)\.getBounds\(\)/);
  assert.match(acc, /captureScreenSnapshot\(false\)/);
  assert.match(acc, /captureSynchronizedFrame\(/);
  assert.match(acc, /CAPABILITY_CAN_TAKE_SCREENSHOT/);
  assert.match(acc, /contains\("\(code 5\)"\)/);
  assert.match(acc, /boolean isPointTap = Math\.abs\(x1 - x2\) < 4f/);
  assert.match(acc, /verifyUiStateChanged/);
  assert.match(acc, /isStrictBankingOrOtpScreen\(lastSnapshotPkg, lastSnapshotSensitiveReason\)/);
  assert.match(acc, /o\.put\("verified", verified\)/);
});

test("v1.7.4 OfflineCommandBrain non-hijack logic executes cleanly in Java", () => {
  const src = read("app/src/main/java/com/talim/ai/OfflineCommandBrain.java");
  assert.match(src, /CORE_VERSION = 174;/);
  const startIdx = src.indexOf("public static boolean isLikelyUiNodeCommand");
  const endIdx = src.indexOf("private static JSONObject tryExecuteCompoundMacro");
  assert.ok(startIdx > 0 && endIdx > startIdx, "Found isLikelyUiNodeCommand");
  const snippet = src.slice(startIdx, endIdx);

  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "talim-v174-brain-"));
  const javaFile = path.join(tmpDir, "BrainCheck.java");
  const javaCode = `
import java.util.Locale;
public class BrainCheck {
  ${snippet}
  static void check(String q, boolean expected) {
    boolean got = isLikelyUiNodeCommand(q);
    if (got != expected) throw new AssertionError(q + ": expected=" + expected + " got=" + got);
  }
  public static void main(String[] args) {
    check("tap wi-fi", true);
    check("click battery", true);
    check("wi-fi par tap karo", true);
    check("type wifi password", true);
    check("screen par kya likha hai", true);
    check("settings me wi-fi kholo", false);
    check("hotspot settings kholo", false);
    check("battery kitni hai", false);
    check("youtube khol ke lo-fi search karo", false);
    System.out.println("BRAIN_NON_HIJACK_OK");
  }
}`;
  fs.writeFileSync(javaFile, javaCode);
  const out = execSync(`javac --release 11 "${javaFile}" && java -cp "${tmpDir}" BrainCheck`, { encoding: "utf8" });
  fs.rmSync(tmpDir, { recursive: true, force: true });
  assert.match(out, /BRAIN_NON_HIJACK_OK/);
});

test("v1.7.4 ColorOS 17 hardening: verified volume change, OEM battery helper, FGS mic check, watchdogs & non-blocking UI bridge", () => {
  const dev = read("app/src/main/java/com/talim/ai/DeviceController.java");
  assert.match(dev, /Android 17 background audio hardening/);
  assert.match(dev, /openOemBackgroundSettings/);
  assert.match(dev, /com\.coloros\.safecenter/);
  assert.match(dev, /orb_last_error/);

  const orb = read("app/src/main/java/com/talim/ai/FloatingOrbService.java");
  assert.match(orb, /lastOrbError/);
  assert.match(orb, /if \(intent == null\)/);
  assert.match(orb, /boolean micFgsOk = startAsForeground/);
  assert.match(orb, /followUpToken/);
  assert.match(orb, /lastHandledCmd/);
  assert.match(orb, /captureSynchronizedFrame/);

  const voice = read("app/src/main/java/com/talim/ai/VoiceController.java");
  assert.match(voice, /scheduleTtsWatchdog/);
  assert.match(voice, /scheduleRecognizerWatchdog/);
  assert.match(voice, /scheduleWakeRestart\(4500L\)/);
  assert.match(voice, /if \(voiceSetOk\) lastAppliedGender = wantGender;/);

  const agent = read("app/src/main/java/com/talim/ai/ScreenAgentController.java");
  assert.match(agent, /GLOBAL_RUNNING\.compareAndSet\(false, true\)/);
  assert.match(agent, /captureSynchronizedFrame/);
  assert.match(agent, /\\\\b\(volume\|vol\|awaz\|awaaz\|sound\)\\\\b/);

  const gem = read("app/src/main/java/com/talim/ai/GeminiClient.java");
  assert.match(gem, /SNAPSHOT META:/);
  assert.match(gem, /\.put\("lock"\)/);

  const bridge = read("app/src/main/java/com/talim/ai/AndroidBridge.java");
  assert.match(bridge, /tryDirectScreenActionAsync/);
  assert.match(bridge, /openOemBackgroundSettings/);
  assert.match(bridge, /captureSynchronizedFrame/);

  const html = read("app/src/main/assets/index.html");
  assert.match(html, /runDirectActionNonBlocking/);
  assert.match(html, /onNativeDirectActionResult/);
  assert.match(html, /launchFollowUpAgentDirect/);
  assert.match(html, /lock_screen:\s*\{\s*type:\s*"lock"\s*\}/);
  assert.match(html, /<section id="screen-auth" class="screen active">/);
  assert.match(html, /startFirebaseSignInUI\(\)/);
  for (const m of html.matchAll(/<script[^>]*>([\s\S]*?)<\/script>/gi)) {
    new vm.Script(m[1]);
  }

  assert.ok(fs.existsSync(path.join(root, "docs/ARTEMIS_TESTING_COLOROS17.md")));
});
