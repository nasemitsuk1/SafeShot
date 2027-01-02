package com.safeshot.app.bypass

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import com.safeshot.app.R
import com.safeshot.app.notification.LiveCaptureCapsuleManager
import com.safeshot.app.ui.MainActivity

object BypassCapsuleManager {

    private const val REQUEST_CODE_OPEN_APP = 4310

    fun ensureChannel(context: Context) {
        val manager = context.applicationContext.getSystemService(NotificationManager::class.java)
            ?: return
        val channel = NotificationChannel(
            BypassConstants.CAPSULE_CHANNEL_ID,
            "PT Mode Live Capsule",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Displays a live status bar pill while USB-PD bypass (PT) is active"
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    fun buildActiveCapsuleNotification(
        context: Context,
        snapshot: BypassUiSnapshot
    ): Notification {
        val appContext = context.applicationContext
        ensureChannel(appContext)

        val level = snapshot.telemetry.batteryLevelPercent
        val title = "Bypass · $level%"
        val contentText = "Direct USB power"

        val openAppIntent = Intent(appContext, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val contentPendingIntent = PendingIntent.getActivity(
            appContext,
            REQUEST_CODE_OPEN_APP,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = Notification.Builder(appContext, BypassConstants.CAPSULE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_qs_bypass)
            .setContentTitle(title)
            .setContentText(contentText)
            .setContentIntent(contentPendingIntent)
            .setCategory(Notification.CATEGORY_STATUS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)

        if (Build.VERSION.SDK_INT >= 36) {
            builder.setShortCriticalText("PT")
            builder.addExtras(
                Bundle().apply {
                    putBoolean("android.requestPromotedOngoing", true)
                }
            )
        }

        return builder.build().apply {
            flags = flags or Notification.FLAG_NO_CLEAR
        }
    }

    fun sync(context: Context, snapshot: BypassUiSnapshot) {
        val appContext = context.applicationContext
        if (BypassGuardService.isRunning) {
            return
        }

        if (!snapshot.config.enabled ||
            snapshot.phase != BypassPhase.ACTIVE_BYPASS ||
            !snapshot.telemetry.isActivelyUsingPhone
        ) {
            dismiss(appContext)
            return
        }

        if (!LiveCaptureCapsuleManager.hasPostNotificationsPermission(appContext)) {
            return
        }

        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            manager.cancel(BypassConstants.NOTIFICATION_ID)
            manager.notify(
                BypassConstants.CAPSULE_NOTIFICATION_ID,
                buildActiveCapsuleNotification(appContext, snapshot)
            )
        }
    }

    fun dismiss(context: Context) {
        val manager = context.applicationContext.getSystemService(NotificationManager::class.java)
            ?: return
        runCatching {
            if (!BypassGuardService.isRunning) {
                manager.cancel(BypassConstants.CAPSULE_NOTIFICATION_ID)
            }
            manager.cancel(BypassConstants.NOTIFICATION_ID)
        }
    }
}
