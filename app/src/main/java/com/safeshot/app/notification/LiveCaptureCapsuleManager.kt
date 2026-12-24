package com.safeshot.app.notification

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.safeshot.app.R
import java.io.File
import java.util.concurrent.atomic.AtomicLong

object LiveCaptureCapsuleManager {
    const val CHANNEL_ID = "safeshot_live_capsule_v1"
    const val NOTIFICATION_ID = 4096
    const val DEFAULT_DURATION_MS = 60_000L

    private const val REQUEST_CODE_SHARE = 4101
    private const val REQUEST_CODE_EDIT = 4102
    private const val REQUEST_CODE_DISCARD = 4103
    private const val REQUEST_CODE_CONTENT = 4104

    private val stateLock = Any()
    private val activeSessionToken = AtomicLong(0L)

    @Volatile
    private var activeFilePath: String? = null

    @Volatile
    private var pendingCleanupRunnable: Runnable? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    fun ensureChannel(context: Context) {
        val notificationManager =
            context.applicationContext.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "SafeShot Live Capture",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    fun hasPostNotificationsPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun canPostPromotedNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 36) return false
        return try {
            val notificationManager =
                context.applicationContext.getSystemService(NotificationManager::class.java)
                    ?: return false
            val method = NotificationManager::class.java.getMethod("canPostPromotedNotifications")
            (method.invoke(notificationManager) as? Boolean) ?: false
        } catch (_: Throwable) {
            false
        }
    }

    fun showCountdownCapsule(
        context: Context,
        shareFilePath: String,
        shareUri: Uri,
        maskedCount: Int,
        durationMs: Long = DEFAULT_DURATION_MS
    ): Boolean {
        val appContext = context.applicationContext
        if (!hasPostNotificationsPermission(appContext)) {
            return false
        }

        val notificationManager =
            appContext.getSystemService(NotificationManager::class.java) ?: return false

        ensureChannel(appContext)

        val token: Long
        val supersededPath: String?
        synchronized(stateLock) {
            pendingCleanupRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingCleanupRunnable = null
            supersededPath = activeFilePath?.takeIf { it != shareFilePath }
            token = activeSessionToken.incrementAndGet()
            activeFilePath = shareFilePath
        }
        deleteFileSafely(supersededPath)

        val contentEditPendingIntent = buildActionPendingIntent(
            context = appContext,
            action = CapsuleActionReceiver.ACTION_EDIT,
            requestCode = REQUEST_CODE_CONTENT,
            shareFilePath = shareFilePath,
            shareUri = shareUri,
            sessionToken = token
        )
        val sharePendingIntent = buildActionPendingIntent(
            context = appContext,
            action = CapsuleActionReceiver.ACTION_SHARE,
            requestCode = REQUEST_CODE_SHARE,
            shareFilePath = shareFilePath,
            shareUri = shareUri,
            sessionToken = token
        )
        val editPendingIntent = buildActionPendingIntent(
            context = appContext,
            action = CapsuleActionReceiver.ACTION_EDIT,
            requestCode = REQUEST_CODE_EDIT,
            shareFilePath = shareFilePath,
            shareUri = shareUri,
            sessionToken = token
        )
        val discardPendingIntent = buildActionPendingIntent(
            context = appContext,
            action = CapsuleActionReceiver.ACTION_DISCARD,
            requestCode = REQUEST_CODE_DISCARD,
            shareFilePath = shareFilePath,
            shareUri = shareUri,
            sessionToken = token
        )

        val actionIcon = Icon.createWithResource(appContext, R.drawable.ic_stat_safeshot)
        val shareAction = Notification.Action.Builder(
            actionIcon,
            "Share",
            sharePendingIntent
        ).build()
        val editAction = Notification.Action.Builder(
            actionIcon,
            "Edit",
            editPendingIntent
        ).build()
        val discardAction = Notification.Action.Builder(
            actionIcon,
            "Discard",
            discardPendingIntent
        ).build()

        val title = if (maskedCount > 0) {
            "✓ $maskedCount masked · Ready to share"
        } else {
            "SafeShot · Ready to share"
        }
        val expiresAtWallMs = System.currentTimeMillis() + durationMs

        val builder = Notification.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_safeshot)
            .setContentTitle(title)
            .setContentText("Auto-clears in 60s · Not saved to gallery")
            .setContentIntent(contentEditPendingIntent)
            .setCategory(Notification.CATEGORY_STATUS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(true)
            .setWhen(expiresAtWallMs)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .setTimeoutAfter(durationMs)
            .addAction(shareAction)
            .addAction(editAction)
            .addAction(discardAction)

        if (Build.VERSION.SDK_INT >= 36) {
            builder.addExtras(
                Bundle().apply {
                    putBoolean("android.requestPromotedOngoing", true)
                }
            )
        }

        val posted = try {
            notificationManager.notify(NOTIFICATION_ID, builder.build())
            true
        } catch (_: SecurityException) {
            false
        }

        if (!posted) {
            synchronized(stateLock) {
                if (token == activeSessionToken.get()) {
                    activeFilePath = null
                }
            }
            return false
        }

        val cleanupRunnable = Runnable {
            if (token == activeSessionToken.get()) {
                dismiss(appContext, deleteFile = true, expectedToken = token)
            }
        }
        synchronized(stateLock) {
            if (token == activeSessionToken.get()) {
                pendingCleanupRunnable = cleanupRunnable
                mainHandler.postDelayed(cleanupRunnable, durationMs)
            }
        }

        return true
    }

    fun dismiss(
        context: Context,
        deleteFile: Boolean = true,
        expectedToken: Long? = null
    ) {
        val pathToDelete: String?
        synchronized(stateLock) {
            if (expectedToken != null && expectedToken != activeSessionToken.get()) {
                return
            }
            pendingCleanupRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingCleanupRunnable = null
            pathToDelete = activeFilePath
            activeFilePath = null
        }

        val appContext = context.applicationContext
        appContext.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)

        if (deleteFile) {
            deleteFileSafely(pathToDelete)
        }
    }

    private fun buildActionPendingIntent(
        context: Context,
        action: String,
        requestCode: Int,
        shareFilePath: String,
        shareUri: Uri,
        sessionToken: Long
    ): PendingIntent {
        val intent = Intent(context, CapsuleActionReceiver::class.java).apply {
            this.action = action
            putExtra(CapsuleActionReceiver.EXTRA_ACTION, action)
            putExtra(CapsuleActionReceiver.EXTRA_FILE_PATH, shareFilePath)
            putExtra(CapsuleActionReceiver.EXTRA_URI, shareUri)
            putExtra(CapsuleActionReceiver.EXTRA_SESSION_TOKEN, sessionToken)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun deleteFileSafely(filePath: String?) {
        if (filePath.isNullOrBlank()) return
        runCatching {
            val file = File(filePath)
            if (file.exists()) {
                file.delete()
            }
        }
    }
}
