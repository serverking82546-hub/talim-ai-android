const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const root = path.join(__dirname, "..");
const read = (rel) => fs.readFileSync(path.join(root, rel), "utf8");

test("AndroidManifest configures v1.7.1, Firebase auth callback, and Talk Mode FGS microphone", () => {
  const manifest = read("app/src/main/AndroidManifest.xml");
  assert.match(manifest, /android:versionCode="11"/);
  assert.match(manifest, /android:versionName="1\.7\.1"/);
  assert.match(manifest, /android:name="android\.permission\.FOREGROUND_SERVICE_MICROPHONE"/);
  assert.match(manifest, /android:name="android\.permission\.WRITE_SETTINGS"/);
  assert.match(manifest, /android:foregroundServiceType="specialUse\|microphone"/);
  assert.match(manifest, /android:host="auth"/);
  assert.match(manifest, /android:pathPrefix="\/callback"/);
  assert.match(manifest, /android:scheme="com\.talim\.ai"/);
});

test("assets/firebase-config.json matches live Starter Tier project & Cloud Run URL", () => {
  const cfg = JSON.parse(read("app/src/main/assets/firebase-config.json"));
  const rootCfg = JSON.parse(read("firebase-applet-config.json"));
  assert.equal(cfg.projectId, rootCfg.projectId);
  assert.equal(cfg.firestoreDatabaseId, "talim-ai-db");
  assert.match(cfg.cloudAuthUrl, /^https:\/\/talim-ai-auth-.*\.run\.app$/);
  assert.equal(cfg.apiKey, rootCfg.apiKey);
});

test("firestore.rules syntax invariants, strict default-deny, and blueprint alignment", () => {
  const rules = read("firestore.rules");
  const bp = JSON.parse(read("firebase-blueprint.json"));
  assert.equal((rules.match(/rules_version\s*=\s*'2';/g) || []).length, 1);
  assert.equal((rules.match(/\{/g) || []).length, (rules.match(/\}/g) || []).length, "balanced braces");
  assert.equal((rules.match(/\(/g) || []).length, (rules.match(/\)/g) || []).length, "balanced parens");
  assert.doesNotMatch(rules, /allow\s+(read|write|get|list|create|update)\s*:\s*if\s+true\s*;/);
  assert.doesNotMatch(rules, /allow\s+list\s*:\s*if\s+isAuthenticated\(\)/);
  assert.match(rules, /allow list:\s*if false;/);
  assert.match(rules, /match \/\{document=\*\*\}\s*\{\s*allow read, write:\s*if false;\s*\}/);
  assert.match(rules, /request\.auth\.token\.get\('email_verified', false\)\s*==\s*true/);
  assert.ok(bp.firestore["/users/{userId}"]);
  assert.ok(bp.firestore["/users/{userId}/backups/{backupId}"]);
  assert.ok(bp.firestore["/users/{userId}/history/{entryId}"]);
});

test("index.html inline JS compiles, enforces required auth gate, has Talk Mode, and zero T monograms", () => {
  const html = read("app/src/main/assets/index.html");
  assert.match(html, /<section id="screen-auth" class="screen active">/);
  assert.match(html, /startFirebaseSignInUI\(\)/);
  assert.match(html, /id="home-talk-btn"/);
  assert.match(html, /id="fg-pkg-diag"/);
  assert.match(html, /promptOrApplyRestore\(parsed, "Firestore", true\)/);
  assert.doesNotMatch(html, /setText\("T"\)|>T<|text="T"/);

  const scripts = [...html.matchAll(/<script[^>]*>([\s\S]*?)<\/script>/gi)].map((m) => m[1]);
  assert.ok(scripts.length >= 1);
  for (const code of scripts) {
    new vm.Script(code);
  }
});

test("Live Cloud Run talim-ai-auth endpoints enforce security checks", async () => {
  const base = "https://talim-ai-auth-614096519254.asia-southeast1.run.app";

  const health = await fetch(`${base}/api/health`).then((r) => r.json());
  assert.equal(health.ok, true);
  assert.equal(health.projectId, "organic-gauge-p3zd3");
  assert.equal(health.databaseId, "talim-ai-db");

  const cfg = await fetch(`${base}/api/config`).then((r) => r.json());
  assert.equal(cfg.projectId, "organic-gauge-p3zd3");
  assert.equal(cfg.firestoreDatabaseId, "talim-ai-db");

  const pageHtml = await fetch(`${base}/signup`).then((r) => r.text());
  assert.match(pageHtml, /Continue with Google/);
  assert.match(pageHtml, /signInWithPopup/);

  const badVerify = await fetch(`${base}/api/auth/verify`, {
    method: "POST",
    headers: { Authorization: "Bearer forged.invalid.token" },
  });
  assert.equal(badVerify.status, 401);

  const badHandoff = await fetch(`${base}/api/auth/handoff`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ idToken: "forged.token", state: "short" }),
  });
  assert.equal(badHandoff.status, 400);

  const forgedHandoff = await fetch(`${base}/api/auth/handoff`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ idToken: "forged.token", state: "valid_state_nonce_1234567890" }),
  });
  assert.equal(forgedHandoff.status, 401);

  const badExchange = await fetch(`${base}/api/auth/exchange`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ code: "nonexistent_code_1234567890", state: "valid_state_nonce_1234567890" }),
  });
  assert.equal(badExchange.status, 404);
});
