package io.clipbridge.android;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import java.io.OutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class ShellClipService extends IClipMonitor.Stub {
    private static final String ALLOWED_PACKAGE = "io.clipbridge.android";

    private final Context baseContext;
    private final ExecutorService pipeWriter = Executors.newSingleThreadExecutor();
    private ShellClipCore core;
    private volatile IClipCallback callback;

    public ShellClipService() {
        this.baseContext = null;
    }

    public ShellClipService(Context context) {
        this.baseContext = context;
    }

    @Override
    public synchronized void start(IClipCallback cb) {
        this.callback = cb;
        if (core != null) {
            core.stop();
        }
        core = new ShellClipCore(baseContext, new ShellClipCore.Listener() {
            @Override
            public void onClip(String mime, byte[] data, long timestamp,
                    boolean sensitive, boolean remote, String origin) {
                deliverClip(mime, data, timestamp, sensitive, remote, origin);
            }

            @Override
            public void onStatus(boolean active, String detail) {
                IClipCallback target = callback;
                if (target != null) {
                    try { target.onStatus(active, detail); }
                    catch (Throwable ignored) {}
                }
            }
        });
        core.start();
    }

    @Override
    public synchronized void stop() {
        callback = null;
        if (core != null) {
            core.stop();
            core = null;
        }
    }

    @Override
    public void bootstrapApp(String packageName, boolean hideToast) {
        if (!ALLOWED_PACKAGE.equals(packageName)) {
            throw new SecurityException("Unauthorized package");
        }
        runCmd("pm", "grant", ALLOWED_PACKAGE, "android.permission.WRITE_SECURE_SETTINGS");
        runCmd("pm", "grant", ALLOWED_PACKAGE, "android.permission.READ_LOGS");
        runCmd("appops", "set", ALLOWED_PACKAGE, "ACCESS_RESTRICTED_SETTINGS", "allow");
        runCmd("dumpsys", "deviceidle", "whitelist", "+" + ALLOWED_PACKAGE);
        if (hideToast) {
            runCmd("settings", "put", "secure", "clipboard_show_access_notifications", "0");
        }
    }

    @Override
    public void setHideToast(boolean hideToast) {
        runCmd("settings", "put", "secure", "clipboard_show_access_notifications",
            hideToast ? "0" : "1");
    }

    @Override
    public String ping() {
        return "ok:" + android.os.Process.myUid();
    }

    @Override
    public void destroy() {
        stop();
        pipeWriter.shutdownNow();
        System.exit(0);
    }

    private void deliverClip(String mime, byte[] data, long timestamp,
            boolean sensitive, boolean remote, String origin) {
        IClipCallback target = callback;
        if (target == null) return;
        try {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            final ParcelFileDescriptor readEnd = pipe[0];
            final ParcelFileDescriptor writeEnd = pipe[1];
            pipeWriter.execute(() -> {
                try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(writeEnd)) {
                    out.write(data);
                } catch (Throwable ignored) {}
            });
            try {
                target.onClip(mime, timestamp, sensitive, remote, origin, readEnd, data.length);
            } finally {
                try { readEnd.close(); } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    private static void runCmd(String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            p.waitFor();
        } catch (Throwable ignored) {}
    }
}
