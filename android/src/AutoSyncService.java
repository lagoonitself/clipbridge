package io.clipbridge.android;

import android.accessibilityservice.AccessibilityService;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.PixelFormat;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import android.view.accessibility.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

public final class AutoSyncService extends AccessibilityService {
    private static final Pattern COPY_WORD = Pattern.compile(
        "\\b(copy|copied|cut|clip|clipboard|kopier\\w*|copia\\w*|kopya\\w*)\\b",
        Pattern.CASE_INSENSITIVE
    );
    private static final String[] CJK_COPY = {"\u30b3\u30d4\u30fc", "\u590d\u5236", "\ubcf5\uc0ac"};

    private static volatile AutoSyncService instance;
    private static volatile boolean connectedToHost;
    private static volatile String hostStatus = "Off";
    private static volatile boolean logWatchActive;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService extractor = Executors.newSingleThreadExecutor();
    private final Watcher.Listener watcherListener = (ok, status) -> {
        connectedToHost = ok;
        hostStatus = status;
    };
    private final ClipboardManager.OnPrimaryClipChangedListener clipListener = () -> {
        if (!ShizukuClient.isActive()) scheduleCheck(50);
    };
    private final Runnable checkTask = this::readClipboard;

    private WindowManager windows;
    private ClipboardManager clipboard;
    private View activeOverlay;
    private Runnable overlayTimeout;
    private boolean readingOverlay;
    private boolean pendingRead;
    private long lastSelectionAt;
    private long lastSwitchReadAt;
    private long lastSelfReadAt;
    private String lastForegroundPkg = "";
    private Thread logThread;
    private java.lang.Process logProcess;
    private volatile boolean stopped;

    static boolean isRunning() {
        return instance != null;
    }

    static boolean isLogWatchActive() {
        return instance != null && logWatchActive;
    }

    static String statusText() {
        return instance == null ? "Off" : hostStatus;
    }

    static boolean isHostConnected() {
        return instance != null && connectedToHost;
    }

    static void refresh() {
        AutoSyncService service = instance;
        if (service != null) service.syncWatcher();
    }

    static void tryStartLogWatcher() {
        AutoSyncService service = instance;
        if (service != null) service.startLogWatcherIfPermitted();
    }

    static boolean ensureEnabledWithSecureSettings(Context context) {
        if (context.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS")
                != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        try {
            ContentResolver cr = context.getContentResolver();
            String component = context.getPackageName() + "/" + AutoSyncService.class.getName();
            String shortComp = context.getPackageName() + "/.AutoSyncService";
            String current = Settings.Secure.getString(cr,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (current == null) current = "";
            boolean present = false;
            for (String entry : current.split(":")) {
                if (component.equals(entry) || shortComp.equals(entry)) {
                    present = true;
                    break;
                }
            }
            if (!present) {
                String updated = current.isEmpty() ? component : current + ":" + component;
                Settings.Secure.putString(cr,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated);
            }
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        stopped = false;
        instance = this;
        windows = getSystemService(WindowManager.class);
        clipboard = getSystemService(ClipboardManager.class);
        if (clipboard != null) clipboard.addPrimaryClipChangedListener(clipListener);
        syncWatcher();
        startLogWatcherIfPermitted();
        ShizukuClient.ensureMonitorBound();
    }

    private void syncWatcher() {
        if (!Setup.address(this).isEmpty()) {
            Watcher.start(this, watcherListener);
            Watcher.wake();
            ShizukuClient.ensureMonitorBound();
        } else {
            Watcher.stop(watcherListener);
            connectedToHost = false;
            hostStatus = "Pair a computer first";
        }
    }

    private synchronized void startLogWatcherIfPermitted() {
        if (stopped) return;
        if (checkSelfPermission("android.permission.READ_LOGS") != PackageManager.PERMISSION_GRANTED) {
            logWatchActive = false;
            return;
        }
        if (logThread != null && logThread.isAlive()) return;
        logThread = new Thread(() -> {
            String pkg = getPackageName();
            int failures = 0;
            while (!stopped) {
                try {
                    logProcess = Runtime.getRuntime().exec(
                        new String[]{"logcat", "-T", "1", "-v", "raw", "ClipboardService:E", "*:S"});
                    logWatchActive = true;
                    try (BufferedReader reader = new BufferedReader(
                            new InputStreamReader(logProcess.getInputStream()))) {
                        String line;
                        while (!stopped && (line = reader.readLine()) != null) {
                            failures = 0;
                            if (ShizukuClient.isActive()) continue;
                            if (line.contains(pkg) && line.contains("Denying")) {
                                long now = SystemClock.elapsedRealtime();
                                // Ignore denial lines caused by our own read attempt.
                                if (now - lastSelfReadAt > 400) {
                                    scheduleCheck(100);
                                }
                            }
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    logWatchActive = false;
                    if (logProcess != null) {
                        logProcess.destroy();
                        logProcess = null;
                    }
                }
                if (stopped) break;
                failures++;
                if (failures > 3) break;
                try { Thread.sleep(2000L * failures); } catch (InterruptedException e) { break; }
            }
        }, "ClipbridgeLogWatch");
        logThread.setDaemon(true);
        logThread.start();
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || stopped) return;
        // Tier 1 (Shizuku / UID 2000) is active: stand down completely (zero focus steals).
        if (ShizukuClient.isActive()) return;
        if (Setup.address(this).isEmpty()) return;

        int type = event.getEventType();
        if (type == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            if (hasClipboardOverlayWindow() && Watcher.unlocked(this)) {
                scheduleCheck(120);
            }
            return;
        }

        CharSequence pkgSeq = event.getPackageName();
        String pkg = pkgSeq != null ? pkgSeq.toString() : "";
        if (getPackageName().equals(pkg)) return;

        if (type == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED) {
            lastSelectionAt = SystemClock.elapsedRealtime();
            return;
        }

        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if ("com.android.systemui".equals(pkg) || pkg.contains("clipboard")) {
                if (!event.isFullScreen() && hasCopyWord(eventText(event))) {
                    scheduleCheck(140);
                }
                return;
            }
            // Catch-up read on app switch: catches silent/icon-only/Ctrl+C copies invisibly.
            if (!pkg.isEmpty() && !pkg.equals(lastForegroundPkg) && event.isFullScreen()) {
                String prev = lastForegroundPkg;
                lastForegroundPkg = pkg;
                long now = SystemClock.elapsedRealtime();
                if (!prev.isEmpty() && now - lastSwitchReadAt > 1500 && Watcher.unlocked(this)) {
                    lastSwitchReadAt = now;
                    scheduleCheck(250);
                }
            }
            return;
        }

        if (type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            if (hasCopyWord(eventText(event))) {
                scheduleCheck(150);
            }
            return;
        }

        if (type == AccessibilityEvent.TYPE_VIEW_CLICKED
                || type == AccessibilityEvent.TYPE_VIEW_CONTEXT_CLICKED) {
            if (hasCopyWord(eventText(event)) || hasCopyWord(event.getContentDescription())) {
                scheduleCheck(180);
                return;
            }
            AccessibilityNodeInfo source = event.getSource();
            boolean editable = false;
            boolean imeWindow = false;
            boolean matched = false;
            if (source != null) {
                try {
                    editable = source.isEditable();
                    AccessibilityWindowInfo win = source.getWindow();
                    if (win != null) {
                        imeWindow = win.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD;
                        win.recycle();
                    }
                    if (!imeWindow) {
                        if (nodeHasCopyLabel(source)) {
                            matched = true;
                        } else if (!editable) {
                            for (AccessibilityNodeInfo.AccessibilityAction action : source.getActionList()) {
                                int id = action.getId();
                                if (id == AccessibilityNodeInfo.ACTION_COPY
                                        || id == AccessibilityNodeInfo.ACTION_CUT) {
                                    matched = true;
                                    break;
                                }
                            }
                        }
                    }
                } finally {
                    source.recycle();
                }
            }
            if (matched) {
                lastSelectionAt = 0;
                scheduleCheck(180);
            } else if (!editable && !imeWindow
                    && lastSelectionAt > 0
                    && (SystemClock.elapsedRealtime() - lastSelectionAt) < 6000) {
                lastSelectionAt = 0;
                scheduleCheck(220);
            }
        }
    }

    private boolean hasClipboardOverlayWindow() {
        try {
            List<AccessibilityWindowInfo> list = getWindows();
            if (list == null) return false;
            for (AccessibilityWindowInfo w : list) {
                CharSequence title = w.getTitle();
                if (title != null && hasCopyWord(title)) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static String eventText(AccessibilityEvent event) {
        List<CharSequence> texts = event.getText();
        if (texts == null || texts.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (CharSequence part : texts) {
            if (part != null) sb.append(part).append(' ');
        }
        return sb.toString();
    }

    private static boolean hasCopyWord(CharSequence raw) {
        if (raw == null || raw.length() == 0) return false;
        String text = raw.toString();
        if (COPY_WORD.matcher(text).find()) return true;
        for (String cjk : CJK_COPY) {
            if (text.contains(cjk)) return true;
        }
        return false;
    }

    private static boolean nodeHasCopyLabel(AccessibilityNodeInfo node) {
        if (hasCopyWord(node.getText()) || hasCopyWord(node.getContentDescription())) return true;
        int children = Math.min(node.getChildCount(), 4);
        for (int i = 0; i < children; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                try {
                    if (hasCopyWord(child.getText()) || hasCopyWord(child.getContentDescription())) {
                        return true;
                    }
                } finally {
                    child.recycle();
                }
            }
        }
        AccessibilityNodeInfo parent = node.getParent();
        if (parent != null) {
            try {
                if (hasCopyWord(parent.getText()) || hasCopyWord(parent.getContentDescription())) {
                    return true;
                }
            } finally {
                parent.recycle();
            }
        }
        return false;
    }

    private void scheduleCheck(long delayMs) {
        if (stopped || ShizukuClient.isActive()) return;
        if (readingOverlay) {
            pendingRead = true;
            return;
        }
        main.removeCallbacks(checkTask);
        main.postDelayed(checkTask, delayMs);
    }

    private void readClipboard() {
        if (stopped || ShizukuClient.isActive() || clipboard == null) return;
        if (readingOverlay) {
            pendingRead = true;
            return;
        }
        if (Setup.address(this).isEmpty() || !Watcher.unlocked(this)) return;
        if (windows == null) return;

        readingOverlay = true;
        pendingRead = false;
        final View view = new View(this) {
            private boolean done;
            private boolean retried;

            @Override public void onWindowFocusChanged(boolean focused) {
                super.onWindowFocusChanged(focused);
                if (!focused || done) return;
                attemptRead();
            }

            private void attemptRead() {
                if (done || activeOverlay != this) return;
                ClipData clip = null;
                lastSelfReadAt = SystemClock.elapsedRealtime();
                try {
                    clip = clipboard.getPrimaryClip();
                } catch (Exception ignored) {}
                if ((clip == null || clip.getItemCount() == 0) && !retried) {
                    retried = true;
                    postDelayed(this::attemptRead, 60);
                    return;
                }
                done = true;
                removeOverlay(this);
                if (clip != null && clip.getItemCount() > 0) {
                    processClip(clip);
                }
            }
        };

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
            1, 1,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        );
        params.gravity = Gravity.TOP | Gravity.START;
        activeOverlay = view;
        overlayTimeout = () -> {
            removeOverlay(view);
            SyncCoordinator.recordSendFailure("Overlay focus timed out");
        };
        main.postDelayed(overlayTimeout, 600);
        try {
            windows.addView(view, params);
        } catch (Exception error) {
            removeOverlay(view);
            SyncCoordinator.recordSendFailure("Overlay attach failed: " + error.getMessage());
        }
    }

    private void removeOverlay(View view) {
        if (overlayTimeout != null) {
            main.removeCallbacks(overlayTimeout);
            overlayTimeout = null;
        }
        if (activeOverlay == view) {
            activeOverlay = null;
            readingOverlay = false;
            try {
                if (windows != null) windows.removeView(view);
            } catch (Exception ignored) {}
            if (pendingRead && !stopped && !ShizukuClient.isActive()) {
                pendingRead = false;
                scheduleCheck(120);
            }
        }
    }

    private void processClip(ClipData clip) {
        if (clip == null || clip.getItemCount() == 0) return;
        if (ClipState.isFromRemote(clip)) return;
        ClipDescription desc = clip.getDescription();
        long timestamp = desc != null ? desc.getTimestamp() : 0;
        if (timestamp > 0 && ClipState.isSameTimestamp(timestamp)) return;
        String address = Setup.address(this);
        if (address.isEmpty()) return;
        boolean allowSensitive = Setup.syncSensitive(this);

        extractor.execute(() -> {
            if (stopped) return;
            try {
                ClipState.Payload payload = ClipState.extract(this, clip, address, allowSensitive);
                if (payload == null) return;
                SyncCoordinator.submit(address, payload, timestamp, "Accessibility");
            } catch (ClipState.SensitiveClipException e) {
                SyncCoordinator.recordSkipped("Skipped sensitive copy");
            } catch (ClipState.PairingUrlException e) {
                SyncCoordinator.recordSkipped("Skipped pairing URL");
            } catch (Exception error) {
                SyncCoordinator.recordSendFailure("Extract failed: " + error.getMessage());
            }
        });
    }

    @Override public void onInterrupt() {}

    @Override public boolean onUnbind(Intent intent) {
        cleanup();
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        cleanup();
        super.onDestroy();
    }

    private void cleanup() {
        stopped = true;
        logWatchActive = false;
        if (instance == this) instance = null;
        connectedToHost = false;
        hostStatus = "Off";
        main.removeCallbacks(checkTask);
        if (activeOverlay != null) removeOverlay(activeOverlay);
        if (clipboard != null) {
            try { clipboard.removePrimaryClipChangedListener(clipListener); }
            catch (Exception ignored) {}
        }
        if (logProcess != null) {
            logProcess.destroy();
            logProcess = null;
        }
        if (logThread != null) {
            logThread.interrupt();
            logThread = null;
        }
        Watcher.stop(watcherListener);
        extractor.shutdownNow();
    }
}
