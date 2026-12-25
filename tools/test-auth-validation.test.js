const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const html = fs.readFileSync(path.join(__dirname, "../app/src/main/assets/index.html"), "utf8");
const start = html.indexOf("function validateSupabaseAuthInput");
const end = html.indexOf("function submitSupabaseAuth", start);
assert.notEqual(start, -1, "signup form validation function exists");
assert.notEqual(end, -1, "signup form submit handler follows validation helpers");

const context = vm.createContext({});
vm.runInContext(html.slice(start, end), context);

test("signup rejects malformed emails, empty passwords, and short passwords", () => {
  assert.equal(context.validateSupabaseAuthInput("not-an-email", "long-enough-password", true), "Enter a valid email address.");
  assert.equal(context.validateSupabaseAuthInput("person@example.com", "", true), "Enter your password.");
  assert.equal(context.validateSupabaseAuthInput("person@example.com", "short", true), "Use a password with at least 8 characters.");
});

test("existing accounts can sign in without the signup-only length rule", () => {
  assert.equal(context.validateSupabaseAuthInput(" Person@Example.com ", "sixsix", false), "");
});

test("failed auth responses retain useful duplicate-account and API messages", () => {
  assert.equal(
    context.supabaseAuthFailureMessage({ error: "An account with this email already exists. Sign in instead." }),
    "An account with this email already exists. Sign in instead."
  );
  assert.equal(context.supabaseAuthFailureMessage({ error: "Network timeout" }), "Network timeout");
  assert.equal(context.supabaseAuthFailureMessage({ ok: false }), "Supabase authentication failed. Please try again.");
});
