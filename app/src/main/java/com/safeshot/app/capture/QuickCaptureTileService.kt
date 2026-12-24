package com.safeshot.app.capture

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.safeshot.app.model.CaptureSource

class QuickCaptureTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        val running = SafeShotAccessibilityService.instance != null &&
            SafeShotAccessibilityService.isRunning.value
        val isZombie = !running && SafeShotAccessibilityService.isEnabledInSystemSettings(this)
        // One-shot action tile: stay inactive (neutral) rather than permanently lit up
        tile.state = Tile.STATE_INACTIVE
        tile.subtitle = when {
            running -> "Tap to capture"
            isZombie -> "Restart service"
            else -> "Setup required"
        }
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val running = SafeShotAccessibilityService.instance != null &&
            SafeShotAccessibilityService.isRunning.value
        if (!running && SafeShotAccessibilityService.isEnabledInSystemSettings(this)) {
            Toast.makeText(
                this,
                "SafeShot service needs a restart — toggle it Off and On in Accessibility settings",
                Toast.LENGTH_LONG
            ).show()
            val settingsIntent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            launchAndCollapse(settingsIntent, REQUEST_CODE_SETTINGS)
            return
        }

        val triggerIntent = Intent(this, CaptureTriggerActivity::class.java).apply {
            putExtra(CaptureTriggerActivity.EXTRA_SOURCE, CaptureSource.QUICK_SETTINGS_TILE.name)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        launchAndCollapse(triggerIntent, REQUEST_CODE_TILE)
    }

    private fun launchAndCollapse(intent: Intent, requestCode: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        private const val REQUEST_CODE_TILE = 2026
        private const val REQUEST_CODE_SETTINGS = 2027
    }
}
