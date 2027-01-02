package com.safeshot.app.bypass

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock

object BypassMonitor {

    fun readTelemetry(
        context: Context,
        deliveredIntent: Intent? = null,
        passThroughSettingValue: Int? = null,
        cachedDumpSnapshot: DumpsysBatterySnapshot? = null
    ): BatteryTelemetry {
        val intent = deliveredIntent ?: runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()

        val pluggedExtra = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val plugged = pluggedExtra != 0

        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val levelPercent = if (level >= 0 && scale > 0) {
            ((level * 100f) / scale).toInt().coerceIn(0, 100)
        } else {
            0
        }
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1

        val powerManager = context.getSystemService(PowerManager::class.java)
        val keyguardManager = context.getSystemService(KeyguardManager::class.java)
        val isScreenInteractive = runCatching { powerManager?.isInteractive ?: true }.getOrDefault(true)
        val isDeviceLocked = runCatching { keyguardManager?.isKeyguardLocked ?: false }.getOrDefault(false)

        val broadcastMisc = intent?.let {
            val raw = it.getIntExtra("misc_event", Int.MIN_VALUE)
            if (raw != Int.MIN_VALUE) raw else null
        }

        val batteryManager = context.getSystemService(BatteryManager::class.java)
        val currentNowMicroAmps = batteryManager?.let {
            runCatching {
                val value = it.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
                if (value != Long.MIN_VALUE) value else null
            }.getOrNull()
        } ?: cachedDumpSnapshot?.currentNowMicroAmps

        val chargeCounterMicroAh = batteryManager?.let {
            runCatching {
                val value = it.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
                if (value > 0L) value else null
            }.getOrNull()
        } ?: cachedDumpSnapshot?.chargeCounterMicroAh

        val chargeTimeRemainingMs = batteryManager?.let {
            runCatching { it.computeChargeTimeRemaining() }.getOrNull()
        }

        return BatteryTelemetry(
            plugged = plugged,
            batteryLevelPercent = levelPercent,
            batteryStatus = status,
            isScreenInteractive = isScreenInteractive,
            isDeviceLocked = isDeviceLocked,
            currentNowMicroAmps = currentNowMicroAmps,
            chargeCounterMicroAh = chargeCounterMicroAh,
            chargeTimeRemainingMs = chargeTimeRemainingMs,
            miscEventFromBroadcast = broadcastMisc,
            miscEventFromDump = cachedDumpSnapshot?.miscEvent,
            directChargingStatus = cachedDumpSnapshot?.directChargingStatus,
            passThroughSettingValue = passThroughSettingValue,
            chargeCounterFlatSeconds = 0,
            timestampElapsedMs = SystemClock.elapsedRealtime()
        )
    }
}
