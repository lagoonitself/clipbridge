package io.clipbridge.android;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class ShellClipCore {
    static final String EXTRA_SENSITIVE = "android.content.extra.IS_SENSITIVE";
    static final String EXTRA_REMOTE = "android.content.extra.IS_REMOTE_DEVICE";
    static final String EXTRA_ORIGIN = "io.clipbridge.origin";

    interface Listener {
        void onClip(String mime, byte[] data, long timestamp, boolean sensitive, boolean remote, String origin);
        void onStatus(boolean active, String detail);
    }

    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService reader = Executors.newSingleThreadExecutor();
    private final Listener listener;
    private ClipboardManager clipboard;
    private volatile boolean started;
    private long lastTimestamp;

    private final ClipboardManager.OnPrimaryClipChangedListener clipListener = this::onChanged;

    ShellClipCore(Context fallbackBase, Listener listener) {
        this.context = ShellContext.get(fallbackBase);
        this.listener = listener;
    }

    void start() {
        main.post(() -> {
            if (started) return;
            try {
                clipboard = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
                if (clipboard == null) {
                    listener.onStatus(false, "Clipboard service unavailable");
                    return;
                }
                // Record baseline timestamp so existing pre-start clipboard isn't spuriously pushed.
                try {
                    ClipDescription desc = clipboard.getPrimaryClipDescription();
                    if (desc != null) lastTimestamp = desc.getTimestamp();
                } catch (Throwable ignored) {}
                clipboard.addPrimaryClipChangedListener(clipListener);
                started = true;
                listener.onStatus(true, "Shell clipboard listener active");
            } catch (Throwable error) {
                listener.onStatus(false, "Shell listener failed: " + error.getMessage());
            }
        });
    }

    void stop() {
        main.post(() -> {
            started = false;
            if (clipboard != null) {
                try { clipboard.removePrimaryClipChangedListener(clipListener); }
                catch (Throwable ignored) {}
                clipboard = null;
            }
            listener.onStatus(false, "Stopped");
        });
    }

    void shutdown() {
        stop();
        reader.shutdownNow();
    }

    private void onChanged() {
        if (!started || clipboard == null) return;
        final ClipData clip;
        try {
            clip = clipboard.getPrimaryClip();
        } catch (Throwable error) {
            listener.onStatus(true, "Read denied: " + error.getMessage());
            return;
        }
        if (clip == null || clip.getItemCount() == 0) return;

        ClipDescription desc = clip.getDescription();
        long timestamp = desc != null ? desc.getTimestamp() : 0;
        if (timestamp > 0 && timestamp == lastTimestamp) return;
        if (timestamp > 0) lastTimestamp = timestamp;

        boolean sensitive = false;
        boolean remote = false;
        String origin = "";
        if (desc != null) {
            PersistableBundle extras = desc.getExtras();
            if (extras != null) {
                sensitive = extras.getBoolean(EXTRA_SENSITIVE, false);
                remote = extras.getBoolean(EXTRA_REMOTE, false);
                String o = extras.getString(EXTRA_ORIGIN, "");
                if (o != null && !o.isEmpty()) {
                    origin = o;
                    remote = true;
                }
            }
        }

        ClipData.Item item = clip.getItemAt(0);
        Uri uri = item.getUri();
        if (uri != null && Pictures.AUTHORITY.equals(uri.getAuthority())) {
            remote = true;
        }
        if (remote) return;

        final boolean fSensitive = sensitive;
        final String fOrigin = origin;
        final long fTimestamp = timestamp;
        final String descImageMime = findImageMime(desc);

        if (uri != null && "content".equals(uri.getScheme())
                && (descImageMime != null || (desc != null && desc.hasMimeType("image/*")))) {
            reader.execute(() -> {
                if (!started) return;
                try {
                    byte[] data = ShellContext.readContentUri(context, uri, Link.MAX);
                    if (data == null || data.length == 0) return;
                    String resolved = null;
                    try { resolved = context.getContentResolver().getType(uri); }
                    catch (Throwable ignored) {}
                    String mime = ShellContext.sniffImageMime(data,
                        resolved != null ? resolved : descImageMime);
                    if (mime == null) return;
                    listener.onClip(mime, data, fTimestamp, fSensitive, false, fOrigin);
                } catch (Throwable error) {
                    listener.onStatus(true, "Image read failed: " + error.getMessage());
                }
            });
            return;
        }

        CharSequence chars = item.getText();
        if (chars == null) {
            try { chars = item.coerceToText(context); }
            catch (Throwable ignored) {}
        }
        if (chars == null || chars.length() == 0) return;
        final byte[] bytes = chars.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length == 0 || bytes.length > ClipState.TEXT_MAX) return;
        reader.execute(() -> {
            if (!started) return;
            listener.onClip("text/plain", bytes, fTimestamp, fSensitive, false, fOrigin);
        });
    }

    private static String findImageMime(ClipDescription desc) {
        if (desc == null) return null;
        int count = desc.getMimeTypeCount();
        for (int i = 0; i < count; i++) {
            String m = desc.getMimeType(i);
            if (m != null && m.startsWith("image/") && !"image/*".equals(m)) return m;
        }
        return null;
    }
}
