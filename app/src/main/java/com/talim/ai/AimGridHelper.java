package com.talim.ai;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;

/**
 * Android Bitmap rendering helpers for the labelled 8x12 aim grid (A1..H12 / a1..h12),
 * magenta aim crosshair (distinct from unread red notification dots), zoomed region crops,
 * and masked coarse luma signatures for pixel-diff screen-change verification.
 *
 * Techniques inspired by Andee / jarvis-ai-82546/Talim (see THIRD_PARTY_NOTICES.md).
 */
public final class AimGridHelper {
    private static final String TAG = "TalimAimGrid";
    private static final int CROSSHAIR_COLOR = Color.rgb(224, 0, 255); // Magenta

    private AimGridHelper() {}

    /** Draws the two-tone hairline grid with top/left ruler pills (never inside cells). */
    public static Bitmap withAimGrid(Bitmap src, boolean zoom) {
        if (src == null) return null;
        Bitmap out;
        try {
            out = src.copy(Bitmap.Config.ARGB_8888, true);
        } catch (Throwable t) {
            return src;
        }
        if (out == null) return src;
        try {
            int w = out.getWidth();
            int h = out.getHeight();
            float cw = w / (float) AimGridMath.GRID_COLS;
            float ch = h / (float) AimGridMath.GRID_ROWS;
            float unit = Math.min(cw, ch);
            Canvas canvas = new Canvas(out);

            Paint halo = new Paint(Paint.ANTI_ALIAS_FLAG);
            halo.setStyle(Paint.Style.STROKE);
            halo.setColor(Color.WHITE);
            halo.setAlpha(40);
            halo.setStrokeWidth(Math.max(2f, Math.min(3f, unit * 0.06f)));

            Paint hair = new Paint(Paint.ANTI_ALIAS_FLAG);
            hair.setStyle(Paint.Style.STROKE);
            hair.setColor(Color.BLACK);
            hair.setAlpha(98);
            hair.setStrokeWidth(1f);

            for (int i = 0; i <= AimGridMath.GRID_COLS; i++) {
                float x = Math.max(0.5f, Math.min(w - 0.5f, i * cw));
                canvas.drawLine(x, 0f, x, h, halo);
                canvas.drawLine(x, 0f, x, h, hair);
            }
            for (int i = 0; i <= AimGridMath.GRID_ROWS; i++) {
                float y = Math.max(0.5f, Math.min(h - 0.5f, i * ch));
                canvas.drawLine(0f, y, w, y, halo);
                canvas.drawLine(0f, y, w, y, hair);
            }

            float textSize = Math.max(9f, Math.min(22f, unit * 0.22f));
            Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
            text.setTextSize(textSize);
            text.setTypeface(Typeface.DEFAULT_BOLD);
            text.setTextAlign(Paint.Align.CENTER);
            text.setColor(Color.WHITE);
            text.setAlpha(240);

            Paint pillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            pillPaint.setStyle(Paint.Style.FILL);
            pillPaint.setColor(Color.BLACK);
            pillPaint.setAlpha(155);

            RectF pill = new RectF();
            float top = textSize * 1.25f;
            for (int col = 0; col < AimGridMath.GRID_COLS; col++) {
                String lbl = String.valueOf((char) ((zoom ? 'a' : 'A') + col));
                drawLabelPill(canvas, text, pillPaint, pill, lbl, (col + 0.5f) * cw, top, textSize);
            }
            for (int row = 0; row < AimGridMath.GRID_ROWS; row++) {
                String lbl = String.valueOf(row + 1);
                float half = text.measureText(lbl) / 2f;
                drawLabelPill(canvas, text, pillPaint, pill, lbl,
                        half + textSize * 0.35f, (row + 0.5f) * ch + textSize * 0.35f, textSize);
            }
        } catch (Throwable t) {
            Log.w(TAG, "withAimGrid failed: " + t.getMessage());
        }
        return out;
    }

    private static void drawLabelPill(
            Canvas canvas, Paint text, Paint pillPaint, RectF pill,
            String label, float cx, float baseline, float textSize
    ) {
        float half = text.measureText(label) / 2f;
        pill.set(cx - half - textSize * 0.25f, baseline - textSize * 1.02f,
                cx + half + textSize * 0.25f, baseline + textSize * 0.28f);
        canvas.drawRoundRect(pill, textSize * 0.3f, textSize * 0.3f, pillPaint);
        canvas.drawText(label, cx, baseline, text);
    }

    /** Draws a hollow magenta crosshair with white halo at (x, y) in bitmap coordinates. */
    public static void drawCrosshair(Bitmap bmp, float x, float y) {
        if (bmp == null) return;
        try {
            Canvas canvas = new Canvas(bmp);
            float r = Math.min(bmp.getWidth(), bmp.getHeight()) * 0.045f;
            Paint halo = new Paint(Paint.ANTI_ALIAS_FLAG);
            halo.setStyle(Paint.Style.STROKE);
            halo.setColor(Color.WHITE);
            halo.setStrokeWidth(Math.max(2f, r * 0.30f));

            Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
            ink.setStyle(Paint.Style.STROKE);
            ink.setColor(CROSSHAIR_COLOR);
            ink.setStrokeWidth(Math.max(1.5f, r * 0.14f));

            Paint[] paints = {halo, ink};
            for (Paint p : paints) {
                canvas.drawCircle(x, y, r, p);
                canvas.drawLine(x - r * 1.8f, y, x - r * 0.4f, y, p);
                canvas.drawLine(x + r * 0.4f, y, x + r * 1.8f, y, p);
                canvas.drawLine(x, y - r * 1.8f, x, y - r * 0.4f, p);
                canvas.drawLine(x, y + r * 0.4f, x, y + r * 1.8f, p);
            }
            ink.setStyle(Paint.Style.FILL);
            canvas.drawCircle(x, y, Math.max(1.5f, r * 0.08f), ink);
        } catch (Throwable t) {
            Log.w(TAG, "drawCrosshair failed: " + t.getMessage());
        }
    }

    /**
     * Computes a coarse 8x12 luma signature masking the status bar and optional overlay rect
     * (Floating Orb) to Float.NaN so background animations/clocks/orb don't trigger false diffs.
     */
    public static float[] signatureOf(Bitmap bmp, Rect overlayMaskPx) {
        if (bmp == null || bmp.getWidth() <= 0 || bmp.getHeight() <= 0) return null;
        int sw = AimGridMath.PX_COLS * AimGridMath.PX_SAMPLE;
        int sh = AimGridMath.PX_ROWS * AimGridMath.PX_SAMPLE;
        Bitmap scaled = null;
        Bitmap soft = null;
        try {
            scaled = Bitmap.createScaledBitmap(bmp, sw, sh, true);
            soft = (scaled.getConfig() == Bitmap.Config.HARDWARE)
                    ? scaled.copy(Bitmap.Config.ARGB_8888, false)
                    : scaled;
            if (soft == null) return null;
            int[] px = new int[sw * sh];
            soft.getPixels(px, 0, sw, 0, 0, sw, sh);

            int bw = bmp.getWidth();
            int bh = bmp.getHeight();
            float cellW = bw / (float) AimGridMath.PX_COLS;
            float cellH = bh / (float) AimGridMath.PX_ROWS;
            int statusBar = (int) (bh * AimGridMath.STATUS_BAR_FRACTION);
            float[] out = new float[AimGridMath.PX_COLS * AimGridMath.PX_ROWS];
            Rect cell = new Rect();
            for (int i = 0; i < out.length; i++) {
                int cx = i % AimGridMath.PX_COLS;
                int cy = i / AimGridMath.PX_COLS;
                cell.set((int) (cx * cellW), (int) (cy * cellH), (int) ((cx + 1) * cellW), (int) ((cy + 1) * cellH));
                if (cell.top < statusBar || (overlayMaskPx != null && Rect.intersects(overlayMaskPx, cell))) {
                    out[i] = Float.NaN;
                    continue;
                }
                float sum = 0f;
                for (int yy = 0; yy < AimGridMath.PX_SAMPLE; yy++) {
                    for (int xx = 0; xx < AimGridMath.PX_SAMPLE; xx++) {
                        int c = px[(cy * AimGridMath.PX_SAMPLE + yy) * sw + cx * AimGridMath.PX_SAMPLE + xx];
                        sum += 0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c);
                    }
                }
                out[i] = sum / (AimGridMath.PX_SAMPLE * AimGridMath.PX_SAMPLE);
            }
            return out;
        } catch (Throwable t) {
            Log.w(TAG, "signatureOf failed: " + t.getMessage());
            return null;
        } finally {
            if (soft != null && soft != scaled) soft.recycle();
            if (scaled != null && scaled != bmp) scaled.recycle();
        }
    }

    public static final class ZoomResult {
        public final String jpegBase64;
        public final int[] regionNorm; // [left, top, right, bottom] in 0..1000
        public final int width;
        public final int height;
        public ZoomResult(String jpegBase64, int[] regionNorm, int width, int height) {
            this.jpegBase64 = jpegBase64;
            this.regionNorm = regionNorm;
            this.width = width;
            this.height = height;
        }
    }

    /** Crops a normalized region around (nx, ny), magnifies it, draws lowercase a1..h12 grid & crosshair. */
    public static ZoomResult cropRegionWithCrosshair(
            Bitmap fullBmp, int nx, int ny, int nw, int nh, int maxSide, int jpegQuality, boolean markCenter
    ) {
        if (fullBmp == null || fullBmp.getWidth() < 8 || fullBmp.getHeight() < 8) return null;
        Bitmap region = null, scaled = null, gridded = null;
        try {
            int bw = fullBmp.getWidth();
            int bh = fullBmp.getHeight();
            int regW = Math.max(16, (int) Math.round(bw * Math.max(50, Math.min(1000, nw)) / 1000.0));
            int regH = Math.max(16, (int) Math.round(bh * Math.max(50, Math.min(1000, nh)) / 1000.0));
            int cx = AimGridMath.normToPixel(nx, bw);
            int cy = AimGridMath.normToPixel(ny, bh);
            int left = AimGridMath.clamp(cx - regW / 2, 0, Math.max(0, bw - regW));
            int top = AimGridMath.clamp(cy - regH / 2, 0, Math.max(0, bh - regH));
            int right = Math.min(bw, left + regW);
            int bottom = Math.min(bh, top + regH);
            int cw = Math.max(8, right - left);
            int ch = Math.max(8, bottom - top);

            float mag = Math.max(1f, Math.max(1, maxSide) / (float) Math.max(cw, ch));
            int outW = Math.max(16, Math.round(cw * mag));
            int outH = Math.max(16, Math.round(ch * mag));

            region = Bitmap.createBitmap(fullBmp, left, top, cw, ch);
            scaled = Bitmap.createScaledBitmap(region, outW, outH, true);
            gridded = withAimGrid(scaled, true);
            int relLeft = (int) Math.round(left * 1000.0 / bw);
            int relTop = (int) Math.round(top * 1000.0 / bh);
            int relRight = (int) Math.round(right * 1000.0 / bw);
            int relBottom = (int) Math.round(bottom * 1000.0 / bh);
            if (markCenter) {
                float mx = (nx - relLeft) * outW / (float) Math.max(1, relRight - relLeft);
                float my = (ny - relTop) * outH / (float) Math.max(1, relBottom - relTop);
                drawCrosshair(gridded, mx, my);
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            gridded.compress(Bitmap.CompressFormat.JPEG, Math.max(40, Math.min(90, jpegQuality)), baos);
            String b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
            return new ZoomResult(b64, new int[]{relLeft, relTop, relRight, relBottom}, outW, outH);
        } catch (Throwable t) {
            Log.w(TAG, "cropRegionWithCrosshair failed: " + t.getMessage());
            return null;
        } finally {
            if (gridded != null && gridded != scaled) gridded.recycle();
            if (scaled != null && scaled != region) scaled.recycle();
            if (region != null && region != fullBmp) region.recycle();
        }
    }
}
