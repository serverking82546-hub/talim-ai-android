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
 * Fullscreen hardware-accelerated WebView host for Talim AI v1.4.0:
 * - Local-First storage + Google Sign-In & Drive appDataFolder backup/restore (OAuth 2.0 PKCE)
 * - Manual JSON Export/Import via Android Storage Access Framework (ACTION_CREATE_DOCUMENT / ACTION_OPEN_DOCUMENT)
 * - Gallery Profile Photo Picker (ACTION_OPEN_DOCUMENT -> square crop -> app-private filesDir/profile/avatar.jpg)
 * - Camera single-frame vision + permanent-denial detection
 * - "Talim" wake-word continuous session listener relayed to WebView
 */
public class MainActivity extends Activity {
    private static final int REQ_RUNTIME_PERMS = 1001;
    private static final int REQ_CAMERA_PERM = 1002;
    private static final int REQ_PICK_AVATAR = 1003;
    private static final int REQ_EXPORT_BACKUP = 1004;
    private static final int REQ_IMPORT_BACKUP = 1005;

    private WebView webView;
    private SecurePrefs prefs;
    private DeviceController device;
    private GeminiClient gemini;
    private VoicePackManager voicePack;
    private VoiceController voice;
    private CameraVisionController cameraVision;
    private DriveBackupManager drive;
    private FirebaseCloudAuthManager cloudAuth;
    private ScreenAgentController agent;
    private DiagnosticEngine diagnostics;

    private Uri pendingOAuthUri;
    private Uri pendingCloudAuthUri;
    private String currentUiScreen = "";
    private String pendingExportJson;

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
        drive = new DriveBackupManager(this, prefs);
        cloudAuth = new FirebaseCloudAuthManager(this, prefs);
        agent = new ScreenAgentController(gemini, device, prefs, drive);
        diagnostics = new DiagnosticEngine(prefs, device, drive, voice, voicePack);
        OfflineCommandBrain.ensureSeeded(this);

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
                runOnUiThread(() -> {
                    List<String> allowed = new ArrayList<>();
                    for (String res : request.getResources()) {
                        if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(res)
                                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                            allowed.add(res);
                        } else if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(res)
                                && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                            allowed.add(res);
                        }
                    }
                    if (!allowed.isEmpty()) request.grant(allowed.toArray(new String[0]));
                    else request.deny();
                });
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
                this, webView, prefs, device, gemini, agent, voice, voicePack, cameraVision, drive, cloudAuth, diagnostics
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
            // Android 13+ privacy-preserving Photo Picker (zero storage permission needed!)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                try {
                    Intent pick = new Intent(android.provider.MediaStore.ACTION_PICK_IMAGES);
                    pick.setType("image/*");
                    startActivityForResult(pick, REQ_PICK_AVATAR);
                    return;
                } catch (Throwable ignored) {}
            }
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

    public void launchExportBackup(String jsonPayload) {
        pendingExportJson = jsonPayload == null ? "" : jsonPayload;
        runOnUiThread(() -> {
            try {
                String date = new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(new java.util.Date());
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("application/json");
                i.putExtra(Intent.EXTRA_TITLE, "talim-ai-backup-" + date + ".json");
                startActivityForResult(i, REQ_EXPORT_BACKUP);
            } catch (Throwable t) {
                emitBackupFileEvent("export", false, "", "Export unavailable: " + t.getMessage());
            }
        });
    }

    public void launchImportBackup() {
        runOnUiThread(() -> {
            try {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("application/json");
                i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/json", "text/plain", "application/octet-stream"});
                startActivityForResult(i, REQ_IMPORT_BACKUP);
            } catch (Throwable t) {
                try {
                    Intent fb = new Intent(Intent.ACTION_GET_CONTENT).setType("*/*");
                    startActivityForResult(fb, REQ_IMPORT_BACKUP);
                } catch (Throwable t2) {
                    emitBackupFileEvent("import", false, "", "Import unavailable: " + t2.getMessage());
                }
            }
        });
    }

    private void emitBackupFileEvent(String type, boolean ok, String payload, String message) {
        try {
            JSONObject obj = new JSONObject().put("type", type).put("ok", ok).put("message", message == null ? "" : message);
            if (payload != null && !payload.isEmpty()) obj.put("payload", payload);
            String json = obj.toString();
            runOnUiThread(() -> {
                if (webView != null) webView.evaluateJavascript("if (window.onNativeBackupFileEvent) window.onNativeBackupFileEvent(" + json + ");", null);
            });
        } catch (Exception ignored) {}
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
        } else if (requestCode == REQ_EXPORT_BACKUP) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                emitBackupFileEvent("export", false, "", "Export cancelled.");
                return;
            }
            final Uri uri = data.getData();
            final String content = pendingExportJson == null ? "" : pendingExportJson;
            pendingExportJson = null;
            new Thread(() -> {
                try (java.io.OutputStream os = getContentResolver().openOutputStream(uri, "wt")) {
                    if (os == null) throw new IllegalStateException("Could not open target file.");
                    byte[] bytes = content.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    os.write(bytes);
                    os.flush();
                    emitBackupFileEvent("export", true, "", "Backup exported (" + bytes.length + " bytes).");
                } catch (Throwable t) {
                    emitBackupFileEvent("export", false, "", "Export failed: " + t.getMessage());
                }
            }, "TalimExportBackup").start();
        } else if (requestCode == REQ_IMPORT_BACKUP) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                emitBackupFileEvent("import", false, "", "Import cancelled.");
                return;
            }
            final Uri uri = data.getData();
            new Thread(() -> {
                try (InputStream is = getContentResolver().openInputStream(uri)) {
                    if (is == null) throw new IllegalStateException("Could not read selected file.");
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = is.read(buf)) != -1) baos.write(buf, 0, n);
                    String raw = new String(baos.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
                    new JSONObject(raw); // validate JSON syntax before emitting
                    emitBackupFileEvent("import", true, raw, "Backup file loaded.");
                } catch (Throwable t) {
                    emitBackupFileEvent("import", false, "", "Invalid JSON backup: " + t.getMessage());
                }
            }, "TalimImportBackup").start();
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
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            prefs.putBoolean(SecurePrefs.K_MIC_PERM_REQUESTED, true);
            needed.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) needed.add(Manifest.permission.POST_NOTIFICATIONS);
        if (!needed.isEmpty()) requestPermissions(needed.toArray(new String[0]), REQ_RUNTIME_PERMS);
    }

    public boolean requestMicPermissionOrOpenSettings() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) return true;
        boolean askedBefore = prefs.getBoolean(SecurePrefs.K_MIC_PERM_REQUESTED, false);
        if (askedBefore && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            device.openAppSettings();
            return false;
        }
        prefs.putBoolean(SecurePrefs.K_MIC_PERM_REQUESTED, true);
        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RUNTIME_PERMS);
        return false;
    }

    public JSONObject getMicPermissionStatusJson() {
        JSONObject j = new JSONObject();
        try {
            boolean granted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
            boolean askedBefore = prefs.getBoolean(SecurePrefs.K_MIC_PERM_REQUESTED, false);
            boolean rationale = !granted && shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO);
            boolean permanentlyDenied = !granted && askedBefore && !rationale;
            boolean micHardware = getPackageManager().hasSystemFeature(PackageManager.FEATURE_MICROPHONE);
            boolean srAvailable = android.speech.SpeechRecognizer.isRecognitionAvailable(this);
            j.put("granted", granted)
             .put("permanentlyDenied", permanentlyDenied)
             .put("micHardware", micHardware)
             .put("speechRecognizerAvailable", srAvailable)
             .put("available", micHardware || srAvailable)
             .put("message", granted
                     ? (srAvailable ? "Microphone granted & speech recognizer ready." : "Microphone granted, but Speech Recognition service unavailable.")
                     : (permanentlyDenied
                         ? "Microphone permanently denied — open App Settings to enable it."
                         : "Microphone permission required for voice commands and live voice sessions."));
        } catch (Exception ignored) {}
        return j;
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
    // GOOGLE OAUTH 2.0 PKCE DEEP-LINK (com.talim.ai:/oauth2redirect)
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
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase();
        String path = uri.getPath() == null ? "" : uri.getPath();
        if ("com.talim.ai".equals(scheme) && "auth".equals(host) && path.startsWith("/callback")) {
            pendingCloudAuthUri = uri;
            return true;
        }
        if ("com.talim.ai".equals(scheme) && (path.startsWith("/oauth2redirect") || "oauth2redirect".equals(host))) {
            pendingOAuthUri = uri;
            return true;
        }
        return false;
    }

    private void processPendingOAuthIfAny() {
        Uri fbUri = pendingCloudAuthUri;
        if (fbUri != null) {
            pendingCloudAuthUri = null;
            new Thread(() -> {
                JSONObject authRes;
                try {
                    authRes = cloudAuth.handleCallback(fbUri);
                } catch (Throwable t) {
                    authRes = new JSONObject();
                    try { authRes.put("ok", false).put("error", "Cloud sign-in callback failed: " + t.getMessage()); }
                    catch (Exception ignored) {}
                }
                final JSONObject finalRes = authRes;
                runOnUiThread(() -> {
                    if (webView != null) {
                        webView.evaluateJavascript("if (window.onNativeFirebaseAuthEvent) window.onNativeFirebaseAuthEvent(" + finalRes + ");", null);
                        webView.evaluateJavascript("if (window.onNativeFirebaseAuthStatus) window.onNativeFirebaseAuthStatus(" + cloudAuth.getStatusJson() + ");", null);
                    }
                });
                if (finalRes.optBoolean("ok", false)) {
                    try {
                        JSONObject restored = cloudAuth.restoreBackupFromFirestore();
                        runOnUiThread(() -> {
                            if (webView != null) {
                                webView.evaluateJavascript("if (window.onNativeFirebaseRestoreResult) window.onNativeFirebaseRestoreResult(" + restored + ");", null);
                                webView.evaluateJavascript("if (window.onNativeFirebaseAuthStatus) window.onNativeFirebaseAuthStatus(" + cloudAuth.getStatusJson() + ");", null);
                            }
                        });
                    } catch (Throwable ignored) {}
                }
            }, "TalimCloudAuthCallback").start();
        }

        Uri uri = pendingOAuthUri;
        if (uri == null) return;
        pendingOAuthUri = null;
        new Thread(() -> {
            JSONObject authRes;
            try {
                authRes = drive.handleOAuthCallback(uri);
                if (authRes.optBoolean("ok", false)) {
                    prefs.putBoolean(SecurePrefs.K_ONBOARD_GOOGLE_DONE, true);
                }
            } catch (Throwable t) {
                authRes = new JSONObject();
                try {
                    authRes.put("ok", false).put("error", "Google sign-in callback failed: " + t.getMessage());
                } catch (Exception ignored) {}
            }
            final JSONObject result = authRes;
            runOnUiThread(() -> {
                if (webView != null) {
                    webView.evaluateJavascript("if (window.onNativeGoogleAuthEvent) window.onNativeGoogleAuthEvent(" + result + ");", null);
                }
            });
            if (result.optBoolean("ok", false)) {
                try {
                    JSONObject restored = drive.restoreBackupFromDrive();
                    restored.put("fromLogin", true);
                    restored.put("autoOnlyIfEmpty", false);
                    runOnUiThread(() -> {
                        if (webView != null) {
                            webView.evaluateJavascript("if (window.onNativeDriveRestoreResult) window.onNativeDriveRestoreResult(" + restored + ");", null);
                            webView.evaluateJavascript("if (window.onNativeDriveStatus) window.onNativeDriveStatus(" + drive.getStatusJson() + ");", null);
                        }
                    });
                } catch (Throwable t) {
                    JSONObject restoreError = new JSONObject();
                    try {
                        restoreError.put("ok", false)
                                .put("error", "Signed in, but Drive restore failed: " + t.getMessage())
                                .put("fromLogin", true)
                                .put("autoOnlyIfEmpty", false);
                    } catch (Exception ignored) {}
                    runOnUiThread(() -> {
                        if (webView != null) {
                            webView.evaluateJavascript("if (window.onNativeDriveRestoreResult) window.onNativeDriveRestoreResult(" + restoreError + ");", null);
                            webView.evaluateJavascript("if (window.onNativeDriveStatus) window.onNativeDriveStatus(" + drive.getStatusJson() + ");", null);
                        }
                    });
                }
            }
        }, "TalimOAuthCallback").start();
    }

    private void refreshSessionAndQueueAsync() {
        if (cloudAuth != null && cloudAuth.isSignedIn()) {
            new Thread(() -> {
                cloudAuth.ensureValidIdToken();
                final JSONObject status = cloudAuth.getStatusJson();
                runOnUiThread(() -> {
                    if (webView != null) {
                        webView.evaluateJavascript("if (window.onNativeFirebaseAuthStatus) window.onNativeFirebaseAuthStatus(" + status + ");", null);
                    }
                });
            }, "TalimFbRefresh").start();
        }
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

    public void setCurrentUiScreen(String screenId) {
        currentUiScreen = screenId == null ? "" : screenId;
    }

    @Override public void onBackPressed() {
        // Required Sign-Up/Sign-In gate cannot be bypassed with Back
        if ("screen-auth".equals(currentUiScreen)) {
            moveTaskToBack(true);
            return;
        }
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
