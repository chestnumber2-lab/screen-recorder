package io.github.chestnumber2lab.screenrecorder;

import android.app.PendingIntent;
import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** Quick Settings tile: tap to start, tap again to stop. */
public class RecorderTile extends TileService {
    @Override public void onTileAdded() { RecorderService.prefs(this).edit().putBoolean("tile", true).apply(); }
    @Override public void onTileRemoved() { RecorderService.prefs(this).edit().remove("tile").apply(); }

    @Override public void onStartListening() {
        Tile t = getQsTile();
        if (t == null) return;
        boolean on = RecorderService.state != RecorderService.IDLE;
        t.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        t.setLabel(on ? "Stop recording" : getString(R.string.tile_label));
        t.updateTile();
    }

    @Override public void onClick() {
        if (RecorderService.state != RecorderService.IDLE) {
            RecorderService.send(this, RecorderService.STOP);
        } else if (isLocked()) {
            unlockAndRun(new Runnable() {
                @Override public void run() { open(); }
            });
        } else {
            open();
        }
    }

    @SuppressWarnings("deprecation")
    private void open() {
        Intent i = new Intent(this, CaptureActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        if (Build.VERSION.SDK_INT >= 34)
            startActivityAndCollapse(PendingIntent.getActivity(this, 3, i, PendingIntent.FLAG_IMMUTABLE));
        else
            startActivityAndCollapse(i);
    }
}
