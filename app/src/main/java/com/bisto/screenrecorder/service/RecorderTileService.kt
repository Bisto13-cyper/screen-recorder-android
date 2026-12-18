package com.bisto.screenrecorder.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.bisto.screenrecorder.MainActivity
import com.bisto.screenrecorder.core.RecorderPhase
import com.bisto.screenrecorder.core.RecorderState

/**
 * Quick Settings tile. Tapping opens the app — recording itself always goes
 * through the in-app settings + system consent dialog, never silently from
 * the tile. While recording, the tile shows the active state.
 */
class RecorderTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated") // PendingIntent variant is API 34+; guarded below
    override fun onClick() {
        super.onClick()
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pending = PendingIntent.getActivity(
                this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pending)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val recording = RecorderState.state.value.phase == RecorderPhase.RECORDING ||
            RecorderState.state.value.phase == RecorderPhase.PAUSED
        tile.state = if (recording) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (recording) "Recording…" else "Record screen"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (recording) "Tap to open controls" else "Leklaro Recorder"
        }
        tile.updateTile()
    }
}
