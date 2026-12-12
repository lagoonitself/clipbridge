package io.clipbridge.android;

import android.app.*;
import android.content.*;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

public final class Receiver extends Service {
    private static final String CHANNEL = "automatic";
    private static volatile boolean running;

    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean started;
    private String macStatus = "Connecting…";

    private final Watcher.Listener listener = (connected, status) -> {
        macStatus = status;
        updateNotification();
    };

    private final BroadcastReceiver unlockReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            Watcher.wake();
            ShizukuClient.ensureMonitorBound();
            updateNotification();
        }
    };

    private final Runnable watchdog = new Runnable() {
        @Override public void run() {
            if (!started) return;
            if (!Setup.address(Receiver.this).isEmpty()) {
                ShizukuClient.ensureMonitorBound();
                if (!ShizukuClient.isActive() && !AutoSyncService.isRunning()) {
                    AutoSyncService.ensureEnabledWithSecureSettings(Receiver.this);
                }
            }
            updateNotification();
            main.postDelayed(this, 60_000);
        }
    };

    static boolean isRunning() {
        return running;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private Notification notice(String text) {
        PendingIntent stop = PendingIntent.getService(this, 0,
            new Intent(this, Receiver.class).setAction("stop"), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent open = PendingIntent.getActivity(this, 1,
            new Intent(this, Setup.class), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.sync)
            .setContentTitle("Clipbridge · Two-way sync").setContentText(text)
            .setContentIntent(open)
            .setOngoing(true).setOnlyAlertOnce(true)
            .addAction(new Notification.Action.Builder(null, "Stop", stop).build()).build();
    }

    private void updateNotification() {
        NotificationManager notifications = getSystemService(NotificationManager.class);
        if (notifications == null) return;
        String send = ShizukuClient.isActive() ? "Shell" :
            (AutoSyncService.isRunning() ? "Accessibility" : "Manual");
        notifications.notify(1, notice("Mac: " + macStatus + " · Send: " + send));
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent != null && "stop".equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!started) {
            started = true;
            running = true;
            getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "Clipbridge sync", NotificationManager.IMPORTANCE_LOW));
            startForeground(1, notice("Connecting…"));
            IntentFilter filter = new IntentFilter(Intent.ACTION_USER_PRESENT);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(unlockReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(unlockReceiver, filter);
            }
            Watcher.start(this, listener);
            ShizukuClient.ensureMonitorBound();
            main.postDelayed(watchdog, 15_000);
        } else {
            Watcher.wake();
            ShizukuClient.ensureMonitorBound();
            updateNotification();
        }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        started = false;
        running = false;
        main.removeCallbacks(watchdog);
        try { unregisterReceiver(unlockReceiver); } catch (Throwable ignored) {}
        Watcher.stop(listener);
        super.onDestroy();
    }
}
