package io.clipbridge.android;

import android.content.*;
import android.net.Uri;
import android.os.SystemClock;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

final class ClipState {
    static final int TEXT_MAX = 1024 * 1024;
    private static final long REMOTE_SUPPRESS_MS = 4000;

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

    private static String lastDigest;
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

    static synchronized void recordRemote(String digest) {
        lastDigest = digest;
        lastLocalDigest = null;
        lastRemoteAt = SystemClock.elapsedRealtime();
        lastClipTimestamp = 0;
    }

    static synchronized void recordLocal(String digest, long timestamp, String revision) {
        lastDigest = digest;
        lastLocalDigest = digest;
        if (timestamp > 0) lastClipTimestamp = timestamp;
        if (revision != null && !revision.isEmpty()) serverRevision = revision;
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

    static synchronized boolean isSameDigest(String digest) {
        return digest != null && digest.equals(lastDigest);
    }

    static synchronized boolean isSameAsLocalSend(String digest) {
        return digest != null && digest.equals(lastLocalDigest);
    }

    static synchronized boolean isSameTimestamp(long timestamp) {
        return timestamp > 0 && timestamp == lastClipTimestamp;
    }

    static synchronized boolean isFromRemote(ClipData clip) {
        if (clip == null) return false;
        if (clip.getItemCount() > 0) {
            Uri uri = clip.getItemAt(0).getUri();
            if (uri != null && Pictures.AUTHORITY.equals(uri.getAuthority())) return true;
        }
        ClipDescription desc = clip.getDescription();
        return desc != null && "Clipbridge".equals(desc.getLabel())
            && (SystemClock.elapsedRealtime() - lastRemoteAt) < REMOTE_SUPPRESS_MS;
    }

    static synchronized void reset() {
        lastDigest = null;
        lastLocalDigest = null;
        lastRemoteAt = 0;
        lastClipTimestamp = 0;
        serverRevision = null;
    }

    private static boolean containsPairingSecret(String text, String address) {
        if (address == null || address.isEmpty()) return false;
        if (text.contains(address)) return true;
        int idx = address.indexOf("/sync/");
        if (idx >= 0 && idx + 6 < address.length()) {
            String token = address.substring(idx + 6);
            if (token.length() == 32 && text.contains(token)) return true;
        }
        return false;
    }

    static Payload extract(Context context, ClipData clip, String address) throws IOException {
        if (clip == null || clip.getItemCount() == 0) return null;
        ClipData.Item item = clip.getItemAt(0);
        Uri uri = item.getUri();
        ClipDescription desc = clip.getDescription();
        if (uri != null && "content".equals(uri.getScheme())
                && desc != null && desc.hasMimeType("image/*")) {
            if (Pictures.AUTHORITY.equals(uri.getAuthority())) return null;
            String type = context.getContentResolver().getType(uri);
            if (type == null || !type.startsWith("image/")) throw new IOException("Unsupported picture");
            InputStream stream = context.getContentResolver().openInputStream(uri);
            if (stream == null) throw new IOException("Could not open picture");
            byte[] data = Link.read(stream, Link.MAX);
            if (data.length == 0) return null;
            return new Payload(data, type, sha256(data));
        }
        CharSequence chars = item.getText();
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
