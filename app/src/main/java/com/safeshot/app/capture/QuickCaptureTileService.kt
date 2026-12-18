package com.safeshot.app.capture

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.safeshot.app.model.CaptureSource

class QuickCaptureTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        val running = SafeShotAccessibilityService.isRunning.value
        // One-shot action tile: stay inactive (neutral) rather than permanently lit up
        tile.state = Tile.STATE_INACTIVE
        tile.subtitle = if (running) "Tap to capture" else "Setup required"
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val triggerIntent = Intent(this, CaptureTriggerActivity::class.java).apply {
            putExtra(CaptureTriggerActivity.EXTRA_SOURCE, CaptureSource.QUICK_SETTINGS_TILE.name)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                REQUEST_CODE_TILE,
                triggerIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(triggerIntent)
        }
    }

    companion object {
        private const val REQUEST_CODE_TILE = 2026
    }
}
