package io.clipbridge.android;

import io.clipbridge.android.IClipCallback;

interface IClipMonitor {
    void start(IClipCallback callback) = 1;
    void stop() = 2;
    void bootstrapApp(String packageName, boolean hideToast) = 3;
    void setHideToast(boolean hideToast) = 4;
    String ping() = 5;
    void destroy() = 16777114;
}
