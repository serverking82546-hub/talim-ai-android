package com.talim.ai;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.InputMethod;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.SurroundingText;

/**
 * Zero-setup native typing channel on Android 13+ (API 33+) via AccessibilityService.getInputMethod().
 * Requires flagInputMethodEditor in accessibility_service_config.xml.
 *
 * Uses the focused editor's own AccessibilityInputConnection without switching the user's keyboard
 * or leaking text via clipboard broadcasts, and verifies committed text directly via
 * getSurroundingText(). Falls back safely (returning null/false) on API < 33 or detached editors.
 *
 * Architecture inspired by Andee / jarvis-ai-82546/Talim (see THIRD_PARTY_NOTICES.md).
 */
public final class A11yIme {
    public static final String VIA = "a11y_ime";
    private static final String TAG = "TalimA11yIme";

    private static final int MAX_READ = 8192;
    private static final long READBACK_BUDGET_MS = 600L;
    private static final long READBACK_POLL_MS = 60L;
    private static final long SESSION_WAIT_MS = 400L;
    private static final long SESSION_POLL_MS = 50L;

    private A11yIme() {}

    public static boolean isApiSupported() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU;
    }

    /** Appends text to the focused editor without wiping existing content, with readback verification. */
    public static String append(AccessibilityService service, String text) {
        if (service == null || text == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null;
        InputMethod.AccessibilityInputConnection conn = awaitConnection(service);
        if (conn == null) return null;
        try {
            SurroundingText st = conn.getSurroundingText(MAX_READ, MAX_READ, 0);
            if (st != null && st.getText() != null) {
                int endPos = st.getOffset() + st.getText().length();
                conn.setSelection(endPos, endPos);
            }
            conn.commitText(text, 1, null);
        } catch (Throwable t) {
            Log.w(TAG, "append commitText failed: " + t.getMessage());
            return null;
        }
        try { Thread.sleep(READBACK_POLL_MS); } catch (InterruptedException ignored) { return null; }
        return read(conn);
    }

    /** Clears the focused editor buffer and returns remaining text (null if channel unavailable). */
    public static String clearField(AccessibilityService service) {
        if (service == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null;
        InputMethod.AccessibilityInputConnection conn = awaitConnection(service);
        if (conn == null) return null;
        clear(conn);
        try { Thread.sleep(READBACK_POLL_MS); } catch (InterruptedException ignored) { return null; }
        return read(conn);
    }

    /** Selects all text in the focused editor via AccessibilityInputConnection. */
    public static boolean selectAll(AccessibilityService service) {
        if (service == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false;
        InputMethod.AccessibilityInputConnection conn = connection(service);
        if (conn == null) return false;
        try {
            SurroundingText st = conn.getSurroundingText(MAX_READ, MAX_READ, 0);
            if (st == null || st.getText() == null) return false;
            int offset = Math.max(0, st.getOffset());
            conn.setSelection(offset, offset + st.getText().length());
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Deletes current selection, or one character before cursor if nothing selected. */
    public static boolean deleteSelectionOrBack(AccessibilityService service) {
        if (service == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false;
        InputMethod.AccessibilityInputConnection conn = connection(service);
        if (conn == null) return false;
        try {
            SurroundingText st = conn.getSurroundingText(MAX_READ, MAX_READ, 0);
            if (st != null && st.getSelectionStart() >= 0 && st.getSelectionEnd() > st.getSelectionStart()) {
                conn.commitText("", 1, null);
                return true;
            }
            conn.deleteSurroundingText(1, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Inserts a newline character cleanly into multiline editors. */
    public static boolean insertNewline(AccessibilityService service) {
        if (service == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false;
        InputMethod.AccessibilityInputConnection conn = connection(service);
        if (conn == null) return false;
        try {
            conn.commitText("\n", 1, null);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Reads the focused editor's current text directly without relying on the Accessibility tree. */
    public static String readCurrentText(AccessibilityService service) {
        if (service == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null;
        InputMethod.AccessibilityInputConnection conn = connection(service);
        if (conn == null) return null;
        return read(conn);
    }

    /**
     * Replaces the focused editor's content with {@code text} and reads back the editor buffer.
     *
     * @return {@code null} when the channel is unavailable and nothing was typed (caller may fall back);
     *         a non-null string equal to {@code text} on verified success; or a non-null differing string
     *         when text was committed but the editor buffer disagrees (caller MUST NOT double-type).
     */
    public static String replace(AccessibilityService service, String text) {
        if (service == null || text == null) return null;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null;

        InputMethod.AccessibilityInputConnection conn = awaitConnection(service);
        if (conn == null) return null;

        clear(conn);
        try {
            conn.commitText(text, 1, null);
        } catch (Throwable t) {
            Log.w(TAG, "commitText failed: " + t.getMessage());
            return null;
        }

        String got = "";
        long deadline = SystemClock.uptimeMillis() + READBACK_BUDGET_MS;
        do {
            try {
                Thread.sleep(READBACK_POLL_MS);
            } catch (InterruptedException ignored) {
                return null;
            }
            String readBack = read(conn);
            if (readBack == null) return null;
            got = readBack;
            if (got.equals(text)) break;
        } while (SystemClock.uptimeMillis() < deadline);
        return got;
    }

    /**
     * Fires the focused editor's declared IME action (Search / Send / Next / Done).
     * Respects IME_FLAG_NO_ENTER_ACTION so comment boxes that send only from a button return false.
     */
    public static boolean editorAction(AccessibilityService service) {
        if (service == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false;
        InputMethod.AccessibilityInputConnection conn = connection(service);
        if (conn == null) return false;
        EditorInfo info = getEditorInfo(service);
        if (info == null) return false;

        int action = info.actionId != 0 ? info.actionId : (info.imeOptions & EditorInfo.IME_MASK_ACTION);
        if (action == 0 || action == EditorInfo.IME_ACTION_NONE) return false;
        if (info.actionId == 0 && (info.imeOptions & EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0) return false;
        try {
            conn.performEditorAction(action);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "performEditorAction failed: " + t.getMessage());
            return false;
        }
    }

    /** An editor is focused and bound to our input connection right now. */
    public static boolean editing(AccessibilityService service) {
        return connection(service) != null;
    }

    /** True when the focused editor sets IME_FLAG_NO_ENTER_ACTION with no custom actionId. */
    public static boolean sendsOnlyFromButton(AccessibilityService service) {
        if (service == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false;
        if (connection(service) == null) return false;
        EditorInfo info = getEditorInfo(service);
        if (info == null) return false;
        return info.actionId == 0 && (info.imeOptions & EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0;
    }

    private static EditorInfo getEditorInfo(AccessibilityService service) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null;
        try {
            InputMethod im = service.getInputMethod();
            return im != null ? im.getCurrentInputEditorInfo() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static InputMethod.AccessibilityInputConnection awaitConnection(AccessibilityService service) {
        long deadline = SystemClock.uptimeMillis() + SESSION_WAIT_MS;
        while (true) {
            InputMethod.AccessibilityInputConnection conn = connection(service);
            if (conn != null) return conn;
            if (SystemClock.uptimeMillis() >= deadline) return null;
            try {
                Thread.sleep(SESSION_POLL_MS);
            } catch (InterruptedException ignored) {
                return null;
            }
        }
    }

    private static InputMethod.AccessibilityInputConnection connection(AccessibilityService service) {
        if (service == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null;
        try {
            InputMethod im = service.getInputMethod();
            if (im == null || !im.getCurrentInputStarted()) return null;
            return im.getCurrentInputConnection();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void clear(InputMethod.AccessibilityInputConnection conn) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return;
        try {
            SurroundingText st = conn.getSurroundingText(MAX_READ, MAX_READ, 0);
            if (st == null || st.getText() == null) return;
            String txt = st.getText().toString();
            if (txt.isEmpty()) return;
            int start = st.getSelectionStart();
            int end = st.getSelectionEnd();
            if (start >= 0 && end >= 0 && end >= start && end <= txt.length()) {
                conn.deleteSurroundingText(start, txt.length() - end);
            } else {
                int offset = Math.max(0, st.getOffset());
                conn.setSelection(offset, offset + txt.length());
            }
        } catch (Throwable ignored) {}
    }

    private static String read(InputMethod.AccessibilityInputConnection conn) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null;
        try {
            SurroundingText st = conn.getSurroundingText(MAX_READ, MAX_READ, 0);
            if (st == null) return null;
            CharSequence cs = st.getText();
            return cs != null ? cs.toString() : "";
        } catch (Throwable ignored) {
            return null;
        }
    }
}
