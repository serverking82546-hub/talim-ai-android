package com.talim.ai;

import android.app.Application;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.os.Build;

public class TalimApp extends Application {
    public static final String CHANNEL_ORB = "talim_orb_channel";

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannels();
    }

    private void createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel orbChannel = new NotificationChannel(
                    CHANNEL_ORB,
                    getString(R.string.notif_channel_orb),
                    NotificationManager.IMPORTANCE_LOW
            );
            orbChannel.setDescription(getString(R.string.notif_channel_orb_desc));
            orbChannel.setShowBadge(false);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.createNotificationChannel(orbChannel);
            }
        }
    }
}
