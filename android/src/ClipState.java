package io.clipbridge.android;

import android.content.*;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.PersistableBundle;
import android.os.SystemClock;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

final class ClipState {
    static final int TEXT_MAX = 1024 * 1024;
    private static final long REMOTE_SUPPRESS_MS = 4000;
    private static final Set<String> DESKTOP_IMAGE_MIMES = new HashSet<>(Arrays.asList(
        "image/png", "image/jpeg", "image/webp", "image/bmp", "image/gif", "image/tiff"
    ));

    static final class Payload {
        final byte[] data;
        final String mime;
        final String digest;

        Payload(byte[] data, String mime, String digest) {
            this.data = data;
            this.mime = mime;
            this.digest = digest;
        }
    }

    static final class PairingUrlException extends IOException {
        PairingUrlException() { super("Pairing URL"); }
    }

    static final class SensitiveClipException extends IOException {
        SensitiveClipException() { super("Sensitive clip skipped"); }
    }

    private static String lastDigest;
    private static String lastDigestServerRev;
    private static String lastLocalDigest;
    private static long lastRemoteAt;
    private static long lastClipTimestamp;
    private static String serverRevision;

    static String sha256(byte[] data) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(data);
            char[] hex = new char[hash.length * 2];
            final char[] digits = "0123456789abcdef".toCharArray();
            for (int i = 0; i < hash.length; i++) {
                int v = hash[i] & 0xFF;
                hex[i * 2] = digits[v >>> 4];
                hex[i * 2 + 1] = digits[v & 0x0F];
            }
            return new String(hex);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static synchronized void recordRemote(String digest, String revision) {
        lastDigest = digest;
        lastLocalDigest = null;
        lastRemoteAt = SystemClock.elapsedRealtime();
        lastClipTimestamp = 0;
        if (revision != null && !revision.isEmpty()) {
            serverRevision = revision;
            lastDigestServerRev = revision;
        }
    }

    static synchronized void recordLocal(String digest, long timestamp, String revision) {
        lastDigest = digest;
        lastLocalDigest = digest;
        if (timestamp > 0) lastClipTimestamp = timestamp;
        if (revision != null && !revision.isEmpty()) {
            serverRevision = revision;
            lastDigestServerRev = revision;
        }
    }

    static synchronized void recordTimestamp(long timestamp) {
        if (timestamp > 0) lastClipTimestamp = timestamp;
    }

    static synchronized void recordServerRevision(String revision) {
        if (revision != null && !revision.isEmpty()) serverRevision = revision;
    }

    static synchronized String serverRevision() {
        return serverRevision;
    }

    static synchronized boolean isDuplicateForServer(String digest, long timestamp) {
        if (digest == null) return false;
        if (timestamp > 0 && timestamp == lastClipTimestamp && digest.equals(lastDigest)) {
            return true;
        }
        // If server revision hasn't moved since we last synced this exact digest, skip.
        // If server moved (Mac copied something else), allow re-copying the same text intentionally.
        if (digest.equals(lastDigest)) {
            if (serverRevision == null || serverRevision.equals(lastDigestServerRev)) {
                return true;
            }
        }
        return false;
    }

    static synchronized boolean isSameAsLocalSend(String digest) {
        return digest != null && digest.equals(lastLocalDigest);
    }

    static synchronized boolean isSameTimestamp(long timestamp) {
        return timestamp > 0 && timestamp == lastClipTimestamp;
    }

    static boolean isSensitive(ClipData clip) {
        if (clip == null) return false;
        ClipDescription desc = clip.getDescription();
        if (desc == null) return false;
        PersistableBundle extras = desc.getExtras();
        return extras != null && extras.getBoolean(ShellClipCore.EXTRA_SENSITIVE, false);
    }

    static synchronized boolean isFromRemote(ClipData clip) {
        if (clip == null) return false;
        if (clip.getItemCount() > 0) {
            Uri uri = clip.getItemAt(0).getUri();
            if (uri != null && Pictures.AUTHORITY.equals(uri.getAuthority())) return true;
        }
        ClipDescription desc = clip.getDescription();
        if (desc == null) return false;
        PersistableBundle extras = desc.getExtras();
        if (extras != null) {
            if (extras.getBoolean(ShellClipCore.EXTRA_REMOTE, false)) return true;
            String origin = extras.getString(ShellClipCore.EXTRA_ORIGIN, "");
            if (origin != null && !origin.isEmpty()) return true;
        }
        return "Clipbridge".equals(desc.getLabel())
            && (SystemClock.elapsedRealtime() - lastRemoteAt) < REMOTE_SUPPRESS_MS;
    }

    static synchronized void reset() {
        lastDigest = null;
        lastDigestServerRev = null;
        lastLocalDigest = null;
        lastRemoteAt = 0;
        lastClipTimestamp = 0;
        serverRevision = null;
    }

    static boolean containsPairingSecret(String text, String address) {
        if (address == null || address.isEmpty() || text == null) return false;
        if (text.contains(address)) return true;
        int idx = address.indexOf("/sync/");
        if (idx >= 0 && idx + 6 < address.length()) {
            String token = address.substring(idx + 6);
            if (token.length() == 32 && text.contains(token)) return true;
        }
        return false;
    }

    static Payload normalizeImage(byte[] raw, String mime) throws IOException {
        String detected = ShellContext.sniffImageMime(raw, mime);
        if (detected == null) throw new IOException("Unsupported picture");
        if (DESKTOP_IMAGE_MIMES.contains(detected)) {
            if (raw.length > Link.MAX) throw new IOException("Picture too large");
            return new Payload(raw, detected, sha256(raw));
        }
        // Transcode HEIC/AVIF/etc. into PNG or JPEG so desktop accepts it cleanly.
        Bitmap bitmap = BitmapFactory.decodeByteArray(raw, 0, raw.length);
        if (bitmap == null) throw new IOException("Could not decode " + detected);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Bitmap.CompressFormat fmt = bitmap.hasAlpha()
                ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG;
            int quality = bitmap.hasAlpha() ? 100 : 90;
            if (!bitmap.compress(fmt, quality, out)) {
                throw new IOException("Picture transcode failed");
            }
            byte[] encoded = out.toByteArray();
            if (encoded.length > Link.MAX) throw new IOException("Picture too large");
            String outMime = fmt == Bitmap.CompressFormat.PNG ? "image/png" : "image/jpeg";
            return new Payload(encoded, outMime, sha256(encoded));
        } finally {
            bitmap.recycle();
        }
    }

    static Payload extract(Context context, ClipData clip, String address) throws IOException {
        return extract(context, clip, address, true);
    }

    static Payload extract(Context context, ClipData clip, String address,
            boolean allowSensitive) throws IOException {
        if (clip == null || clip.getItemCount() == 0) return null;
        if (!allowSensitive && isSensitive(clip)) throw new SensitiveClipException();
        ClipData.Item item = clip.getItemAt(0);
        Uri uri = item.getUri();
        ClipDescription desc = clip.getDescription();
        if (uri != null && "content".equals(uri.getScheme())
                && desc != null && desc.hasMimeType("image/*")) {
            if (Pictures.AUTHORITY.equals(uri.getAuthority())) return null;
            String type = context.getContentResolver().getType(uri);
            InputStream stream = context.getContentResolver().openInputStream(uri);
            if (stream == null) throw new IOException("Could not open picture");
            byte[] data = Link.read(stream, Link.MAX);
            if (data.length == 0) return null;
            return normalizeImage(data, type);
        }
        CharSequence chars = item.getText();
        if (chars == null) {
            try { chars = item.coerceToText(context); }
            catch (Exception ignored) {}
        }
        if (chars != null) {
            String text = chars.toString();
            if (text.isEmpty()) return null;
            if (containsPairingSecret(text, address)) throw new PairingUrlException();
            byte[] data = text.getBytes(StandardCharsets.UTF_8);
            if (data.length > TEXT_MAX) throw new IOException("Text too large");
            return new Payload(data, "text/plain", sha256(data));
        }
        return null;
    }

    static void send(String address, Payload payload, long timestamp) throws IOException {
        Link link = new Link(address);
        link.request("send", payload.data, payload.mime);
        recordLocal(payload.digest, timestamp, link.revision);
    }
}
