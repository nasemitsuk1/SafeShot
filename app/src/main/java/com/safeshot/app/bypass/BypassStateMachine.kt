package com.safeshot.app.bypass

class BypassStateMachine(
    private val negotiationWindowMs: Long = BypassConstants.DEFAULT_NEGOTIATION_WINDOW_MS,
    private val pulseCooldownMs: Long = BypassConstants.REHANDSHAKE_PULSE_COOLDOWN_MS,
    private val screenOffGraceMs: Long = BypassConstants.SCREEN_OFF_GRACE_MS
) {
    private var negotiationStartedElapsedMs: Long? = null
    private var dumpVerifiedForCurrentNegotiation: Boolean = false
    private var isHysteresisRecharging: Boolean = false
    private var lastPulseElapsedMs: Long = Long.MIN_VALUE / 4
    private var inactiveSinceElapsedMs: Long? = null

    private var lastCounterMicroAh: Long? = null
    private var counterFlatSinceElapsedMs: Long? = null

    fun evaluate(
        config: BypassConfig,
        shizukuReady: Boolean,
        telemetry: BatteryTelemetry,
        trigger: BypassTrigger,
        nowElapsedMs: Long
    ): BypassDecision {
        val effectiveFlatSeconds = updateCounterFlatSeconds(
            counterMicroAh = telemetry.chargeCounterMicroAh,
            providedFlatSeconds = telemetry.chargeCounterFlatSeconds,
            nowElapsedMs = nowElapsedMs
        )
        val trackedTelemetry = telemetry.copy(chargeCounterFlatSeconds = effectiveFlatSeconds)

        if (!config.enabled) {
            negotiationStartedElapsedMs = null
            dumpVerifiedForCurrentNegotiation = false
            isHysteresisRecharging = false
            inactiveSinceElapsedMs = null
            val action = if (trackedTelemetry.passThroughSettingValue == 1) {
                BypassAction.WRITE_DISABLE
            } else {
                BypassAction.NONE
            }
            return BypassDecision(
                phase = BypassPhase.OFF,
                action = action,
                note = if (action == BypassAction.WRITE_DISABLE) "Restoring normal charging" else null,
                chargeCounterFlatSeconds = effectiveFlatSeconds
            )
        }

        if (!shizukuReady) {
            inactiveSinceElapsedMs = null
            return BypassDecision(
                phase = BypassPhase.SHIZUKU_UNAVAILABLE,
                action = BypassAction.NONE,
                note = "Start and authorize Shizuku",
                chargeCounterFlatSeconds = effectiveFlatSeconds
            )
        }

        if (!trackedTelemetry.plugged) {
            negotiationStartedElapsedMs = null
            dumpVerifiedForCurrentNegotiation = false
            inactiveSinceElapsedMs = null
            return BypassDecision(
                phase = BypassPhase.WAITING_FOR_CHARGER,
                action = BypassAction.NONE,
                note = "Plug in a ≥25W USB-PD PPS charger",
                chargeCounterFlatSeconds = effectiveFlatSeconds
            )
        }

        if (trackedTelemetry.batteryLevelPercent < BypassConstants.MIN_BATTERY_LEVEL_PERCENT) {
            negotiationStartedElapsedMs = null
            dumpVerifiedForCurrentNegotiation = false
            inactiveSinceElapsedMs = null
            val action = if (trackedTelemetry.passThroughSettingValue == 1) {
                BypassAction.WRITE_DISABLE
            } else {
                BypassAction.NONE
            }
            return BypassDecision(
                phase = BypassPhase.BATTERY_TOO_LOW,
                action = action,
                note = "Battery below ${BypassConstants.MIN_BATTERY_LEVEL_PERCENT}%",
                chargeCounterFlatSeconds = effectiveFlatSeconds
            )
        }

        if (config.onlyWhileUsingPhone) {
            if (trackedTelemetry.isActivelyUsingPhone) {
                inactiveSinceElapsedMs = null
            } else {
                val shouldHoldGrace = trackedTelemetry.passThroughSettingValue == 1 ||
                    trackedTelemetry.isHardwareBypassConfirmed
                if (!shouldHoldGrace) {
                    inactiveSinceElapsedMs = null
                    negotiationStartedElapsedMs = null
                    dumpVerifiedForCurrentNegotiation = false
                    return BypassDecision(
                        phase = BypassPhase.IDLE_CHARGING,
                        action = BypassAction.NONE,
                        note = "Normal charging · Screen off or locked",
                        chargeCounterFlatSeconds = effectiveFlatSeconds
                    )
                }

                val inactiveStart = inactiveSinceElapsedMs ?: nowElapsedMs.also {
                    inactiveSinceElapsedMs = it
                }
                val elapsedInactive = (nowElapsedMs - inactiveStart).coerceAtLeast(0L)
                if (elapsedInactive < screenOffGraceMs) {
                    val remainingGraceSec =
                        ((screenOffGraceMs - elapsedInactive + 999L) / 1000L).toInt().coerceAtLeast(1)
                    val startedMs = negotiationStartedElapsedMs
                    val elapsedNeg = startedMs?.let { (nowElapsedMs - it).coerceAtLeast(0L) }
                    val remainingNegSec = if (elapsedNeg != null && elapsedNeg < negotiationWindowMs) {
                        remainingSeconds(elapsedNeg)
                    } else {
                        0
                    }
                    val holdPhase = if (trackedTelemetry.isHardwareBypassConfirmed) {
                        BypassPhase.ACTIVE_BYPASS
                    } else {
                        BypassPhase.NEGOTIATING
                    }
                    return BypassDecision(
                        phase = holdPhase,
                        action = BypassAction.NONE,
                        remainingNegotiationSec = remainingNegSec,
                        remainingScreenOffGraceSec = remainingGraceSec,
                        note = "Screen off · Resuming normal charging in ${remainingGraceSec}s",
                        chargeCounterFlatSeconds = effectiveFlatSeconds
                    )
                }

                inactiveSinceElapsedMs = null
                negotiationStartedElapsedMs = null
                dumpVerifiedForCurrentNegotiation = false
                val action = if (trackedTelemetry.passThroughSettingValue == 1) {
                    BypassAction.WRITE_DISABLE
                } else {
                    BypassAction.NONE
                }
                return BypassDecision(
                    phase = BypassPhase.IDLE_CHARGING,
                    action = action,
                    note = "Normal charging · Screen off or locked",
                    chargeCounterFlatSeconds = effectiveFlatSeconds
                )
            }
        } else {
            inactiveSinceElapsedMs = null
        }

        if (config.pcQuotaEnabled) {
            val lowThreshold = (config.pcQuotaTargetPercent - config.hysteresisPercent)
                .coerceAtLeast(BypassConstants.MIN_BATTERY_LEVEL_PERCENT)

            if (trackedTelemetry.batteryLevelPercent < lowThreshold) {
                isHysteresisRecharging = true
            } else if (
                !isHysteresisRecharging &&
                trackedTelemetry.batteryLevelPercent < config.pcQuotaTargetPercent &&
                negotiationStartedElapsedMs == null &&
                !trackedTelemetry.isHardwareBypassConfirmed
            ) {
                isHysteresisRecharging = true
            }

            if (isHysteresisRecharging) {
                if (trackedTelemetry.batteryLevelPercent >= config.pcQuotaTargetPercent) {
                    isHysteresisRecharging = false
                } else {
                    negotiationStartedElapsedMs = null
                    dumpVerifiedForCurrentNegotiation = false
                    val action = if (trackedTelemetry.passThroughSettingValue == 1) {
                        BypassAction.WRITE_DISABLE
                    } else {
                        BypassAction.NONE
                    }
                    return BypassDecision(
                        phase = BypassPhase.PC_MODE_CHARGING,
                        action = action,
                        note = "Charging to ${config.pcQuotaTargetPercent}% (re-enters bypass at target)",
                        chargeCounterFlatSeconds = effectiveFlatSeconds
                    )
                }
            }
        } else {
            isHysteresisRecharging = false
        }

        val startedMs = negotiationStartedElapsedMs
        val elapsedInNegotiation = startedMs?.let { (nowElapsedMs - it).coerceAtLeast(0L) }
        val inNegotiationWindow = elapsedInNegotiation != null && elapsedInNegotiation < negotiationWindowMs

        if (trackedTelemetry.isHardwareBypassConfirmed && trackedTelemetry.passThroughSettingValue == 1) {
            negotiationStartedElapsedMs = null
            dumpVerifiedForCurrentNegotiation = false
            return BypassDecision(
                phase = BypassPhase.ACTIVE_BYPASS,
                action = BypassAction.NONE,
                note = "Hardware bypass active",
                chargeCounterFlatSeconds = effectiveFlatSeconds
            )
        }

        if (trackedTelemetry.passThroughSettingValue == 0 || trackedTelemetry.passThroughSettingValue == null) {
            if (inNegotiationWindow && trigger != BypassTrigger.SETTING_CHANGED) {
                val remaining = remainingSeconds(elapsedInNegotiation!!)
                return BypassDecision(
                    phase = BypassPhase.NEGOTIATING,
                    action = BypassAction.NONE,
                    remainingNegotiationSec = remaining,
                    note = "Negotiating PPS (${remaining}s)",
                    chargeCounterFlatSeconds = effectiveFlatSeconds
                )
            }
            if (trigger == BypassTrigger.SETTING_CHANGED && !config.keepActiveGuardEnabled) {
                negotiationStartedElapsedMs = null
                dumpVerifiedForCurrentNegotiation = false
                return BypassDecision(
                    phase = BypassPhase.FALLBACK_WARNING,
                    action = BypassAction.NONE,
                    note = "pass_through was reset externally",
                    chargeCounterFlatSeconds = effectiveFlatSeconds
                )
            }
            startNegotiation(nowElapsedMs)
            return BypassDecision(
                phase = BypassPhase.NEGOTIATING,
                action = BypassAction.WRITE_ENABLE,
                remainingNegotiationSec = (negotiationWindowMs / 1000L).toInt().coerceAtLeast(1),
                note = if (trigger == BypassTrigger.SETTING_CHANGED) {
                    "Restoring pass_through after external reset"
                } else {
                    "Enabling pass_through"
                },
                chargeCounterFlatSeconds = effectiveFlatSeconds
            )
        }

        if ((trigger == BypassTrigger.POWER_CONNECTED || trigger == BypassTrigger.USER_PRESENT) &&
            config.rehandshakePulseEnabled &&
            !inNegotiationWindow &&
            (nowElapsedMs - lastPulseElapsedMs >= pulseCooldownMs) &&
            !trackedTelemetry.isHardwareBypassConfirmed
        ) {
            lastPulseElapsedMs = nowElapsedMs
            startNegotiation(nowElapsedMs)
            return BypassDecision(
                phase = BypassPhase.NEGOTIATING,
                action = BypassAction.SEND_REHANDSHAKE_PULSE,
                remainingNegotiationSec = (negotiationWindowMs / 1000L).toInt().coerceAtLeast(1),
                note = "Sending 0→1 re-handshake pulse",
                chargeCounterFlatSeconds = effectiveFlatSeconds
            )
        }

        if (inNegotiationWindow) {
            val remaining = remainingSeconds(elapsedInNegotiation!!)
            return BypassDecision(
                phase = BypassPhase.NEGOTIATING,
                action = BypassAction.NONE,
                remainingNegotiationSec = remaining,
                note = "Negotiating PPS (${remaining}s)",
                chargeCounterFlatSeconds = effectiveFlatSeconds
            )
        }

        if (startedMs == null) {
            startNegotiation(nowElapsedMs)
            return BypassDecision(
                phase = BypassPhase.NEGOTIATING,
                action = BypassAction.WRITE_ENABLE,
                remainingNegotiationSec = (negotiationWindowMs / 1000L).toInt().coerceAtLeast(1),
                note = "Starting PPS negotiation",
                chargeCounterFlatSeconds = effectiveFlatSeconds
            )
        }

        if (!trackedTelemetry.isDirectBroadcastMiscSupported && !dumpVerifiedForCurrentNegotiation) {
            dumpVerifiedForCurrentNegotiation = true
            return BypassDecision(
                phase = BypassPhase.NEGOTIATING,
                action = BypassAction.REQUEST_ON_DEMAND_DUMP_VERIFY,
                remainingNegotiationSec = 0,
                note = "Checking dumpsys battery",
                chargeCounterFlatSeconds = effectiveFlatSeconds
            )
        }

        return BypassDecision(
            phase = BypassPhase.FALLBACK_WARNING,
            action = BypassAction.NONE,
            note = "Not confirmed — check PPS charger, Fast charging, or Battery protection",
            chargeCounterFlatSeconds = effectiveFlatSeconds
        )
    }

    fun markNegotiationStarted(nowElapsedMs: Long) {
        startNegotiation(nowElapsedMs)
    }

    fun markPulseSent(nowElapsedMs: Long) {
        lastPulseElapsedMs = nowElapsedMs
        startNegotiation(nowElapsedMs)
    }

    fun resetDumpVerificationFlag() {
        dumpVerifiedForCurrentNegotiation = false
    }

    fun clearNegotiation() {
        negotiationStartedElapsedMs = null
        dumpVerifiedForCurrentNegotiation = false
    }

    private fun startNegotiation(nowElapsedMs: Long) {
        negotiationStartedElapsedMs = nowElapsedMs
        dumpVerifiedForCurrentNegotiation = false
    }

    private fun remainingSeconds(elapsedMs: Long): Int {
        return ((negotiationWindowMs - elapsedMs) / 1000L).toInt().coerceAtLeast(1)
    }

    private fun updateCounterFlatSeconds(
        counterMicroAh: Long?,
        providedFlatSeconds: Int,
        nowElapsedMs: Long
    ): Int {
        val computed = if (counterMicroAh == null || counterMicroAh <= 0L) {
            lastCounterMicroAh = null
            counterFlatSinceElapsedMs = null
            0
        } else if (lastCounterMicroAh == counterMicroAh) {
            val since = counterFlatSinceElapsedMs ?: nowElapsedMs.also {
                counterFlatSinceElapsedMs = it
            }
            ((nowElapsedMs - since).coerceAtLeast(0L) / 1000L).toInt()
        } else {
            lastCounterMicroAh = counterMicroAh
            counterFlatSinceElapsedMs = nowElapsedMs
            0
        }
        return maxOf(computed, providedFlatSeconds)
    }
}
