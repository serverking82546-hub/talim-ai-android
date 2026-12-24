# Talim AI — Android Assistant OS (Screen Control + Screen Reading + Gemini + Supabase)

An ultra-fast, zero-bloat Android AI assistant APK built directly from your Talim AI glassmorphism interface with native Android superpowers:

## Key Features
- **Full Screen Reading (`TalimAccessibilityService`)** — Reads any active app screen into a compact, token-efficient element index (with **automatic password masking** so passwords are never sent to AI). Includes optional **Android 11+ screenshot vision capture** for images/games/canvas apps.
- **Full Screen Control & Autonomous Agent (`ScreenAgentController`)** — Multi-step Gemini AI agent that can open apps, tap buttons by index/text/coordinates, type text (with clipboard paste fallback), press enter, swipe, scroll, go Back/Home/Recents, take screenshots, and lock screen — with **safety pause guardrails** for payments, UPI, OTP, passwords, and account deletion.
- **Fastest Gemini Reply (`GeminiClient`)** — Connects directly to `generativelanguage.googleapis.com` using the `x-goog-api-key` header, TLS 1.3 pre-warmup on launch, **SSE streaming (`streamGenerateContent?alt=sse`)**, and **`gemini-3.5-flash-lite`** (`MINIMAL` thinking) as default with automatic fallback to `gemini-3.6-flash`, `gemini-3.8-flash`, `gemini-helium`, and `gemini-3.1-flash-lite`.
- **Floating Talim Orb (`FloatingOrbService`)** — Draggable overlay button above ANY app with one-tap **Read**, **Voice**, **Stop**, **App**, and live status pill.
- **Notification Reader & Quick Reply (`TalimNotificationListener`)** — Reads incoming WhatsApp/SMS/Telegram notifications and replies directly via `RemoteInput`.
- **Native Voice & TTS (`VoiceController`)** — Hindi / Hinglish / English `SpeechRecognizer` and `TextToSpeech` with Male/Female pitch presets.
- **Supabase Cloud Sync (`supabase/schema.sql`)** — Complete PostgreSQL schema with Row Level Security (RLS) for `talim_profiles`, `talim_memories`, `talim_history`, `talim_messages`, and `talim_agent_logs`.
- **Encrypted Key Vault (`SecurePrefs`)** — API keys are encrypted at rest using **Android Keystore `AES-256-GCM`** and protected inside the app by your Vault password. Never hardcoded or committed to GitHub.

## Quick Setup
1. **Install APK**: Transfer `dist/talim-ai.apk` to your Android phone (Android 8.0+ / API 26+) and install (allow "Install unknown apps").
2. **Set Up Supabase**: Follow [`supabase/README.md`](supabase/README.md) — run [`supabase/schema.sql`](supabase/schema.sql) in your Supabase SQL Editor.
3. **Configure Keys in App**: Open **Profile → API & Supabase Keys Vault**, set a Vault password, and enter:
   - Gemini API Key (from Google AI Studio)
   - Supabase Project URL & Anon/Publishable Key
4. **Enable Phone Control Permissions**: Open the **Control** tab and turn ON:
   - **Accessibility (Screen Control)** — required for screen reading & touch automation
   - **Display Over Other Apps** — required for the Floating Talim Orb
   - **Microphone Access** — for voice commands
   - **Notification Access** — for reading/replying to incoming messages
   - **Unrestricted Battery** — keeps the floating orb responsive

> **Android 13/14+ tip for sideloaded APKs:** If Accessibility toggle says *"Restricted setting"*, open **Phone Settings → Apps → Talim AI → ⋮ (top right) → Allow restricted settings**, then enable Accessibility.

## Build From Source
### Option A: Zero-dependency local build
```bash
chmod +x build-apk-local.sh
./build-apk-local.sh
# Output: dist/talim-ai.apk
```
### Option B: GitHub Actions CI
Push this repository to GitHub. `.github/workflows/build-apk.yml` automatically builds `dist/talim-ai.apk` and uploads it as the `talim-ai-apk` artifact on every push!
Optional GitHub Secrets: `SUPABASE_URL`, `SUPABASE_ANON_KEY`, `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`.

### Option C: Android Studio / Gradle
Open this folder in Android Studio (JDK 11+, Android SDK 35). Standard `build.gradle` and `settings.gradle` are included.
