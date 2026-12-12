package io.clipbridge.android;

import android.content.Context;
import android.os.SystemClock;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Latest-copy-wins outbound delivery coordinator with bounded transient retries
 * and truthful per-capability status reporting.
 */
final class SyncCoordinator {
    private static final long[] RETRY_DELAYS_MS = {1000, 3000, 8000};
    private static final long MAX_PENDING_AGE_MS = 20_000;

    private static final class PendingSend {
        final String address;
        final ClipState.Payload payload;
        final long timestamp;
        final String source;
        final int generation;
        final long createdAt;

        PendingSend(String address, ClipState.Payload payload, long timestamp,
                String source, int generation) {
            this.address = address;
            this.payload = payload;
            this.timestamp = timestamp;
            this.source = source;
            this.generation = generation;
            this.createdAt = SystemClock.elapsedRealtime();
        }
    }

    private static final Object queueLock = new Object();
    private static PendingSend pending;
    private static Thread worker;
    private static int pairingGeneration;

    private static volatile boolean macConnected;
    private static volatile String macStatusText = "Connecting…";
    private static volatile String lastSentText = "None yet";
    private static volatile String lastReceivedText = "None yet";
    private static volatile String lastErrorText = "";
    private static volatile int sendCount;

    static void onPairingChanged() {
        synchronized (queueLock) {
            pairingGeneration++;
            pending = null;
            queueLock.notifyAll();
        }
        ClipState.reset();
        lastErrorText = "";
    }

    static void onMacState(boolean connected, String status) {
        macConnected = connected;
        macStatusText = status != null ? status : (connected ? "Connected" : "Offline");
    }

    static void onSourceStateChanged() {
        // Status getters read live state from ShizukuClient and AutoSyncService.
    }

    static void recordReceived() {
        lastReceivedText = nowClock();
    }

    static void recordSendFailure(String message) {
        lastErrorText = nowClock() + " · " + message;
    }

    static void recordSkipped(String reason) {
        lastErrorText = nowClock() + " · " + reason;
    }

    static boolean isMacConnected() { return macConnected; }
    static String macStatus() { return macStatusText; }
    static String lastSentSummary() { return lastSentText; }
    static String lastReceivedSummary() { return lastReceivedText; }
    static String lastErrorSummary() { return lastErrorText; }
    static int sendCount() { return sendCount; }

    static String sendModeSummary(Context ctx) {
        if (Setup.address(ctx).isEmpty()) return "Pair a computer first";
        if (ShizukuClient.isActive()) return "Active · Shell (Shizuku) — instant, every copy";
        if (ShizukuClient.isReady() && !ShizukuClient.hasPermission()) {
            return "Action needed · Tap Authorize Shizuku";
        }
        if (AutoSyncService.isRunning()) {
            return AutoSyncService.isLogWatchActive()
                ? "Compatibility · Accessibility + Logcat"
                : "Compatibility · Accessibility";
        }
        if (ShizukuClient.isInstalled(ctx)) {
            return "Paused · Start Shizuku (or enable Accessibility)";
        }
        return "Off · Enable Shizuku or Accessibility";
    }

    static void onShellClip(Context ctx, String mime, byte[] data, long timestamp,
            boolean sensitive, boolean remote, String origin) {
        if (remote || data == null || data.length == 0) return;
        if (sensitive && !Setup.syncSensitive(ctx)) {
            recordSkipped("Skipped sensitive copy");
            return;
        }
        String address = Setup.address(ctx);
        if (address.isEmpty()) return;
        try {
            ClipState.Payload payload;
            if ("text/plain".equals(mime)) {
                String text = new String(data, StandardCharsets.UTF_8);
                if (text.isEmpty()) return;
                if (ClipState.containsPairingSecret(text, address)) {
                    recordSkipped("Skipped pairing URL");
                    return;
                }
                if (data.length > ClipState.TEXT_MAX) {
                    recordSendFailure("Text exceeds 1 MiB limit");
                    return;
                }
                payload = new ClipState.Payload(data, "text/plain", ClipState.sha256(data));
            } else {
                payload = ClipState.normalizeImage(data, mime);
            }
            enqueue(address, payload, timestamp, "Shell");
        } catch (Throwable error) {
            recordSendFailure("Capture error: " + error.getMessage());
        }
    }

    static void submit(String address, ClipState.Payload payload, long timestamp, String source) {
        enqueue(address, payload, timestamp, source);
    }

    private static void enqueue(String address, ClipState.Payload payload,
            long timestamp, String source) {
        if (payload == null || address == null || address.isEmpty()) return;
        if (ClipState.isDuplicateForServer(payload.digest, timestamp)) {
            ClipState.recordTimestamp(timestamp);
            return;
        }
        synchronized (queueLock) {
            pending = new PendingSend(address, payload, timestamp, source, pairingGeneration);
            if (worker == null || !worker.isAlive()) {
                worker = new Thread(SyncCoordinator::runLoop, "ClipbridgeSender");
                worker.setDaemon(true);
                worker.start();
            }
            queueLock.notifyAll();
        }
    }

    private static void runLoop() {
        while (true) {
            PendingSend job;
            synchronized (queueLock) {
                while (pending == null) {
                    try {
                        queueLock.wait();
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                job = pending;
                pending = null;
            }
            deliver(job);
        }
    }

    private static void deliver(PendingSend job) {
        int attempt = 0;
        while (true) {
            synchronized (queueLock) {
                if (job.generation != pairingGeneration) return;
                if (pending != null) return; // Superseded by a newer copy
            }
            if (SystemClock.elapsedRealtime() - job.createdAt > MAX_PENDING_AGE_MS) {
                recordSendFailure("Dropped after Mac stayed unreachable");
                return;
            }
            long t0 = SystemClock.elapsedRealtime();
            try {
                ClipState.send(job.address, job.payload, job.timestamp);
                long ms = SystemClock.elapsedRealtime() - t0;
                sendCount++;
                lastSentText = nowClock() + " · " + ms + " ms · " + job.source;
                lastErrorText = "";
                return;
            } catch (Link.HttpException http) {
                if (http.isPermanent()) {
                    recordSendFailure(describeHttp(http.status));
                    return;
                }
                recordSendFailure("HTTP " + http.status + " (retrying)");
            } catch (IOException error) {
                recordSendFailure("Mac unreachable (" + safeMsg(error) + ")");
            } catch (Throwable error) {
                recordSendFailure("Send failed (" + safeMsg(error) + ")");
                return;
            }
            if (attempt >= RETRY_DELAYS_MS.length) {
                return;
            }
            long waitMs = RETRY_DELAYS_MS[attempt++];
            synchronized (queueLock) {
                if (pending != null || job.generation != pairingGeneration) return;
                try {
                    queueLock.wait(waitMs);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    private static String describeHttp(int status) {
        if (status == 403) return "Rejected (403) — pair computer again";
        if (status == 413) return "Too large for transfer (413)";
        if (status == 415) return "Unsupported format (415)";
        return "Rejected (HTTP " + status + ")";
    }

    private static String safeMsg(Throwable t) {
        String m = t.getMessage();
        return (m == null || m.isEmpty()) ? t.getClass().getSimpleName() : m;
    }

    private static String nowClock() {
        return new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
    }
}
