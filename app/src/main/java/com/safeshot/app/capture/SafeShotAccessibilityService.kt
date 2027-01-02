package com.safeshot.app.capture

import android.accessibilityservice.AccessibilityButtonController
import android.accessibilityservice.AccessibilityService
import android.app.ActivityOptions
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import com.safeshot.app.bypass.BypassController
import com.safeshot.app.capture.longshot.LongCaptureSessionCoordinator
import com.safeshot.app.capture.longshot.LongCaptureStartRequest
import com.safeshot.app.detection.PrivacyDetectorRegistry
import com.safeshot.app.model.CaptureError
import com.safeshot.app.model.CaptureResult
import com.safeshot.app.model.CaptureSource
import com.safeshot.app.ui.CaptureDebugActivity
import com.safeshot.app.ui.EditorActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

sealed class LongShotFrameResult {
    data class Success(val bitmap: Bitmap, val isLikelyPureBlack: Boolean = false) : LongShotFrameResult()
    data class Failure(val errorCode: Int, val isRetryable: Boolean = false) : LongShotFrameResult()
}

internal interface LongShotScreenshotHandle {
    fun extractSoftwareBitmap(): Bitmap?
    fun closeBuffer()
}

open class SafeShotAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val isCapturing = AtomicBoolean(false)
    private val isLongShotCapturing = AtomicBoolean(false)
    private val lastCaptureTimestamp = AtomicLong(0L)

    @Volatile
    private var effectiveLongShotCooldownMs = INITIAL_LONGSHOT_COOLDOWN_MS

    private var accessibilityButtonCallback: AccessibilityButtonController.AccessibilityButtonCallback? = null
    private var longCaptureCoordinator: LongCaptureSessionCoordinator? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        isCapturing.set(false)
        isLongShotCapturing.set(false)
        effectiveLongShotCooldownMs = INITIAL_LONGSHOT_COOLDOWN_MS
        PrivacyDetectorRegistry.configure(applicationContext)
        longCaptureCoordinator?.cancelAll()
        longCaptureCoordinator = LongCaptureSessionCoordinator(
            service = this,
            captureFrameBitmap = {
                (captureSingleFrameForLongShotResult() as? LongShotFrameResult.Success)?.bitmap
            },
            getRemainingCooldownMs = {
                val sinceLast = SystemClock.elapsedRealtime() - lastCaptureTimestamp.get()
                (effectiveLongShotCooldownMs - sinceLast).coerceAtLeast(0L)
            },
            onLaunchEditor = { launchEditorDirectly() },
            captureFrameResult = { captureSingleFrameForLongShotResult() }
        )
        instance = this
        _isRunning.value = true
        runCatching { BypassController.syncGuardService(applicationContext) }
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
        if (event == null) return
        val pkg = event.packageName?.toString()
        val coordinator = longCaptureCoordinator ?: return
        if (!coordinator.isRunning) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                coordinator.onWindowStateChanged(pkg)
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                if (pkg != packageName && pkg != SYSTEM_UI_PACKAGE) {
                    coordinator.onWindowContentChanged(pkg)
                }
            }
        }
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onUnbind(intent: Intent?): Boolean {
        unregisterAccessibilityShortcutCallback()
        longCaptureCoordinator?.cancelAll()
        longCaptureCoordinator = null
        isCapturing.set(false)
        isLongShotCapturing.set(false)
        mainHandler.removeCallbacksAndMessages(null)
        if (instance === this) {
            instance = null
        }
        _isRunning.value = false
        runCatching { BypassController.syncGuardService(applicationContext) }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        unregisterAccessibilityShortcutCallback()
        longCaptureCoordinator?.cancelAll()
        longCaptureCoordinator = null
        isCapturing.set(false)
        isLongShotCapturing.set(false)
        if (instance === this) {
            instance = null
        }
        _isRunning.value = false
        runCatching { BypassController.syncGuardService(applicationContext) }
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    fun startLongCaptureFromEditor(request: LongCaptureStartRequest): Boolean {
        val coordinator = longCaptureCoordinator ?: return false
        if (coordinator.isRunning || isCapturing.get()) return false
        return coordinator.startFromEditor(request)
    }

    fun requestCapture(
        source: CaptureSource,
        delayMs: Long,
        onCaptureFinished: (() -> Unit)? = null
    ) {
        val longShotWasInFlight = isLongShotCapturing.get()
        longCaptureCoordinator?.cancelAll()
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

        val sinceLast = requestStart - lastCaptureTimestamp.get()
        val cooldownTarget = if (longShotWasInFlight) {
            maxOf(MIN_CAPTURE_INTERVAL_MS, effectiveLongShotCooldownMs)
        } else {
            MIN_CAPTURE_INTERVAL_MS
        }
        val cooldownWait = (cooldownTarget - sinceLast).coerceAtLeast(0L)
        val baseDelay = if (longShotWasInFlight) maxOf(delayMs, 350L) else delayMs
        val effectiveDelay = maxOf(baseDelay, cooldownWait)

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
        val statusBarPx = queryStatusBarHeightPx()

        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        lastCaptureTimestamp.set(SystemClock.elapsedRealtime())
                        val softwareBitmap = extractSoftwareBitmap(screenshot)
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
                        if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                            lastCaptureTimestamp.set(SystemClock.elapsedRealtime())
                        }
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

    internal fun deliverResultForTest(
        result: CaptureResult,
        onCaptureFinished: (() -> Unit)? = null
    ) {
        deliverResult(result, onCaptureFinished)
    }

    private fun deliverResult(
        result: CaptureResult,
        onCaptureFinished: (() -> Unit)? = null
    ) {
        CaptureSessionStore.update(result, applicationContext)
        launchTargetActivityForTest(result, onCaptureFinished)
    }

    internal open fun launchTargetActivityForTest(
        result: CaptureResult,
        onCaptureFinished: (() -> Unit)?
    ) {
        val target = if (result.hasValidImage && result.error == null) EditorActivity::class.java else CaptureDebugActivity::class.java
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

    internal open fun launchEditorDirectly() {
        val intent = Intent(this, EditorActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION
            )
        }
        val options = ActivityOptions.makeCustomAnimation(this, 0, 0).toBundle()
        startActivity(intent, options)
    }

    internal suspend fun captureSingleFrameForLongShotResult(): LongShotFrameResult {
        val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (keyguard?.isKeyguardLocked == true || powerManager?.isInteractive == false) {
            return LongShotFrameResult.Failure(ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR, isRetryable = false)
        }
        if (isCapturing.get()) {
            return LongShotFrameResult.Failure(ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR, isRetryable = false)
        }

        var attempt = 0
        while (true) {
            val result = takeScreenshotOnceForLongShot()
            if (result is LongShotFrameResult.Success) {
                return result
            }
            val failure = result as LongShotFrameResult.Failure
            if (failure.errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT &&
                attempt < MAX_INTERVAL_SHORT_RETRIES
            ) {
                attempt++
                effectiveLongShotCooldownMs = MIN_CAPTURE_INTERVAL_MS
                lastCaptureTimestamp.set(SystemClock.elapsedRealtime())
                safeLogW("takeScreenshot INTERVAL_TIME_SHORT (attempt=$attempt); escalating cooldown=${MIN_CAPTURE_INTERVAL_MS}ms and retrying")
                delay(INTERVAL_SHORT_RETRY_DELAY_MS)
                continue
            }
            return failure
        }
    }

    private suspend fun takeScreenshotOnceForLongShot(): LongShotFrameResult {
        if (!isLongShotCapturing.compareAndSet(false, true)) {
            return LongShotFrameResult.Failure(
                errorCode = ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT,
                isRetryable = true
            )
        }

        return suspendCancellableCoroutine { cont ->
            try {
                dispatchLongShotScreenshot(
                    onSuccess = { handle ->
                        isLongShotCapturing.set(false)
                        lastCaptureTimestamp.set(SystemClock.elapsedRealtime())
                        if (!cont.isActive) {
                            handle.closeBuffer()
                            return@dispatchLongShotScreenshot
                        }
                        val softwareBitmap = handle.extractSoftwareBitmap()
                        if (!cont.isActive) {
                            if (softwareBitmap != null && !softwareBitmap.isRecycled) {
                                softwareBitmap.recycle()
                            }
                            return@dispatchLongShotScreenshot
                        }
                        if (softwareBitmap == null) {
                            cont.resume(
                                LongShotFrameResult.Failure(
                                    errorCode = ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR,
                                    isRetryable = false
                                )
                            )
                        } else {
                            val pureBlack = isLikelyPureBlackFrame(softwareBitmap)
                            cont.resume(
                                LongShotFrameResult.Success(
                                    bitmap = softwareBitmap,
                                    isLikelyPureBlack = pureBlack
                                )
                            )
                        }
                    },
                    onFailure = { errorCode ->
                        isLongShotCapturing.set(false)
                        if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                            lastCaptureTimestamp.set(SystemClock.elapsedRealtime())
                        }
                        val retryable = errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
                        safeLogW("takeScreenshot onFailure errorCode=$errorCode retryable=$retryable")
                        if (cont.isActive) {
                            cont.resume(
                                LongShotFrameResult.Failure(
                                    errorCode = errorCode,
                                    isRetryable = retryable
                                )
                            )
                        }
                    }
                )
            } catch (t: Throwable) {
                isLongShotCapturing.set(false)
                safeLogW("takeScreenshot threw ${t.javaClass.simpleName}: ${t.message}")
                if (cont.isActive) {
                    cont.resume(
                        LongShotFrameResult.Failure(
                            errorCode = ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR,
                            isRetryable = false
                        )
                    )
                }
            }
        }
    }

    internal open fun dispatchLongShotScreenshot(
        onSuccess: (LongShotScreenshotHandle) -> Unit,
        onFailure: (Int) -> Unit
    ) {
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    onSuccess(
                        object : LongShotScreenshotHandle {
                            override fun extractSoftwareBitmap(): Bitmap? =
                                this@SafeShotAccessibilityService.extractSoftwareBitmap(screenshot)

                            override fun closeBuffer() {
                                runCatching { screenshot.hardwareBuffer.close() }
                            }
                        }
                    )
                }

                override fun onFailure(errorCode: Int) {
                    onFailure(errorCode)
                }
            }
        )
    }

    internal open fun extractSoftwareBitmap(screenshot: ScreenshotResult): Bitmap? {
        val buffer = screenshot.hardwareBuffer
        val colorSpace = screenshot.colorSpace
        return copyAndReleaseHardwareBitmap(
            wrap = { Bitmap.wrapHardwareBuffer(buffer, colorSpace) },
            closeBuffer = { buffer.close() }
        )
    }

    internal fun copyAndReleaseHardwareBitmap(
        wrap: () -> Bitmap?,
        closeBuffer: () -> Unit
    ): Bitmap? {
        var wrapped: Bitmap? = null
        return try {
            wrapped = wrap()
            wrapped?.copy(Bitmap.Config.ARGB_8888, false)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching {
                if (wrapped != null && !wrapped.isRecycled) {
                    wrapped.recycle()
                }
            }
            runCatching { closeBuffer() }
        }
    }

    internal fun getEffectiveLongShotCooldownMsForTest(): Long = effectiveLongShotCooldownMs

    internal fun getLastCaptureTimestampForTest(): Long = lastCaptureTimestamp.get()

    internal fun resetLongShotStateForTest() {
        isCapturing.set(false)
        isLongShotCapturing.set(false)
        lastCaptureTimestamp.set(0L)
        effectiveLongShotCooldownMs = INITIAL_LONGSHOT_COOLDOWN_MS
    }

    internal fun setLongCaptureCoordinatorForTest(coordinator: LongCaptureSessionCoordinator?) {
        longCaptureCoordinator = coordinator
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

    internal fun isLikelyPureBlackFrame(bitmap: Bitmap): Boolean {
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
                detail = "Android enforces a cooldown between accessibility screenshots."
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
            ERROR_TAKE_SCREENSHOT_INVALID_WINDOW -> CaptureError(
                code = "ERROR_TAKE_SCREENSHOT_INVALID_WINDOW ($code)",
                title = "Invalid Window",
                detail = "The target window is no longer available for capture."
            )
            else -> CaptureError(
                code = "ERROR_TAKE_SCREENSHOT_INTERNAL ($code)",
                title = "System Capture Error",
                detail = "Error code: $code. Try toggling the Accessibility service off and on."
            )
        }
    }

    private fun safeLogW(msg: String) {
        runCatching { Log.w(LOG_TAG, msg) }
    }

    companion object {
        private const val LOG_TAG = "SafeShotLongCap"
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        private const val INITIAL_LONGSHOT_COOLDOWN_MS = 420L
        private const val MIN_CAPTURE_INTERVAL_MS = 1100L
        private const val INTERVAL_SHORT_RETRY_DELAY_MS = 680L
        private const val MAX_INTERVAL_SHORT_RETRIES = 2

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
