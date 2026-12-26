const assert = require("node:assert/strict");
const { execSync } = require("node:child_process");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const root = path.join(__dirname, "..");
const read = (rel) => fs.readFileSync(path.join(root, rel), "utf8");

test("Bug 1 fix: Sensitive screen guard drops broad keywords while keeping real credential guards and allowing screenshot/scroll/quick_settings/lock", () => {
  const acc = read("app/src/main/java/com/talim/ai/TalimAccessibilityService.java");
  assert.doesNotMatch(acc, /"uninstall"/);
  assert.doesNotMatch(acc, /"disable accessibility"/);
  assert.doesNotMatch(acc, /"factory reset"/);
  assert.doesNotMatch(acc, /"erase all data"/);
  assert.doesNotMatch(acc, /"delete account"/);
  assert.doesNotMatch(acc, /"com\.amazon\.mShop"/);
  assert.match(acc, /"enter otp"/);
  assert.match(acc, /"upi pin"/);
  assert.match(acc, /"cvv"/);
  assert.match(acc, /isStrictBankingOrOtpScreen/);

  const bridge = read("app/src/main/java/com/talim/ai/AndroidBridge.java");
  assert.match(bridge, /type\.equals\("quick_settings"\)/);
  assert.match(bridge, /type\.equals\("screenshot"\)/);
  assert.match(bridge, /type\.equals\("lock"\)/);
  assert.match(bridge, /type\.equals\("scroll"\)/);
});

test("Bug 2 fix: GeminiClient raises Screen Agent maxOutputTokens to 1024, uses MINIMAL thinking & responseSchema, and ScreenAgentController validates action allowlist", () => {
  const gem = read("app/src/main/java/com/talim/ai/GeminiClient.java");
  assert.match(gem, /generateFast\(sys,\s*sb\.toString\(\),\s*jpegBase64,\s*"MINIMAL",\s*1024,\s*true,\s*false,\s*buildScreenActionSchema\(\)\)/);
  assert.match(gem, /responseSchema/);
  assert.match(gem, /responseMimeType/);
  assert.match(gem, /MAX_TOKENS/);
  assert.doesNotMatch(gem, /"LOW",\s*260,\s*true/);

  const agent = read("app/src/main/java/com/talim/ai/ScreenAgentController.java");
  assert.match(agent, /public static boolean isValidActionName\(/);
  assert.match(agent, /!isValidActionName\(action\)/);
  assert.match(agent, /isSafeOnSensitiveScreen\(action\)/);
  assert.match(agent, /prevStepFailed/);
});

test("Bug 3, 4 & 5 fixes: Screenshot cooldown/error codes, FloatingOrb background ExecutorService, gesture timeout, and explicit serviceConnected lifecycle", () => {
  const acc = read("app/src/main/java/com/talim/ai/TalimAccessibilityService.java");
  assert.match(acc, /MIN_SCREENSHOT_INTERVAL_MS\s*=\s*1250L/);
  assert.match(acc, /mapScreenshotErrorCode/);
  assert.match(acc, /FLAG_SECURE/);
  assert.match(acc, /Gesture timed out after/);
  assert.match(acc, /private static volatile boolean serviceConnected = false;/);
  assert.match(acc, /getConnectionDiagnostic/);
  assert.match(acc, /Realme UI \/ ColorOS/);
  assert.doesNotMatch(acc, /if\s*\(\s*s\.getServiceInfo\(\)\s*==\s*null\s*\)\s*return null;/);

  const orb = read("app/src/main/java/com/talim/ai/FloatingOrbService.java");
  assert.match(orb, /ExecutorService commandExecutor/);
  assert.match(orb, /commandExecutor\.execute\(\(\) -> handleVoiceIntent\(commandText\)\)/);
  assert.match(orb, /commandExecutor\.shutdownNow\(\)/);
});

test("Live Voice Call Notification: CHANNEL_LIVE_CALL, HH:MM:SS timer, chronometer, End Conversation action, FGS mic, and continuous listening", () => {
  const app = read("app/src/main/java/com/talim/ai/TalimApp.java");
  assert.match(app, /CHANNEL_LIVE_CALL\s*=\s*"talim_live_call_channel"/);

  const orb = read("app/src/main/java/com/talim/ai/FloatingOrbService.java");
  assert.match(orb, /ACTION_END_CONVERSATION/);
  assert.match(orb, /LIVE VOICE SESSION/);
  assert.match(orb, /End Conversation/);
  assert.match(orb, /setUsesChronometer\(true\)/);
  assert.match(orb, /CATEGORY_CALL/);
  assert.match(orb, /formatCallDuration/);
  assert.match(orb, /FOREGROUND_SERVICE_TYPE_MICROPHONE/);
  assert.match(orb, /callTimerRunnable/);

  const voice = read("app/src/main/java/com/talim/ai/VoiceController.java");
  assert.match(voice, /public void endLiveSession\(\)/);
  assert.match(voice, /isInPhoneCall\(\)/);
  assert.match(voice, /startBluetoothScoSafe\(\)/);
  assert.match(voice, /Math\.max\(900L,\s*delayMs\)/);
  assert.match(voice, /broadcastBus\("voice_gender"/);
  assert.match(voice, /public void applyGenderPreference\(/);
});

test("Male & Female Voice Mapping: Java classifyVoiceGender & WebView pickBestVoice pass strict gender tests", () => {
  // 1. Test real Java VoiceController.classifyVoiceGender logic by extracting and executing it in javac/java
  const voiceSrc = read("app/src/main/java/com/talim/ai/VoiceController.java");
  const startIdx = voiceSrc.indexOf("private static final Pattern FEMALE_WORD_PATTERN");
  const endIdx = voiceSrc.indexOf("private final Context context;");
  assert.ok(startIdx > 0 && endIdx > startIdx, "Found classifyVoiceGender block");
  const snippet = voiceSrc.slice(startIdx, endIdx);

  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "talim-voice-test-"));
  const javaFile = path.join(tmpDir, "VoiceGenderCheck.java");
  const javaCode = `
import java.util.*;
import java.util.regex.*;
public class VoiceGenderCheck {
  ${snippet}
  static void eq(String actual, String expected, String label) {
    if (!expected.equals(actual)) throw new AssertionError(label + ": expected=" + expected + " actual=" + actual);
  }
  public static void main(String[] args) {
    eq(classifyVoiceGender("hi-in-x-hia-local", null), "female", "hi-in-x-hia is female");
    eq(classifyVoiceGender("hi-in-x-hid-local", null), "male", "hi-in-x-hid is male");
    eq(classifyVoiceGender("hi-in-x-hie-local", null), "male", "hi-in-x-hie is male");
    eq(classifyVoiceGender("en-in-x-end-local", null), "male", "en-in-x-end is male");
    eq(classifyVoiceGender("en-in-x-ene-network", null), "male", "en-in-x-ene is male");
    eq(classifyVoiceGender("hi-IN-Wavenet-A", null), "female", "hi-IN-Wavenet-A is female");
    eq(classifyVoiceGender("hi-IN-Wavenet-D", null), "female", "hi-IN-Wavenet-D is female");
    eq(classifyVoiceGender("hi-IN-Wavenet-B", null), "male", "hi-IN-Wavenet-B is male");
    eq(classifyVoiceGender("hi-IN-Wavenet-C", null), "male", "hi-IN-Wavenet-C is male");
    eq(classifyVoiceGender("Google UK English Female", null), "female", "female word must NOT match male");
    eq(classifyVoiceGender("Google UK English Male", null), "male", "male word matches male");
    eq(classifyVoiceGender("en-us-custom#female_1-local", null), "female", "#female matches female");
    eq(classifyVoiceGender("en-us-custom#male_2-local", null), "male", "#male matches male");
    eq(classifyVoiceGender("opaque-voice-1", new HashSet<>(Arrays.asList("female"))), "female", "feature female overrides");
    eq(classifyVoiceGender("opaque-voice-2", new HashSet<>(Arrays.asList("male"))), "male", "feature male overrides");
    System.out.println("VOICE_GENDER_JAVA_OK");
  }
}`;
  fs.writeFileSync(javaFile, javaCode);
  const out = execSync(`javac --release 11 "${javaFile}" && java -cp "${tmpDir}" VoiceGenderCheck`, { encoding: "utf8" });
  fs.rmSync(tmpDir, { recursive: true, force: true });
  assert.match(out, /VOICE_GENDER_JAVA_OK/);

  // 2. Test WebView classifyWebVoiceGender & pickBestVoice inside Node vm
  const html = read("app/src/main/assets/index.html");
  const fnMatch = html.match(/function classifyWebVoiceGender\([\s\S]*?\n    function pickBestVoice\(\)[\s\S]*?\n    \}/);
  assert.ok(fnMatch, "Found WebView pickBestVoice");
  const mockVoices = [
    { name: "Google UK English Female", lang: "en-GB" },
    { name: "hi-in-x-hia-local", lang: "hi-IN" },
    { name: "hi-in-x-hid-local", lang: "hi-IN" },
    { name: "Google UK English Male", lang: "en-GB" },
  ];
  const ctx = {
    voiceGender: "male",
    window: { speechSynthesis: { getVoices: () => mockVoices } },
  };
  vm.createContext(ctx);
  vm.runInContext(fnMatch[0], ctx);
  assert.equal(ctx.classifyWebVoiceGender("Google UK English Female"), "female");
  assert.equal(ctx.classifyWebVoiceGender("Google UK English Male"), "male");
  assert.equal(ctx.pickBestVoice().name, "hi-in-x-hid-local");
  ctx.voiceGender = "female";
  assert.equal(ctx.pickBestVoice().name, "hi-in-x-hia-local");

  // 3. VoicePackManager manifest bumped to v3 with gender mismatch detection
  const vp = read("app/src/main/java/com/talim/ai/VoicePackManager.java");
  assert.match(vp, /if\s*\(\s*mfVer\s*<\s*3/);
  assert.match(vp, /\.put\("version",\s*3\)/);
});

test("Microphone permission management, CI artifact name Talim-AI-v1.7.2, and signup/login protection", () => {
  const act = read("app/src/main/java/com/talim/ai/MainActivity.java");
  assert.match(act, /requestMicPermissionOrOpenSettings/);
  assert.match(act, /getMicPermissionStatusJson/);
  assert.match(act, /permanentlyDenied/);

  const wf = read(".github/workflows/build-apk.yml");
  assert.match(wf, /name:\s*Talim-AI-v1\.7\.2/);
  assert.match(wf, /KEYSTORE_BASE64/);
  assert.match(wf, /GOOGLE_OAUTH_CLIENT_ID/);
  assert.match(wf, /SHA-1/);

  // Confirm signup/login screen and Firebase auth bridge remain intact and untouched
  const html = read("app/src/main/assets/index.html");
  assert.match(html, /<section id="screen-auth" class="screen active">/);
  assert.match(html, /startFirebaseSignInUI\(\)/);
  assert.match(html, /id="live-call-banner"/);
  assert.match(html, /id="live-call-timer"/);
  assert.match(html, /id="live-call-end-btn"/);
  assert.match(html, /id="mic-perm-banner"/);

  for (const m of html.matchAll(/<script[^>]*>([\s\S]*?)<\/script>/gi)) {
    new vm.Script(m[1]);
  }
});
