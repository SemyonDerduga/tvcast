package net.tvcast.phone;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** Quick Settings button: one tap from anywhere starts or stops showing the phone on the TV. */
public final class CastTile extends TileService {
    private static Context app;

    static void refresh() {
        if (app != null) TileService.requestListeningState(app, new ComponentName(app, CastTile.class));
    }

    @Override public void onCreate() { super.onCreate(); app = getApplicationContext(); }

    @Override public void onStartListening() { update(); }

    private void update() {
        Tile t = getQsTile();
        if (t == null) return;
        boolean on = CastService.state != CastService.IDLE;
        t.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        t.setLabel("На телевизор");
        if (Build.VERSION.SDK_INT >= 29) t.setSubtitle(on ? "Показывает" : null);
        t.updateTile();
    }

    @Override
    public void onClick() {
        if (CastService.state != CastService.IDLE) {
            CastService.stop(this);
            update();
            return;
        }
        // Android asks the user for consent to share the screen; that needs an activity.
        Intent i = new Intent(this, MainActivity.class).putExtra("start", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, i,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        } else {
            startActivityAndCollapse(i);
        }
    }
}
