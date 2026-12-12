package io.clipbridge.android;

import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import java.io.IOException;

public final class Setup extends Activity {
    static String address(Context context) {
        return context.getSharedPreferences("pair", MODE_PRIVATE).getString("url", "");
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private LinearLayout layout;
    private TextView autoStatusView;
    private boolean lastAutoOn;
    private final Runnable refreshStatus = new Runnable() {
        @Override public void run() {
            boolean nowOn = AutoSyncService.isRunning();
            if (nowOn != lastAutoOn) {
                showSetup();
                return;
            }
            if (autoStatusView != null) {
                autoStatusView.setText(autoStatusMessage(nowOn));
            }
            main.postDelayed(this, 1000);
        }
    };

    private void text(String value, int size) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setPadding(0, 16, 0, 16);
        layout.addView(view);
    }

    private TextView statusText(String value) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(16);
        view.setPadding(0, 12, 0, 16);
        layout.addView(view);
        return view;
    }

    private void button(String label, Runnable action) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setOnClickListener(v -> action.run());
        layout.addView(button);
    }

    private String autoStatusMessage(boolean autoOn) {
        if (autoOn) {
            return "Status: Active (" + AutoSyncService.statusText()
                + "). Copy on Android or your computer and paste on the other. Keep Tailscale connected.";
        }
        return "Status: Off. Enable Clipbridge Automatic Sync in Accessibility Settings so copying on either device syncs automatically with no tapping. On Android 13+, tap Open App Info first and choose ⋮ → Allow restricted settings.";
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        handleDeepLink(getIntent());
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleDeepLink(intent);
    }

    @Override protected void onResume() {
        super.onResume();
        showSetup();
    }

    @Override protected void onPause() {
        main.removeCallbacks(refreshStatus);
        super.onPause();
    }

    private void handleDeepLink(Intent intent) {
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction())) return;
        Uri data = intent.getData();
        intent.setData(null);
        if (data == null || !"clipbridge".equals(data.getScheme())) return;
        String authority = data.getEncodedAuthority();
        String path = data.getEncodedPath();
        if (authority == null || path == null) return;
        String url = "http://" + authority + path;
        try {
            new Link(url);
        } catch (IOException e) {
            Toast.makeText(this, "Invalid pairing link.", Toast.LENGTH_SHORT).show();
            return;
        }
        String current = address(this);
        if (!current.isEmpty() && !current.equals(url)) {
            new AlertDialog.Builder(this)
                .setTitle("Pair new computer?")
                .setMessage("Replace the currently paired computer with " + data.getHost() + "?")
                .setPositiveButton("Pair", (d, w) -> completePair(url))
                .setNegativeButton("Cancel", null)
                .show();
            return;
        }
        completePair(url);
    }

    private void completePair(String url) {
        getSharedPreferences("pair", MODE_PRIVATE).edit().putString("url", url).apply();
        ClipState.reset();
        AutoSyncService.refresh();
        ClipboardManager cb = getSystemService(ClipboardManager.class);
        ClipData clip = cb != null ? cb.getPrimaryClip() : null;
        if (clip != null && clip.getItemCount() > 0
                && url.contentEquals(String.valueOf(clip.getItemAt(0).getText()))) {
            cb.clearPrimaryClip();
        }
        Toast.makeText(this, "Computer paired", Toast.LENGTH_SHORT).show();
        showSetup();
    }

    private void showSetup() {
        main.removeCallbacks(refreshStatus);
        autoStatusView = null;
        ScrollView scroll = new ScrollView(this);
        layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        layout.setPadding(pad, pad * 2, pad, pad * 2);
        scroll.addView(layout);
        setContentView(scroll);
        text("Clipbridge", 30);
        if (address(this).isEmpty()) {
            text("Scan the QR code on your computer and tap Open in Clipbridge Android app — or paste the private /sync/ URL below.", 17);
            EditText box = new EditText(this);
            box.setHint("Private sync URL");
            box.setSingleLine();
            box.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            box.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            box.setSaveEnabled(false);
            layout.addView(box);
            button("Pair computer", () -> {
                String url = box.getText().toString().trim();
                try { new Link(url); }
                catch (IOException e) { box.setError("Paste the complete private /sync/ URL."); return; }
                completePair(url);
            });
            return;
        }
        lastAutoOn = AutoSyncService.isRunning();
        text("Automatic two-way sync", 21);
        autoStatusView = statusText(autoStatusMessage(lastAutoOn));
        button(lastAutoOn ? "Accessibility Settings (Active)" : "Enable automatic two-way sync", () ->
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        if (!lastAutoOn && Build.VERSION.SDK_INT >= 33) {
            button("Open App Info (Allow restricted settings)", () ->
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null))));
        }
        text("Manual & receive-only", 21);
        text("Use these if you prefer not to enable Accessibility, or to force a transfer right now.", 16);
        button("Start automatic receive", () -> {
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
            } else startReceiver();
        });
        button("Stop automatic receive", () -> {
            stopService(new Intent(this, Receiver.class));
            Toast.makeText(this, "Automatic receive stopped", Toast.LENGTH_SHORT).show();
        });
        button("Receive once", () -> startActivity(new Intent(this, SyncActivity.class).setAction("receive")));
        button("Send current clipboard", () -> startActivity(new Intent(this, SyncActivity.class)));
        button("Forget computer", () -> {
            stopService(new Intent(this, Receiver.class));
            getSharedPreferences("pair", MODE_PRIVATE).edit().clear().apply();
            ClipState.reset();
            AutoSyncService.refresh();
            showSetup();
        });
        main.postDelayed(refreshStatus, 1000);
    }

    private void startReceiver() {
        startForegroundService(new Intent(this, Receiver.class));
        Toast.makeText(this, "Starting automatic receive", Toast.LENGTH_SHORT).show();
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code == 1 && results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED)
            startReceiver();
    }
}
