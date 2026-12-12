package io.clipbridge.android;

import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.os.*;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import java.io.IOException;

public final class Setup extends Activity {
    static String address(Context context) {
        return context.getSharedPreferences("pair", MODE_PRIVATE).getString("url", "");
    }

    private LinearLayout layout;

    private void text(String value, int size) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setPadding(0, 20, 0, 20);
        layout.addView(view);
    }

    private void button(String label, Runnable action) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setOnClickListener(v -> action.run());
        layout.addView(button);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }

    @Override protected void onResume() {
        super.onResume();
        showSetup();
    }

    private void showSetup() {
        ScrollView scroll = new ScrollView(this);
        layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        layout.setPadding(pad, pad * 2, pad, pad * 2);
        scroll.addView(layout);
        setContentView(scroll);
        text("Clipbridge", 30);
        if (address(this).isEmpty()) {
            text("Scan the QR on your computer, copy the private URL from setup and paste it here.", 17);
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
                getSharedPreferences("pair", MODE_PRIVATE).edit().putString("url", url).apply();
                ClipboardManager cb = getSystemService(ClipboardManager.class);
                ClipData clip = cb.getPrimaryClip();
                if (clip != null && url.contentEquals(String.valueOf(clip.getItemAt(0).getText())))
                    cb.clearPrimaryClip();
                showSetup();
            });
            return;
        }
        text("Computer → Android", 21);
        text("Automatically replace this phone’s clipboard with new computer copies while unlocked. This includes passwords and can overwrite unsent items. Keep Tailscale connected.", 16);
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
        text("Android → Computer", 21);
        text("Copy text or an image, then tap the Clipbridge home-screen widget or Quick Settings tile. Add either from your phone’s widget or tile picker.", 16);
        button("Send current clipboard", () -> startActivity(new Intent(this, SyncActivity.class)));
        button("Forget computer", () -> {
            stopService(new Intent(this, Receiver.class));
            getSharedPreferences("pair", MODE_PRIVATE).edit().clear().apply();
            showSetup();
        });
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
