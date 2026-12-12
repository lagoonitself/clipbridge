package io.clipbridge.android;

import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.TileService;

public final class SyncTile extends TileService {
    @Override public void onClick() {
        if (isLocked()) unlockAndRun(this::launch);
        else launch();
    }

    @SuppressWarnings("deprecation")
    private void launch() {
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(SyncActivity.trigger(this));
        else startActivityAndCollapse(new Intent(this, SyncActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }
}
