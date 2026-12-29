package com.talim.ai;

/**
 * Pure-Java honest action-verification manager (JDK 11, zero Android imports).
 * Prevents fake "verified=true" bugs caused by mismatched signature formats (fixed from v1.8.0)
 * and evaluates real before/after state signatures, package transitions, text readbacks,
 * and masked pixel-diff fallbacks.
 */
public final class ActionVerificationManager {
    public static final class VerificationReport {
        public final boolean verified;
        public final String evidence;

        public VerificationReport(boolean verified, String evidence) {
            this.verified = verified;
            this.evidence = evidence == null ? "" : evidence;
        }
    }

    private ActionVerificationManager() {}

    /** Verifies whether an action actually modified screen state (tree signature, package, or pixels). */
    public static VerificationReport verifyScreenTransition(
            String beforePkg, String afterPkg,
            String beforeStateSig, String afterStateSig,
            float[] beforePixels, float[] afterPixels
    ) {
        String bp = beforePkg == null ? "" : beforePkg;
        String ap = afterPkg == null ? "" : afterPkg;
        if (!bp.isEmpty() && !ap.isEmpty() && !bp.equals(ap)) {
            return new VerificationReport(true, "foreground_changed:" + bp + "->" + ap);
        }
        String bs = beforeStateSig == null ? "" : beforeStateSig;
        String as = afterStateSig == null ? "" : afterStateSig;
        if (!bs.isEmpty() && !as.isEmpty() && !bs.equals(as)) {
            return new VerificationReport(true, "tree_changed");
        }
        if (beforePixels != null && afterPixels != null && AimGridMath.pixelsMoved(beforePixels, afterPixels)) {
            return new VerificationReport(true, "pixels_moved");
        }
        return new VerificationReport(false, "screen_unchanged");
    }

    /** Verifies inserted/replaced/appended text honestly against editor readback. */
    public static VerificationReport verifyTextInsertion(String expected, String actual, boolean isAppend) {
        if (expected == null) return new VerificationReport(false, "null_expected");
        if (actual == null) return new VerificationReport(false, "no_readback");
        if (isAppend) {
            boolean ok = actual.endsWith(expected) || actual.contains(expected);
            return new VerificationReport(ok, ok ? "append_verified" : "append_mismatch");
        }
        boolean exact = actual.equals(expected);
        return new VerificationReport(exact, exact ? "text_exact_match" : "text_mismatch");
    }

    /** Prevents duplicate execution of identical commands inside a short debounce window. */
    public static boolean isDuplicateWithinWindow(
            String prevCmd, long prevAtMs, String newCmd, long nowMs, long windowMs
    ) {
        if (prevCmd == null || newCmd == null || prevAtMs <= 0L) return false;
        String a = prevCmd.trim().toLowerCase(java.util.Locale.ROOT);
        String b = newCmd.trim().toLowerCase(java.util.Locale.ROOT);
        return !a.isEmpty() && a.equals(b) && (nowMs - prevAtMs) >= 0L && (nowMs - prevAtMs) < Math.max(0L, windowMs);
    }
}
