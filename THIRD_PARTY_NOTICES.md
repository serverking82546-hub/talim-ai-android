# Third-Party Notices & Architectural References

## Andee (`kuafuai/andee`, mirrored at `jarvis-ai-82546/Talim`)
- **Copyright:** Copyright 2026 KUAFUAI
- **Upstream License:** Andee Open Source License (Apache License 2.0 with Part A additional conditions)
- **Usage in Talim AI v1.8.0:**
  Talim AI v1.8.0 does **not** copy or bundle Kotlin/Jetpack Compose source files from Andee.
  Instead, Talim AI independently implements the following general Android engineering techniques in its existing zero-dependency Java JDK 11 + WebView architecture:
  1. Android 13+ (`API 33`) `AccessibilityService.getInputMethod()` native typing with `getSurroundingText()` readback verification and `IME_FLAG_NO_ENTER_ACTION` handling (`A11yIme.java`).
  2. Temporarily hiding the floating overlay during `takeScreenshot()` (`shotGuard`) and overlapping `dispatchGesture()` strokes (`gestureGuard`) so Android does not mark taps as obscured or show the orb in agent screenshots (`TalimAccessibilityService.java` + `FloatingOrbService.java`).
  3. Minimum `150ms` point-tap gesture duration so touch-filtering apps do not silently drop short synthetic taps (`TalimAccessibilityService.java`).
  4. Labelled `8x12` aim grid (`A1..H12` / lowercase `a1..h12` for zoom crops), `3x5` cell-part subdivision, and magenta crosshair magnification (`AimGridMath.java` + `AimGridHelper.java`).
  5. Coarse masked luma-grid diff fallback for verifying screen changes on tree-blind surfaces (`AimGridMath.java` + `AimGridHelper.java`).
  6. Floating popup window (`TYPE_APPLICATION` small window) detection, blind-tap repetition bucket guard, and fenced/tool-less notification triage (`TalimAccessibilityService.java`, `GeminiClient.java`, `TalimNotificationListener.java`).

> **Important License Note for Redistribution:**
> If you ever decide to directly copy or redistribute derivative source code from `kuafuai/andee` / `jarvis-ai-82546/Talim`, review its Part A additional conditions (including A.1(a) no white-labelling, A.1(b) no multi-tenant hosting, A.1(c) license notice preservation, and A.1(d) prior written authorization before embedding inside another product offered to third parties).

## Google ARTEMIS (`google/artemis`)
- Used strictly as an external testing/debugging architecture reference (`docs/ARTEMIS_TESTING_COLOROS17.md`). Zero ARTEMIS code is copied into Talim AI.
