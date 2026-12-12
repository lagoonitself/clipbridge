package io.clipbridge.android;

import android.app.*;
import android.content.Intent;
import android.os.IBinder;

public final class Receiver extends Service {
    private static final String CHANNEL = "automatic";
    private boolean started;
    private final Watcher.Listener listener = (connected, status) -> {
        NotificationManager notifications = getSystemService(NotificationManager.class);
        if (notifications != null) notifications.notify(1, notice(status));
    };

    @Override public IBinder onBind(Intent intent) { return null; }

    private Notification notice(String text) {
        PendingIntent stop = PendingIntent.getService(this, 0,
            new Intent(this, Receiver.class).setAction("stop"), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.sync)
            .setContentTitle("Clipbridge · Automatic receive").setContentText(text)
            .setOngoing(true).setOnlyAlertOnce(true)
            .addAction(new Notification.Action.Builder(null, "Stop", stop).build()).build();
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent != null && "stop".equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!started) {
            started = true;
            getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "Automatic receive", NotificationManager.IMPORTANCE_LOW));
            startForeground(1, notice("Connecting…"));
            Watcher.start(this, listener);
        }
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        started = false;
        Watcher.stop(listener);
        super.onDestroy();
    }
}
