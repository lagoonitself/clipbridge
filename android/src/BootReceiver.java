package io.clipbridge.android;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }
        if (Setup.address(context).isEmpty()) return;
        AutoSyncService.ensureEnabledWithSecureSettings(context);
        try {
            context.startForegroundService(new Intent(context, Receiver.class));
        } catch (Throwable ignored) {}
    }
}
