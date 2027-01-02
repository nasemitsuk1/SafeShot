package com.safeshot.app.bypass

object BypassConstants {
    const val PASS_THROUGH_SETTING_KEY = "pass_through"
    const val MISC_EVENT_PASS_THROUGH_MASK = 0x2000000
    const val MIN_BATTERY_LEVEL_PERCENT = 20
    const val DEFAULT_NEGOTIATION_WINDOW_MS = 30_000L
    const val REHANDSHAKE_PULSE_COOLDOWN_MS = 35_000L
    const val SCREEN_OFF_GRACE_MS = 15_000L
    const val COUNTER_FLAT_CONFIRM_SEC = 12
    const val PULSE_GAP_MS = 450L
    const val NOTIFICATION_ID = 4300
    const val CHANNEL_ID = "safeshot_bypass_v2"
    const val LEGACY_CHANNEL_ID = "safeshot_bypass_v1"
    const val CAPSULE_NOTIFICATION_ID = 4301
    const val CAPSULE_CHANNEL_ID = "safeshot_bypass_capsule_v1"
}

enum class BypassPhase {
    OFF,
    SHIZUKU_UNAVAILABLE,
    WAITING_FOR_CHARGER,
    BATTERY_TOO_LOW,
    IDLE_CHARGING,
    PC_MODE_CHARGING,
    NEGOTIATING,
    ACTIVE_BYPASS,
    FALLBACK_WARNING
}

enum class BypassTrigger {
    INIT,
    TOGGLE,
    BATTERY_UPDATE,
    POWER_CONNECTED,
    POWER_DISCONNECTED,
    SCREEN_ON,
    SCREEN_OFF,
    SCREEN_OFF_GRACE_EXPIRED,
    USER_PRESENT,
    SETTING_CHANGED,
    NEGOTIATION_TICK,
    MANUAL_VERIFY,
    UI_RESUME
}

enum class BypassAction {
    NONE,
    WRITE_ENABLE,
    WRITE_DISABLE,
    SEND_REHANDSHAKE_PULSE,
    REQUEST_ON_DEMAND_DUMP_VERIFY
}

data class BypassConfig(
    val enabled: Boolean = false,
    val onlyWhileUsingPhone: Boolean = true,
    val keepActiveGuardEnabled: Boolean = true,
    val rehandshakePulseEnabled: Boolean = true,
    val pcQuotaEnabled: Boolean = false,
    val pcQuotaTargetPercent: Int = 80,
    val hysteresisPercent: Int = 3
)

data class DumpsysBatterySnapshot(
    val miscEvent: Int?,
    val directChargingStatus: String?,
    val chargeCounterMicroAh: Long?,
    val currentNowMicroAmps: Long?,
    val rawSummary: String
)

data class BatteryTelemetry(
    val plugged: Boolean = false,
    val batteryLevelPercent: Int = 0,
    val batteryStatus: Int = -1,
    val isScreenInteractive: Boolean = true,
    val isDeviceLocked: Boolean = false,
    val currentNowMicroAmps: Long? = null,
    val chargeCounterMicroAh: Long? = null,
    val chargeTimeRemainingMs: Long? = null,
    val miscEventFromBroadcast: Int? = null,
    val miscEventFromDump: Int? = null,
    val directChargingStatus: String? = null,
    val passThroughSettingValue: Int? = null,
    val chargeCounterFlatSeconds: Int = 0,
    val timestampElapsedMs: Long = 0L
) {
    val isActivelyUsingPhone: Boolean
        get() = isScreenInteractive && !isDeviceLocked

    val effectiveMiscEvent: Int?
        get() = miscEventFromBroadcast ?: miscEventFromDump

    val isDirectBroadcastMiscSupported: Boolean
        get() = miscEventFromBroadcast != null

    val isMiscPassThroughBitSet: Boolean
        get() = effectiveMiscEvent?.let { (it and BypassConstants.MISC_EVENT_PASS_THROUGH_MASK) != 0 } == true

    val isHardwareBypassConfirmed: Boolean
        get() = isMiscPassThroughBitSet ||
            directChargingStatus == "PT_MODE" ||
            (passThroughSettingValue == 1 &&
                chargeTimeRemainingMs == -1L &&
                chargeCounterFlatSeconds >= BypassConstants.COUNTER_FLAT_CONFIRM_SEC)
}

data class BypassDecision(
    val phase: BypassPhase,
    val action: BypassAction,
    val remainingNegotiationSec: Int = 0,
    val remainingScreenOffGraceSec: Int = 0,
    val note: String? = null,
    val chargeCounterFlatSeconds: Int = 0
)

data class BypassUiSnapshot(
    val config: BypassConfig = BypassConfig(),
    val phase: BypassPhase = BypassPhase.OFF,
    val telemetry: BatteryTelemetry = BatteryTelemetry(),
    val remainingNegotiationSec: Int = 0,
    val remainingScreenOffGraceSec: Int = 0,
    val lastNote: String? = null,
    val lastUpdatedMs: Long = 0L
)
