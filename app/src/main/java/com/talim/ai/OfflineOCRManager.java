package com.talim.ai;

import android.graphics.Bitmap;
import android.graphics.Color;

/**
 * Honest zero-dependency Offline OCR fallback manager.
 *
 * Since Talim AI compiles without bundled ML Kit / Tesseract native libraries (~250 KB APK),
 * this class checks via reflection if an optional local OCR provider is installed on the host build
 * and otherwise inspects screenshot contrast/edge density honestly to distinguish protected/blank
 * frames from visually rich screens (never fabricating fake OCR text).
 */
public final class OfflineOCRManager {
    public static final class OcrResult {
        public final boolean engineAvailable;
        public final boolean hasVisualContent;
        public final String text;
        public final String note;

        public OcrResult(boolean engineAvailable, boolean hasVisualContent, String text, String note) {
            this.engineAvailable = engineAvailable;
            this.hasVisualContent = hasVisualContent;
            this.text = text == null ? "" : text;
            this.note = note == null ? "" : note;
        }
    }

    private OfflineOCRManager() {}

    public static boolean isOptionalOcrProviderPresent() {
        try {
            Class.forName("com.talim.ai.ocr.LocalOcrProvider");
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Attempts optional local OCR provider; if absent, measures screen visual variance honestly
     * so ScreenReader can tell the user whether the app is blank/FLAG_SECURE or needs Aim Grid / Gemini Vision.
     */
    public static OcrResult analyzeBitmap(Bitmap bmp) {
        if (bmp == null) {
            return new OcrResult(isOptionalOcrProviderPresent(), false, "",
                    "Screenshot unavailable (FLAG_SECURE/DRM ya Android 11+ needed).");
        }
        if (isOptionalOcrProviderPresent()) {
            try {
                Class<?> cls = Class.forName("com.talim.ai.ocr.LocalOcrProvider");
                Object out = cls.getMethod("extractText", Bitmap.class).invoke(null, bmp);
                String extracted = out == null ? "" : out.toString().trim();
                return new OcrResult(true, !extracted.isEmpty(), extracted,
                        extracted.isEmpty() ? "Local OCR returned no text." : "Local OCR succeeded.");
            } catch (Throwable t) {
                return new OcrResult(true, true, "", "Local OCR failed: " + t.getMessage());
            }
        }
        boolean rich = hasSignificantContrast(bmp);
        return new OcrResult(false, rich, "",
                rich ? "Screen visually rich hai par Accessibility tree khali hai. Embedded offline OCR model bundle nahi hai — Aim Grid (A1-H12) ya online Gemini Vision use karo."
                        : "Screen almost blank/uniform lag rahi hai (ya protected surface).");
    }

    private static boolean hasSignificantContrast(Bitmap bmp) {
        try {
            int w = Math.max(1, bmp.getWidth());
            int h = Math.max(1, bmp.getHeight());
            int stepX = Math.max(1, w / 24);
            int stepY = Math.max(1, h / 32);
            float min = 255f, max = 0f;
            for (int y = 0; y < h; y += stepY) {
                for (int x = 0; x < w; x += stepX) {
                    int c = bmp.getPixel(x, y);
                    float luma = 0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c);
                    if (luma < min) min = luma;
                    if (luma > max) max = luma;
                    if (max - min > 38f) return true;
                }
            }
            return (max - min) > 38f;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
