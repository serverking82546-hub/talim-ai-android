# Talim AI — Android Assistant OS (v1.5.0)

An ultra-fast, zero-dependency Android AI assistant APK built with a Java native bridge + WebView glassmorphism UI:

## Key Features
- **Local-First + Private Google Drive Backup (`DriveBackupManager`)** — Stores all chat history, voice command logs, memories, profile metadata, and preferences locally first (100% offline-capable). With Google Sign-In (`openid email profile https://www.googleapis.com/auth/drive.appdata`), automatically syncs a gzip-compressed backup (`assistant_backup.json.gz`) to the hidden private `appDataFolder` — never accessing personal Drive files and **never** including your Gemini API key or OAuth tokens. Includes manual **Backup Now**, **Restore from Drive** (with **Merge / Replace / Keep Local** confirmation if local data exists), and **Export/Import Backup (.json)** fallback.
- **Optional Supabase Auth** — Email/password sign-up and sign-in plus Google OAuth (PKCE); confirmation and OAuth links return through `com.talim.ai://auth/callback`. Session tokens are encrypted with Android Keystore and refreshed when needed. Auth is optional and separate from Google Drive; it does not upload local chat/history.
- **Zero Supabase Setup Required** — End users only enter their **Google / Gemini API Key** (encrypted at rest via **Android Keystore AES-256-GCM** in `SecurePrefs`). Clean 3-step onboarding: **Continue with Google** (or Skip Offline) → **Terms & Permissions Disclosure** → **Gemini API Key Setup** → Main Glass Workspace.
- **Optional sign-up configuration** — For account creation, configure `SUPABASE_URL` and `SUPABASE_ANON_KEY` via GitHub Actions Variables, `local.properties`, or the in-app Profile → Supabase Account screen. The public anon/publishable key is safe for client use; never bundle a `service_role` or secret key.
- **Full Screen Reading & Real Screen Control (`TalimAccessibilityService` + `ScreenAgentController`)** — `ACTION_CLICK`, `ACTION_LONG_CLICK`, `ACTION_SET_TEXT`, `ACTION_SCROLL_FORWARD/BACKWARD`, `performGlobalAction` (Back, Home, Recents, Notifications), live instance verification (Reading vs Control separately), password masking, and sensitive-screen guard pausing on OTP, UPI/payment, and password fields. The Control & Permissions screen reports Accessibility, overlay, notification-listener, and foreground-package status with Settings shortcuts.
- **Instant Voice-Only App Launch (`DeviceController`)** — Matches Hindi/Devanagari/Hinglish/English app names and aliases against installed packages via `PackageManager` + Levenshtein fuzzy match.
- **"Talim" Wake-Word & Continuous Session (`VoiceController`)** — Phonetic wake detection (`"Talim"`), inline commands, multi-turn `ACTIVE_SESSION`, explicit dismiss (`"ab tum ja sakte ho"`), and TTS echo ducking. Starting the floating orb starts hands-free listening in its visible microphone foreground service; pause/resume and stop are available from the orb and notification.
- **Downloadable Indian Male & Female TTS Voice Packs (`VoicePackManager`)** — Two selectable packs stored in `filesDir/voices/` with progress bar, cancel/retry, and SHA-256 verification, with graceful fallback to native Android `TextToSpeech` (Hindi/English).
- **Single-Frame Camera Vision (`CameraVisionController`)** — Voice/UI triggered rear/front Camera2 single frame analyzed via Gemini multimodal vision with a visible red active indicator (no silent background recording).
- **Live Data & Web Grounding (`GeminiClient`)** — Default `gemini-3.5-flash-lite` (`MINIMAL` thinking, SSE streaming, `x-goog-api-key` header) with Google Search grounding (`google_search` tool) and offline fallback.
- **Self-Scan & Auto-Repair Diagnostics (`DiagnosticEngine`)** — Real live checks for Gemini API key (`Alza` vs `AIza` typo + optional live check), Terms consent, Backup/Sync (`Drive Connected | Local Only | Offline | Sync Error`), Microphone, Camera, Overlay/Orb, live Accessibility instance, Notifications, Battery, TTS, and Voice Packs.
- **Gallery Profile Avatar & Floating Talim Orb (`FloatingOrbService`)** — App-private square-cropped gallery photo for Profile/Header; bundled `ic_talim_logo` asset on Floating Orb and HUD with zero `"T"` monogram fallbacks.

## Google Cloud Console Setup (for Google Drive `appDataFolder` Backup)
1. Open [Google Cloud Console](https://console.cloud.google.com/) and create/select a project.
2. Enable the **Google Drive API**.
3. Configure the **OAuth consent screen** and add the narrow non-sensitive scope:
   - `https://www.googleapis.com/auth/drive.appdata` (plus `openid`, `email`, `profile`).
4. Create an **OAuth 2.0 Client ID** of type **Android**:
   - **Package name**: `com.talim.ai`
   - **SHA-1 certificate fingerprint**: Run `keytool -list -v -keystore <your-keystore> -alias <your-alias>` (note: CI builds generate an ephemeral debug keystore unless `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, and `KEY_PASSWORD` secrets are configured — register a stable keystore's SHA-1 for persistent OAuth across upgrades!).
   - **Redirect URI**: `com.talim.ai:/oauth2redirect` (handled automatically by Android OAuth clients and declared in `AndroidManifest.xml`).
5. Supply the Client ID either:
   - At build time via `local.properties` / GitHub Secret `GOOGLE_OAUTH_CLIENT_ID`, **OR**
   - At runtime inside the app under **Profile → Local-First & Google Drive Backup → OAuth Client ID Setup**.

## Build From Source
### Option A: Zero-dependency local build
```bash
chmod +x build-apk-local.sh
./build-apk-local.sh
# Output: dist/talim-ai.apk
```
### Option B: GitHub Actions CI (Persistent Signing + SHA-1 Summary)
Push a branch or `v*` tag to build `dist/talim-ai.apk` and publish a GitHub Release on tag pushes.
- **Persistent signing secrets** (keeps the APK's SHA-1 constant across releases; falls back safely to an ephemeral debug keystore if unset):
  - `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, and optional `KEY_PASSWORD` (defaults to `KEYSTORE_PASSWORD`).
- **Optional build-time OAuth / API defaults** (in-app override in **Profile → Local-First & Google Drive Backup → OAuth Client ID Setup** always takes priority):
  - `GOOGLE_OAUTH_CLIENT_ID` (Secret or Repository Variable)
  - `GEMINI_API_KEY` (optional Secret)
- Every CI run logs the final signed APK's colon-separated **SHA-1** and **SHA-256** fingerprints (also shown in the workflow **Summary** tab).

### Generate a Persistent `.jks` Keystore Locally
```bash
# 1. Generate release keystore (choose strong passwords when prompted)
keytool -genkeypair -v -keystore talim-release.jks -storetype JKS \
  -keyalg RSA -keysize 2048 -validity 10000 -alias talim-release

# 2. Check SHA-1 fingerprint for Google Cloud Console
keytool -list -v -keystore talim-release.jks -alias talim-release

# 3. Convert to single-line Base64 for the KEYSTORE_BASE64 GitHub Secret
# Linux:
base64 -w 0 talim-release.jks > talim-release.jks.b64
# macOS:
base64 -i talim-release.jks | tr -d '\n' > talim-release.jks.b64
# Windows (PowerShell):
[Convert]::ToBase64String([IO.File]::ReadAllBytes("talim-release.jks")) | Set-Content -NoNewline talim-release.jks.b64
```
Never commit `*.jks`, `*.keystore`, or `*.b64` files to GitHub.

### Option C: Android Studio / Gradle
Open this folder in Android Studio (JDK 11+, Android SDK 35). Standard `build.gradle` and `settings.gradle` are included.

> **Android 13/14+ tip for sideloaded APKs:** If Accessibility says *"Restricted setting"*, open **Phone Settings → Apps → Talim AI → ⋮ → Allow restricted settings**, then enable Accessibility.
>
> **Note on `supabase/` directory:** Legacy schema files from earlier versions are kept only for reference and are no longer required or referenced by the v1.4.0 app.
