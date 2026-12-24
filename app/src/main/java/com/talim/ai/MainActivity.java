package com.talim.ai;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Base64;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Fullscreen hardware-accelerated WebView host for Talim AI v1.3.0:
 * - Gallery Profile Photo Picker (ACTION_OPEN_DOCUMENT -> square crop -> app-private filesDir/profile/avatar.jpg)
 * - Camera single-frame vision + permanent-denial detection
 * - "Talim" wake-word continuous session listener relayed to WebView
 * - Optional Google/Gmail OAuth PKCE deep-link handler (never required for API-key-only mode!)
 */
public class MainActivity extends Activity {
    private static final int REQ_RUNTIME_PERMS = 1001;
    private static final int REQ_CAMERA_PERM = 1002;
    private static final int REQ_PICK_AVATAR = 1003;

    private WebView webView;
    private SecurePrefs prefs;
    private DeviceController device;
    private GeminiClient gemini;
    private VoicePackManager voicePack;
    private VoiceController voice;
    private CameraVisionController cameraVision;
    private SupabaseSyncClient supabase;
    private ScreenAgentController agent;
    private DiagnosticEngine diagnostics;

    private Uri pendingOAuthUri;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().setStatusBarColor(Color.parseColor("#0C0608"));
        getWindow().setNavigationBarColor(Color.parseColor("#0C0608"));

        prefs = new SecurePrefs(this);
        device = new DeviceController(this);
        gemini = new GeminiClient(prefs);
        voicePack = new VoicePackManager(this, prefs);
        voice = new VoiceController(this, prefs, voicePack);
        cameraVision = new CameraVisionController(this);
        supabase = new SupabaseSyncClient(prefs);
        agent = new ScreenAgentController(gemini, device, prefs, supabase);
        diagnostics = new DiagnosticEngine(prefs, device, supabase, voice, voicePack);

        gemini.warmUpAsync();
        captureOAuthIntent(getIntent());

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#0C0608"));

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> request.grant(request.getResources()));
            }
        });

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
                if (scheme.equals("http") || scheme.equals("https") || scheme.equals("tel") || scheme.equals("mailto")) {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, uri)); } catch (Throwable ignored) {}
                    return true;
                }
                return false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                processPendingOAuthIfAny();
                refreshSessionAndQueueAsync();
            }
        });

        voice.setPlaybackStateListener(stateJson -> runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript("if (window.onNativePlaybackState) window.onNativePlaybackState(" + stateJson.toString() + ");", null);
            }
        }));

        voice.setSessionCommandListener(new VoiceController.SessionCommandListener() {
            @Override public void onWakeStateChanged(String sessionState, boolean wakeEnabled) {
                try {
                    String json = new JSONObject().put("type", "state")
                            .put("sessionState", sessionState).put("wakeEnabled", wakeEnabled).toString();
                    runOnUiThread(() -> {
                        if (webView != null) webView.evaluateJavascript("if (window.onNativeWakeEvent) window.onNativeWakeEvent(" + json + ");", null);
                    });
                } catch (Exception ignored) {}
            }
            @Override public void onCommandReady(String commandText, boolean fromWakeInline) {
                try {
                    String json = new JSONObject().put("type", "command")
                            .put("text", commandText).put("fromWakeInline", fromWakeInline).toString();
                    runOnUiThread(() -> {
                        if (webView != null) webView.evaluateJavascript("if (window.onNativeWakeEvent) window.onNativeWakeEvent(" + json + ");", null);
                    });
                } catch (Exception ignored) {}
            }
            @Override public void onDismissed() {
                runOnUiThread(() -> {
                    if (webView != null) webView.evaluateJavascript("if (window.onNativeWakeEvent) window.onNativeWakeEvent({\"type\":\"dismissed\"});", null);
                });
            }
        });

        AndroidBridge bridge = new AndroidBridge(
                this, webView, prefs, device, gemini, agent, voice, voicePack, cameraVision, supabase, diagnostics
        );
        webView.addJavascriptInterface(bridge, "AndroidBridge");

        setContentView(webView);
        webView.loadUrl("file:///android_asset/index.html");
    }

    // -------------------------------------------------------------------------
    // GALLERY PROFILE PHOTO PICKER (APP-PRIVATE SQUARE CROP)
    // -------------------------------------------------------------------------

    public File getAvatarFile() {
        File dir = new File(getFilesDir(), "profile");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, "avatar.jpg");
    }

    public void launchGalleryPicker() {
        runOnUiThread(() -> {
            try {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("image/*");
                startActivityForResult(i, REQ_PICK_AVATAR);
            } catch (Throwable t) {
                try {
                    Intent fallback = new Intent(Intent.ACTION_GET_CONTENT).setType("image/*");
                    startActivityForResult(fallback, REQ_PICK_AVATAR);
                } catch (Throwable t2) {
                    emitAvatarEvent(false, "", "Gallery unavailable: " + t2.getMessage());
                }
            }
        });
    }

    public String getProfilePhotoDataUrl() {
        File f = getAvatarFile();
        if (!f.exists() || f.length() == 0) return "";
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] data = new byte[(int) f.length()];
            int off = 0;
            while (off < data.length) {
                int r = fis.read(data, off, data.length - off);
                if (r < 0) break;
                off += r;
            }
            return "data:image/jpeg;base64," + Base64.encodeToString(data, Base64.NO_WRAP);
        } catch (Throwable ignored) {
            return "";
        }
    }

    public boolean removeProfilePhoto() {
        File f = getAvatarFile();
        return !f.exists() || f.delete();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_AVATAR) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                emitAvatarEvent(false, "", "No photo selected.");
                return;
            }
            Uri uri = data.getData();
            new Thread(() -> saveCroppedAvatar(uri), "TalimAvatarCrop").start();
        }
    }

    private void saveCroppedAvatar(Uri uri) {
        try {
            // Read bounds first
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (InputStream is = getContentResolver().openInputStream(uri)) {
                BitmapFactory.decodeStream(is, null, bounds);
            }
            int sample = 1;
            int maxSrc = Math.max(bounds.outWidth, bounds.outHeight);
            while (maxSrc / sample > 1024) sample *= 2;

            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            Bitmap decoded;
            try (InputStream is = getContentResolver().openInputStream(uri)) {
                decoded = BitmapFactory.decodeStream(is, null, opts);
            }
            if (decoded == null) throw new IllegalStateException("Could not decode image.");

            // EXIF rotation handling
            int rotation = 0;
            try (InputStream is = getContentResolver().openInputStream(uri)) {
                ExifInterface exif = new ExifInterface(is);
                int o = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
                if (o == ExifInterface.ORIENTATION_ROTATE_90) rotation = 90;
                else if (o == ExifInterface.ORIENTATION_ROTATE_180) rotation = 180;
                else if (o == ExifInterface.ORIENTATION_ROTATE_270) rotation = 270;
            } catch (Throwable ignored) {}

            Bitmap oriented = decoded;
            if (rotation != 0) {
                Matrix m = new Matrix();
                m.postRotate(rotation);
                oriented = Bitmap.createBitmap(decoded, 0, 0, decoded.getWidth(), decoded.getHeight(), m, true);
                if (oriented != decoded) decoded.recycle();
            }

            // Center square crop + scale to 384x384
            int size = Math.min(oriented.getWidth(), oriented.getHeight());
            int x = (oriented.getWidth() - size) / 2;
            int y = (oriented.getHeight() - size) / 2;
            Bitmap sq = Bitmap.createBitmap(oriented, x, y, size, size);
            if (sq != oriented) oriented.recycle();
            Bitmap scaled = Bitmap.createScaledBitmap(sq, 384, 384, true);
            if (scaled != sq) sq.recycle();

            File out = getAvatarFile();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            scaled.compress(Bitmap.CompressFormat.JPEG, 86, baos);
            scaled.recycle();
            try (FileOutputStream fos = new FileOutputStream(out)) {
                fos.write(baos.toByteArray());
            }
            String dataUrl = "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
            emitAvatarEvent(true, dataUrl, "Profile photo updated!");
        } catch (Throwable t) {
            emitAvatarEvent(false, "", "Failed to load image: " + t.getMessage());
        }
    }

    private void emitAvatarEvent(boolean ok, String dataUrl, String message) {
        try {
            String json = new JSONObject().put("ok", ok).put("dataUrl", dataUrl).put("message", message).toString();
            runOnUiThread(() -> {
                if (webView != null) webView.evaluateJavascript("if (window.onNativeProfilePhoto) window.onNativeProfilePhoto(" + json + ");", null);
            });
        } catch (Exception ignored) {}
    }

    // -------------------------------------------------------------------------
    // RUNTIME PERMISSIONS (MIC, NOTIFICATIONS, CAMERA WITH PERMANENT-DENIAL HINT)
    // -------------------------------------------------------------------------

    public void requestRuntimePermissions() {
        List<String> needed = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) needed.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) needed.add(Manifest.permission.POST_NOTIFICATIONS);
        if (!needed.isEmpty()) requestPermissions(needed.toArray(new String[0]), REQ_RUNTIME_PERMS);
    }

    public boolean requestCameraPermissionOrOpenSettings() {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) return true;
        boolean askedBefore = prefs.getBoolean(SecurePrefs.K_CAMERA_PERM_REQUESTED, false);
        if (askedBefore && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            device.openAppSettings();
            return false;
        }
        prefs.putBoolean(SecurePrefs.K_CAMERA_PERM_REQUESTED, true);
        requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA_PERM);
        return false;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (webView != null) {
            webView.evaluateJavascript(
                    "if (window.refreshNativeStatus) window.refreshNativeStatus();"
                            + "if (window.onNativeAutoRescan) window.onNativeAutoRescan('permission');",
                    null
            );
        }
    }

    // -------------------------------------------------------------------------
    // OPTIONAL GOOGLE OAUTH PKCE DEEP-LINK (ONLY IF USER CONFIGURES SUPABASE)
    // -------------------------------------------------------------------------

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (captureOAuthIntent(intent)) processPendingOAuthIfAny();
    }

    private boolean captureOAuthIntent(Intent intent) {
        if (intent == null || intent.getData() == null) return false;
        Uri uri = intent.getData();
        if ("com.talim.ai".equalsIgnoreCase(uri.getScheme()) && "auth".equalsIgnoreCase(uri.getHost())) {
            pendingOAuthUri = uri;
            return true;
        }
        return false;
    }

    private void processPendingOAuthIfAny() {
        Uri uri = pendingOAuthUri;
        if (uri == null) return;
        pendingOAuthUri = null;
        new Thread(() -> {
            JSONObject authRes = supabase.handleOAuthCallback(uri);
            runOnUiThread(() -> {
                if (webView != null) webView.evaluateJavascript("if (window.onNativeAuthEvent) window.onNativeAuthEvent(" + authRes.toString() + ");", null);
            });
            if (authRes.optBoolean("ok", false)) {
                supabase.flushPendingQueue();
                JSONObject restored = supabase.restoreAllFromCloud();
                runOnUiThread(() -> {
                    if (webView != null) webView.evaluateJavascript("if (window.onNativeCloudRestored) window.onNativeCloudRestored(" + restored.toString() + ");", null);
                });
            }
        }, "TalimOAuthCallback").start();
    }

    private void refreshSessionAndQueueAsync() {
        if (!supabase.isConfigured()) return;
        new Thread(() -> {
            JSONObject ref = supabase.refreshSessionIfNeeded(false);
            if (supabase.isConfiguredWithSession()) {
                supabase.flushPendingQueue();
                runOnUiThread(() -> {
                    if (webView != null) webView.evaluateJavascript("if (window.onNativeAuthEvent) window.onNativeAuthEvent(" + ref.toString() + ");", null);
                });
            }
        }, "TalimBootAuth").start();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) {
            webView.evaluateJavascript(
                    "if (window.refreshNativeStatus) window.refreshNativeStatus();"
                            + "if (window.onNativeAutoRescan) window.onNativeAutoRescan('resume');",
                    null
            );
        }
        refreshSessionAndQueueAsync();
    }

    @Override public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (agent != null) agent.stop();
        if (voice != null) voice.release();
        if (webView != null) { webView.destroy(); webView = null; }
        super.onDestroy();
    }
}
