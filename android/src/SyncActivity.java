package io.clipbridge.android;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.Bundle;
import android.view.WindowManager;
import android.widget.*;
import java.io.*;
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
        boolean receive = "receive".equals(getIntent().getAction());
        ClipData clip = receive ? null : getSystemService(ClipboardManager.class).getPrimaryClip();
        new Thread(() -> {
            try {
                Link link = new Link(address);
                if (receive) {
                    byte[] data = link.request("receive", null, null);
                    if (data == null) { done("Computer clipboard is empty"); return; }
                    if (!closed) Pictures.copy(this, link.type, data);
                    done("Copied to phone");
                } else {
                    if (clip == null || clip.getItemCount() == 0) { done("Copy something first"); return; }
                    ClipData.Item item = clip.getItemAt(0);
                    Uri uri = item.getUri();
                    String type = "text/plain";
                    byte[] data;
                    if (uri != null && "content".equals(uri.getScheme())
                            && clip.getDescription().hasMimeType("image/*")) {
                        type = getContentResolver().getType(uri);
                        if (type == null || !type.startsWith("image/")) throw new IOException();
                        data = Link.read(getContentResolver().openInputStream(uri), Link.MAX);
                    } else if (item.getText() != null) {
                        String text = item.getText().toString();
                        if (text.contains(address)) { done("Copy something other than the pairing URL"); return; }
                        data = text.getBytes(StandardCharsets.UTF_8);
                    } else { done("Copy text or a supported picture"); return; }
                    if (!closed) link.request("send", data, type);
                    done("Copied to computer");
                }
            } catch (Exception error) {
                done("Transfer failed. Check the clipboard, pairing and Tailscale.");
            }
        }).start();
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
