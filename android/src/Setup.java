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

    static boolean syncSensitive(Context context) {
        return context.getSharedPreferences("pair", MODE_PRIVATE)
            .getBoolean("sync_sensitive", false);
    }

    static boolean hideClipboardToast(Context context) {
        return context.getSharedPreferences("pair", MODE_PRIVATE)
            .getBoolean("hide_toast", false);
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private LinearLayout layout;
    private TextView statusDashboard;
    private String lastUiFingerprint = "";

    private final Runnable refreshStatus = new Runnable() {
        @Override public void run() {
            String fp = uiFingerprint();
            if (!fp.equals(lastUiFingerprint)) {
                showSetup();
                return;
            }
            if (statusDashboard != null) {
                statusDashboard.setText(buildDashboard());
            }
            main.postDelayed(this, 1000);
        }
    };

    private String uiFingerprint() {
        return ShizukuClient.isInstalled(this) + ":"
            + ShizukuClient.isReady() + ":"
            + ShizukuClient.hasPermission() + ":"
            + ShizukuClient.isActive() + ":"
            + AutoSyncService.isRunning() + ":"
            + Receiver.isRunning();
    }

    private String buildDashboard() {
        StringBuilder sb = new StringBuilder();
        sb.append("Computer: ").append(SyncCoordinator.macStatus()).append('\n');
        sb.append("Auto-send: ").append(SyncCoordinator.sendModeSummary(this)).append('\n');
        sb.append("Auto-receive: ").append(
            (Receiver.isRunning() || AutoSyncService.isRunning()) ? "Active (instant)" : "Off"
        ).append('\n');
        sb.append("Last sent: ").append(SyncCoordinator.lastSentSummary()).append('\n');
        sb.append("Last received: ").append(SyncCoordinator.lastReceivedSummary());
        String err = SyncCoordinator.lastErrorSummary();
        if (err != null && !err.isEmpty()) {
            sb.append("\nNote: ").append(err);
        }
        return sb.toString();
    }

    private void text(String value, int size) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setPadding(0, 14, 0, 10);
        layout.addView(view);
    }

    private TextView statusBox(String value) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(15);
        view.setPadding(24, 20, 24, 20);
        view.setBackgroundColor(0x14000000);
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

    private void checkbox(String label, boolean checked, CompoundButton.OnCheckedChangeListener listener) {
        CheckBox cb = new CheckBox(this);
        cb.setText(label);
        cb.setChecked(checked);
        cb.setPadding(8, 12, 8, 12);
        cb.setOnCheckedChangeListener(listener);
        layout.addView(cb);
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
        if (!address(this).isEmpty()) {
            ShizukuClient.ensureMonitorBound();
            AutoSyncService.tryStartLogWatcher();
        }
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
        SyncCoordinator.onPairingChanged();
        AutoSyncService.refresh();
        ShizukuClient.ensureMonitorBound();
        startReceiverIfPermitted(false);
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
        statusDashboard = null;
        ScrollView scroll = new ScrollView(this);
        layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        layout.setPadding(pad, pad * 2, pad, pad * 2);
        scroll.addView(layout);
        setContentView(scroll);
        text("Clipbridge", 30);

        if (address(this).isEmpty()) {
            text("Scan the QR code on your computer and tap Open in Clipbridge Android app — or paste the private /sync/ URL below.", 16);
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

        lastUiFingerprint = uiFingerprint();
        statusDashboard = statusBox(buildDashboard());

        // Tier 1: Shizuku (UID 2000) — true hands-free sync
        text("1. True hands-free sync (Recommended)", 20);
        text("Catches every copy in any app with zero focus stealing and keeps your keyboard. Uses Shizuku (no root; start once via Wireless Debugging).", 15);
        if (ShizukuClient.isActive()) {
            button("Shell clipboard monitor active ✓", () ->
                Toast.makeText(this, "Copy anything in any app and paste on your computer.", Toast.LENGTH_SHORT).show());
        } else if (ShizukuClient.isReady() && !ShizukuClient.hasPermission()) {
            button("Authorize Shizuku (1 tap)", ShizukuClient::requestPermission);
        } else if (ShizukuClient.isReady()) {
            button("Start Shell clipboard monitor", ShizukuClient::ensureMonitorBound);
        } else if (ShizukuClient.isInstalled(this)) {
            button("Open Shizuku (tap Start)", () -> {
                Intent launch = getPackageManager().getLaunchIntentForPackage(ShizukuClient.MANAGER_PACKAGE);
                if (launch != null) startActivity(launch);
            });
        } else {
            button("Install Shizuku", () ->
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/"))));
        }

        // Tier 2: Accessibility fallback
        text("2. Reboot fallback (Accessibility)", 20);
        boolean a11yOn = AutoSyncService.isRunning();
        text(a11yOn
            ? "Compatibility fallback is active. Stands down automatically while Shizuku is running and takes over after a reboot."
            : "Optional fallback if Shizuku is not started after a reboot. On Android 13+, tap Allow restricted settings first.", 15);
        button(a11yOn ? "Accessibility fallback (Active)" : "Enable Accessibility fallback", () -> {
            if (!AutoSyncService.ensureEnabledWithSecureSettings(this)) {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            } else {
                Toast.makeText(this, "Accessibility fallback enabled", Toast.LENGTH_SHORT).show();
            }
        });
        if (!a11yOn && Build.VERSION.SDK_INT >= 33) {
            button("Open App Info (Allow restricted settings)", () ->
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null))));
        }

        // Preferences
        text("3. Preferences", 20);
        checkbox("Sync passwords & sensitive copies", syncSensitive(this), (v, checked) ->
            getSharedPreferences("pair", MODE_PRIVATE).edit().putBoolean("sync_sensitive", checked).apply());
        checkbox("Hide Android 'pasted from clipboard' toast", hideClipboardToast(this), (v, checked) -> {
            getSharedPreferences("pair", MODE_PRIVATE).edit().putBoolean("hide_toast", checked).apply();
            ShizukuClient.setHideToast(checked);
            if (checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS")
                    == PackageManager.PERMISSION_GRANTED) {
                try {
                    Settings.Secure.putInt(getContentResolver(),
                        "clipboard_show_access_notifications", checked ? 0 : 1);
                } catch (Throwable ignored) {}
            }
        });

        // Background receive & manual actions
        text("4. Sync service & manual actions", 20);
        if (Receiver.isRunning()) {
            button("Stop background sync service", () -> {
                stopService(new Intent(this, Receiver.class));
                Toast.makeText(this, "Background sync stopped", Toast.LENGTH_SHORT).show();
            });
        } else {
            button("Start background sync service", () -> startReceiverIfPermitted(true));
        }
        button("Send current clipboard now", () -> startActivity(new Intent(this, SyncActivity.class)));
        button("Receive from computer once", () ->
            startActivity(new Intent(this, SyncActivity.class).setAction("receive")));
        button("Forget computer", () -> {
            stopService(new Intent(this, Receiver.class));
            ShizukuClient.stopMonitor(true);
            getSharedPreferences("pair", MODE_PRIVATE).edit().remove("url").apply();
            SyncCoordinator.onPairingChanged();
            AutoSyncService.refresh();
            showSetup();
        });

        main.postDelayed(refreshStatus, 1000);
    }

    private void startReceiverIfPermitted(boolean requestPrompt) {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                != PackageManager.PERMISSION_GRANTED) {
            if (requestPrompt) {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
            }
            return;
        }
        startForegroundService(new Intent(this, Receiver.class));
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code == 1 && results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            startForegroundService(new Intent(this, Receiver.class));
            showSetup();
        }
    }
}
