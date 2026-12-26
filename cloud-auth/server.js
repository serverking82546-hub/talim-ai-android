import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import express from "express";
import { initializeApp, getApps } from "firebase-admin/app";
import { getAuth } from "firebase-admin/auth";

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

const cfgPath = path.join(__dirname, "firebase-applet-config.json");
const firebaseConfig = JSON.parse(fs.readFileSync(cfgPath, "utf8"));

if (!getApps().length) {
  initializeApp({ projectId: firebaseConfig.projectId });
}
const adminAuth = getAuth();

const app = express();
app.disable("x-powered-by");
app.use(express.json({ limit: "64kb" }));

app.use((req, res, next) => {
  res.setHeader("X-Content-Type-Options", "nosniff");
  res.setHeader("Referrer-Policy", "no-referrer");
  res.setHeader("Cache-Control", "no-store");
  next();
});

// Single-use short-lived handoff codes for secure Android APK sign-in (never put raw tokens in intent URIs).
const HANDOFF_TTL_MS = 120_000;
const MAX_HANDOFF_ENTRIES = 1000;
const handoffStore = new Map();

const STATE_RE = /^[a-zA-Z0-9_-]{16,128}$/;

function cleanupExpiredHandoffs() {
  const now = Date.now();
  for (const [k, v] of handoffStore.entries()) {
    if (!v || v.expiresAt <= now) handoffStore.delete(k);
  }
}

setInterval(cleanupExpiredHandoffs, 30_000).unref();

function safeEqual(a, b) {
  const ba = Buffer.from(String(a || ""), "utf8");
  const bb = Buffer.from(String(b || ""), "utf8");
  if (ba.length !== bb.length || ba.length === 0) return false;
  return crypto.timingSafeEqual(ba, bb);
}

app.get("/api/health", (req, res) => {
  res.json({
    ok: true,
    service: "talim-ai-cloud-auth",
    projectId: firebaseConfig.projectId,
    databaseId: firebaseConfig.firestoreDatabaseId || "",
  });
});

app.get("/api/config", (req, res) => {
  res.json({
    apiKey: firebaseConfig.apiKey,
    authDomain: firebaseConfig.authDomain,
    projectId: firebaseConfig.projectId,
    appId: firebaseConfig.appId,
    messagingSenderId: firebaseConfig.messagingSenderId || "",
    storageBucket: firebaseConfig.storageBucket || "",
    firestoreDatabaseId: firebaseConfig.firestoreDatabaseId || "",
  });
});

app.post("/api/auth/verify", async (req, res) => {
  try {
    const authHeader = req.get("authorization") || "";
    const token = authHeader.startsWith("Bearer ") ? authHeader.slice(7).trim() : "";
    if (!token || token.length > 8192) {
      return res.status(401).json({ ok: false, error: "Missing Bearer ID token." });
    }
    const decoded = await adminAuth.verifyIdToken(token);
    res.json({
      ok: true,
      uid: decoded.uid,
      email: decoded.email || "",
      emailVerified: !!decoded.email_verified,
      name: decoded.name || "",
      picture: decoded.picture || "",
    });
  } catch (err) {
    res.status(401).json({ ok: false, error: "Invalid or expired Firebase ID token." });
  }
});

app.post("/api/auth/handoff", async (req, res) => {
  try {
    cleanupExpiredHandoffs();
    if (handoffStore.size >= MAX_HANDOFF_ENTRIES) {
      return res.status(429).json({ ok: false, error: "Too many pending sign-ins. Try again shortly." });
    }

    const idToken = typeof req.body?.idToken === "string" ? req.body.idToken.trim() : "";
    const refreshToken = typeof req.body?.refreshToken === "string" ? req.body.refreshToken.trim() : "";
    const state = typeof req.body?.state === "string" ? req.body.state.trim() : "";

    if (!idToken || idToken.length > 8192) {
      return res.status(400).json({ ok: false, error: "Missing Firebase ID token." });
    }
    if (!STATE_RE.test(state)) {
      return res.status(400).json({ ok: false, error: "Invalid Android sign-in state parameter." });
    }
    if (refreshToken.length > 4096) {
      return res.status(400).json({ ok: false, error: "Invalid refresh token length." });
    }

    const decoded = await adminAuth.verifyIdToken(idToken);
    const code = crypto.randomBytes(32).toString("base64url");
    handoffStore.set(code, {
      uid: decoded.uid,
      email: decoded.email || "",
      emailVerified: !!decoded.email_verified,
      displayName: decoded.name || (decoded.email ? decoded.email.split("@")[0] : "Talim User"),
      photoURL: decoded.picture || "",
      idToken,
      refreshToken,
      state,
      expiresAt: Date.now() + HANDOFF_TTL_MS,
    });

    const redirectUrl = `com.talim.ai://auth/callback?code=${encodeURIComponent(code)}&state=${encodeURIComponent(state)}`;
    res.json({ ok: true, code, redirectUrl });
  } catch (err) {
    res.status(401).json({ ok: false, error: "Firebase ID token verification failed." });
  }
});

app.post("/api/auth/exchange", (req, res) => {
  cleanupExpiredHandoffs();
  const code = typeof req.body?.code === "string" ? req.body.code.trim() : "";
  const state = typeof req.body?.state === "string" ? req.body.state.trim() : "";
  if (!STATE_RE.test(code) || !STATE_RE.test(state)) {
    return res.status(400).json({ ok: false, error: "Malformed code or state." });
  }

  const entry = handoffStore.get(code);
  if (!entry || entry.expiresAt <= Date.now()) {
    handoffStore.delete(code);
    return res.status(404).json({ ok: false, error: "Sign-in link expired. Please try again from Talim AI." });
  }
  if (!safeEqual(entry.state, state)) {
    handoffStore.delete(code);
    return res.status(403).json({ ok: false, error: "Sign-in state mismatch. Please retry." });
  }

  handoffStore.delete(code); // strictly single-use
  res.json({
    ok: true,
    uid: entry.uid,
    email: entry.email,
    emailVerified: entry.emailVerified,
    displayName: entry.displayName,
    photoURL: entry.photoURL,
    idToken: entry.idToken,
    refreshToken: entry.refreshToken,
    expiresIn: 3600,
    apiKey: firebaseConfig.apiKey,
    projectId: firebaseConfig.projectId,
    databaseId: firebaseConfig.firestoreDatabaseId || "",
  });
});

app.use(express.static(path.join(__dirname, "public"), { index: false }));

const sendIndex = (req, res) => {
  res.sendFile(path.join(__dirname, "public", "index.html"));
};
app.get(["/", "/signup", "/login", "/auth"], sendIndex);

app.use((req, res) => {
  res.status(404).json({ ok: false, error: "Not found" });
});

const port = Number(process.env.PORT || 8080);
app.listen(port, "0.0.0.0", () => {
  console.log(`Talim AI Cloud Auth listening on 0.0.0.0:${port} (project=${firebaseConfig.projectId})`);
});
