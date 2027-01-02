package com.safeshot.app.bypass

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.safeshot.app.core.shizuku.ShizukuBridge
import com.safeshot.app.core.shizuku.ShizukuState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

object BypassRuntimeMonitor {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val started = AtomicBoolean(false)

    private var snapshotJob: Job? = null
    private var shizukuJob: Job? = null
    private var negotiationTickerJob: Job? = null
    private var screenOffGraceJob: Job? = null

    private var receiversRegistered = false
    private var observerRegistered = false

    @Volatile
    private var registeredContext: Context? = null

    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_BATTERY_CHANGED -> {
                    BypassController.refresh(context, BypassTrigger.BATTERY_UPDATE, intent)
                }
                Intent.ACTION_POWER_CONNECTED -> {
                    BypassController.refresh(context, BypassTrigger.POWER_CONNECTED)
                }
                Intent.ACTION_POWER_DISCONNECTED -> {
                    BypassController.refresh(context, BypassTrigger.POWER_DISCONNECTED)
                }
                Intent.ACTION_SCREEN_ON -> {
                    BypassController.refresh(context, BypassTrigger.SCREEN_ON)
                }
                Intent.ACTION_SCREEN_OFF -> {
                    BypassCapsuleManager.dismiss(context)
                    BypassController.refresh(context, BypassTrigger.SCREEN_OFF)
                }
                Intent.ACTION_USER_PRESENT -> {
                    BypassController.refresh(context, BypassTrigger.USER_PRESENT)
                }
            }
        }
    }

    private val settingObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            val ctx = registeredContext ?: return
            BypassController.refresh(ctx, BypassTrigger.SETTING_CHANGED)
        }
    }

    fun start(context: Context) {
        val appContext = context.applicationContext
        if (!started.compareAndSet(false, true)) return

        registeredContext = appContext
        ShizukuBridge.registerListeners(appContext)
        registerMonitors(appContext)

        snapshotJob = scope.launch {
            BypassController.snapshot.collect { snap ->
                if (!snap.config.enabled && !BypassPrefs.isEnabled(appContext)) {
                    stop(appContext)
                    return@collect
                }
                if (snap.phase == BypassPhase.NEGOTIATING && snap.remainingScreenOffGraceSec == 0) {
                    startNegotiationTicker(appContext)
                } else {
                    negotiationTickerJob?.cancel()
                    negotiationTickerJob = null
                }

                if (snap.remainingScreenOffGraceSec > 0) {
                    scheduleScreenOffGraceCheck(appContext, snap.remainingScreenOffGraceSec)
                } else {
                    screenOffGraceJob?.cancel()
                    screenOffGraceJob = null
                }
            }
        }

        shizukuJob = scope.launch {
            ShizukuBridge.state.collect { state ->
                if (state == ShizukuState.READY) {
                    BypassController.refresh(appContext, BypassTrigger.INIT)
                }
            }
        }

        BypassController.refresh(appContext, BypassTrigger.INIT)
    }

    fun stop(context: Context) {
        val appContext = context.applicationContext
        started.set(false)

        snapshotJob?.cancel()
        snapshotJob = null
        shizukuJob?.cancel()
        shizukuJob = null
        negotiationTickerJob?.cancel()
        negotiationTickerJob = null
        screenOffGraceJob?.cancel()
        screenOffGraceJob = null

        unregisterMonitors(registeredContext ?: appContext)
        registeredContext = null
        BypassCapsuleManager.dismiss(appContext)
    }

    private fun registerMonitors(appContext: Context) {
        if (!receiversRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_BATTERY_CHANGED)
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(systemReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appContext.registerReceiver(systemReceiver, filter)
            }
            receiversRegistered = true
        }
        if (!observerRegistered) {
            runCatching {
                val uri = Settings.System.getUriFor(BypassConstants.PASS_THROUGH_SETTING_KEY)
                appContext.contentResolver.registerContentObserver(uri, false, settingObserver)
                observerRegistered = true
            }
        }
    }

    private fun unregisterMonitors(appContext: Context) {
        if (receiversRegistered) {
            runCatching { appContext.unregisterReceiver(systemReceiver) }
            receiversRegistered = false
        }
        if (observerRegistered) {
            runCatching { appContext.contentResolver.unregisterContentObserver(settingObserver) }
            observerRegistered = false
        }
    }

    private fun startNegotiationTicker(appContext: Context) {
        if (negotiationTickerJob?.isActive == true) return
        negotiationTickerJob = scope.launch {
            while (isActive) {
                delay(2_000L)
                BypassController.refresh(appContext, BypassTrigger.NEGOTIATION_TICK)
            }
        }
    }

    private fun scheduleScreenOffGraceCheck(appContext: Context, remainingSec: Int) {
        if (screenOffGraceJob?.isActive == true) return
        val delayMs = (remainingSec.coerceAtLeast(1) * 1_000L) + 300L
        screenOffGraceJob = scope.launch {
            delay(delayMs)
            BypassController.refresh(appContext, BypassTrigger.SCREEN_OFF_GRACE_EXPIRED)
        }
    }
}
