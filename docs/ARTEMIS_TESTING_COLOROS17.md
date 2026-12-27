# External Google ARTEMIS Testing Guide — Talim AI (`v1.7.4`) on ColorOS 17

Google ARTEMIS (`https://github.com/google/artemis`) is an **external** Apache-2.0 Android device testing and automation tool. It is **not** embedded inside the Talim AI APK.

> **Environment Note:** No physical ColorOS 17 device was connected over ADB in the remote Linux build VM (`adb devices -l` returned empty), so all 12 real-device tests below are marked **PENDING** until you run them locally against your USB-connected ColorOS 17 phone.

## 1. Local Setup (Host Machine with USB Debugging)

```bash
# 1. Clone official Google ARTEMIS outside the Talim AI repo
git clone https://github.com/google/artemis.git && cd artemis

# 2. Verify your authorized ColorOS 17 device is visible
adb devices -l

# 3. Install ARTEMIS & its accessibility helper (runs locally on phone, uses FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
./start.sh        # or .\start.bat on Windows PowerShell
uv run artemis helper install
uv run artemis doctor
```

## 2. Install Talim AI `v1.7.4` & ColorOS 17 Prep

```bash
adb install -r path/to/talim-ai.apk
```

On the ColorOS 17 device (standard Android user settings — no bypasses):
1. Open **Talim AI → Sign In** → complete onboarding.
2. **Settings → Apps → Talim AI → ⋮ → Allow restricted settings** (if sideloaded), then enable **Talim AI** in **Settings → Accessibility**.
3. **Settings → Battery / App Management → Talim AI**: enable **Allow background activity** and **Allow auto-launch**, disable **Sleep standby optimization**, and **Lock Talim AI in Recents**.
4. Grant **Display over other apps**, **Microphone**, and **Notifications**.
5. Optional Android 17 audio hardening test:
   ```bash
   adb shell cmd audio set-enable-hardening enable
   # Check for silent AudioHardening failures:
   adb logcat -d | grep -E "AudioHardening|TalimAccessibility|TalimDeviceCtrl|TalimVoice|TalimOrb"
   ```

## 3. Controlled 12-Scenario Test Matrix (All Safe, Non-Destructive)

Run each scenario via ARTEMIS (`uv run artemis run "<prompt>" --profile flash`):

| # | Scenario | Expected Result | Device Status |
| --- | --- | --- | --- |
| 1 | Open Settings | `com.android.settings` launches cleanly | PENDING (no device in VM) |
| 2 | Read visible Settings screen text | Node tree returns readable items + `scrollableCount > 0` | PENDING (no device in VM) |
| 3 | Find Wi-Fi and open its settings (`"tap Wi-Fi"` inside Settings, and `"Settings me Wi-Fi kholo"` from Home) | Taps live Wi-Fi node inside Settings (no hijack); deep-links Wi-Fi panel from Home | PENDING (no device in VM) |
| 4 | Scroll down and up | `ACTION_SCROLL_FORWARD`/`BACKWARD` or edge-safe swipe succeeds (`verified=true` when content shifts) | PENDING (no device in VM) |
| 5 | Tap a visible, harmless UI element (e.g., About phone / Display) | Click executes without shifting edge buttons | PENDING (no device in VM) |
| 6 | Navigate back | `GLOBAL_ACTION_BACK` returns to previous screen | PENDING (no device in VM) |
| 7 | Open another installed app (e.g., Calculator / YouTube) | Package resolves & launches; foreground polling detects switch | PENDING (no device in VM) |
| 8 | Read its visible screen content | `SynchronizedFrame` returns matching snapshot + optional screenshot (no code-3/code-5 failure) | PENDING (no device in VM) |
| 9 | Test Floating Orb | Orb stays visible over other apps; any `addView` error populates `orb_last_error` | PENDING (no device in VM) |
| 10 | Test Talk Mode | Persistent `LIVE VOICE SESSION` notification + `HH:MM:SS` timer + repeated commands + Male/Female voice check | PENDING (no device in VM) |
| 11 | Repeat tests after returning to Home screen | Orb + Accessibility still live (`service_connected=true`) | PENDING (no device in VM) |
| 12 | Test service recovery after app restart | `START_STICKY` resets stale Talk Mode honestly; tapping Talk ON re-acquires mic FGS cleanly | PENDING (no device in VM) |

## 4. Log Capture for Debugging

```bash
adb logcat -c
# Reproduce issue on phone, then collect:
adb logcat -d -s TalimAccessibility TalimAgent TalimDeviceCtrl TalimVoice TalimOfflineCore TalimGemini AndroidRuntime > talim-v174-logcat.txt
```

**Privacy Rule:** Never point tests at private messages, OTPs, banking/UPI apps, password inputs, or destructive settings.
