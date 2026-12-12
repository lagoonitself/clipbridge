package io.clipbridge.android;

import android.os.Looper;
import java.net.URL;

/**
 * Standalone UID 2000 clipboard daemon launchable directly via adb shell app_process
 * (no Shizuku required):
 *   CLASSPATH=$(pm path io.clipbridge.android | sed 's/^package://') \
 *     app_process /system/bin io.clipbridge.android.ShellClipDaemon <sync-url>
 */
public final class ShellClipDaemon {
    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("Usage: ShellClipDaemon <sync-url> [--sync-sensitive] [--loopback]");
            System.exit(2);
        }
        String address = args[0];
        boolean syncSensitive = false;
        boolean loopback = false;
        for (int i = 1; i < args.length; i++) {
            if ("--sync-sensitive".equals(args[i])) syncSensitive = true;
            else if ("--loopback".equals(args[i])) loopback = true;
        }
        final boolean allowSensitive = syncSensitive;
        final boolean allowLoopback = loopback;
        // Validate URL upfront
        if (allowLoopback) new Link(new URL(address));
        else new Link(address);

        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper();
        }

        ShellClipCore core = new ShellClipCore(null, new ShellClipCore.Listener() {
            @Override
            public void onClip(String mime, byte[] data, long timestamp,
                    boolean sensitive, boolean remote, String origin) {
                if (remote) return;
                if (sensitive && !allowSensitive) {
                    System.out.println("SKIP sensitive");
                    return;
                }
                if ("text/plain".equals(mime)
                        && ClipState.containsPairingSecret(new String(data), address)) {
                    System.out.println("SKIP pairing-secret");
                    return;
                }
                try {
                    Link link = allowLoopback ? new Link(new URL(address)) : new Link(address);
                    link.request("send", data, mime);
                    System.out.println("SENT " + mime + " " + data.length + "B rev=" + link.revision);
                    System.out.flush();
                } catch (Throwable error) {
                    System.err.println("SEND_ERROR " + error.getMessage());
                    System.err.flush();
                }
            }

            @Override
            public void onStatus(boolean active, String detail) {
                System.out.println("STATUS active=" + active + " " + detail);
                System.out.flush();
            }
        });
        core.start();
        Looper.loop();
    }
}
