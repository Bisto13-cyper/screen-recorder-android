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
 * Quick Settings tile. While recording, tapping wakes the floating
 * controls (ACTION_SHOW_CONTROLS — the way back for an auto-hidden or
 * hidden bubble) without opening the app. While idle it opens the app —
 * recording itself always goes through the in-app settings + system
 * consent dialog, never silently from the tile.
 */
class RecorderTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        val phase = RecorderState.state.value.phase
        if (phase == RecorderPhase.RECORDING ||
            phase == RecorderPhase.PAUSED ||
            phase == RecorderPhase.COUNTDOWN) {
            // Wake the bubble; the service toasts if it cannot attach
            // (e.g. overlay permission missing).
            try {
                startService(RecorderService.actionIntent(
                    this, RecorderService.ACTION_SHOW_CONTROLS))
            } catch (_: Throwable) {
                // Service already gone; fall through to opening the app.
                openApp()
            }
            return
        }
        openApp()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated") // PendingIntent variant is API 34+; guarded below
    private fun openApp() {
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
            tile.subtitle = if (recording) "Tap to show controls" else "Leklaro Recorder"
        }
        tile.updateTile()
    }
}
