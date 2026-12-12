package io.clipbridge.android;

import android.app.KeyguardManager;
import android.content.Context;
import android.os.PowerManager;
import java.util.*;

final class Watcher {
    interface Listener {
        void onState(boolean connected, String status);
    }

    private static final int LONG_POLL_SECONDS = 20;
    private static final Set<Listener> listeners = new LinkedHashSet<>();
    private static Context appContext;
    private static Thread worker;
    private static volatile boolean running;
    private static boolean lastConnected;
    private static String lastStatus = "Connecting…";

    static synchronized void start(Context context, Listener listener) {
        appContext = context.getApplicationContext();
        listeners.add(listener);
        if (worker == null || !running) {
            running = true;
            lastConnected = false;
            lastStatus = "Connecting…";
            worker = new Thread(Watcher::loop, "ClipbridgeWatcher");
            worker.start();
        } else {
            listener.onState(lastConnected, lastStatus);
        }
    }

    static synchronized void stop(Listener listener) {
        listeners.remove(listener);
        if (listeners.isEmpty()) {
            running = false;
            if (worker != null) {
                worker.interrupt();
                worker = null;
            }
        }
    }

    static synchronized void wake() {
        if (worker != null) worker.interrupt();
    }

    static boolean unlocked(Context context) {
        PowerManager power = context.getSystemService(PowerManager.class);
        KeyguardManager keyguard = context.getSystemService(KeyguardManager.class);
        return power != null && keyguard != null
            && power.isInteractive() && !keyguard.isDeviceLocked();
    }

    private static void notifyState(boolean connected, String status) {
        SyncCoordinator.onMacState(connected, status);
        List<Listener> copy;
        synchronized (Watcher.class) {
            if (connected == lastConnected && status.equals(lastStatus)) return;
            lastConnected = connected;
            lastStatus = status;
            copy = new ArrayList<>(listeners);
        }
        for (Listener l : copy) l.onState(connected, status);
    }

    private static void loop() {
        String activeUrl = "";
        Link link = null;
        int failures = 0;
        while (running) {
            int delay = 1500;
            try {
                Context context = appContext;
                String url = Setup.address(context);
                if (url.isEmpty()) {
                    link = null;
                    activeUrl = "";
                    notifyState(false, "Pair a computer first");
                    delay = 3000;
                } else {
                    if (!url.equals(activeUrl)) {
                        activeUrl = url;
                        link = null;
                    }
                    if (unlocked(context)) {
                        if (link == null) link = new Link(url);
                        String known = ClipState.serverRevision();
                        if (known != null && !known.equals(link.revision)) {
                            link.revision = known;
                        }
                        String previous = link.revision;
                        int waitSecs = previous == null ? 0 : LONG_POLL_SECONDS;
                        byte[] data = link.request("watch", null, null, waitSecs);
                        if (!running) break;
                        failures = 0;
                        if (data != null) {
                            String next = link.revision;
                            link.revision = previous;
                            String digest = ClipState.sha256(data);
                            if (ClipState.isSameAsLocalSend(digest)) {
                                link.revision = next;
                                ClipState.recordServerRevision(next);
                            } else if (unlocked(context)) {
                                Pictures.copy(context, link.type, data, next);
                                link.revision = next;
                                ClipState.recordServerRevision(next);
                            }
                        } else {
                            ClipState.recordServerRevision(link.revision);
                        }
                        notifyState(true, "Connected");
                        // Long-poll returns immediately on copy or after 20s idle; reconnect promptly.
                        delay = previous == null ? 50 : 120;
                    }
                }
            } catch (Exception error) {
                if (!running) break;
                failures = Math.min(failures + 1, 3);
                notifyState(false, "Offline · Retrying…");
                delay = failures == 1 ? 3000 : (failures == 2 ? 6000 : 10000);
            }
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                if (!running) break;
            }
        }
    }
}
