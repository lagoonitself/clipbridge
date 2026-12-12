package io.clipbridge.android;

import android.app.*;
import android.content.*;
import android.os.Bundle;
import android.view.WindowManager;
import android.widget.*;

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
        long timestamp = clip != null && clip.getDescription() != null
            ? clip.getDescription().getTimestamp() : 0;
        new Thread(() -> {
            try {
                if (receive) {
                    Link link = new Link(address);
                    byte[] data = link.request("receive", null, null);
                    if (data == null) { done("Computer clipboard is empty"); return; }
                    if (!closed) Pictures.copy(this, link.type, data);
                    done("Copied to phone");
                } else {
                    if (clip == null || clip.getItemCount() == 0) { done("Copy something first"); return; }
                    ClipState.Payload payload = ClipState.extract(this, clip, address);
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
