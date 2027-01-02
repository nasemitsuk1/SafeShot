package com.safeshot.app.bypass

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BypassStateMachineTest {

    private fun baseConfig(
        enabled: Boolean = true,
        onlyWhileUsingPhone: Boolean = true,
        keepActive: Boolean = true,
        pulse: Boolean = true,
        pcQuota: Boolean = false,
        target: Int = 80,
        hysteresis: Int = 3
    ) = BypassConfig(
        enabled = enabled,
        onlyWhileUsingPhone = onlyWhileUsingPhone,
        keepActiveGuardEnabled = keepActive,
        rehandshakePulseEnabled = pulse,
        pcQuotaEnabled = pcQuota,
        pcQuotaTargetPercent = target,
        hysteresisPercent = hysteresis
    )

    private fun baseTelemetry(
        plugged: Boolean = true,
        level: Int = 65,
        isScreenInteractive: Boolean = true,
        isDeviceLocked: Boolean = false,
        passThrough: Int? = 0,
        miscBroadcast: Int? = 0x10000,
        miscDump: Int? = null,
        directStatus: String? = null,
        remainMs: Long? = 1800_000L,
        counter: Long? = 3_200_000L,
        flatSec: Int = 0
    ) = BatteryTelemetry(
        plugged = plugged,
        batteryLevelPercent = level,
        isScreenInteractive = isScreenInteractive,
        isDeviceLocked = isDeviceLocked,
        currentNowMicroAmps = 1_500_000L,
        chargeCounterMicroAh = counter,
        chargeTimeRemainingMs = remainMs,
        miscEventFromBroadcast = miscBroadcast,
        miscEventFromDump = miscDump,
        directChargingStatus = directStatus,
        passThroughSettingValue = passThrough,
        chargeCounterFlatSeconds = flatSec
    )

    @Test
    fun unplugged_waitsForChargerWithoutClearingEnabled() {
        val sm = BypassStateMachine()
        val decision = sm.evaluate(
            config = baseConfig(enabled = true),
            shizukuReady = true,
            telemetry = baseTelemetry(plugged = false, passThrough = 0),
            trigger = BypassTrigger.POWER_DISCONNECTED,
            nowElapsedMs = 1_000L
        )
        assertEquals(BypassPhase.WAITING_FOR_CHARGER, decision.phase)
        assertEquals(BypassAction.NONE, decision.action)
    }

    @Test
    fun batteryBelow20_pausesAndDisablesPassThrough() {
        val sm = BypassStateMachine()
        val decision = sm.evaluate(
            config = baseConfig(enabled = true),
            shizukuReady = true,
            telemetry = baseTelemetry(plugged = true, level = 19, passThrough = 1),
            trigger = BypassTrigger.BATTERY_UPDATE,
            nowElapsedMs = 1_000L
        )
        assertEquals(BypassPhase.BATTERY_TOO_LOW, decision.phase)
        assertEquals(BypassAction.WRITE_DISABLE, decision.action)
    }

    @Test
    fun pluggedAbove20_writesEnableAndBlocksPrematurePulseInside30sWindow() {
        val sm = BypassStateMachine()
        val start = sm.evaluate(
            config = baseConfig(enabled = true, pulse = true),
            shizukuReady = true,
            telemetry = baseTelemetry(level = 60, passThrough = 0, miscBroadcast = 0x10000),
            trigger = BypassTrigger.TOGGLE,
            nowElapsedMs = 10_000L
        )
        assertEquals(BypassPhase.NEGOTIATING, start.phase)
        assertEquals(BypassAction.WRITE_ENABLE, start.action)

        val duringWindow = sm.evaluate(
            config = baseConfig(enabled = true, pulse = true),
            shizukuReady = true,
            telemetry = baseTelemetry(level = 60, passThrough = 1, miscBroadcast = 0x10000),
            trigger = BypassTrigger.USER_PRESENT,
            nowElapsedMs = 20_000L
        )
        assertEquals(BypassPhase.NEGOTIATING, duringWindow.phase)
        assertEquals(BypassAction.NONE, duringWindow.action)
        assertTrue(duringWindow.remainingNegotiationSec in 19..20)
    }

    @Test
    fun miscPassThroughBit_confirmsActiveBypass() {
        val sm = BypassStateMachine()
        sm.evaluate(
            config = baseConfig(enabled = true),
            shizukuReady = true,
            telemetry = baseTelemetry(passThrough = 0, miscBroadcast = 0x10000),
            trigger = BypassTrigger.TOGGLE,
            nowElapsedMs = 1_000L
        )

        val confirmed = sm.evaluate(
            config = baseConfig(enabled = true),
            shizukuReady = true,
            telemetry = baseTelemetry(passThrough = 1, miscBroadcast = 0x2010000),
            trigger = BypassTrigger.BATTERY_UPDATE,
            nowElapsedMs = 9_400L
        )
        assertEquals(BypassPhase.ACTIVE_BYPASS, confirmed.phase)
        assertEquals(BypassAction.NONE, confirmed.action)
    }

    @Test
    fun noBroadcastMisc_requestsSingleDumpAfter30sThenSettles() {
        val sm = BypassStateMachine()
        val first = sm.evaluate(
            config = baseConfig(enabled = true),
            shizukuReady = true,
            telemetry = baseTelemetry(passThrough = 0, miscBroadcast = null),
            trigger = BypassTrigger.TOGGLE,
            nowElapsedMs = 0L
        )
        assertEquals(BypassAction.WRITE_ENABLE, first.action)

        val after30s = sm.evaluate(
            config = baseConfig(enabled = true),
            shizukuReady = true,
            telemetry = baseTelemetry(passThrough = 1, miscBroadcast = null),
            trigger = BypassTrigger.NEGOTIATION_TICK,
            nowElapsedMs = 31_000L
        )
        assertEquals(BypassPhase.NEGOTIATING, after30s.phase)
        assertEquals(BypassAction.REQUEST_ON_DEMAND_DUMP_VERIFY, after30s.action)

        val confirmed = sm.evaluate(
            config = baseConfig(enabled = true),
            shizukuReady = true,
            telemetry = baseTelemetry(passThrough = 1, miscBroadcast = null, miscDump = 0x2010000),
            trigger = BypassTrigger.MANUAL_VERIFY,
            nowElapsedMs = 31_500L
        )
        assertEquals(BypassPhase.ACTIVE_BYPASS, confirmed.phase)

        val smFail = BypassStateMachine()
        smFail.evaluate(
            config = baseConfig(enabled = true),
            shizukuReady = true,
            telemetry = baseTelemetry(passThrough = 0, miscBroadcast = null),
            trigger = BypassTrigger.TOGGLE,
            nowElapsedMs = 0L
        )
        smFail.evaluate(
            config = baseConfig(enabled = true),
            shizukuReady = true,
            telemetry = baseTelemetry(passThrough = 1, miscBroadcast = null),
            trigger = BypassTrigger.NEGOTIATION_TICK,
            nowElapsedMs = 31_000L
        )
        val fallback = smFail.evaluate(
            config = baseConfig(enabled = true),
            shizukuReady = true,
            telemetry = baseTelemetry(passThrough = 1, miscBroadcast = null, miscDump = 0x10000),
            trigger = BypassTrigger.MANUAL_VERIFY,
            nowElapsedMs = 31_500L
        )
        assertEquals(BypassPhase.FALLBACK_WARNING, fallback.phase)
        assertEquals(BypassAction.NONE, fallback.action)
    }

    @Test
    fun externalResetWithKeepActiveGuard_restoresPassThrough() {
        val sm = BypassStateMachine()
        sm.evaluate(
            config = baseConfig(enabled = true, keepActive = true),
            shizukuReady = true,
            telemetry = baseTelemetry(passThrough = 1, miscBroadcast = 0x2010000),
            trigger = BypassTrigger.BATTERY_UPDATE,
            nowElapsedMs = 5_000L
        )

        val restored = sm.evaluate(
            config = baseConfig(enabled = true, keepActive = true),
            shizukuReady = true,
            telemetry = baseTelemetry(passThrough = 0, miscBroadcast = 0x10000),
            trigger = BypassTrigger.SETTING_CHANGED,
            nowElapsedMs = 10_000L
        )
        assertEquals(BypassPhase.NEGOTIATING, restored.phase)
        assertEquals(BypassAction.WRITE_ENABLE, restored.action)
    }

    @Test
    fun userPresentOutsideNegotiationWindow_sendsRehandshakePulse() {
        val sm = BypassStateMachine()
        sm.evaluate(
            config = baseConfig(enabled = true, pulse = true),
            shizukuReady = true,
            telemetry = baseTelemetry(passThrough = 0, miscBroadcast = 0x10000),
            trigger = BypassTrigger.TOGGLE,
            nowElapsedMs = 0L
        )

        val pulseDecision = sm.evaluate(
            config = baseConfig(enabled = true, pulse = true),
            shizukuReady = true,
            telemetry = baseTelemetry(passThrough = 1, miscBroadcast = 0x10000),
            trigger = BypassTrigger.USER_PRESENT,
            nowElapsedMs = 40_000L
        )
        assertEquals(BypassPhase.NEGOTIATING, pulseDecision.phase)
        assertEquals(BypassAction.SEND_REHANDSHAKE_PULSE, pulseDecision.action)
    }

    @Test
    fun pcQuotaMode_appliesThreePercentHysteresis() {
        val sm = BypassStateMachine()
        val cfg = baseConfig(enabled = true, pcQuota = true, target = 80, hysteresis = 3)

        // Confirmed bypass at 80%
        val at80 = sm.evaluate(
            config = cfg,
            shizukuReady = true,
            telemetry = baseTelemetry(level = 80, passThrough = 1, miscBroadcast = 0x2010000),
            trigger = BypassTrigger.BATTERY_UPDATE,
            nowElapsedMs = 1_000L
        )
        assertEquals(BypassPhase.ACTIVE_BYPASS, at80.phase)

        // Slight drain to 78% stays in bypass (above 77% threshold)
        val at78Bypass = sm.evaluate(
            config = cfg,
            shizukuReady = true,
            telemetry = baseTelemetry(level = 78, passThrough = 1, miscBroadcast = 0x2010000),
            trigger = BypassTrigger.BATTERY_UPDATE,
            nowElapsedMs = 10_000L
        )
        assertEquals(BypassPhase.ACTIVE_BYPASS, at78Bypass.phase)

        // Drop below 77% (76%) triggers recharge
        val at76Recharge = sm.evaluate(
            config = cfg,
            shizukuReady = true,
            telemetry = baseTelemetry(level = 76, passThrough = 1, miscBroadcast = 0x2010000),
            trigger = BypassTrigger.BATTERY_UPDATE,
            nowElapsedMs = 20_000L
        )
        assertEquals(BypassPhase.PC_MODE_CHARGING, at76Recharge.phase)
        assertEquals(BypassAction.WRITE_DISABLE, at76Recharge.action)

        // Recharging through 78% and 79% stays charging
        val at78Charging = sm.evaluate(
            config = cfg,
            shizukuReady = true,
            telemetry = baseTelemetry(level = 78, passThrough = 0, miscBroadcast = 0x10000),
            trigger = BypassTrigger.BATTERY_UPDATE,
            nowElapsedMs = 30_000L
        )
        assertEquals(BypassPhase.PC_MODE_CHARGING, at78Charging.phase)

        val at79Charging = sm.evaluate(
            config = cfg,
            shizukuReady = true,
            telemetry = baseTelemetry(level = 79, passThrough = 0, miscBroadcast = 0x10000),
            trigger = BypassTrigger.BATTERY_UPDATE,
            nowElapsedMs = 40_000L
        )
        assertEquals(BypassPhase.PC_MODE_CHARGING, at79Charging.phase)

        // Reaching 80% re-enters bypass
        val backAt80 = sm.evaluate(
            config = cfg,
            shizukuReady = true,
            telemetry = baseTelemetry(level = 80, passThrough = 0, miscBroadcast = 0x10000),
            trigger = BypassTrigger.BATTERY_UPDATE,
            nowElapsedMs = 50_000L
        )
        assertEquals(BypassPhase.NEGOTIATING, backAt80.phase)
        assertEquals(BypassAction.WRITE_ENABLE, backAt80.action)
    }

    @Test
    fun onlyWhileUsingPhone_chargesNormallyWhenScreenOffOrLocked() {
        val sm = BypassStateMachine()
        val cfg = baseConfig(enabled = true, onlyWhileUsingPhone = true)

        val screenOff = sm.evaluate(
            config = cfg,
            shizukuReady = true,
            telemetry = baseTelemetry(isScreenInteractive = false, isDeviceLocked = true, passThrough = 0),
            trigger = BypassTrigger.POWER_CONNECTED,
            nowElapsedMs = 1_000L
        )
        assertEquals(BypassPhase.IDLE_CHARGING, screenOff.phase)
        assertEquals(BypassAction.NONE, screenOff.action)
        assertEquals(0, screenOff.remainingScreenOffGraceSec)

        val lockScreenOnly = sm.evaluate(
            config = cfg,
            shizukuReady = true,
            telemetry = baseTelemetry(isScreenInteractive = true, isDeviceLocked = true, passThrough = 0),
            trigger = BypassTrigger.SCREEN_ON,
            nowElapsedMs = 2_000L
        )
        assertEquals(BypassPhase.IDLE_CHARGING, lockScreenOnly.phase)
        assertEquals(BypassAction.NONE, lockScreenOnly.action)

        val unlocked = sm.evaluate(
            config = cfg,
            shizukuReady = true,
            telemetry = baseTelemetry(isScreenInteractive = true, isDeviceLocked = false, passThrough = 0),
            trigger = BypassTrigger.USER_PRESENT,
            nowElapsedMs = 3_000L
        )
        assertEquals(BypassPhase.NEGOTIATING, unlocked.phase)
        assertEquals(BypassAction.WRITE_ENABLE, unlocked.action)
    }

    @Test
    fun onlyWhileUsingPhone_holds15sGraceOnScreenOffThenResumesNormalCharging() {
        val sm = BypassStateMachine(screenOffGraceMs = 15_000L)
        val cfg = baseConfig(enabled = true, onlyWhileUsingPhone = true)

        // Active PT while using phone
        val active = sm.evaluate(
            config = cfg,
            shizukuReady = true,
            telemetry = baseTelemetry(
                isScreenInteractive = true,
                isDeviceLocked = false,
                passThrough = 1,
                miscBroadcast = 0x2010000
            ),
            trigger = BypassTrigger.BATTERY_UPDATE,
            nowElapsedMs = 10_000L
        )
        assertEquals(BypassPhase.ACTIVE_BYPASS, active.phase)

        // Screen turns off -> enters 15s grace without immediately writing 0
        val screenOffAt10s = sm.evaluate(
            config = cfg,
            shizukuReady = true,
            telemetry = baseTelemetry(
                isScreenInteractive = false,
                isDeviceLocked = true,
                passThrough = 1,
                miscBroadcast = 0x2010000
            ),
            trigger = BypassTrigger.SCREEN_OFF,
            nowElapsedMs = 10_000L
        )
        assertEquals(BypassPhase.ACTIVE_BYPASS, screenOffAt10s.phase)
        assertEquals(BypassAction.NONE, screenOffAt10s.action)
        assertEquals(15, screenOffAt10s.remainingScreenOffGraceSec)

        // Still inside grace window at +8s
        val screenOffAt18s = sm.evaluate(
            config = cfg,
            shizukuReady = true,
            telemetry = baseTelemetry(
                isScreenInteractive = false,
                isDeviceLocked = true,
                passThrough = 1,
                miscBroadcast = 0x2010000
            ),
            trigger = BypassTrigger.BATTERY_UPDATE,
            nowElapsedMs = 18_000L
        )
        assertEquals(BypassPhase.ACTIVE_BYPASS, screenOffAt18s.phase)
        assertEquals(BypassAction.NONE, screenOffAt18s.action)
        assertEquals(7, screenOffAt18s.remainingScreenOffGraceSec)

        // Grace expires at +15s -> switches to normal charging and writes pass_through=0
        val expired = sm.evaluate(
            config = cfg,
            shizukuReady = true,
            telemetry = baseTelemetry(
                isScreenInteractive = false,
                isDeviceLocked = true,
                passThrough = 1,
                miscBroadcast = 0x2010000
            ),
            trigger = BypassTrigger.SCREEN_OFF_GRACE_EXPIRED,
            nowElapsedMs = 25_000L
        )
        assertEquals(BypassPhase.IDLE_CHARGING, expired.phase)
        assertEquals(BypassAction.WRITE_DISABLE, expired.action)
        assertEquals(0, expired.remainingScreenOffGraceSec)
    }

    @Test
    fun onlyWhileUsingPhone_quickUnlockWithinGraceCancelsExit() {
        val sm = BypassStateMachine(screenOffGraceMs = 15_000L)
        val cfg = baseConfig(enabled = true, onlyWhileUsingPhone = true)

        sm.evaluate(
            config = cfg,
            shizukuReady = true,
            telemetry = baseTelemetry(
                isScreenInteractive = false,
                isDeviceLocked = true,
                passThrough = 1,
                miscBroadcast = 0x2010000
            ),
            trigger = BypassTrigger.SCREEN_OFF,
            nowElapsedMs = 1_000L
        )

        val unlockedQuickly = sm.evaluate(
            config = cfg,
            shizukuReady = true,
            telemetry = baseTelemetry(
                isScreenInteractive = true,
                isDeviceLocked = false,
                passThrough = 1,
                miscBroadcast = 0x2010000
            ),
            trigger = BypassTrigger.USER_PRESENT,
            nowElapsedMs = 6_000L
        )
        assertEquals(BypassPhase.ACTIVE_BYPASS, unlockedQuickly.phase)
        assertEquals(BypassAction.NONE, unlockedQuickly.action)
        assertEquals(0, unlockedQuickly.remainingScreenOffGraceSec)
    }

    @Test
    fun alwaysBypassMode_staysActiveWhenScreenOff() {
        val sm = BypassStateMachine()
        val cfg = baseConfig(enabled = true, onlyWhileUsingPhone = false)

        val screenOff = sm.evaluate(
            config = cfg,
            shizukuReady = true,
            telemetry = baseTelemetry(
                isScreenInteractive = false,
                isDeviceLocked = true,
                passThrough = 0,
                miscBroadcast = 0x10000
            ),
            trigger = BypassTrigger.SCREEN_OFF,
            nowElapsedMs = 1_000L
        )
        assertEquals(BypassPhase.NEGOTIATING, screenOff.phase)
        assertEquals(BypassAction.WRITE_ENABLE, screenOff.action)
    }
}
