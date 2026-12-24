package com.talim.ai;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.util.ArrayList;
import java.util.List;

/**
 * Fullscreen hardware-accelerated WebView host for Talim AI with native AndroidBridge,
 * runtime permissions, microphone WebRTC grant, and instant Gemini TLS warmup.
 */
public class MainActivity extends Activity {
    private static final int REQ_RUNTIME_PERMS = 1001;

    private WebView webView;
    private SecurePrefs prefs;
    private DeviceController device;
    private GeminiClient gemini;
    private VoiceController voice;
    private SupabaseSyncClient supabase;
    private ScreenAgentController agent;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().setStatusBarColor(Color.parseColor("#0C0608"));
        getWindow().setNavigationBarColor(Color.parseColor("#0C0608"));

        prefs = new SecurePrefs(this);
        device = new DeviceController(this);
        gemini = new GeminiClient(prefs);
        voice = new VoiceController(this, prefs);
        supabase = new SupabaseSyncClient(prefs);
        agent = new ScreenAgentController(gemini, device, prefs, supabase);

        // Pre-warm TLS 1.3 socket to Gemini API immediately for fastest first reply!
        gemini.warmUpAsync();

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
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, uri));
                    } catch (Throwable ignored) {}
                    return true;
                }
                return false;
            }
        });

        AndroidBridge bridge = new AndroidBridge(this, webView, prefs, device, gemini, agent, voice, supabase);
        webView.addJavascriptInterface(bridge, "AndroidBridge");

        setContentView(webView);
        webView.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) {
            webView.evaluateJavascript("if (window.refreshNativeStatus) window.refreshNativeStatus();", null);
        }
    }

    public void requestRuntimePermissions() {
        List<String> needed = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!needed.isEmpty()) {
            requestPermissions(needed.toArray(new String[0]), REQ_RUNTIME_PERMS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (webView != null) {
            webView.evaluateJavascript("if (window.refreshNativeStatus) window.refreshNativeStatus();", null);
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        if (agent != null) agent.stop();
        if (voice != null) voice.release();
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
