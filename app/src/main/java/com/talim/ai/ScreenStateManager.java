package com.talim.ai;

/**
 * Process-wide live state tracker for foreground app, previous app ("return to previous app"),
 * last screen snapshot signature, and the user-controlled Emergency Stop / automation switch.
 */
public final class ScreenStateManager {
    private static volatile boolean automationEnabled = true;
    private static volatile String currentForegroundPkg = "";
    private static volatile String previousForegroundPkg = "";
    private static volatile String lastKnownScreenSignature = "";
    private static volatile long lastStateChangeMs = 0L;
    private static volatile String lastEmergencyReason = "";

    private ScreenStateManager() {}

    public static boolean isAutomationEnabled() {
        return automationEnabled;
    }

    public static void setAutomationEnabled(boolean enabled, String reason) {
        automationEnabled = enabled;
        lastEmergencyReason = enabled ? "" : (reason == null || reason.isEmpty() ? "Automation paused by user" : reason);
        lastStateChangeMs = System.currentTimeMillis();
    }

    public static String getLastEmergencyReason() {
        return lastEmergencyReason;
    }

    public static synchronized void onForegroundAppChanged(String newPkg, String ownPkg) {
        if (newPkg == null || newPkg.trim().isEmpty()) return;
        String clean = newPkg.trim();
        if (ownPkg != null && clean.equals(ownPkg)) return;
        if (!clean.equals(currentForegroundPkg)) {
            if (!currentForegroundPkg.isEmpty()) {
                previousForegroundPkg = currentForegroundPkg;
            }
            currentForegroundPkg = clean;
            lastStateChangeMs = System.currentTimeMillis();
        }
    }

    public static void recordScreenSignature(String signature) {
        if (signature == null || signature.isEmpty()) return;
        if (!signature.equals(lastKnownScreenSignature)) {
            lastKnownScreenSignature = signature;
            lastStateChangeMs = System.currentTimeMillis();
        }
    }

    public static String getCurrentForegroundPkg() { return currentForegroundPkg; }
    public static String getPreviousForegroundPkg() { return previousForegroundPkg; }
    public static String getLastKnownScreenSignature() { return lastKnownScreenSignature; }
    public static long getLastStateChangeMs() { return lastStateChangeMs; }
}
