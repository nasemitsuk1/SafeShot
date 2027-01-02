package com.safeshot.app.bypass

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.safeshot.app.core.shizuku.ShizukuBridge

class BypassTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        BypassController.refresh(this, BypassTrigger.UI_RESUME)
        updateTile(BypassController.snapshot.value)
    }

    override fun onClick() {
        super.onClick()
        if (!ShizukuBridge.isReady()) {
            Toast.makeText(this, "Start and authorize Shizuku first", Toast.LENGTH_SHORT).show()
            updateTile(
                BypassController.snapshot.value.copy(phase = BypassPhase.SHIZUKU_UNAVAILABLE)
            )
            return
        }
        val nextEnabled = !BypassPrefs.isEnabled(this)
        BypassController.setEnabled(this, nextEnabled)
        val previewPhase = if (nextEnabled) BypassPhase.NEGOTIATING else BypassPhase.OFF
        updateTile(
            BypassController.snapshot.value.copy(
                config = BypassController.snapshot.value.config.copy(enabled = nextEnabled),
                phase = previewPhase
            )
        )
    }

    private fun updateTile(snapshot: BypassUiSnapshot) {
        val tile = qsTile ?: return
        tile.state = when (snapshot.phase) {
            BypassPhase.ACTIVE_BYPASS,
            BypassPhase.NEGOTIATING,
            BypassPhase.IDLE_CHARGING,
            BypassPhase.PC_MODE_CHARGING -> Tile.STATE_ACTIVE

            BypassPhase.OFF,
            BypassPhase.WAITING_FOR_CHARGER,
            BypassPhase.BATTERY_TOO_LOW,
            BypassPhase.SHIZUKU_UNAVAILABLE,
            BypassPhase.FALLBACK_WARNING -> Tile.STATE_INACTIVE
        }
        tile.subtitle = when (snapshot.phase) {
            BypassPhase.ACTIVE_BYPASS -> "PT mode active"
            BypassPhase.NEGOTIATING -> if (snapshot.remainingNegotiationSec > 0) {
                "Negotiating ${snapshot.remainingNegotiationSec}s"
            } else {
                "Verifying…"
            }
            BypassPhase.IDLE_CHARGING -> "Normal · Screen off"
            BypassPhase.PC_MODE_CHARGING -> "Charging → ${snapshot.config.pcQuotaTargetPercent}%"
            BypassPhase.WAITING_FOR_CHARGER -> "No charger"
            BypassPhase.BATTERY_TOO_LOW -> "Battery < 20%"
            BypassPhase.SHIZUKU_UNAVAILABLE -> "Shizuku needed"
            BypassPhase.FALLBACK_WARNING -> "Unconfirmed"
            BypassPhase.OFF -> "Off"
        }
        tile.updateTile()
    }
}
