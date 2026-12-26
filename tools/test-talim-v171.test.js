const assert = require("node:assert/strict");
const { execSync } = require("node:child_process");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const root = path.join(__dirname, "..");
const read = (rel) => fs.readFileSync(path.join(root, rel), "utf8");

test("accessibility_service_config.xml includes required OEM-safe flags and events", () => {
  const xml = read("app/src/main/res/xml/accessibility_service_config.xml");
  assert.match(xml, /android:canPerformGestures="true"/);
  assert.match(xml, /android:canRetrieveWindowContent="true"/);
  assert.match(xml, /flagReportViewIds/);
  assert.match(xml, /flagIncludeNotImportantViews/);
  assert.match(xml, /flagRetrieveInteractiveWindows/);
  assert.match(xml, /typeWindowStateChanged/);
  assert.match(xml, /typeWindowContentChanged/);
});

test("TalimAccessibilityService tracks live connection, resets stale state, and records action telemetry", () => {
  const src = read("app/src/main/java/com/talim/ai/TalimAccessibilityService.java");
  assert.match(src, /public static boolean isServiceConnected\(\)/);
  assert.match(src, /public static void recordActionStatus\(/);
  assert.match(src, /onUnbind[\s\S]*lastPackage = "";[\s\S]*lastClass = "";[\s\S]*lastUpdateMs = 0L;/);
  assert.match(src, /type == AccessibilityEvent\.TYPE_WINDOW_CONTENT_CHANGED && lastPackage\.isEmpty\(\)/);
  assert.match(src, /win\.isActive\(\) \|\| win\.isFocused\(\)/);
  assert.match(src, /float safeX = Math\.max\(24f/);
  assert.match(src, /GLOBAL_ACTION_BACK/);
  assert.match(src, /GLOBAL_ACTION_HOME/);
  assert.match(src, /GLOBAL_ACTION_RECENTS/);
});

test("DeviceController uses TorchCallback, adjustStreamVolume, DND policy check, and app disambiguation", () => {
  const src = read("app/src/main/java/com/talim/ai/DeviceController.java");
  assert.match(src, /registerTorchCallback/);
  assert.match(src, /public JSONObject setTorchDetailed\(String mode\)/);
  assert.match(src, /CameraAccessException\.CAMERA_IN_USE/);
  assert.match(src, /am\.adjustStreamVolume\(stream, AudioManager\.ADJUST_RAISE/);
  assert.match(src, /am\.adjustStreamVolume\(stream, AudioManager\.ADJUST_LOWER/);
  assert.match(src, /am\.adjustStreamVolume\(stream, AudioManager\.ADJUST_MUTE/);
  assert.match(src, /am\.isVolumeFixed\(\)/);
  assert.match(src, /isNotificationPolicyAccessGranted\(\)/);
  assert.match(src, /openDndPolicySettings\(\)/);
  assert.match(src, /put\("candidates", cands\)/);
  assert.match(src, /put\("storeUrl", storeUrl\)/);
  assert.match(src, /put\("service_connected", accLive\)/);
  assert.match(src, /put\("last_action_status", lastStatus\)/);
  assert.match(src, /put\("last_error", lastErr\)/);
});

test("ScreenAgentController and index.html route Talk Mode & quick tiles deterministically with detailed errors", () => {
  const agent = read("app/src/main/java/com/talim/ai/ScreenAgentController.java");
  assert.match(agent, /device\.setTorchDetailed\(tMode\)/);
  assert.match(agent, /device\.adjustVolumeDetailed\(volMode, stream\)/);
  assert.match(agent, /device\.launchAppByVoice\(text\)/);

  const html = read("app/src/main/assets/index.html");
  assert.match(html, /id="fg-pkg-diag"/);
  assert.match(html, /id="diag-acc-btn"/);
  assert.match(html, /id="home-talk-btn"/);
  assert.match(html, /window\.AndroidBridge\.setTorchDetailedJson\("toggle"\)/);
  assert.match(html, /window\.AndroidBridge\.adjustVolumeDetailedJson\(volMap\[action\], "music"\)/);
  assert.match(html, /openAccessibilitySettings/);
  assert.doesNotMatch(html, /setText\("T"\)|>T<|text="T"/);

  for (const m of html.matchAll(/<script[^>]*>([\s\S]*?)<\/script>/gi)) {
    new vm.Script(m[1]);
  }
});

test("Security & secret-safety scan: zero leaked private keys, Gemini keys, keystores, or token logs", () => {
  const tracked = execSync("git ls-files", { cwd: root, encoding: "utf8" });
  assert.doesNotMatch(tracked, /\.(jks|keystore|p12|pem)$/im);
  assert.doesNotMatch(tracked, /service[-_]?account.*\.json$/im);
  assert.doesNotMatch(tracked, /(^|\/)\.env(\.|$)/m);

  const codeFiles = [
    "app/src/main/assets/index.html",
    "cloud-auth/server.js",
    "cloud-auth/public/index.html",
    "app/src/main/java/com/talim/ai/FirebaseCloudAuthManager.java",
    "app/src/main/java/com/talim/ai/DeviceController.java",
    "app/src/main/java/com/talim/ai/TalimAccessibilityService.java",
  ];
  for (const rel of codeFiles) {
    const content = read(rel);
    assert.doesNotMatch(content, /AIzaSy[0-9A-Za-z_-]{30,}/, `No hardcoded API key in ${rel}`);
    assert.doesNotMatch(content, /BEGIN (RSA |EC )?PRIVATE KEY/, `No private key in ${rel}`);
    assert.doesNotMatch(content, /Log\.[a-z]\([^\n]*(apiKey|GEMINI_API_KEY|idToken|refreshToken)/, `No secret logging in ${rel}`);
  }

  const server = read("cloud-auth/server.js");
  assert.match(server, /adminAuth\.verifyIdToken/);
  assert.match(server, /crypto\.timingSafeEqual/);

  const wf = read(".github/workflows/build-apk.yml");
  assert.match(wf, /KEYSTORE_BASE64/);
  assert.match(wf, /if:\s*always\(\)/);
  assert.match(wf, /rm -f "\$RUNNER_TEMP\/release\.keystore"/);
});

test("Hardened firestore.rules enforces HTTPS-only photoURL, backupId latest, 400k cap, and append-only history", () => {
  const rules = read("firestore.rules");
  const bp = JSON.parse(read("firebase-blueprint.json"));
  assert.equal((rules.match(/rules_version\s*=\s*'2';/g) || []).length, 1);
  assert.equal((rules.match(/\{/g) || []).length, (rules.match(/\}/g) || []).length);
  assert.doesNotMatch(rules, /http:\/\//);
  assert.match(rules, /request\.auth\.token\.get\('email_verified', false\) == true/);
  assert.match(rules, /backupId == 'latest'/);
  assert.match(rules, /compressedPayload\.size\(\) > 0 && data\.compressedPayload\.size\(\) <= 400000/);
  assert.match(rules, /allow update: if false;/);
  assert.match(rules, /isEmailUnchangedOrValidBackfill/);
  assert.equal(bp.entities.UserBackup.properties.compressedPayload.maxLength, 400000);
});
