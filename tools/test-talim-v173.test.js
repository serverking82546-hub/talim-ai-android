const assert = require("node:assert/strict");
const { execSync } = require("node:child_process");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const root = path.join(__dirname, "..");
const read = (rel) => fs.readFileSync(path.join(root, rel), "utf8");

test("v1.7.3 API Key Fix: Accepts modern 2026 AQ. Auth keys and legacy AIza keys, sanitizes quotes/Bearer/env prefixes", () => {
  const diagSrc = read("app/src/main/java/com/talim/ai/DiagnosticEngine.java");
  const startIdx = diagSrc.indexOf("public static String sanitizeApiKey");
  const endIdx = diagSrc.indexOf("public JSONObject checkGeminiKey");
  assert.ok(startIdx > 0 && endIdx > startIdx, "Found sanitizeApiKey & checkKeyFormat");
  const snippet = diagSrc.slice(startIdx, endIdx);

  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "talim-key-test-"));
  const javaFile = path.join(tmpDir, "KeyCheck.java");
  const javaCode = `
import java.util.Locale;
public class KeyCheck {
  ${snippet}
  static void assertEq(String actual, String expected, String label) {
    if (!expected.equals(actual)) throw new AssertionError(label + ": expected=" + expected + " actual=" + actual);
  }
  public static void main(String[] args) {
    assertEq(sanitizeApiKey("  \\"AQ.Ab8RN6TestKey1234567890123456\\"  "), "AQ.Ab8RN6TestKey1234567890123456", "strip quotes/spaces");
    assertEq(sanitizeApiKey("Bearer AQ.Ab8RN6TestKey1234567890123456"), "AQ.Ab8RN6TestKey1234567890123456", "strip Bearer");
    assertEq(sanitizeApiKey("GEMINI_API_KEY=AIzaSyDummyTestKey123456789012345678"), "AIzaSyDummyTestKey123456789012345678", "strip env var");
    assertEq(checkKeyFormat("AQ.Ab8RN6TestKey12345678901234567890123456")[0], "OK", "modern AQ. key accepted");
    assertEq(checkKeyFormat("AIzaSyDummyTestKey123456789012345678")[0], "OK", "legacy AIza key accepted");
    assertEq(checkKeyFormat("AlzaSyDummyTypo123456789012345678")[0], "Format Warning", "Alza typo caught");
    assertEq(checkKeyFormat("AQ.short")[0], "Format Warning", "truncated AQ. key flagged");
    assertEq(checkKeyFormat("")[0], "Missing", "empty key flagged");
    assertEq(checkKeyFormat("your_api_key_here")[0], "Format Warning", "placeholder flagged");
    System.out.println("API_KEY_CHECK_OK");
  }
}`;
  fs.writeFileSync(javaFile, javaCode);
  const out = execSync(`javac --release 11 "${javaFile}" && java -cp "${tmpDir}" KeyCheck`, { encoding: "utf8" });
  fs.rmSync(tmpDir, { recursive: true, force: true });
  assert.match(out, /API_KEY_CHECK_OK/);

  const html = read("app/src/main/assets/index.html");
  assert.match(html, /function sanitizeGeminiKeyJS\(/);
  assert.match(html, /function validateGeminiKeyJS\(/);
  assert.doesNotMatch(html, /Unusual Gemini key format \(expected AIza\.\.\.\)/);
  assert.doesNotMatch(diagSrc, /Unusual Gemini key format \(expected 'AIza\.\.\.'/);

  const fnMatch = html.match(/function sanitizeGeminiKeyJS\([\s\S]*?\n    function validateGeminiKeyJS\([\s\S]*?\n    \}/);
  assert.ok(fnMatch, "Found JS key validator");
  const ctx = {};
  vm.createContext(ctx);
  vm.runInContext(fnMatch[0], ctx);
  assert.equal(ctx.validateGeminiKeyJS("AQ.Ab8RN6SampleKey1234567890123456789012345").status, "OK");
  assert.equal(ctx.validateGeminiKeyJS("AlzaSyTypoKey1234567890123456789012345").status, "Format Warning");
  assert.equal(ctx.sanitizeGeminiKeyJS('  "Bearer AQ.Sample123456789012345678"  '), "AQ.Sample123456789012345678");
});

test("v1.7.3 Offline Core: OfflineCommandBrain seeds filesDir/core/offline_commands.json and handles 24 Settings, search macros, info queries & offline screen summary", () => {
  const brain = read("app/src/main/java/com/talim/ai/OfflineCommandBrain.java");
  assert.match(brain, /public static final int CORE_VERSION = 174;/);
  assert.match(brain, /offline_commands\.json/);
  assert.match(brain, /Settings\.ACTION_WIFI_SETTINGS/);
  assert.match(brain, /Settings\.ACTION_BLUETOOTH_SETTINGS/);
  assert.match(brain, /android\.settings\.TETHER_SETTINGS/);
  assert.match(brain, /launchYouTubeSearch/);
  assert.match(brain, /launchWebSearch/);
  assert.match(brain, /getBatteryReply/);
  assert.match(brain, /tryParseAlarm/);
  assert.match(brain, /tryParseTimer/);
  assert.match(brain, /tryParseCall/);
  assert.match(brain, /parseOrdinalIndex/);
  assert.match(brain, /summarizeSnapshotOffline/);

  const agent = read("app/src/main/java/com/talim/ai/ScreenAgentController.java");
  assert.match(agent, /OfflineCommandBrain\.tryExecuteOffline/);
  assert.match(agent, /JSONObject direct = tryDirectAction\(device, goal\);/);

  const dev = read("app/src/main/java/com/talim/ai/DeviceController.java");
  assert.match(dev, /max >= 30/);
  assert.match(dev, /Math\.round\(max \* 0\.10f\)/);

  const act = read("app/src/main/java/com/talim/ai/MainActivity.java");
  assert.match(act, /OfflineCommandBrain\.ensureSeeded\(this\);/);
  const orb = read("app/src/main/java/com/talim/ai/FloatingOrbService.java");
  assert.match(orb, /OfflineCommandBrain\.ensureSeeded\(this\);/);
  assert.match(orb, /OfflineCommandBrain\.summarizeSnapshotOffline\(snap\)/);
  const bridge = read("app/src/main/java/com/talim/ai/AndroidBridge.java");
  assert.match(bridge, /getOfflineCoreStatusJson/);
  assert.match(bridge, /addOfflineShortcut/);
  assert.match(bridge, /OfflineCommandBrain\.summarizeSnapshotOffline\(snap\)/);
});

test("v1.7.3 Control UI & auth screen preservation", () => {
  const html = read("app/src/main/assets/index.html");
  assert.match(html, /id="offline-core-status"/);
  assert.match(html, /<section id="screen-auth" class="screen active">/);
  assert.match(html, /startFirebaseSignInUI\(\)/);
  for (const m of html.matchAll(/<script[^>]*>([\s\S]*?)<\/script>/gi)) {
    new vm.Script(m[1]);
  }
});
