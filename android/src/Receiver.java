package io.clipbridge.android;

import android.app.*;
import android.content.Intent;
import android.os.IBinder;
import android.os.PowerManager;

public final class Receiver extends Service {
    private static final String CHANNEL = "automatic";
    private volatile boolean stopped;
    private Thread worker;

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
        if ("stop".equals(intent.getAction())) {
            stopped = true;
            stopSelf();
            return START_NOT_STICKY;
        }
        if (worker == null) {
            getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "Automatic receive", NotificationManager.IMPORTANCE_LOW));
            startForeground(1, notice("Connecting…"));
            worker = new Thread(this::watch);
            worker.start();
        }
        return START_NOT_STICKY;
    }

    private boolean unlocked() {
        return getSystemService(PowerManager.class).isInteractive()
            && !getSystemService(KeyguardManager.class).isDeviceLocked();
    }

    private void watch() {
        Link link = null;
        boolean connected = false;
        NotificationManager notifications = getSystemService(NotificationManager.class);
        while (!stopped) {
            int delay = 2000;
            try {
                if (unlocked()) {
                    if (link == null) link = new Link(Setup.address(this));
                    String previous = link.revision;
                    byte[] data = link.request("watch", null, null);
                    if (stopped) break;
                    if (data != null) {
                        String next = link.revision;
                        link.revision = previous;
                        if (unlocked()) {
                            Pictures.copy(this, link.type, data);
                            link.revision = next;
                        }
                    }
                    if (!connected) notifications.notify(1, notice("Receiving new copies while unlocked"));
                    connected = true;
                }
            } catch (Exception error) {
                if (stopped) break;
                notifications.notify(1, notice("Could not receive. Retrying…"));
                connected = false;
                delay = 8000;
            }
            try { Thread.sleep(delay); } catch (InterruptedException e) { break; }
        }
    }

    @Override public void onDestroy() {
        stopped = true;
        if (worker != null) worker.interrupt();
        super.onDestroy();
    }
}
