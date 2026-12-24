package com.safeshot.app.capture

import android.accessibilityservice.AccessibilityButtonController
import android.accessibilityservice.AccessibilityService
import android.app.ActivityOptions
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import com.safeshot.app.detection.PrivacyDetectorRegistry
import com.safeshot.app.export.MediaStoreSafeExporter
import com.safeshot.app.model.CaptureError
import com.safeshot.app.model.CaptureResult
import com.safeshot.app.model.CaptureSource
import com.safeshot.app.model.EditorDocument
import com.safeshot.app.notification.LiveCaptureCapsuleManager
import com.safeshot.app.ui.CaptureDebugActivity
import com.safeshot.app.ui.EditorActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

class SafeShotAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val isCapturing = AtomicBoolean(false)
    private var serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var activeCapsuleJob: Job? = null
    private var lastCaptureTimestamp = 0L
    private var accessibilityButtonCallback: AccessibilityButtonController.AccessibilityButtonCallback? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceScope.cancel()
        serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        isCapturing.set(false)
        PrivacyDetectorRegistry.configure(applicationContext)
        instance = this
        _isRunning.value = true
        PrivacyDetectorRegistry.ensureInitialized(applicationContext)
        registerAccessibilityShortcutCallback()
    }

    private fun registerAccessibilityShortcutCallback() {
        unregisterAccessibilityShortcutCallback()
        val callback = object : AccessibilityButtonController.AccessibilityButtonCallback() {
            override fun onClicked(controller: AccessibilityButtonController) {
                requestCapture(
                    source = CaptureSource.OHO_SHORTCUT,
                    delayMs = 0L
                )
            }
        }
        accessibilityButtonCallback = callback
        accessibilityButtonController.registerAccessibilityButtonCallback(callback)
    }

    private fun unregisterAccessibilityShortcutCallback() {
        val existing = accessibilityButtonCallback ?: return
        try {
            accessibilityButtonController.unregisterAccessibilityButtonCallback(existing)
        } catch (_: Throwable) {
            // Ignore if controller is already torn down.
        }
        accessibilityButtonCallback = null
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // On-demand screenshot capture only; no background event inspection.
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onUnbind(intent: Intent?): Boolean {
        unregisterAccessibilityShortcutCallback()
        isCapturing.set(false)
        mainHandler.removeCallbacksAndMessages(null)
        activeCapsuleJob?.cancel()
        activeCapsuleJob = null
        serviceScope.cancel()
        if (instance === this) {
            instance = null
        }
        _isRunning.value = false
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        unregisterAccessibilityShortcutCallback()
        isCapturing.set(false)
        if (instance === this) {
            instance = null
        }
        _isRunning.value = false
        mainHandler.removeCallbacksAndMessages(null)
        activeCapsuleJob?.cancel()
        activeCapsuleJob = null
        serviceScope.cancel()
        super.onDestroy()
    }

    fun requestCapture(
        source: CaptureSource,
        delayMs: Long,
        onCaptureFinished: (() -> Unit)? = null
    ) {
        if (!isCapturing.compareAndSet(false, true)) {
            onCaptureFinished?.invoke()
            return
        }

        val requestStart = SystemClock.elapsedRealtime()

        val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (keyguard?.isKeyguardLocked == true || powerManager?.isInteractive == false) {
            isCapturing.set(false)
            deliverResult(
                CaptureResult(
                    bitmap = null,
                    source = source,
                    capturedAtMillis = System.currentTimeMillis(),
                    elapsedMs = 0L,
                    appliedDelayMs = delayMs,
                    statusBarHeightPx = queryStatusBarHeightPx(),
                    error = CaptureError(
                        code = "DEVICE_LOCKED",
                        title = "Screen Locked",
                        detail = "Unlock your device before triggering SafeShot."
                    )
                ),
                onCaptureFinished = onCaptureFinished
            )
            return
        }

        val sinceLast = requestStart - lastCaptureTimestamp
        val cooldownWait = (MIN_CAPTURE_INTERVAL_MS - sinceLast).coerceAtLeast(0L)
        val effectiveDelay = maxOf(delayMs, cooldownWait)

        mainHandler.postDelayed({
            performTakeScreenshot(source, effectiveDelay, requestStart, onCaptureFinished)
        }, effectiveDelay)
    }

    private fun performTakeScreenshot(
        source: CaptureSource,
        appliedDelayMs: Long,
        requestStart: Long,
        onCaptureFinished: (() -> Unit)?
    ) {
        lastCaptureTimestamp = SystemClock.elapsedRealtime()
        val statusBarPx = queryStatusBarHeightPx()

        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val buffer = screenshot.hardwareBuffer
                        val colorSpace = screenshot.colorSpace
                        val softwareBitmap: Bitmap? = try {
                            val wrapped = Bitmap.wrapHardwareBuffer(buffer, colorSpace)
                            wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                        } catch (e: Throwable) {
                            null
                        } finally {
                            buffer.close()
                        }

                        val elapsed = SystemClock.elapsedRealtime() - requestStart

                        if (softwareBitmap == null) {
                            isCapturing.set(false)
                            deliverResult(
                                CaptureResult(
                                    bitmap = null,
                                    source = source,
                                    capturedAtMillis = System.currentTimeMillis(),
                                    elapsedMs = elapsed,
                                    appliedDelayMs = appliedDelayMs,
                                    statusBarHeightPx = statusBarPx,
                                    error = CaptureError(
                                        code = "BITMAP_COPY_FAILED",
                                        title = "Bitmap Conversion Failed",
                                        detail = "Failed to copy HardwareBuffer into a software Bitmap. Please try again."
                                    )
                                ),
                                onCaptureFinished = onCaptureFinished
                            )
                            return
                        }

                        val warning = if (isLikelyPureBlackFrame(softwareBitmap)) {
                            "Pure black frame detected: this screen may be protected by FLAG_SECURE."
                        } else {
                            null
                        }

                        isCapturing.set(false)
                        deliverResult(
                            CaptureResult(
                                bitmap = softwareBitmap,
                                source = source,
                                capturedAtMillis = System.currentTimeMillis(),
                                elapsedMs = elapsed,
                                appliedDelayMs = appliedDelayMs,
                                statusBarHeightPx = statusBarPx,
                                warningMessage = warning
                            ),
                            onCaptureFinished = onCaptureFinished
                        )
                    }

                    override fun onFailure(errorCode: Int) {
                        isCapturing.set(false)
                        val elapsed = SystemClock.elapsedRealtime() - requestStart
                        val error = mapErrorCode(errorCode)
                        deliverResult(
                            CaptureResult(
                                bitmap = null,
                                source = source,
                                capturedAtMillis = System.currentTimeMillis(),
                                elapsedMs = elapsed,
                                appliedDelayMs = appliedDelayMs,
                                statusBarHeightPx = statusBarPx,
                                error = error
                            ),
                            onCaptureFinished = onCaptureFinished
                        )
                    }
                }
            )
        } catch (t: Throwable) {
            isCapturing.set(false)
            deliverResult(
                CaptureResult(
                    bitmap = null,
                    source = source,
                    capturedAtMillis = System.currentTimeMillis(),
                    elapsedMs = SystemClock.elapsedRealtime() - requestStart,
                    appliedDelayMs = appliedDelayMs,
                    statusBarHeightPx = statusBarPx,
                    error = CaptureError(
                        code = "TAKE_SCREENSHOT_EXCEPTION",
                        title = "System Capture Error",
                        detail = t.localizedMessage ?: "Failed to invoke takeScreenshot."
                    )
                ),
                onCaptureFinished = onCaptureFinished
            )
        }
    }

    private fun deliverResult(
        result: CaptureResult,
        onCaptureFinished: (() -> Unit)? = null
    ) {
        activeCapsuleJob?.cancel()
        activeCapsuleJob = null
        CaptureSessionStore.update(result, applicationContext)

        if (result.bitmap != null &&
            result.error == null &&
            result.source != CaptureSource.ANIMATION_SANDBOX &&
            CaptureSettingsStore.getLiveCapsuleModeEnabled(this) &&
            LiveCaptureCapsuleManager.hasPostNotificationsPermission(this)
        ) {
            val capturedBitmap = result.bitmap
            onCaptureFinished?.invoke()
            activeCapsuleJob = serviceScope.launch {
                var exportedFilePath: String? = null
                try {
                    val detected = withContext(Dispatchers.Default) {
                        runCatching {
                            withTimeoutOrNull(3000L) {
                                PrivacyDetectorRegistry.activeDetector?.detect(capturedBitmap)
                            }
                        }.getOrNull().orEmpty()
                    }
                    coroutineContext.ensureActive()

                    val shouldCropStatusBar = CaptureSettingsStore.getAutoCropStatusBar(this@SafeShotAccessibilityService) &&
                        result.source != CaptureSource.SYSTEM_SHARE &&
                        result.statusBarHeightPx > 0
                    val doc = EditorDocument(
                        cropStatusBar = shouldCropStatusBar,
                        items = detected
                    )
                    CaptureSessionStore.update(result.copy(initialDocument = doc), applicationContext)

                    val exportStyle = CaptureSettingsStore.getRedactionExportStyle(this@SafeShotAccessibilityService)
                    val isDarkTheme = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
                    val exported = MediaStoreSafeExporter(applicationContext).exportToCacheForShare(
                        original = capturedBitmap,
                        document = doc,
                        statusBarHeightPx = result.statusBarHeightPx,
                        exportStyle = exportStyle,
                        isDarkTheme = isDarkTheme
                    ).getOrNull()
                    exportedFilePath = exported?.file?.absolutePath

                    coroutineContext.ensureActive()

                    val shown = if (exported != null) {
                        LiveCaptureCapsuleManager.showCountdownCapsule(
                            context = applicationContext,
                            shareFilePath = exported.file.absolutePath,
                            shareUri = exported.uri,
                            maskedCount = detected.count { it.isEnabled }
                        )
                    } else {
                        false
                    }

                    if (!shown) {
                        MediaStoreSafeExporter.deleteShareCacheFileByPath(exportedFilePath)
                        launchTargetActivity(result, onCaptureFinished = null)
                    }
                } catch (ce: CancellationException) {
                    MediaStoreSafeExporter.deleteShareCacheFileByPath(exportedFilePath)
                    throw ce
                }
            }
            return
        }

        launchTargetActivity(result, onCaptureFinished)
    }

    private fun launchTargetActivity(
        result: CaptureResult,
        onCaptureFinished: (() -> Unit)?
    ) {
        val target = if (result.bitmap != null && result.error == null) EditorActivity::class.java else CaptureDebugActivity::class.java
        val intent = Intent(this, target).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION
            )
        }
        val options = ActivityOptions.makeCustomAnimation(this, 0, 0).toBundle()
        startActivity(intent, options)
        onCaptureFinished?.invoke()
    }

    private fun queryStatusBarHeightPx(): Int {
        return try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val insets = wm.currentWindowMetrics.windowInsets
            if (!insets.isVisible(WindowInsets.Type.statusBars())) {
                0
            } else {
                insets.getInsets(WindowInsets.Type.statusBars()).top
            }
        } catch (_: Throwable) {
            val resId = resources.getIdentifier("status_bar_height", "dimen", "android")
            if (resId > 0) resources.getDimensionPixelSize(resId) else 0
        }
    }

    private fun isLikelyPureBlackFrame(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 10 || h < 10) return false
        val grid = 6
        for (i in 1..grid) {
            for (j in 1..grid) {
                val x = (w * i) / (grid + 1)
                val y = (h * j) / (grid + 1)
                val pixel = bitmap.getPixel(x, y)
                if (Color.red(pixel) > 4 || Color.green(pixel) > 4 || Color.blue(pixel) > 4) {
                    return false
                }
            }
        }
        return true
    }

    private fun mapErrorCode(code: Int): CaptureError {
        return when (code) {
            ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> CaptureError(
                code = "ERROR_TAKE_SCREENSHOT_SECURE_WINDOW ($code)",
                title = "Protected Screen",
                detail = "This window sets FLAG_SECURE (e.g., banking, payment, or incognito). Android blocks silent capture."
            )
            ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> CaptureError(
                code = "ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT ($code)",
                title = "Triggered Too Quickly",
                detail = "Android enforces a ~1 second cooldown between accessibility screenshots."
            )
            ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> CaptureError(
                code = "ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS ($code)",
                title = "Accessibility Permission Missing",
                detail = "Enable SafeShot Capture Service in system Accessibility settings."
            )
            ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> CaptureError(
                code = "ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY ($code)",
                title = "Invalid Display",
                detail = "Default display is unavailable."
            )
            else -> CaptureError(
                code = "ERROR_TAKE_SCREENSHOT_INTERNAL ($code)",
                title = "System Capture Error",
                detail = "Error code: $code. Try toggling the Accessibility service off and on."
            )
        }
    }

    companion object {
        private const val MIN_CAPTURE_INTERVAL_MS = 1100L

        @Volatile
        var instance: SafeShotAccessibilityService? = null
            private set

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        fun isEnabledInSystemSettings(context: Context): Boolean {
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val expected = ComponentName(context, SafeShotAccessibilityService::class.java)
            return enabledServices.split(':').any { entry ->
                ComponentName.unflattenFromString(entry.trim()) == expected
            }
        }
    }
}