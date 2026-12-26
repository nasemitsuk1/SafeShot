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
import android.net.Uri
import android.os.Build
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
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import com.safeshot.app.animation.LumaVeilThemeMode
import com.safeshot.app.capture.longshot.LongCaptureSessionCoordinator
import com.safeshot.app.capture.longshot.LongCaptureStartRequest
import com.safeshot.app.capture.longshot.PostCaptureFloatingBarController
import com.safeshot.app.detection.PrivacyDetectorRegistry
import com.safeshot.app.export.MediaStoreSafeExporter
import com.safeshot.app.export.SafeExporter
import com.safeshot.app.model.CaptureError
import com.safeshot.app.model.CaptureResult
import com.safeshot.app.model.CaptureSource
import com.safeshot.app.model.EditorDocument
import com.safeshot.app.notification.LiveCaptureCapsuleManager
import com.safeshot.app.ui.CaptureDebugActivity
import com.safeshot.app.ui.EditorActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlin.random.Random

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
    private val isFloatingBarActionRunning = AtomicBoolean(false)
    private val lastCaptureTimestamp = AtomicLong(0L)

    @Volatile
    private var effectiveLongShotCooldownMs = INITIAL_LONGSHOT_COOLDOWN_MS

    @Volatile
    private var serviceScope: CoroutineScope = newServiceScope()

    @Volatile
    private var activeFloatingBar: PostCaptureFloatingBarController? = null

    @Volatile
    private var floatingBarTargetPackage: String? = null

    @Volatile
    private var floatingBarCapturedAtMillis: Long = 0L

    private var activeFloatingScanJob: Deferred<Frame1ScanOutcome>? = null
    private var activeFloatingExportJob: Job? = null

    private var accessibilityButtonCallback: AccessibilityButtonController.AccessibilityButtonCallback? = null
    private var longCaptureCoordinator: LongCaptureSessionCoordinator? = null

    private fun newServiceScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onServiceConnected() {
        super.onServiceConnected()
        isCapturing.set(false)
        isLongShotCapturing.set(false)
        isFloatingBarActionRunning.set(false)
        effectiveLongShotCooldownMs = INITIAL_LONGSHOT_COOLDOWN_MS
        dismissFloatingBar(cancelScan = true)
        activeFloatingExportJob?.cancel()
        activeFloatingExportJob = null
        serviceScope.cancel()
        serviceScope = newServiceScope()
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

        val floatingBar = activeFloatingBar
        if (floatingBar != null &&
            floatingBar.isShowing &&
            !isFloatingBarActionRunning.get() &&
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) {
            val targetPkg = floatingBarTargetPackage
            if (!targetPkg.isNullOrBlank() &&
                !pkg.isNullOrBlank() &&
                pkg != targetPkg &&
                pkg != packageName &&
                pkg !in IGNORED_PACKAGES &&
                shouldDismissFloatingBarOnWindowSwitch(pkg, targetPkg)
            ) {
                dismissFloatingBar(cancelScan = false)
            }
        }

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
        dismissFloatingBar(cancelScan = true)
        activeFloatingExportJob?.cancel()
        activeFloatingExportJob = null
        serviceScope.cancel()
        longCaptureCoordinator?.cancelAll()
        longCaptureCoordinator = null
        isCapturing.set(false)
        isLongShotCapturing.set(false)
        isFloatingBarActionRunning.set(false)
        mainHandler.removeCallbacksAndMessages(null)
        if (instance === this) {
            instance = null
        }
        _isRunning.value = false
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        unregisterAccessibilityShortcutCallback()
        dismissFloatingBar(cancelScan = true)
        activeFloatingExportJob?.cancel()
        activeFloatingExportJob = null
        serviceScope.cancel()
        longCaptureCoordinator?.cancelAll()
        longCaptureCoordinator = null
        isCapturing.set(false)
        isLongShotCapturing.set(false)
        isFloatingBarActionRunning.set(false)
        if (instance === this) {
            instance = null
        }
        _isRunning.value = false
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    fun startLongCaptureFromEditor(request: LongCaptureStartRequest): Boolean {
        val coordinator = longCaptureCoordinator ?: return false
        if (coordinator.isRunning || isCapturing.get()) return false
        val started = coordinator.startFromEditor(request)
        if (started) {
            dismissFloatingBar(cancelScan = false)
        }
        return started
    }

    fun requestCapture(
        source: CaptureSource,
        delayMs: Long,
        onCaptureFinished: (() -> Unit)? = null
    ) {
        val floatingBarWasShowing = activeFloatingBar?.isShowing == true
        if (floatingBarWasShowing) {
            dismissFloatingBar(cancelScan = !isFloatingBarActionRunning.get())
        }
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
        val shutterFloor = if (floatingBarWasShowing) FLOATING_BAR_SHUTTER_CLEARANCE_MS else 0L
        val baseDelay = maxOf(
            if (longShotWasInFlight) maxOf(delayMs, 350L) else delayMs,
            shutterFloor
        )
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
        if (result.error == null &&
            result.hasValidImage &&
            CaptureSettingsStore.isFloatingBarFirstEnabled(this) &&
            result.source != CaptureSource.SYSTEM_SHARE
        ) {
            presentFloatingBarAfterCapture(result, onCaptureFinished)
            return
        }
        launchTargetActivityForTest(result, onCaptureFinished)
    }

    private fun presentFloatingBarAfterCapture(
        result: CaptureResult,
        onCaptureFinished: (() -> Unit)?
    ) {
        val activeTargetPkg = resolveActiveTargetPackage()
        val sessionIsDark = resolveSessionDarkTheme()
        val storedResult = result.copy(preservedDarkTheme = sessionIsDark)
        CaptureSessionStore.update(storedResult, applicationContext)

        val shouldCropStatusBar = CaptureSettingsStore.getAutoCropStatusBar(this) &&
            storedResult.statusBarHeightPx > 0
        val frameBitmap = storedResult.effectiveTiles.first().bitmap

        dismissFloatingBar(cancelScan = !isFloatingBarActionRunning.get())

        val frame1ScanDeferred: Deferred<Frame1ScanOutcome> = serviceScope.async(Dispatchers.Default) {
            val detector = PrivacyDetectorRegistry.activeDetector
                ?: return@async Frame1ScanOutcome.Failed("Privacy detector unavailable")
            try {
                val detected = withTimeoutOrNull(FRAME1_SCAN_TIMEOUT_MS) {
                    detector.detect(frameBitmap)
                }
                if (detected == null) {
                    Frame1ScanOutcome.Failed("Privacy scan timed out")
                } else {
                    Frame1ScanOutcome.Completed(
                        EditorDocument(
                            cropStatusBar = shouldCropStatusBar,
                            items = detected
                        )
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Frame1ScanOutcome.Failed(t.localizedMessage ?: "Privacy scan failed")
            }
        }

        CaptureSessionStore.registerPendingInitialScan(storedResult.capturedAtMillis, frame1ScanDeferred)
        activeFloatingScanJob = frame1ScanDeferred
        floatingBarTargetPackage = activeTargetPkg
        floatingBarCapturedAtMillis = storedResult.capturedAtMillis

        lateinit var floatingBar: PostCaptureFloatingBarController
        floatingBar = createPostCaptureFloatingBar(
            isDarkTheme = sessionIsDark,
            onScrollCaptureClicked = {
                if (!isFloatingBarActionRunning.compareAndSet(false, true)) return@createPostCaptureFloatingBar
                try {
                    dismissFloatingBar(cancelScan = false)
                    val latest = CaptureSessionStore.latestResult.value?.takeIf {
                        it.capturedAtMillis == storedResult.capturedAtMillis && it.hasValidImage
                    } ?: storedResult
                    val initialDoc = latest.initialDocument ?: EditorDocument(
                        cropStatusBar = shouldCropStatusBar,
                        items = emptyList()
                    )
                    val req = LongCaptureStartRequest(
                        source = latest.source,
                        capturedAtMillis = latest.capturedAtMillis,
                        statusBarHeightPx = latest.statusBarHeightPx,
                        initialTiles = latest.effectiveTiles,
                        initialDocument = initialDoc,
                        frame1NeedsScan = latest.initialDocument == null,
                        isDarkTheme = sessionIsDark,
                        screenCountSoFar = latest.screenCount
                    )
                    val started = longCaptureCoordinator?.startOverActiveTarget(
                        request = req,
                        activeTargetPackage = activeTargetPkg,
                        pendingFrame1Scan = frame1ScanDeferred
                    ) == true
                    if (!started) {
                        showToast("无法启动长截图，已在编辑器中打开")
                        launchEditorDirectly()
                    }
                } finally {
                    isFloatingBarActionRunning.set(false)
                }
            },
            onEditClicked = {
                if (isFloatingBarActionRunning.get()) return@createPostCaptureFloatingBar
                dismissFloatingBar(cancelScan = false)
                launchEditorDirectly()
            },
            onShareClicked = {
                handleFloatingBarExport(
                    isShare = true,
                    floatingBar = floatingBar,
                    storedResult = storedResult,
                    frame1ScanDeferred = frame1ScanDeferred,
                    sessionIsDark = sessionIsDark
                )
            },
            onSaveClicked = {
                handleFloatingBarExport(
                    isShare = false,
                    floatingBar = floatingBar,
                    storedResult = storedResult,
                    frame1ScanDeferred = frame1ScanDeferred,
                    sessionIsDark = sessionIsDark
                )
            },
            onDismissClicked = {
                if (isFloatingBarActionRunning.get()) return@createPostCaptureFloatingBar
                dismissFloatingBar(cancelScan = false)
            },
            onAutoDismissed = {
                if (isFloatingBarActionRunning.get()) return@createPostCaptureFloatingBar
                dismissFloatingBar(cancelScan = false)
            }
        )

        activeFloatingBar = floatingBar
        val preview = buildFloatingPreviewBitmap(frameBitmap)
        val shown = floatingBar.show(preview, PostCaptureFloatingBarController.DEFAULT_AUTO_DISMISS_MS)
        if (!shown) {
            if (activeFloatingBar === floatingBar) {
                activeFloatingBar = null
                floatingBarTargetPackage = null
                floatingBarCapturedAtMillis = 0L
            }
            launchTargetActivityForTest(storedResult, onCaptureFinished)
            return
        }

        if (!frame1ScanDeferred.isCompleted) {
            floatingBar.updateScanState(isScanning = true, maskedCount = 0, scanFailed = false)
        }
        onCaptureFinished?.invoke()

        serviceScope.launch {
            val outcome = try {
                frame1ScanDeferred.await()
            } catch (_: CancellationException) {
                return@launch
            } catch (t: Throwable) {
                Frame1ScanOutcome.Failed(t.localizedMessage ?: "Privacy scan failed")
            }
            when (outcome) {
                is Frame1ScanOutcome.Completed -> {
                    CaptureSessionStore.updateInitialDocumentIfMatching(
                        capturedAtMillis = storedResult.capturedAtMillis,
                        document = outcome.document,
                        context = applicationContext
                    )
                    if (activeFloatingBar === floatingBar &&
                        floatingBar.isShowing &&
                        !isFloatingBarActionRunning.get()
                    ) {
                        floatingBar.updateScanState(
                            isScanning = false,
                            maskedCount = outcome.document.items.count { it.isEnabled },
                            scanFailed = false
                        )
                    }
                }
                is Frame1ScanOutcome.Failed -> {
                    if (activeFloatingBar === floatingBar &&
                        floatingBar.isShowing &&
                        !isFloatingBarActionRunning.get()
                    ) {
                        floatingBar.updateScanState(
                            isScanning = false,
                            maskedCount = 0,
                            scanFailed = true
                        )
                    }
                }
            }
        }
    }

    private fun handleFloatingBarExport(
        isShare: Boolean,
        floatingBar: PostCaptureFloatingBarController,
        storedResult: CaptureResult,
        frame1ScanDeferred: Deferred<Frame1ScanOutcome>,
        sessionIsDark: Boolean
    ) {
        if (!isFloatingBarActionRunning.compareAndSet(false, true)) return
        floatingBar.setActionBusy("正在隐私识别…")
        activeFloatingExportJob = serviceScope.launch {
            try {
                val outcome = try {
                    withTimeoutOrNull(EXPORT_SCAN_WAIT_TIMEOUT_MS) {
                        frame1ScanDeferred.await()
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Frame1ScanOutcome.Failed(t.localizedMessage ?: "Privacy scan failed")
                }

                if (outcome !is Frame1ScanOutcome.Completed) {
                    dismissFloatingBar(cancelScan = false)
                    showToast("隐私识别未完成，请在编辑器中确认")
                    launchEditorDirectly()
                    return@launch
                }

                val doc = outcome.document
                CaptureSessionStore.updateInitialDocumentIfMatching(
                    capturedAtMillis = storedResult.capturedAtMillis,
                    document = doc,
                    context = applicationContext
                )

                floatingBar.setActionBusy(if (isShare) "正在准备分享…" else "正在保存…")
                val latest = CaptureSessionStore.latestResult.value?.takeIf {
                    it.capturedAtMillis == storedResult.capturedAtMillis && it.hasValidImage
                } ?: storedResult
                val tiles = latest.effectiveTiles
                val exporter = createSafeExporter()
                val exportStyle = CaptureSettingsStore.getRedactionExportStyle(this@SafeShotAccessibilityService)
                val saveOriginal = CaptureSettingsStore.getSaveOriginalEnabled(this@SafeShotAccessibilityService)

                if (!isShare) {
                    val saveResult = exporter.exportTiles(
                        tiles = tiles,
                        document = doc,
                        statusBarHeightPx = latest.statusBarHeightPx,
                        saveOriginal = saveOriginal,
                        exportStyle = exportStyle,
                        isDarkTheme = sessionIsDark
                    )
                    saveResult.onSuccess { exportResult ->
                        maybePostFloatingBarCapsule(
                            capture = latest,
                            docSnapshot = doc,
                            shareUri = exportResult.redactedUri,
                            shareFilePath = null,
                            isGallerySaved = true
                        )
                        dismissFloatingBar(cancelScan = false)
                        showToast("Saved")
                    }.onFailure {
                        dismissFloatingBar(cancelScan = false)
                        showToast("保存失败，请在编辑器中重试")
                        launchEditorDirectly()
                    }
                } else {
                    val shareOnly = CaptureSettingsStore.getShareOnlyDefault(this@SafeShotAccessibilityService)
                    if (shareOnly) {
                        val cacheResult = exporter.exportTilesToCacheForShare(
                            tiles = tiles,
                            document = doc,
                            statusBarHeightPx = latest.statusBarHeightPx,
                            exportStyle = exportStyle,
                            isDarkTheme = sessionIsDark
                        )
                        cacheResult.onSuccess { shareCache ->
                            maybePostFloatingBarCapsule(
                                capture = latest,
                                docSnapshot = doc,
                                shareUri = shareCache.uri,
                                shareFilePath = shareCache.file.absolutePath,
                                isGallerySaved = false
                            )
                            dismissFloatingBar(cancelScan = false)
                            val shareIntent = MediaStoreSafeExporter.buildShareIntent(shareCache.uri).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            runCatching { startExternalActivity(shareIntent) }.onFailure {
                                showToast("无法打开分享面板")
                            }
                        }.onFailure {
                            dismissFloatingBar(cancelScan = false)
                            showToast("分享准备失败，请在编辑器中重试")
                            launchEditorDirectly()
                        }
                    } else {
                        val saveResult = exporter.exportTiles(
                            tiles = tiles,
                            document = doc,
                            statusBarHeightPx = latest.statusBarHeightPx,
                            saveOriginal = saveOriginal,
                            exportStyle = exportStyle,
                            isDarkTheme = sessionIsDark
                        )
                        saveResult.onSuccess { exportResult ->
                            maybePostFloatingBarCapsule(
                                capture = latest,
                                docSnapshot = doc,
                                shareUri = exportResult.redactedUri,
                                shareFilePath = null,
                                isGallerySaved = true
                            )
                            dismissFloatingBar(cancelScan = false)
                            val shareIntent = MediaStoreSafeExporter.buildShareIntent(exportResult.redactedUri).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            runCatching { startExternalActivity(shareIntent) }.onFailure {
                                showToast("无法打开分享面板")
                            }
                        }.onFailure {
                            dismissFloatingBar(cancelScan = false)
                            showToast("分享准备失败，请在编辑器中重试")
                            launchEditorDirectly()
                        }
                    }
                }
            } finally {
                isFloatingBarActionRunning.set(false)
                if (activeFloatingExportJob === coroutineContext[Job]) {
                    activeFloatingExportJob = null
                }
            }
        }
    }

    private fun maybePostFloatingBarCapsule(
        capture: CaptureResult,
        docSnapshot: EditorDocument,
        shareUri: Uri,
        shareFilePath: String?,
        isGallerySaved: Boolean
    ) {
        if (!CaptureSettingsStore.getLiveCapsuleModeEnabled(this) ||
            !LiveCaptureCapsuleManager.hasPostNotificationsPermission(this)
        ) {
            return
        }
        val appCtx = applicationContext
        CaptureSessionStore.update(capture.copy(initialDocument = docSnapshot), appCtx)
        LiveCaptureCapsuleManager.showCountdownCapsule(
            context = appCtx,
            shareFilePath = shareFilePath,
            shareUri = shareUri,
            maskedCount = docSnapshot.items.count { it.isEnabled },
            isGallerySaved = isGallerySaved
        )
    }

    private fun dismissFloatingBar(cancelScan: Boolean) {
        val bar = activeFloatingBar
        val capturedAt = floatingBarCapturedAtMillis
        activeFloatingBar = null
        floatingBarTargetPackage = null
        floatingBarCapturedAtMillis = 0L
        bar?.dismiss()
        if (cancelScan) {
            activeFloatingScanJob?.cancel()
            activeFloatingScanJob = null
            if (capturedAt > 0L) {
                CaptureSessionStore.clearPendingInitialScan(capturedAt)
            }
        }
    }

    private fun resolveSessionDarkTheme(): Boolean {
        val mode = CaptureSettingsStore.getAnimationThemeMode(this)
        val systemDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        return when (mode) {
            LumaVeilThemeMode.SYSTEM -> systemDark
            LumaVeilThemeMode.DARK -> true
            LumaVeilThemeMode.LIGHT -> false
            LumaVeilThemeMode.ALTERNATE -> CaptureSettingsStore.consumeNextAlternatingDark(this)
            LumaVeilThemeMode.RANDOM -> Random.nextBoolean()
        }
    }

    private fun resolveActiveTargetPackage(): String? {
        val windowList = runCatching { windows }.getOrNull().orEmpty()
        var activeApp: String? = null
        val imePkgs = HashSet<String>()
        for (w in windowList) {
            val root = runCatching { w.root }.getOrNull()
            val pkg = runCatching { root?.packageName?.toString() }.getOrNull()
            if (root != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                runCatching { root.recycle() }
            }
            if (pkg.isNullOrBlank()) continue
            when (w.type) {
                AccessibilityWindowInfo.TYPE_INPUT_METHOD -> imePkgs.add(pkg)
                AccessibilityWindowInfo.TYPE_APPLICATION -> {
                    if (pkg != packageName && pkg !in IGNORED_PACKAGES && (w.isActive || w.isFocused)) {
                        if (activeApp == null) activeApp = pkg
                    }
                }
            }
        }
        if (activeApp != null) return activeApp

        val rootPkg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
        return rootPkg?.takeUnless {
            it == packageName || it in IGNORED_PACKAGES || it in imePkgs
        }
    }

    private fun shouldDismissFloatingBarOnWindowSwitch(newPkg: String, targetPkg: String): Boolean {
        val windowList = runCatching { windows }.getOrNull().orEmpty()
        if (windowList.isEmpty()) {
            return true
        }
        val visibleAppPackages = HashSet<String>()
        val imePackages = HashSet<String>()
        for (w in windowList) {
            val root = runCatching { w.root }.getOrNull()
            val pkg = runCatching { root?.packageName?.toString() }.getOrNull()
            if (root != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                runCatching { root.recycle() }
            }
            if (pkg.isNullOrBlank()) continue
            when (w.type) {
                AccessibilityWindowInfo.TYPE_INPUT_METHOD -> imePackages.add(pkg)
                AccessibilityWindowInfo.TYPE_APPLICATION -> {
                    if (pkg != packageName && pkg !in IGNORED_PACKAGES) {
                        visibleAppPackages.add(pkg)
                    }
                }
            }
        }
        if (newPkg in imePackages) return false
        return newPkg in visibleAppPackages && targetPkg !in visibleAppPackages
    }

    internal open fun buildFloatingPreviewBitmap(source: Bitmap): Bitmap? {
        if (source.isRecycled || source.width <= 0 || source.height <= 0) return null
        val targetW = minOf(FLOATING_PREVIEW_MAX_WIDTH_PX, source.width).coerceAtLeast(1)
        val targetH = ((source.height.toFloat() / source.width.toFloat()) * targetW)
            .roundToInt()
            .coerceIn(1, FLOATING_PREVIEW_MAX_HEIGHT_PX)
        return Bitmap.createScaledBitmap(source, targetW, targetH, true)
    }

    internal open fun createPostCaptureFloatingBar(
        isDarkTheme: Boolean,
        onScrollCaptureClicked: () -> Unit,
        onEditClicked: () -> Unit,
        onShareClicked: () -> Unit,
        onSaveClicked: () -> Unit,
        onDismissClicked: () -> Unit,
        onAutoDismissed: () -> Unit
    ): PostCaptureFloatingBarController {
        return PostCaptureFloatingBarController(
            context = this,
            isDarkTheme = isDarkTheme,
            onScrollCaptureClicked = onScrollCaptureClicked,
            onEditClicked = onEditClicked,
            onShareClicked = onShareClicked,
            onSaveClicked = onSaveClicked,
            onDismissClicked = onDismissClicked,
            onAutoDismissed = onAutoDismissed
        )
    }

    internal open fun createSafeExporter(): SafeExporter = MediaStoreSafeExporter(applicationContext)

    internal open fun startExternalActivity(intent: Intent) {
        startActivity(intent)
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

    private fun showToast(message: String) {
        runCatching {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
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
        isFloatingBarActionRunning.set(false)
        lastCaptureTimestamp.set(0L)
        effectiveLongShotCooldownMs = INITIAL_LONGSHOT_COOLDOWN_MS
        dismissFloatingBar(cancelScan = true)
        activeFloatingExportJob?.cancel()
        activeFloatingExportJob = null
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
        private const val FRAME1_SCAN_TIMEOUT_MS = 3500L
        private const val EXPORT_SCAN_WAIT_TIMEOUT_MS = 4000L
        private const val FLOATING_BAR_SHUTTER_CLEARANCE_MS = 65L
        private const val FLOATING_PREVIEW_MAX_WIDTH_PX = 160
        private const val FLOATING_PREVIEW_MAX_HEIGHT_PX = 420

        private val IGNORED_PACKAGES = setOf(
            "com.android.systemui",
            "android",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.samsung.android.sidegesturepad",
            "com.samsung.android.app.cocktailbarservice",
            "com.google.android.gms"
        )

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
