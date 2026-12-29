package com.talim.ai;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Intent;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;

/**
 * Reads incoming notifications (WhatsApp, SMS, Telegram, etc.) into a small
 * in-memory ring buffer and supports replying directly via RemoteInput when instructed.
 */
public class TalimNotificationListener extends NotificationListenerService {
    private static final String TAG = "TalimNotifListener";
    private static final int MAX_ITEMS = 25;

    public static class NotifItem {
        public final String key;
        public final String packageName;
        public final String title;
        public final String text;
        public final long timeMs;
        public final Notification.Action replyAction;
        public final RemoteInput remoteInput;

        NotifItem(String key, String pkg, String title, String text, long timeMs,
                  Notification.Action replyAction, RemoteInput remoteInput) {
            this.key = key;
            this.packageName = pkg;
            this.title = title;
            this.text = text;
            this.timeMs = timeMs;
            this.replyAction = replyAction;
            this.remoteInput = remoteInput;
        }
    }

    private static volatile TalimNotificationListener instance;
    private static final LinkedList<NotifItem> RECENT = new LinkedList<>();

    public static boolean isConnected() {
        return instance != null;
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        instance = this;
    }

    @Override
    public void onListenerDisconnected() {
        super.onListenerDisconnected();
        if (instance == this) instance = null;
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null || sbn.getNotification() == null) return;
        String pkg = sbn.getPackageName();
        if (pkg == null || pkg.equals(getPackageName())) return;
        // Skip ongoing system status bars
        if ((sbn.getNotification().flags & Notification.FLAG_ONGOING_EVENT) != 0) return;

        Bundle extras = sbn.getNotification().extras;
        if (extras == null) return;
        CharSequence titleCs = extras.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence textCs = extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
        if (textCs == null) textCs = extras.getCharSequence(Notification.EXTRA_TEXT);
        String title = titleCs != null ? titleCs.toString().trim() : "";
        String text = textCs != null ? textCs.toString().trim() : "";
        if (title.isEmpty() && text.isEmpty()) return;

        Notification.Action replyAct = null;
        RemoteInput foundInput = null;
        if (sbn.getNotification().actions != null) {
            for (Notification.Action act : sbn.getNotification().actions) {
                if (act != null && act.getRemoteInputs() != null && act.getRemoteInputs().length > 0) {
                    replyAct = act;
                    foundInput = act.getRemoteInputs()[0];
                    break;
                }
            }
        }

        NotifItem item = new NotifItem(
                sbn.getKey(), pkg, title, text, sbn.getPostTime(), replyAct, foundInput
        );
        synchronized (RECENT) {
            RECENT.addFirst(item);
            while (RECENT.size() > MAX_ITEMS) RECENT.removeLast();
        }
    }

    public static JSONArray getRecentJson(int limit) {
        JSONArray arr = new JSONArray();
        List<NotifItem> copy;
        synchronized (RECENT) {
            copy = new ArrayList<>(RECENT);
        }
        int count = Math.min(Math.max(1, limit), copy.size());
        for (int i = 0; i < count; i++) {
            NotifItem n = copy.get(i);
            try {
                JSONObject o = new JSONObject();
                o.put("package", n.packageName);
                o.put("title", n.title);
                o.put("text", n.text);
                o.put("timeMs", n.timeMs);
                o.put("canReply", n.replyAction != null && n.remoteInput != null);
                arr.put(o);
            } catch (Exception ignored) {}
        }
        return arr;
    }

    public static String getRecentReadableSummary(int limit) {
        List<NotifItem> copy;
        synchronized (RECENT) {
            copy = new ArrayList<>(RECENT);
        }
        if (copy.isEmpty()) return "Abhi koi nayi notification nahi hai.";
        StringBuilder sb = new StringBuilder();
        int max = Math.min(Math.max(1, limit), copy.size());
        for (int i = 0; i < max; i++) {
            NotifItem n = copy.get(i);
            sb.append(i + 1).append(". ");
            if (!n.title.isEmpty()) sb.append(n.title).append(": ");
            sb.append(n.text).append('\n');
        }
        return sb.toString().trim();
    }

    public static boolean replyToSender(String senderQuery, String replyText) {
        TalimNotificationListener svc = instance;
        if (svc == null || senderQuery == null || replyText == null || replyText.trim().isEmpty()) {
            return false;
        }
        String q = senderQuery.trim().toLowerCase(Locale.ROOT);
        NotifItem target = null;
        synchronized (RECENT) {
            for (NotifItem n : RECENT) {
                if (n.replyAction != null && n.remoteInput != null
                        && n.title.toLowerCase(Locale.ROOT).contains(q)) {
                    target = n;
                    break;
                }
            }
        }
        if (target == null) return false;
        try {
            Intent intent = new Intent();
            Bundle results = new Bundle();
            results.putCharSequence(target.remoteInput.getResultKey(), replyText);
            RemoteInput.addResultsToIntent(new RemoteInput[]{target.remoteInput}, intent, results);
            target.replyAction.actionIntent.send(svc, 0, intent);
            return true;
        } catch (PendingIntent.CanceledException e) {
            Log.w(TAG, "Quick reply failed: " + e.getMessage());
            return false;
        }
    }

    /** Safely triages one buffered notification via the cheap tool-less Gemini classifier. */
    public static JSONObject triageRecentItem(GeminiClient gemini, int index) {
        JSONObject out = new JSONObject();
        try {
            if (gemini == null) return out.put("ok", false).put("error", "Gemini client unavailable");
            NotifItem target;
            synchronized (RECENT) {
                if (index < 0 || index >= RECENT.size()) {
                    return out.put("ok", false).put("error", "Notification index out of range");
                }
                target = RECENT.get(index);
            }
            JSONObject res = gemini.triageNotification(target.packageName, target.packageName, target.title, target.text);
            res.put("package", target.packageName);
            res.put("title", target.title);
            return res;
        } catch (Throwable t) {
            try { return out.put("ok", false).put("error", t.getMessage()); } catch (Exception ignored) { return out; }
        }
    }
}
