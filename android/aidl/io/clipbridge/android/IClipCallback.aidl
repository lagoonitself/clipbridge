package io.clipbridge.android;

import android.os.ParcelFileDescriptor;

interface IClipCallback {
    oneway void onClip(
        String mime,
        long timestamp,
        boolean sensitive,
        boolean remote,
        String origin,
        in ParcelFileDescriptor dataFd,
        int size
    );
    oneway void onStatus(boolean active, String detail);
}
