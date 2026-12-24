package com.talim.ai;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.TotalCaptureResult;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Privacy-guarded, single-frame Camera2 vision capture (zero external dependencies):
 * - NEVER records silently in the background; opens camera ONLY for explicit user request,
 *   captures ONE frame (rear by default, front when requested), and IMMEDIATELY closes device.
 * - Notifies listener while active so UI displays a clear active camera indicator.
 */
public class CameraVisionController {
    private static final String TAG = "TalimCamVision";
    private static final int MAX_DIM = 960;

    public interface CaptureListener {
        void onCameraState(boolean active, String facingLabel);
        void onResult(boolean ok, boolean needsPermission, String jpegBase64, String facingLabel, String error);
    }

    private final Context context;
    private final AtomicBoolean busy = new AtomicBoolean(false);

    public CameraVisionController(Context context) {
        this.context = context.getApplicationContext();
    }

    public boolean isBusy() { return busy.get(); }

    public boolean hasCameraPermission() {
        return context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean isCameraVisionCommand(String text) {
        if (text == null || text.trim().isEmpty()) return false;
        String q = text.trim().toLowerCase(Locale.ROOT);
        String[] hints = {
                "batao tum kya dekh rahe ho", "tum kya dekh rahe ho", "kya dekh rahe ho",
                "camera se dekho", "camera se batao", "camere se dekho", "front camera",
                "what do you see", "what are you seeing", "look at this", "see with camera",
                "read this with camera", "ye kya hai dekh", "isme kya hai dekho",
                "सामने क्या है", "क्या देख रहे हो", "कैमरे से देखो", "कैमरा से देखो"
        };
        for (String h : hints) {
            if (q.contains(h)) return true;
        }
        return false;
    }

    public static boolean wantsFrontCamera(String text) {
        if (text == null) return false;
        String q = text.toLowerCase(Locale.ROOT);
        return q.contains("front") || q.contains("selfie") || q.contains("mujhe dekho")
                || q.contains("aage wala") || q.contains("फ्रंट") || q.contains("सेल्फी");
    }

    @SuppressLint("MissingPermission")
    public void captureSingleFrameAsync(boolean useFront, CaptureListener listener) {
        String facingLabel = useFront ? "front" : "rear";
        if (!hasCameraPermission()) {
            if (listener != null) listener.onResult(false, true, null, facingLabel, "Camera permission required.");
            return;
        }
        if (!busy.compareAndSet(false, true)) {
            if (listener != null) listener.onResult(false, false, null, facingLabel, "Camera already busy.");
            return;
        }

        if (listener != null) listener.onCameraState(true, facingLabel);

        new Thread(() -> {
            HandlerThread ht = new HandlerThread("TalimCamThread");
            ht.start();
            Handler handler = new Handler(ht.getLooper());
            CameraDevice camera = null;
            CameraCaptureSession session = null;
            ImageReader reader = null;
            AtomicReference<byte[]> jpegRef = new AtomicReference<>(null);
            AtomicReference<String> errRef = new AtomicReference<>("");
            CountDownLatch done = new CountDownLatch(1);

            try {
                CameraManager cm = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
                if (cm == null) throw new IllegalStateException("CameraManager unavailable");

                int targetFacing = useFront ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
                String chosenId = null;
                int sensorOrient = 90;
                for (String id : cm.getCameraIdList()) {
                    CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                    Integer f = cc.get(CameraCharacteristics.LENS_FACING);
                    if (f != null && f == targetFacing) {
                        chosenId = id;
                        Integer o = cc.get(CameraCharacteristics.SENSOR_ORIENTATION);
                        sensorOrient = o != null ? o : (useFront ? 270 : 90);
                        break;
                    }
                }
                if (chosenId == null) {
                    String[] all = cm.getCameraIdList();
                    if (all.length == 0) throw new IllegalStateException("No camera found on this device.");
                    chosenId = all[0];
                }

                reader = ImageReader.newInstance(1280, 720, ImageFormat.JPEG, 2);
                final ImageReader fReader = reader;
                fReader.setOnImageAvailableListener(r -> {
                    Image img = null;
                    try {
                        img = r.acquireLatestImage();
                        if (img != null) {
                            ByteBuffer buf = img.getPlanes()[0].getBuffer();
                            byte[] bytes = new byte[buf.remaining()];
                            buf.get(bytes);
                            jpegRef.compareAndSet(null, bytes);
                        }
                    } catch (Throwable t) {
                        errRef.compareAndSet("", t.getMessage());
                    } finally {
                        if (img != null) img.close();
                        done.countDown();
                    }
                }, handler);

                final CountDownLatch openLatch = new CountDownLatch(1);
                final AtomicReference<CameraDevice> devRef = new AtomicReference<>(null);
                cm.openCamera(chosenId, new CameraDevice.StateCallback() {
                    @Override public void onOpened(CameraDevice cd) { devRef.set(cd); openLatch.countDown(); }
                    @Override public void onDisconnected(CameraDevice cd) { cd.close(); errRef.compareAndSet("", "Camera disconnected"); openLatch.countDown(); done.countDown(); }
                    @Override public void onError(CameraDevice cd, int error) { cd.close(); errRef.compareAndSet("", "Camera error code " + error); openLatch.countDown(); done.countDown(); }
                }, handler);

                if (!openLatch.await(4, TimeUnit.SECONDS) || devRef.get() == null) {
                    throw new IllegalStateException(errRef.get().isEmpty() ? "Timed out opening camera." : errRef.get());
                }
                camera = devRef.get();

                final CountDownLatch sessLatch = new CountDownLatch(1);
                final AtomicReference<CameraCaptureSession> sessRef = new AtomicReference<>(null);
                final CameraDevice fCam = camera;
                fCam.createCaptureSession(Collections.singletonList(fReader.getSurface()), new CameraCaptureSession.StateCallback() {
                    @Override public void onConfigured(CameraCaptureSession s) { sessRef.set(s); sessLatch.countDown(); }
                    @Override public void onConfigureFailed(CameraCaptureSession s) { errRef.compareAndSet("", "Camera session configure failed"); sessLatch.countDown(); done.countDown(); }
                }, handler);

                if (!sessLatch.await(4, TimeUnit.SECONDS) || sessRef.get() == null) {
                    throw new IllegalStateException(errRef.get().isEmpty() ? "Timed out configuring camera." : errRef.get());
                }
                session = sessRef.get();

                CaptureRequest.Builder req = fCam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
                req.addTarget(fReader.getSurface());
                req.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                req.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                session.capture(req.build(), new CameraCaptureSession.CaptureCallback() {
                    @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult res) {}
                }, handler);

                done.await(5, TimeUnit.SECONDS);
                byte[] rawJpeg = jpegRef.get();
                if (rawJpeg == null || rawJpeg.length == 0) {
                    throw new IllegalStateException(errRef.get().isEmpty() ? "Could not capture camera frame." : errRef.get());
                }

                String b64 = downscaleAndRotateBase64(rawJpeg, sensorOrient, useFront);
                if (listener != null) listener.onResult(true, false, b64, facingLabel, "");
            } catch (Throwable t) {
                Log.w(TAG, "Single-frame capture failed: " + t.getMessage());
                if (listener != null) listener.onResult(false, false, null, facingLabel, t.getMessage());
            } finally {
                if (session != null) { try { session.close(); } catch (Throwable ignored) {} }
                if (camera != null) { try { camera.close(); } catch (Throwable ignored) {} }
                if (reader != null) { try { reader.close(); } catch (Throwable ignored) {} }
                ht.quitSafely();
                busy.set(false);
                if (listener != null) listener.onCameraState(false, facingLabel);
            }
        }, "TalimCamVisionJob").start();
    }

    private static String downscaleAndRotateBase64(byte[] raw, int sensorOrient, boolean mirror) {
        Bitmap orig = BitmapFactory.decodeByteArray(raw, 0, raw.length);
        if (orig == null) return Base64.encodeToString(raw, Base64.NO_WRAP);
        Matrix m = new Matrix();
        if (sensorOrient != 0) m.postRotate(sensorOrient);
        if (mirror) m.postScale(-1f, 1f);
        Bitmap rotated = Bitmap.createBitmap(orig, 0, 0, orig.getWidth(), orig.getHeight(), m, true);
        if (rotated != orig) orig.recycle();

        int w = rotated.getWidth(), h = rotated.getHeight();
        Bitmap outBmp = rotated;
        if (Math.max(w, h) > MAX_DIM) {
            float scale = MAX_DIM / (float) Math.max(w, h);
            outBmp = Bitmap.createScaledBitmap(rotated, Math.max(1, Math.round(w * scale)), Math.max(1, Math.round(h * scale)), true);
            rotated.recycle();
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        outBmp.compress(Bitmap.CompressFormat.JPEG, 72, baos);
        outBmp.recycle();
        return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
    }
}
