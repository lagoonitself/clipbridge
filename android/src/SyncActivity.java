package io.clipbridge.android;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.Bundle;
import android.view.WindowManager;
import android.widget.*;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

public final class SyncActivity extends Activity {
    private boolean started;
    private volatile boolean closed;

    static PendingIntent trigger(Context context) {
        return PendingIntent.getActivity(context, 0, new Intent(context, SyncActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        TextView status = new TextView(this);
        status.setPadding(60, 48, 60, 48);
        status.setText("Clipbridge · Transferring…");
        setContentView(status);
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused || started || isFinishing()) return;
        started = true;
        String address = Setup.address(this);
        if (address.isEmpty()) {
            startActivity(new Intent(this, Setup.class));
            finish();
            return;
        }
        Intent intent = getIntent();
        String action = intent != null ? intent.getAction() : null;
        if (Intent.ACTION_PROCESS_TEXT.equals(action)) {
            CharSequence selected = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT);
            sendDirectText(address, selected != null ? selected.toString() : "");
            return;
        }
        if (Intent.ACTION_SEND.equals(action)) {
            handleShare(address, intent);
            return;
        }
        boolean receive = "receive".equals(action);
        ClipData clip = receive ? null : getSystemService(ClipboardManager.class).getPrimaryClip();
        long timestamp = clip != null && clip.getDescription() != null
            ? clip.getDescription().getTimestamp() : 0;
        new Thread(() -> {
            try {
                if (receive) {
                    Link link = new Link(address);
                    byte[] data = link.request("receive", null, null);
                    if (data == null) { done("Computer clipboard is empty"); return; }
                    if (!closed) Pictures.copy(this, link.type, data, link.revision);
                    done("Copied to phone");
                } else {
                    if (clip == null || clip.getItemCount() == 0) { done("Copy something first"); return; }
                    ClipState.Payload payload = ClipState.extract(this, clip, address, true);
                    if (payload == null) { done("Copy text or a supported picture"); return; }
                    if (!closed) ClipState.send(address, payload, timestamp);
                    done("Copied to computer");
                }
            } catch (ClipState.PairingUrlException error) {
                done("Copy something other than the pairing URL");
            } catch (Exception error) {
                done("Transfer failed. Check the clipboard, pairing and Tailscale.");
            }
        }).start();
    }

    private void sendDirectText(String address, String text) {
        new Thread(() -> {
            try {
                if (text.isEmpty()) { done("Nothing selected"); return; }
                if (ClipState.containsPairingSecret(text, address)) {
                    done("Cannot send pairing URL");
                    return;
                }
                byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
                if (bytes.length > ClipState.TEXT_MAX) { done("Text too large"); return; }
                ClipState.Payload payload = new ClipState.Payload(
                    bytes, "text/plain", ClipState.sha256(bytes));
                if (!closed) ClipState.send(address, payload, 0);
                done("Sent to Mac");
            } catch (Exception error) {
                done("Transfer failed. Check Tailscale and Clipbridge on your computer.");
            }
        }).start();
    }

    private void handleShare(String address, Intent intent) {
        String type = intent.getType();
        if (type != null && type.startsWith("image/")) {
            Uri uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            new Thread(() -> {
                try {
                    if (uri == null) { done("No picture attached"); return; }
                    InputStream stream = getContentResolver().openInputStream(uri);
                    if (stream == null) { done("Could not read picture"); return; }
                    byte[] raw = Link.read(stream, Link.MAX);
                    ClipState.Payload payload = ClipState.normalizeImage(raw, type);
                    if (!closed) ClipState.send(address, payload, 0);
                    done("Picture sent to computer");
                } catch (Exception error) {
                    done("Transfer failed. Check Tailscale and Clipbridge on your computer.");
                }
            }).start();
            return;
        }
        CharSequence shared = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
        sendDirectText(address, shared != null ? shared.toString() : "");
    }

    private void done(String message) {
        runOnUiThread(() -> {
            if (closed) return;
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
            finish();
        });
    }

    @Override protected void onStop() {
        closed = true;
        super.onStop();
    }
}
