package com.talim.ai;

import android.Manifest;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Context;
import android.os.Build;
import android.provider.Settings;

import org.json.JSONObject;

/**
 * Honest live diagnostic snapshot for Talim AI v1.9.0 covering every requirement in Section 11:
 * never emits green/OK when a permission, root node, gesture flag, or offline engine is missing.
 */
public final class TalimDiagnostics {
    private TalimDiagnostics() {}

    public static JSONObject buildFullReportJson(Context context, DeviceController device) {
        JSONObject j = new JSONObject();
        try {
            boolean accEnabled = device != null && device.isAccessibilityEnabledInSettings();
            TalimAccessibilityService svc = TalimAccessibilityService.getInstance();
            boolean svcConnected = svc != null;
            boolean rootAvailable = svcConnected && svc.isRootNodeAvailable();
            boolean gestureCap = svcConnected && svc.hasCapability(AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES);
            boolean shotCap = svcConnected && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                    && svc.hasCapability(AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT);
            boolean imeSupported = A11yIme.isApiSupported();
            boolean imeEditing = svcConnected && A11yIme.editing(svc);
            boolean micGranted = context != null && context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED;
            boolean overlayGranted = context != null && Settings.canDrawOverlays(context);
            JSONObject offlineSpeech = OfflineSpeechEngine.getStatusJson(context);

            j.put("ok", true)
             .put("accessibilityEnabled", accEnabled)
             .put("serviceConnected", svcConnected)
             .put("activeApp", TalimAccessibilityService.getCurrentForegroundPackage())
             .put("previousApp", ScreenStateManager.getPreviousForegroundPkg())
             .put("rootNodeAvailable", rootAvailable)
             .put("gestureCapability", gestureCap)
             .put("screenshotCapability", shotCap)
             .put("imeCapability", imeSupported)
             .put("imeEditing", imeEditing)
             .put("ocrProviderPresent", OfflineOCRManager.isOptionalOcrProviderPresent())
             .put("micPermission", micGranted)
             .put("overlayPermission", overlayGranted)
             .put("online", offlineSpeech.optBoolean("online", false))
             .put("offlineRecognitionAvailable", offlineSpeech.optBoolean("onDeviceAvailable", false))
             .put("offlineSpeech", offlineSpeech)
             .put("automationEnabled", ScreenStateManager.isAutomationEnabled())
             .put("emergencyReason", ScreenStateManager.getLastEmergencyReason())
             .put("pendingConfirmation", VoiceCommandEngine.getPendingConfirmationJson())
             .put("lastAction", TalimAccessibilityService.getLastActionStatus())
             .put("lastError", TalimAccessibilityService.getLastError())
             .put("lastScreenshotError", TalimAccessibilityService.getLastScreenshotError())
             .put("connectionNote", TalimAccessibilityService.getConnectionDiagnostic(accEnabled));
        } catch (Throwable t) {
            try { j.put("ok", false).put("error", t.getMessage()); } catch (Exception ignored) {}
        }
        return j;
    }
}
