package io.clipbridge.android;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public final class Transport {
    public static void main(String[] args) throws Exception {
        String suffix = ":8732/sync/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        new Link("http://100.64.0.1" + suffix);
        for (String host : new String[]{"100.63.0.1", "100.128.0.1", "100.64.0.999", "localhost", "100.65.0.1@evil.com"}) {
            try {
                new Link("http://" + host + suffix);
                throw new AssertionError();
            } catch (IOException expected) {}
        }
        Link app = new Link(new URL(args[0]));
        assert app.request("watch", null, null) == null;
        assert app.request("watch", null, null) == null;
        byte[] text = app.request("watch", null, null);
        assert new String(text, StandardCharsets.UTF_8).equals("desktop 🌱");
        assert app.request("watch", null, null) == null;
        Link send = new Link(app.url);
        byte[] phone = "phone 🌱".getBytes(StandardCharsets.UTF_8);
        assert send.request("send", phone, "text/plain") == null;
        assert send.revision != null && send.revision.matches("[a-f0-9]{64}");
        assert app.request("watch", null, null) == null;
        assert send.revision.equals(app.revision);
        assert Arrays.equals(phone, send.request("receive", null, null));
        byte[] photo = app.request("watch", null, null);
        assert app.type.equals("image/png") && photo.length > 20;
        assert new Link(app.url).request("send", photo, "image/png") == null;
        // Verify long-poll watch (X-Wait) wakes promptly when desktop clipboard changes.
        long t0 = System.nanoTime();
        byte[] pushed = app.request("watch", null, null, 4);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        assert pushed != null && new String(pushed, StandardCharsets.UTF_8).equals("instant 🌱");
        assert elapsedMs < 2500 : "Long-poll took too long: " + elapsedMs + "ms";
        System.out.println("Android HTTP transport passed (long-poll woke in " + elapsedMs + "ms)");
    }
}
