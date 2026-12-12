package io.clipbridge.android;

import java.io.*;
import java.net.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class Link {
    static final int MAX = 32 * 1024 * 1024;
    private static final Pattern ADDRESS = Pattern.compile(
        "http://100[.]([1-9][0-9]{1,2})[.](0|[1-9][0-9]{0,2})[.](0|[1-9][0-9]{0,2}):8732/sync/[a-zA-Z0-9_-]{32}");
    final URL url;
    String revision;
    String type;

    static final class HttpException extends IOException {
        final int status;

        HttpException(int status) {
            super("HTTP " + status);
            this.status = status;
        }

        boolean isPermanent() {
            return status == 400 || status == 403 || status == 413 || status == 415;
        }
    }

    Link(String address) throws IOException {
        Matcher match = ADDRESS.matcher(address);
        if (!match.matches() || Integer.parseInt(match.group(1)) < 64
                || Integer.parseInt(match.group(1)) > 127 || Integer.parseInt(match.group(2)) > 255
                || Integer.parseInt(match.group(3)) > 255) throw new IOException("Invalid address");
        url = new URL(address);
    }

    // Package-private for the loopback transport test. Pairing always uses the validated string.
    Link(URL testServer) { url = testServer; }

    static byte[] read(InputStream in, int max) throws IOException {
        try (InputStream stream = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int count;
            while ((count = stream.read(buf)) != -1) {
                if (out.size() + count > max) throw new IOException("Too large");
                out.write(buf, 0, count);
            }
            return out.toByteArray();
        }
    }

    byte[] request(String op, byte[] body, String mime) throws IOException {
        return request(op, body, mime, 0);
    }

    byte[] request(String op, byte[] body, String mime, int waitSeconds) throws IOException {
        HttpURLConnection http = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        try {
            http.setConnectTimeout(7000);
            http.setReadTimeout(waitSeconds > 0 ? Math.max(25000, (waitSeconds + 10) * 1000) : 25000);
            http.setInstanceFollowRedirects(false);
            http.setUseCaches(false);
            http.setRequestProperty("X-Op", op);
            if (revision != null) http.setRequestProperty("X-Revision", revision);
            if (waitSeconds > 0 && "watch".equals(op)) {
                http.setRequestProperty("X-Wait", Integer.toString(waitSeconds));
            }
            if (body != null) {
                http.setDoOutput(true);
                http.setFixedLengthStreamingMode(body.length);
                http.setRequestProperty("Content-Type", mime);
                try (OutputStream stream = http.getOutputStream()) { stream.write(body); }
            }
            int status = http.getResponseCode();
            if (status != 200 && status != 204) throw new HttpException(status);
            String next = http.getHeaderField("X-Revision");
            if ("watch".equals(op) && (next == null || !next.matches("[a-f0-9]{64}")))
                throw new IOException("Update desktop");
            type = http.getContentType();
            byte[] data = status == 204 ? null : read(http.getInputStream(),
                type != null && type.startsWith("image/") ? MAX : 1024 * 1024);
            revision = next;
            return data;
        } finally {
            http.disconnect();
        }
    }
}
