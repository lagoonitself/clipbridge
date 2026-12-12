package io.clipbridge.android;

import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.net.Uri;
import android.os.Build;
import android.os.Process;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

final class ShellContext extends ContextWrapper {
    static final String SHELL_PACKAGE = "com.android.shell";
    private static volatile ShellContext instance;

    private ShellContext(Context base) {
        super(base);
    }

    static synchronized ShellContext get(Context fallbackBase) {
        if (instance != null) return instance;
        Context sys = resolveSystemContext();
        if (sys == null) sys = fallbackBase;
        if (sys == null) throw new IllegalStateException("No system context available");
        instance = new ShellContext(sys);
        return instance;
    }

    private static Context resolveSystemContext() {
        try {
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Object thread = atClass.getMethod("currentActivityThread").invoke(null);
            if (thread == null) {
                Constructor<?> ctor = atClass.getDeclaredConstructor();
                ctor.setAccessible(true);
                thread = ctor.newInstance();
                setField(atClass, null, "sCurrentActivityThread", thread);
                setField(atClass, thread, "mSystemThread", true);
                if (Build.VERSION.SDK_INT >= 31) {
                    try {
                        Class<?> ccClass = Class.forName("android.app.ConfigurationController");
                        Class<?> atiClass = Class.forName("android.app.ActivityThreadInternal");
                        Constructor<?> ccCtor = ccClass.getDeclaredConstructor(atiClass);
                        ccCtor.setAccessible(true);
                        setField(atClass, thread, "mConfigurationController", ccCtor.newInstance(thread));
                    } catch (Throwable ignored) {}
                }
                try {
                    Class<?> bindClass = Class.forName("android.app.ActivityThread$AppBindData");
                    Constructor<?> bindCtor = bindClass.getDeclaredConstructor();
                    bindCtor.setAccessible(true);
                    Object bindData = bindCtor.newInstance();
                    android.content.pm.ApplicationInfo info = new android.content.pm.ApplicationInfo();
                    info.packageName = SHELL_PACKAGE;
                    setField(bindClass, bindData, "appInfo", info);
                    setField(atClass, thread, "mBoundApplication", bindData);
                } catch (Throwable ignored) {}
            }
            Method getSys = atClass.getDeclaredMethod("getSystemContext");
            getSys.setAccessible(true);
            return (Context) getSys.invoke(thread);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void setField(Class<?> cls, Object target, String name, Object value) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException ignored) {
            } catch (Throwable ignored) {
                return;
            }
        }
    }

    @Override public String getPackageName() { return SHELL_PACKAGE; }
    @Override public String getOpPackageName() { return SHELL_PACKAGE; }

    @Override
    public AttributionSource getAttributionSource() {
        if (Build.VERSION.SDK_INT >= 31) {
            return new AttributionSource.Builder(Process.myUid())
                .setPackageName(SHELL_PACKAGE)
                .build();
        }
        return super.getAttributionSource();
    }

    public int getDeviceId() { return 0; }

    @Override public Context getApplicationContext() { return this; }

    @Override
    public Context createPackageContext(String packageName, int flags) {
        return this;
    }

    @Override
    public Object getSystemService(String name) {
        Object service = super.getSystemService(name);
        if (service == null) return null;
        if (Context.CLIPBOARD_SERVICE.equals(name)
                || "semclipboard".equals(name)
                || Context.ACTIVITY_SERVICE.equals(name)) {
            setField(service.getClass(), service, "mContext", this);
        }
        return service;
    }

    static byte[] readContentUri(Context ctx, Uri uri, int maxBytes) throws IOException {
        try {
            InputStream stream = ctx.getContentResolver().openInputStream(uri);
            if (stream != null) {
                byte[] direct = Link.read(stream, maxBytes);
                if (direct.length > 0) return direct;
            }
        } catch (Throwable ignored) {}

        java.lang.Process proc = new ProcessBuilder("content", "read", "--uri", uri.toString()).start();
        try {
            byte[] data = Link.read(proc.getInputStream(), maxBytes);
            int code = proc.waitFor();
            if (code != 0 || data.length == 0) {
                throw new IOException("content read failed (" + code + ")");
            }
            return data;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted reading content URI", e);
        } finally {
            proc.destroy();
        }
    }

    static String sniffImageMime(byte[] data, String fallback) {
        if (data != null && data.length >= 12) {
            if (data[0] == (byte) 0x89 && data[1] == 0x50 && data[2] == 0x4E && data[3] == 0x47)
                return "image/png";
            if (data[0] == (byte) 0xFF && data[1] == (byte) 0xD8 && data[2] == (byte) 0xFF)
                return "image/jpeg";
            if (data[0] == 0x47 && data[1] == 0x49 && data[2] == 0x46 && data[3] == 0x38)
                return "image/gif";
            if (data[0] == 0x52 && data[1] == 0x49 && data[2] == 0x46 && data[3] == 0x46
                    && data[8] == 0x57 && data[9] == 0x45 && data[10] == 0x42 && data[11] == 0x50)
                return "image/webp";
            if (data[0] == 0x42 && data[1] == 0x4D)
                return "image/bmp";
            if ((data[0] == 0x49 && data[1] == 0x49 && data[2] == 0x2A && data[3] == 0x00)
                    || (data[0] == 0x4D && data[1] == 0x4D && data[2] == 0x00 && data[3] == 0x2A))
                return "image/tiff";
            if (data[4] == 0x66 && data[5] == 0x74 && data[6] == 0x79 && data[7] == 0x70) {
                String brand = new String(data, 8, 4);
                if (brand.startsWith("hei") || brand.startsWith("mif")) return "image/heic";
                if (brand.startsWith("avi")) return "image/avif";
            }
        }
        return (fallback != null && fallback.startsWith("image/") && !fallback.equals("image/*"))
            ? fallback : null;
    }
}
