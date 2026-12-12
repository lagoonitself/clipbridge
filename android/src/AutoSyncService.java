package io.clipbridge.android;

import android.accessibilityservice.AccessibilityService;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.PixelFormat;
import android.os.*;
import android.view.*;
import android.view.accessibility.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

public final class AutoSyncService extends AccessibilityService {
    private static final String[] COPY_WORDS = {
        "copy", "copi", "cut", "clip",
        "kopier", "copia", "kopya",
        "\u30b3\u30d4\u30fc", "\u590d\u5236", "\ubcf5\uc0ac"
    };

    private static volatile AutoSyncService instance;
    private static volatile boolean connectedToHost;
    private static volatile String hostStatus = "Off";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService sender = Executors.newSingleThreadExecutor();
    private final Watcher.Listener watcherListener = (ok, status) -> {
        connectedToHost = ok;
        hostStatus = status;
    };
    private final ClipboardManager.OnPrimaryClipChangedListener clipListener =
        () -> scheduleCheck(50);
    private final Runnable checkTask = this::readClipboard;

    private WindowManager windows;
    private ClipboardManager clipboard;
    private View activeOverlay;
    private Runnable overlayTimeout;
    private boolean readingOverlay;
    private long lastSelectionAt;
    private Thread logThread;
    private java.lang.Process logProcess;
    private volatile boolean stopped;

    static boolean isRunning() {
        return instance != null;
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

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        stopped = false;
        instance = this;
        windows = getSystemService(WindowManager.class);
        clipboard = getSystemService(ClipboardManager.class);
        if (clipboard != null) clipboard.addPrimaryClipChangedListener(clipListener);
        syncWatcher();
        startLogWatcherIfPermitted();
    }

    private void syncWatcher() {
        if (!Setup.address(this).isEmpty()) {
            Watcher.start(this, watcherListener);
            Watcher.wake();
        } else {
            Watcher.stop(watcherListener);
            connectedToHost = false;
            hostStatus = "Pair a computer first";
        }
    }

    private void startLogWatcherIfPermitted() {
        if (checkSelfPermission("android.permission.READ_LOGS") != PackageManager.PERMISSION_GRANTED) return;
        if (logThread != null) return;
        logThread = new Thread(() -> {
            String pkg = getPackageName();
            try {
                logProcess = Runtime.getRuntime().exec(
                    new String[]{"logcat", "-T", "1", "-v", "raw", "ClipboardService:E", "*:S"});
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(logProcess.getInputStream()))) {
                    String line;
                    while (!stopped && (line = reader.readLine()) != null) {
                        if (line.contains(pkg)) scheduleCheck(100);
                    }
                }
            } catch (Exception ignored) {
            }
        }, "ClipbridgeLogWatch");
        logThread.setDaemon(true);
        logThread.start();
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || stopped) return;
        if (Setup.address(this).isEmpty() || !Watcher.unlocked(this)) return;
        CharSequence pkgSeq = event.getPackageName();
        String pkg = pkgSeq != null ? pkgSeq.toString() : "";
        if (getPackageName().equals(pkg)) return;

        int type = event.getEventType();
        if (type == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED) {
            lastSelectionAt = SystemClock.elapsedRealtime();
            return;
        }
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (("com.android.systemui".equals(pkg) || pkg.contains("clipboard"))
                    && !event.isFullScreen()
                    && (event.getContentChangeTypes() == 0 || hasCopyWord(eventText(event)))) {
                scheduleCheck(150);
            }
            return;
        }
        if (type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            CharSequence cls = event.getClassName();
            boolean isToast = cls != null && cls.toString().contains("Toast");
            if (isToast || hasCopyWord(eventText(event))) {
                scheduleCheck(150);
            }
            return;
        }
        if (type == AccessibilityEvent.TYPE_VIEW_CLICKED
                || type == AccessibilityEvent.TYPE_VIEW_CONTEXT_CLICKED) {
            if (hasCopyWord(eventText(event)) || hasCopyWord(event.getContentDescription())) {
                scheduleCheck(200);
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
                scheduleCheck(200);
            } else if (!editable && !imeWindow
                    && lastSelectionAt > 0
                    && (SystemClock.elapsedRealtime() - lastSelectionAt) < 8000) {
                lastSelectionAt = 0;
                scheduleCheck(220);
            }
        }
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
        String lower = raw.toString().toLowerCase(Locale.ROOT);
        for (String word : COPY_WORDS) {
            if (lower.contains(word)) return true;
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
        if (stopped) return;
        main.removeCallbacks(checkTask);
        main.postDelayed(checkTask, delayMs);
    }

    private void readClipboard() {
        if (stopped || readingOverlay || clipboard == null) return;
        if (Setup.address(this).isEmpty() || !Watcher.unlocked(this)) return;

        try {
            ClipData direct = clipboard.getPrimaryClip();
            if (direct != null && direct.getItemCount() > 0) {
                processClip(direct);
                return;
            }
        } catch (Exception ignored) {
        }

        if (windows == null) return;
        readingOverlay = true;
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
                try {
                    clip = clipboard.getPrimaryClip();
                } catch (Exception ignored) {
                }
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
        overlayTimeout = () -> removeOverlay(view);
        main.postDelayed(overlayTimeout, 600);
        try {
            windows.addView(view, params);
        } catch (Exception error) {
            removeOverlay(view);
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
            } catch (Exception ignored) {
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

        sender.execute(() -> {
            if (stopped) return;
            try {
                ClipState.Payload payload = ClipState.extract(this, clip, address);
                if (payload == null) return;
                if (ClipState.isSameDigest(payload.digest)) {
                    ClipState.recordTimestamp(timestamp);
                    return;
                }
                ClipState.send(address, payload, timestamp);
            } catch (Exception ignored) {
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
        sender.shutdownNow();
    }
}
