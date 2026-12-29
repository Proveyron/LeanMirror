package com.leanhome.mirror;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Quick Settings tile (phone): one tap starts or stops casting without opening the app.
 *
 *  - While casting: stops MirrorService immediately (no consent needed).
 *  - While idle: launches MainActivity with EXTRA_START_CAST_FROM_TILE, which starts the normal
 *    flow with the saved TV/bitrate/game-mode/scaling preferences (Android always shows its
 *    screen-capture consent dialog before a new projection can begin).
 */
public class CastTileService extends TileService {

    @Override
    public void onTileAdded() {
        super.onTileAdded();
        refreshTile();
    }

    @Override
    public void onStartListening() {
        super.onStartListening();
        refreshTile();
    }

    @Override
    public void onClick() {
        super.onClick();
        if (ReceiverService.isTvDevice(this)) return; // phone-only feature
        if (MirrorService.running) {
            stopCasting();
            return;
        }
        Runnable launch = new Runnable() {
            @Override
            public void run() {
                launchCastFlow();
            }
        };
        try {
            if (isLocked()) unlockAndRun(launch);
            else launch.run();
        } catch (Throwable t) {
            launch.run();
        }
    }

    private void stopCasting() {
        try {
            Intent stop = new Intent(this, MirrorService.class).setAction(MirrorService.ACTION_STOP);
            startService(stop);
        } catch (Throwable t) {
            try {
                stopService(new Intent(this, MirrorService.class));
            } catch (Throwable ignored) {
            }
        }
        // Optimistic tile update; MirrorService.onDestroy also requests a refresh.
        try {
            Tile tile = getQsTile();
            if (tile != null) {
                tile.setState(Tile.STATE_INACTIVE);
                if (Build.VERSION.SDK_INT >= 29) {
                    tile.setSubtitle(getString(R.string.tile_subtitle_idle));
                }
                tile.updateTile();
            }
        } catch (Throwable ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    private void launchCastFlow() {
        try {
            Intent i = new Intent(this, QuickCastActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (Build.VERSION.SDK_INT >= 34) {
                PendingIntent pi = PendingIntent.getActivity(this, 9, i,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                startActivityAndCollapse(pi);
            } else {
                startActivityAndCollapse(i);
            }
        } catch (Throwable t) {
            try {
                Intent i = new Intent(this, QuickCastActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Throwable ignored) {
            }
        }
    }

    private void refreshTile() {
        try {
            Tile tile = getQsTile();
            if (tile == null) return;
            boolean active = MirrorService.running;
            tile.setState(active ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
            tile.setIcon(Icon.createWithResource(this, R.drawable.ic_stat_mirror));
            tile.setLabel(getString(R.string.tile_label));
            if (Build.VERSION.SDK_INT >= 29) {
                if (active) {
                    String host = MirrorService.targetHost;
                    tile.setSubtitle(host != null && !host.isEmpty()
                            ? getString(R.string.tile_subtitle_active, host)
                            : getString(R.string.tile_subtitle_casting));
                } else {
                    tile.setSubtitle(getString(R.string.tile_subtitle_idle));
                }
            }
            tile.updateTile();
        } catch (Throwable t) {
        }
    }

    /** Asks the system to call onStartListening again (refreshes the tile state). */
    public static void requestUpdate(Context ctx) {
        try {
            TileService.requestListeningState(ctx.getApplicationContext(),
                    new ComponentName(ctx.getApplicationContext(), CastTileService.class));
        } catch (Throwable ignored) {
        }
    }
}
