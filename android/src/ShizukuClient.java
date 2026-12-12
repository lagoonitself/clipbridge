package io.clipbridge.android;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import moe.shizuku.server.IShizukuApplication;
import moe.shizuku.server.IShizukuService;
import moe.shizuku.server.IShizukuServiceConnection;

final class ShizukuClient {
    static final String MANAGER_PACKAGE = "moe.shizuku.privileged.api";
    private static final int SERVER_API_VERSION = 13;
    private static final int SERVICE_VERSION_CODE = 2;

    private static final String ATTACH_API_VERSION = "shizuku:attach-api-version";
    private static final String ATTACH_PACKAGE_NAME = "shizuku:attach-package-name";
    private static final String BIND_SERVER_UID = "shizuku:attach-reply-uid";
    private static final String BIND_SERVER_VERSION = "shizuku:attach-reply-version";
    private static final String BIND_PERMISSION_GRANTED = "shizuku:attach-reply-permission-granted";
    private static final String REPLY_ALLOWED = "shizuku:request-permission-reply-allowed";

    private static final String ARG_COMPONENT = "shizuku:user-service-arg-component";
    private static final String ARG_DEBUGGABLE = "shizuku:user-service-arg-debuggable";
    private static final String ARG_VERSION_CODE = "shizuku:user-service-arg-version-code";
    private static final String ARG_DAEMON = "shizuku:user-service-arg-daemon";
    private static final String ARG_USE_32 = "shizuku:user-service-arg-use-32-bit-app-process";
    private static final String ARG_PROCESS_NAME = "shizuku:user-service-arg-process-name";
    private static final String ARG_TAG = "shizuku:user-service-arg-tag";
    private static final String ARG_REMOVE = "shizuku:user-service-remove";

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final ExecutorService io = Executors.newSingleThreadExecutor();

    private static volatile Context appContext;
    private static volatile IBinder shizukuBinder;
    private static volatile IShizukuService shizukuService;
    private static volatile boolean binderReady;
    private static volatile boolean permissionGranted;
    private static volatile int serverUid = -1;
    private static volatile int serverVersion = -1;
    private static volatile IClipMonitor monitor;
    private static volatile boolean monitorActive;
    private static volatile boolean binding;
    private static volatile boolean bootstrapped;
    private static volatile String statusDetail = "Not running";

    private static final IBinder.DeathRecipient SHIZUKU_DEATH = () -> {
        shizukuBinder = null;
        shizukuService = null;
        binderReady = false;
        permissionGranted = false;
        serverUid = -1;
        monitor = null;
        monitorActive = false;
        binding = false;
        statusDetail = "Paused · Start Shizuku";
        SyncCoordinator.onSourceStateChanged();
    };

    private static final IShizukuApplication APP_CALLBACK = new IShizukuApplication.Stub() {
        @Override
        public void bindApplication(Bundle data) {
            if (data != null) {
                serverUid = data.getInt(BIND_SERVER_UID, -1);
                serverVersion = data.getInt(BIND_SERVER_VERSION, -1);
                permissionGranted = data.getBoolean(BIND_PERMISSION_GRANTED, false);
            }
            binderReady = true;
            statusDetail = permissionGranted ? "Connecting monitor…" : "Permission needed";
            SyncCoordinator.onSourceStateChanged();
            if (permissionGranted) {
                main.post(ShizukuClient::ensureMonitorBound);
            }
        }

        @Override
        public void dispatchRequestPermissionResult(int requestCode, Bundle data) {
            permissionGranted = data != null && data.getBoolean(REPLY_ALLOWED, false);
            statusDetail = permissionGranted ? "Authorized · Starting…" : "Permission denied";
            SyncCoordinator.onSourceStateChanged();
            if (permissionGranted) {
                main.post(ShizukuClient::ensureMonitorBound);
            }
        }

        @Override
        public void showPermissionConfirmation(int uid, int pid, String pkg, int code) {}
    };

    private static final IClipCallback CLIP_CALLBACK = new IClipCallback.Stub() {
        @Override
        public void onClip(String mime, long timestamp, boolean sensitive, boolean remote,
                String origin, ParcelFileDescriptor dataFd, int size) {
            if (dataFd == null) return;
            io.execute(() -> {
                try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(dataFd)) {
                    byte[] data = Link.read(in, Link.MAX);
                    if (data.length > 0 && appContext != null) {
                        SyncCoordinator.onShellClip(appContext, mime, data, timestamp,
                            sensitive, remote, origin);
                    }
                } catch (Throwable error) {
                    SyncCoordinator.recordSendFailure("Shell pipe error: " + error.getMessage());
                }
            });
        }

        @Override
        public void onStatus(boolean active, String detail) {
            monitorActive = active;
            statusDetail = detail != null ? detail : (active ? "Active" : "Stopped");
            SyncCoordinator.onSourceStateChanged();
        }
    };

    private static final IShizukuServiceConnection MONITOR_CONN = new IShizukuServiceConnection.Stub() {
        @Override
        public void connected(IBinder service) {
            binding = false;
            monitor = IClipMonitor.Stub.asInterface(service);
            try {
                service.linkToDeath(() -> {
                    monitor = null;
                    monitorActive = false;
                    statusDetail = "Monitor disconnected";
                    SyncCoordinator.onSourceStateChanged();
                    if (isReady() && hasPermission()) {
                        main.postDelayed(ShizukuClient::ensureMonitorBound, 2000);
                    }
                }, 0);
            } catch (RemoteException ignored) {}
            io.execute(() -> {
                IClipMonitor m = monitor;
                Context ctx = appContext;
                if (m == null || ctx == null) return;
                try {
                    if (!bootstrapped) {
                        bootstrapped = true;
                        m.bootstrapApp(ctx.getPackageName(), Setup.hideClipboardToast(ctx));
                    }
                    m.start(CLIP_CALLBACK);
                    monitorActive = true;
                    statusDetail = "Active (Shell UID " + serverUid + ")";
                } catch (Throwable error) {
                    monitorActive = false;
                    statusDetail = "Monitor start failed: " + error.getMessage();
                }
                SyncCoordinator.onSourceStateChanged();
            });
        }

        @Override
        public void died() {
            binding = false;
            monitor = null;
            monitorActive = false;
            statusDetail = "Monitor stopped";
            SyncCoordinator.onSourceStateChanged();
        }
    };

    static IBinder getBinder() {
        return shizukuBinder;
    }

    static boolean isInstalled(Context ctx) {
        try {
            ctx.getPackageManager().getPackageInfo(MANAGER_PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    static boolean isReady() {
        return binderReady && shizukuBinder != null && shizukuBinder.pingBinder();
    }

    static boolean hasPermission() {
        if (!isReady()) return false;
        if (permissionGranted) return true;
        try {
            IShizukuService svc = shizukuService;
            if (svc != null && svc.checkSelfPermission()) {
                permissionGranted = true;
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    static boolean isActive() {
        return isReady() && monitor != null && monitorActive;
    }

    static String statusDetail() {
        return statusDetail;
    }

    static synchronized void onBinderReceived(Context ctx, IBinder binder) {
        appContext = ctx.getApplicationContext();
        if (shizukuBinder == binder && binder != null && binder.pingBinder()) return;
        if (shizukuBinder != null) {
            try { shizukuBinder.unlinkToDeath(SHIZUKU_DEATH, 0); } catch (Throwable ignored) {}
        }
        shizukuBinder = binder;
        shizukuService = IShizukuService.Stub.asInterface(binder);
        bootstrapped = false;
        try {
            binder.linkToDeath(SHIZUKU_DEATH, 0);
        } catch (Throwable ignored) {}
        String pkg = appContext.getPackageName();
        try {
            if (!attachV13(binder, pkg)) {
                attachV11(binder, pkg);
            }
        } catch (Throwable error) {
            statusDetail = "Shizuku attach failed";
            SyncCoordinator.onSourceStateChanged();
        }
    }

    private static boolean attachV13(IBinder binder, String pkg) throws RemoteException {
        Bundle args = new Bundle();
        args.putInt(ATTACH_API_VERSION, SERVER_API_VERSION);
        args.putString(ATTACH_PACKAGE_NAME, pkg);
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken("moe.shizuku.server.IShizukuService");
            data.writeStrongBinder(APP_CALLBACK.asBinder());
            data.writeInt(1);
            args.writeToParcel(data, 0);
            boolean ok = binder.transact(18, data, reply, 0);
            reply.readException();
            return ok;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static boolean attachV11(IBinder binder, String pkg) throws RemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken("moe.shizuku.server.IShizukuService");
            data.writeStrongBinder(APP_CALLBACK.asBinder());
            data.writeString(pkg);
            boolean ok = binder.transact(14, data, reply, 0);
            reply.readException();
            return ok;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    static void requestPermission() {
        IShizukuService svc = shizukuService;
        if (!isReady() || svc == null) return;
        try {
            svc.requestPermission(1);
        } catch (Throwable error) {
            statusDetail = "Permission request failed";
            SyncCoordinator.onSourceStateChanged();
        }
    }

    static synchronized void ensureMonitorBound() {
        Context ctx = appContext;
        IShizukuService svc = shizukuService;
        if (ctx == null || svc == null || !isReady() || !hasPermission()) return;
        if (Setup.address(ctx).isEmpty()) return;
        if (monitor != null && monitorActive) return;
        if (binding) return;
        binding = true;
        Bundle args = new Bundle();
        args.putParcelable(ARG_COMPONENT,
            new ComponentName(ctx.getPackageName(), ShellClipService.class.getName()));
        args.putBoolean(ARG_DEBUGGABLE, false);
        args.putInt(ARG_VERSION_CODE, SERVICE_VERSION_CODE);
        args.putBoolean(ARG_DAEMON, true);
        args.putBoolean(ARG_USE_32, false);
        args.putString(ARG_PROCESS_NAME, "clipmonitor");
        args.putString(ARG_TAG, "clipmonitor");
        io.execute(() -> {
            try {
                svc.addUserService(MONITOR_CONN, args);
            } catch (Throwable error) {
                binding = false;
                statusDetail = "Bind failed: " + error.getMessage();
                SyncCoordinator.onSourceStateChanged();
            }
        });
    }

    static void setHideToast(boolean hide) {
        IClipMonitor m = monitor;
        if (m == null) return;
        io.execute(() -> {
            try { m.setHideToast(hide); } catch (Throwable ignored) {}
        });
    }

    static synchronized void stopMonitor(boolean remove) {
        binding = false;
        monitorActive = false;
        IClipMonitor m = monitor;
        monitor = null;
        IShizukuService svc = shizukuService;
        Context ctx = appContext;
        io.execute(() -> {
            if (m != null) {
                try { m.stop(); } catch (Throwable ignored) {}
            }
            if (remove && svc != null && ctx != null) {
                Bundle args = new Bundle();
                args.putParcelable(ARG_COMPONENT,
                    new ComponentName(ctx.getPackageName(), ShellClipService.class.getName()));
                args.putString(ARG_TAG, "clipmonitor");
                args.putBoolean(ARG_REMOVE, true);
                try { svc.removeUserService(null, args); } catch (Throwable ignored) {}
            }
        });
        SyncCoordinator.onSourceStateChanged();
    }
}
