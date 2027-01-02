package com.safeshot.app.bypass

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.safeshot.app.R
import com.safeshot.app.capture.SafeShotAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class BypassGuardService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        val initialSnapshot = BypassController.snapshot.value
        startForegroundWithSnapshot(initialSnapshot)
        BypassRuntimeMonitor.start(this)
        observeSnapshot()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!BypassPrefs.isEnabled(this) || SafeShotAccessibilityService.isRunning.value) {
            stopSelf()
            return START_NOT_STICKY
        }
        BypassRuntimeMonitor.start(this)
        BypassController.refresh(this, BypassTrigger.INIT)
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        serviceScope.cancel()
        val appContext = applicationContext
        if (!BypassPrefs.isEnabled(appContext)) {
            BypassRuntimeMonitor.stop(appContext)
        } else {
            Handler(Looper.getMainLooper()).post {
                BypassCapsuleManager.sync(appContext, BypassController.snapshot.value)
            }
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun observeSnapshot() {
        serviceScope.launch {
            BypassController.snapshot.collect { snap ->
                if ((!snap.config.enabled && !BypassPrefs.isEnabled(this@BypassGuardService)) ||
                    SafeShotAccessibilityService.isRunning.value
                ) {
                    stopSelf()
                    return@collect
                }
                updateNotification(snap)
            }
        }
    }

    private fun buildNotificationForSnapshot(snapshot: BypassUiSnapshot): Notification {
        return if (snapshot.config.enabled &&
            snapshot.phase == BypassPhase.ACTIVE_BYPASS &&
            snapshot.telemetry.isActivelyUsingPhone
        ) {
            BypassCapsuleManager.buildActiveCapsuleNotification(this, snapshot)
        } else {
            buildStandbyNotification(snapshot)
        }
    }

    private fun buildStandbyNotification(snapshot: BypassUiSnapshot): Notification =
        NotificationCompat.Builder(this, BypassConstants.CHANNEL_ID)
            .setContentTitle("Bypass charging guard")
            .setContentText(formatStatusText(snapshot))
            .setSmallIcon(R.drawable.ic_qs_bypass)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .build()

    private fun startForegroundWithSnapshot(snapshot: BypassUiSnapshot) {
        val manager = getSystemService(NotificationManager::class.java)
        runCatching {
            manager?.cancel(BypassConstants.NOTIFICATION_ID)
            manager?.deleteNotificationChannel(BypassConstants.LEGACY_CHANNEL_ID)
        }
        val channel = NotificationChannel(
            BypassConstants.CHANNEL_ID,
            "Bypass Charging Guard",
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        manager?.createNotificationChannel(channel)
        BypassCapsuleManager.ensureChannel(this)

        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            BypassConstants.CAPSULE_NOTIFICATION_ID,
            buildNotificationForSnapshot(snapshot),
            fgsType
        )
    }

    private fun updateNotification(snapshot: BypassUiSnapshot) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            manager.notify(
                BypassConstants.CAPSULE_NOTIFICATION_ID,
                buildNotificationForSnapshot(snapshot)
            )
        }
    }

    private fun formatStatusText(snapshot: BypassUiSnapshot): String = when {
        snapshot.remainingScreenOffGraceSec > 0 ->
            "Screen off · Normal charging in ${snapshot.remainingScreenOffGraceSec}s"
        snapshot.phase == BypassPhase.ACTIVE_BYPASS -> "PT active"
        snapshot.phase == BypassPhase.NEGOTIATING -> if (snapshot.remainingNegotiationSec > 0) {
            "Negotiating PPS… (${snapshot.remainingNegotiationSec}s)"
        } else {
            "Verifying PPS bypass…"
        }
        snapshot.phase == BypassPhase.IDLE_CHARGING -> "Normal charging · Screen off/locked"
        snapshot.phase == BypassPhase.WAITING_FOR_CHARGER -> "Waiting for PPS charger"
        snapshot.phase == BypassPhase.BATTERY_TOO_LOW -> "Paused · Battery below 20%"
        snapshot.phase == BypassPhase.PC_MODE_CHARGING ->
            "Charging to ${snapshot.config.pcQuotaTargetPercent}%"
        snapshot.phase == BypassPhase.SHIZUKU_UNAVAILABLE -> "Shizuku not ready"
        snapshot.phase == BypassPhase.FALLBACK_WARNING ->
            snapshot.lastNote ?: "Bypass not confirmed"
        else -> "Off"
    }

    companion object {
        @Volatile
        var isRunning: Boolean = false
            private set
    }
}
