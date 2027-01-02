package com.safeshot.app.bypass

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.service.quicksettings.TileService
import com.safeshot.app.capture.SafeShotAccessibilityService
import com.safeshot.app.core.shizuku.ShizukuBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

object BypassController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val stateMachine = BypassStateMachine()

    @Volatile
    private var cachedDumpSnapshot: DumpsysBatterySnapshot? = null

    private val _snapshot = MutableStateFlow(BypassUiSnapshot())
    val snapshot: StateFlow<BypassUiSnapshot> = _snapshot.asStateFlow()

    fun refresh(
        context: Context,
        trigger: BypassTrigger,
        batteryIntent: Intent? = null
    ) {
        val appContext = context.applicationContext
        scope.launch {
            evaluateAndAct(appContext, trigger, batteryIntent)
        }
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        updateConfig(context) { it.copy(enabled = enabled) }
    }

    fun toggle(context: Context) {
        val current = BypassPrefs.load(context)
        setEnabled(context, !current.enabled)
    }

    fun updateConfig(context: Context, transform: (BypassConfig) -> BypassConfig) {
        val appContext = context.applicationContext
        val updated = transform(BypassPrefs.load(appContext))
        BypassPrefs.save(appContext, updated)
        if (!updated.enabled) {
            cachedDumpSnapshot = null
            BypassRuntimeMonitor.stop(appContext)
            BypassCapsuleManager.dismiss(appContext)
        }
        _snapshot.value = _snapshot.value.copy(
            config = updated,
            phase = if (!updated.enabled) BypassPhase.OFF else _snapshot.value.phase,
            remainingScreenOffGraceSec = if (!updated.enabled) 0 else _snapshot.value.remainingScreenOffGraceSec,
            lastUpdatedMs = System.currentTimeMillis()
        )
        syncGuardService(appContext)
        refresh(appContext, BypassTrigger.TOGGLE)
    }

    fun manualVerifyWithDumpsys(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            mutex.withLock {
                val backend = ShizukuBypassBackend(appContext)
                if (!backend.isReady()) {
                    emitShizukuUnavailable(appContext)
                    return@withLock
                }
                val dump = backend.queryDumpsysBatterySnapshot()
                if (dump != null) {
                    cachedDumpSnapshot = dump
                }
                stateMachine.resetDumpVerificationFlag()
                evaluateAndActLocked(
                    appContext = appContext,
                    backend = backend,
                    trigger = BypassTrigger.MANUAL_VERIFY,
                    batteryIntent = null,
                    noteOverride = dump?.rawSummary?.takeIf { it.isNotBlank() }?.let { "Verified: $it" }
                        ?: "dumpsys battery returned no bypass fields"
                )
            }
        }
    }

    fun sendManualPulse(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            mutex.withLock {
                val backend = ShizukuBypassBackend(appContext)
                if (!backend.isReady()) {
                    emitShizukuUnavailable(appContext)
                    return@withLock
                }
                val config = BypassPrefs.load(appContext)
                if (!config.enabled) return@withLock
                val now = SystemClock.elapsedRealtime()
                cachedDumpSnapshot = null
                backend.writePassThroughSetting(false)
                delay(BypassConstants.PULSE_GAP_MS)
                backend.writePassThroughSetting(true)
                stateMachine.markPulseSent(now)
                evaluateAndActLocked(
                    appContext = appContext,
                    backend = backend,
                    trigger = BypassTrigger.NEGOTIATION_TICK,
                    batteryIntent = null,
                    noteOverride = "Sent manual 0→1 re-handshake pulse"
                )
            }
        }
    }

    fun syncGuardService(context: Context) {
        val appContext = context.applicationContext
        val serviceIntent = Intent(appContext, BypassGuardService::class.java)
        val enabled = BypassPrefs.isEnabled(appContext)
        if (!enabled) {
            BypassRuntimeMonitor.stop(appContext)
            runCatching { appContext.stopService(serviceIntent) }
            BypassCapsuleManager.dismiss(appContext)
            return
        }

        BypassRuntimeMonitor.start(appContext)
        val canRelyOnAccessibility = SafeShotAccessibilityService.isRunning.value ||
            SafeShotAccessibilityService.isEnabledInSystemSettings(appContext)
        if (canRelyOnAccessibility) {
            runCatching { appContext.stopService(serviceIntent) }
            BypassCapsuleManager.sync(appContext, _snapshot.value)
        } else {
            runCatching { appContext.startForegroundService(serviceIntent) }
        }
    }

    private suspend fun evaluateAndAct(
        appContext: Context,
        trigger: BypassTrigger,
        batteryIntent: Intent?
    ) {
        mutex.withLock {
            val backend = ShizukuBypassBackend(appContext)
            evaluateAndActLocked(appContext, backend, trigger, batteryIntent, noteOverride = null)
        }
    }

    private suspend fun evaluateAndActLocked(
        appContext: Context,
        backend: BypassCommandBackend,
        trigger: BypassTrigger,
        batteryIntent: Intent?,
        noteOverride: String?
    ) {
        val config = BypassPrefs.load(appContext)
        val shizukuReady = ShizukuBridge.isReady()
        if (trigger == BypassTrigger.POWER_DISCONNECTED || trigger == BypassTrigger.POWER_CONNECTED) {
            cachedDumpSnapshot = null
        }

        val currentSetting = backend.readPassThroughSetting()
        val telemetry = BypassMonitor.readTelemetry(
            context = appContext,
            deliveredIntent = batteryIntent,
            passThroughSettingValue = currentSetting,
            cachedDumpSnapshot = cachedDumpSnapshot
        )
        val nowElapsed = SystemClock.elapsedRealtime()
        val decision = stateMachine.evaluate(
            config = config,
            shizukuReady = shizukuReady,
            telemetry = telemetry,
            trigger = trigger,
            nowElapsedMs = nowElapsed
        )

        var resolvedSetting = currentSetting
        var resolvedDump = cachedDumpSnapshot
        var resolvedNote = noteOverride ?: decision.note
        var resolvedPhase = decision.phase
        var resolvedRemainingSec = decision.remainingNegotiationSec
        var resolvedGraceSec = decision.remainingScreenOffGraceSec

        when (decision.action) {
            BypassAction.WRITE_ENABLE -> {
                cachedDumpSnapshot = null
                resolvedDump = null
                val ok = backend.writePassThroughSetting(true)
                if (ok) {
                    resolvedSetting = 1
                    stateMachine.markNegotiationStarted(nowElapsed)
                } else {
                    stateMachine.clearNegotiation()
                    resolvedPhase = BypassPhase.FALLBACK_WARNING
                    resolvedRemainingSec = 0
                    resolvedGraceSec = 0
                    resolvedNote = "Failed to write pass_through=1"
                }
            }

            BypassAction.WRITE_DISABLE -> {
                cachedDumpSnapshot = null
                resolvedDump = null
                val ok = backend.writePassThroughSetting(false)
                if (ok) resolvedSetting = 0
            }

            BypassAction.SEND_REHANDSHAKE_PULSE -> {
                cachedDumpSnapshot = null
                resolvedDump = null
                backend.writePassThroughSetting(false)
                delay(BypassConstants.PULSE_GAP_MS)
                val ok = backend.writePassThroughSetting(true)
                if (ok) {
                    resolvedSetting = 1
                    stateMachine.markPulseSent(SystemClock.elapsedRealtime())
                } else {
                    stateMachine.clearNegotiation()
                    resolvedPhase = BypassPhase.FALLBACK_WARNING
                    resolvedRemainingSec = 0
                    resolvedGraceSec = 0
                    resolvedNote = "Re-handshake pulse failed"
                }
            }

            BypassAction.REQUEST_ON_DEMAND_DUMP_VERIFY -> {
                val dump = backend.queryDumpsysBatterySnapshot()
                if (dump != null) {
                    cachedDumpSnapshot = dump
                    resolvedDump = dump
                    val updatedTelemetry = telemetry.copy(
                        miscEventFromDump = dump.miscEvent,
                        directChargingStatus = dump.directChargingStatus,
                        chargeCounterMicroAh = telemetry.chargeCounterMicroAh ?: dump.chargeCounterMicroAh,
                        currentNowMicroAmps = telemetry.currentNowMicroAmps ?: dump.currentNowMicroAmps,
                        chargeCounterFlatSeconds = decision.chargeCounterFlatSeconds
                    )
                    val reDecision = stateMachine.evaluate(
                        config = config,
                        shizukuReady = shizukuReady,
                        telemetry = updatedTelemetry,
                        trigger = BypassTrigger.MANUAL_VERIFY,
                        nowElapsedMs = SystemClock.elapsedRealtime()
                    )
                    resolvedPhase = reDecision.phase
                    resolvedRemainingSec = reDecision.remainingNegotiationSec
                    resolvedGraceSec = reDecision.remainingScreenOffGraceSec
                    resolvedNote = noteOverride ?: reDecision.note
                } else {
                    resolvedPhase = BypassPhase.FALLBACK_WARNING
                    resolvedGraceSec = 0
                    resolvedNote = "Could not verify via dumpsys battery"
                }
            }

            BypassAction.NONE -> Unit
        }

        val finalTelemetry = telemetry.copy(
            passThroughSettingValue = resolvedSetting,
            miscEventFromDump = resolvedDump?.miscEvent,
            directChargingStatus = resolvedDump?.directChargingStatus,
            chargeCounterFlatSeconds = decision.chargeCounterFlatSeconds
        )

        val nextSnapshot = BypassUiSnapshot(
            config = config,
            phase = resolvedPhase,
            telemetry = finalTelemetry,
            remainingNegotiationSec = resolvedRemainingSec,
            remainingScreenOffGraceSec = resolvedGraceSec,
            lastNote = resolvedNote,
            lastUpdatedMs = System.currentTimeMillis()
        )
        _snapshot.value = nextSnapshot
        BypassCapsuleManager.sync(appContext, nextSnapshot)

        requestTileUpdate(appContext)
    }

    private fun emitShizukuUnavailable(appContext: Context) {
        val config = BypassPrefs.load(appContext)
        val nextSnapshot = _snapshot.value.copy(
            config = config,
            phase = BypassPhase.SHIZUKU_UNAVAILABLE,
            remainingScreenOffGraceSec = 0,
            lastNote = "Start and authorize Shizuku",
            lastUpdatedMs = System.currentTimeMillis()
        )
        _snapshot.value = nextSnapshot
        BypassCapsuleManager.sync(appContext, nextSnapshot)
        requestTileUpdate(appContext)
    }

    private fun requestTileUpdate(context: Context) {
        runCatching {
            TileService.requestListeningState(
                context,
                ComponentName(context, BypassTileService::class.java)
            )
        }
    }
}
