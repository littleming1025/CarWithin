package com.example.carwithin

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings tile: one tap starts or stops the whole projection chain.
 *
 * Stopping is pure service work. Starting is not: CarLife only begins listening after the CarWith
 * host activity is brought to the foreground, and a background service cannot launch an activity
 * on Android 10+. That mismatch is why tile start used to sit at "等待手机端监听" until the user
 * pressed the in-app button. So the tile opens [MainActivity] with
 * [MainActivity.EXTRA_AUTO_START] and the activity runs the exact same start sequence as its own
 * button, while it still has foreground privileges.
 */
class ProjectionTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        render(isActive())
    }

    override fun onClick() {
        super.onClick()
        if (isActive()) {
            stop()
            return
        }
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_AUTO_START, true)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(
                PendingIntent.getActivity(
                    this, 0, intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
        render(true)
    }

    private fun stop() {
        val intent = Intent(this, ProjectionService::class.java)
            .setAction(ProjectionService.ACTION_TOGGLE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
        render(false)
    }

    private fun isActive(): Boolean =
        getSharedPreferences("projection", MODE_PRIVATE).getBoolean(ProjectionService.KEY_TILE_ACTIVE, false)

    private fun render(active: Boolean) {
        val tile = qsTile ?: return
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.icon = Icon.createWithResource(this, R.drawable.ic_output_screen)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.label = if (active) "结束投屏" else "开始投屏"
            tile.subtitle = if (active) "CarWithin 运行中" else "CarWithin"
        }
        tile.updateTile()
    }

    companion object {
        fun requestUpdate(context: android.content.Context) {
            requestListeningState(
                context,
                ComponentName(context, ProjectionTileService::class.java),
            )
        }
    }
}
