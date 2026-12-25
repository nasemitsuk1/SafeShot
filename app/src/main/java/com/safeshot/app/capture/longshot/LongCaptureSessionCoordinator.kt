package com.safeshot.app.capture.longshot

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Toast
import com.safeshot.app.capture.CaptureSessionStore
import com.safeshot.app.detection.PrivacyDetectorRegistry
import com.safeshot.app.model.CaptureResult
import com.safeshot.app.model.CaptureSource
import com.safeshot.app.model.CaptureTile
import com.safeshot.app.model.EditorDocument
import com.safeshot.app.model.RedactionItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class LongCaptureStartRequest(
    val source: CaptureSource,
    val capturedAtMillis: Long,
    val statusBarHeightPx: Int,
    val initialTiles: List<CaptureTile>,
    val initialDocument: EditorDocument,
    val frame1NeedsScan: Boolean,
    val isDarkTheme: Boolean,
    val screenCountSoFar: Int
)

/**
 * Coordinates the end-to-end step-by-step long screenshot session over the target app:
 * 1. Waits for EditorActivity to return focus to the underlying target app
 * 2. Shows the floating control bar + live mini-preview strip with [长截图] locked/grayed out
 * 3. Locates the scrollable container -> dispatches zero-inertia controlled vertical drag ->
 *    waits for UI settle + Android's 1.1s screenshot cooldown -> hides overlay briefly ->
 *    captures frame -> stitches O(1) strip -> runs incremental OCR/NER with 200px seam halo
 * 4. Unlocks [长截图] with 3s circular countdown ring; auto-finishes on countdown, ✓, bottom,
 *    max 12 screens / 24,000px limit, mismatch, or app switch.
 */
class LongCaptureSessionCoordinator(
    private val service: AccessibilityService,
    private val captureFrameBitmap: suspend () -> Bitmap?,
    private val getRemainingCooldownMs: () -> Long,
    private val onLaunchEditor: () -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val isSessionActive = AtomicBoolean(false)
    private val isStepBusy = AtomicBoolean(false)
    private val isFinalizing = AtomicBoolean(false)
    private val lastContentChangeElapsedMs = AtomicLong(0L)

    @Volatile
    private var targetPackageName: String? = null

    @Volatile
    private var awaitingTargetResume = false

    private var activeJob: Job? = null
    private var overlay: LongCaptureOverlayController? = null
    private var stitcher: LongScreenshotStitcher? = null
    private var currentRequest: LongCaptureStartRequest? = null
    private var accumulatedItems: MutableList<RedactionItem> = mutableListOf()
    private var cropStatusBar: Boolean = false
    private var sliceCounter: Int = 1
    private var sessionStartElapsedMs: Long = 0L

    // Preserved after finalization so tapping [长截图] again in EditorActivity can seamlessly resume
    private var lastResumableSession: ResumableLongSession? = null

    private data class ResumableLongSession(
        val capturedAtMillis: Long,
        val snapshot: LongScreenshotStitcher.ResumeSnapshot
    )

    val isRunning: Boolean
        get() = isSessionActive.get()

    fun clearResumeCache() {
        lastResumableSession = null
    }

    fun onWindowStateChanged(packageName: String?) {
        if (!isSessionActive.get() || packageName.isNullOrBlank()) return
        if (packageName == service.packageName) return

        if (awaitingTargetResume) {
            targetPackageName = packageName
            awaitingTargetResume = false
            return
        }

        val lockedPkg = targetPackageName
        // If user leaves the target app (e.g. presses Home / switches app) while waiting in countdown,
        // gracefully finalize so the floating overlay never lingers over another app.
        if (lockedPkg != null &&
            packageName != lockedPkg &&
            packageName != "com.android.systemui" &&
            !isStepBusy.get()
        ) {
            requestFinish(reachedEnd = false, allowResume = false, toastMessage = null)
        }
    }

    fun onWindowContentChanged() {
        if (!isSessionActive.get()) return
        lastContentChangeElapsedMs.set(SystemClock.elapsedRealtime())
    }

    fun startFromEditor(request: LongCaptureStartRequest) {
        if (request.initialTiles.isEmpty() || request.initialTiles.any { it.bitmap.isRecycled }) {
            return
        }
        if (!isSessionActive.compareAndSet(false, true)) {
            return
        }

        activeJob?.cancel()
        isFinalizing.set(false)
        isStepBusy.set(true)
        awaitingTargetResume = true
        targetPackageName = null
        currentRequest = request
        cropStatusBar = request.initialDocument.cropStatusBar
        accumulatedItems = request.initialDocument.items.toMutableList()
        sliceCounter = request.screenCountSoFar.coerceAtLeast(1)
        sessionStartElapsedMs = SystemClock.elapsedRealtime()

        val resume = lastResumableSession?.takeIf { it.capturedAtMillis == request.capturedAtMillis }
        val isResumingSession = resume != null && !resume.snapshot.lastFullFrame.isRecycled
        val activeStitcher = if (isResumingSession) {
            val res = resume!!
            LongScreenshotStitcher(
                existingTiles = res.snapshot.bodyTiles,
                lastFullScreenFrame = res.snapshot.lastFullFrame,
                lastBodyEndPx = res.snapshot.lastBodyEndInLastFrame,
                existingScreenCount = res.snapshot.screenCount
            )
        } else {
            LongScreenshotStitcher(initialFrame = request.initialTiles.first().bitmap)
        }
        stitcher = activeStitcher

        val overlayCtrl = LongCaptureOverlayController(
            context = service,
            isDarkTheme = request.isDarkTheme,
            onScrollNextClicked = { triggerNextScrollStep() },
            onFinishClicked = { requestFinish(reachedEnd = false, allowResume = true, toastMessage = null) },
            onCountdownExpired = { requestFinish(reachedEnd = false, allowResume = true, toastMessage = null) }
        )
        overlay = overlayCtrl

        activeJob = scope.launch {
            try {
                // Wait briefly for EditorActivity to close and return focus to the underlying target app
                val waitStart = SystemClock.elapsedRealtime()
                while (awaitingTargetResume &&
                    SystemClock.elapsedRealtime() - waitStart < EDITOR_DISMISS_WAIT_MAX_MS
                ) {
                    delay(25L)
                }
                delay(POST_RESUME_SETTLE_MS)
                awaitingTargetResume = false
                if (targetPackageName == null) {
                    targetPackageName = runCatching {
                        service.rootInActiveWindow?.packageName?.toString()
                    }.getOrNull()?.takeIf { it != service.packageName }
                }

                val initialThumb = withContext(Dispatchers.Default) {
                    activeStitcher.buildMiniPreviewBitmap()
                }
                overlayCtrl.show(
                    initialPreview = initialThumb,
                    screenCount = activeStitcher.screenCount,
                    maxScreens = LongScreenshotStitcher.DEFAULT_MAX_SCREENS,
                    maskedCount = accumulatedItems.count { it.isEnabled }
                )

                // If user tapped [长截图] before Frame #1's scan completed, run it now so Frame #1 stays protected
                if (request.frame1NeedsScan) {
                    overlayCtrl.setBusyLocked("正在扫描首屏…")
                    val firstScan = IncrementalPrivacyScanner.scanAndMergeSlice(
                        detector = PrivacyDetectorRegistry.activeDetector,
                        sliceBitmap = request.initialTiles.first().bitmap,
                        sliceOriginY = 0,
                        sliceIndex = 1,
                        existingItems = accumulatedItems
                    )
                    accumulatedItems = firstScan.mergedItems.toMutableList()
                }

                // When resuming an existing long capture, verify the underlying app is still at the
                // last stitched viewport BEFORE dispatching any scroll gesture.
                if (isResumingSession) {
                    overlayCtrl.setBusyLocked("校验页面位置…")
                    val remainingCooldown = getRemainingCooldownMs()
                    if (remainingCooldown > OVERLAY_HIDE_SHUTTER_MS) {
                        delay(remainingCooldown - OVERLAY_HIDE_SHUTTER_MS)
                    }
                    overlayCtrl.setOverlayVisibleForCapture(false)
                    delay(OVERLAY_HIDE_SHUTTER_MS)
                    val verifyFrame = captureFrameBitmap()
                    overlayCtrl.setOverlayVisibleForCapture(true)

                    val matches = verifyFrame != null && !verifyFrame.isRecycled &&
                        withContext(Dispatchers.Default) {
                            activeStitcher.matchesCurrentViewport(verifyFrame)
                        }
                    if (verifyFrame != null && !verifyFrame.isRecycled) {
                        verifyFrame.recycle()
                    }
                    if (!matches) {
                        finishAndOpenEditor(
                            reachedEnd = false,
                            allowResume = false,
                            toastMessage = "原页面位置已变动，已保留当前长截图"
                        )
                        return@launch
                    }
                }

                // Immediately scroll & capture the next screen (one tap in Editor = scroll right away)
                executeSingleScrollStep()
            } catch (_: CancellationException) {
                if (!isFinalizing.get()) cleanupInternal()
            } catch (_: Throwable) {
                finishAndOpenEditor(
                    reachedEnd = false,
                    allowResume = false,
                    toastMessage = "长截图发生异常，已保留当前画面"
                )
            }
        }
    }

    private fun triggerNextScrollStep() {
        if (!isSessionActive.get() || isFinalizing.get()) return
        if (!isStepBusy.compareAndSet(false, true)) return
        activeJob?.cancel()
        activeJob = scope.launch {
            try {
                executeSingleScrollStep()
            } catch (_: CancellationException) {
                if (!isFinalizing.get()) cleanupInternal()
            } catch (_: Throwable) {
                finishAndOpenEditor(
                    reachedEnd = false,
                    allowResume = false,
                    toastMessage = "拼接中断，已保留已截内容"
                )
            }
        }
    }

    private suspend fun executeSingleScrollStep() {
        val activeStitcher = stitcher ?: return
        val overlayCtrl = overlay ?: return
        isStepBusy.set(true)
        overlayCtrl.setBusyLocked("滚动截屏中…")

        val (screenW, screenH) = queryDisplaySize()
        val scrollTarget = withContext(Dispatchers.Main.immediate) {
            val root = runCatching { service.rootInActiveWindow }.getOrNull()
            ScrollTargetLocator.findScrollBounds(root, screenW, screenH)
        }

        // Allow touch pass-through while visibly keeping the grayed-out button locked
        overlayCtrl.setPassThroughTouches(true)
        lastContentChangeElapsedMs.set(SystemClock.elapsedRealtime())

        val scrolled = ControlledScrollDriver.performControlledScrollDown(
            service = service,
            targetBounds = scrollTarget.bounds,
            screenW = screenW,
            screenH = screenH
        )
        overlayCtrl.setPassThroughTouches(false)

        if (!scrolled) {
            finishAndOpenEditor(reachedEnd = true, allowResume = false, toastMessage = "当前页面无法继续滚动")
            return
        }

        // Wait for UI content changes to settle (debounced quiet window) AND Android's 1.1s capture cooldown
        waitForUiSettleAndCooldown()

        // Briefly hide overlay strictly during the screenshot shutter window (~55ms)
        overlayCtrl.setOverlayVisibleForCapture(false)
        delay(OVERLAY_HIDE_SHUTTER_MS)
        val nextFrame = captureFrameBitmap()
        overlayCtrl.setOverlayVisibleForCapture(true)

        if (nextFrame == null || nextFrame.isRecycled) {
            finishAndOpenEditor(
                reachedEnd = false,
                allowResume = false,
                toastMessage = "截屏受限，已保留前面 ${activeStitcher.screenCount} 屏"
            )
            return
        }

        overlayCtrl.setBusyLocked("拼接与隐私识别中…")

        val outcome = withContext(Dispatchers.Default) {
            activeStitcher.appendFrame(
                nextFrame = nextFrame,
                scrollableBoundsHint = if (scrollTarget.usedAccessibilityNode) scrollTarget.bounds else null
            )
        }

        when (outcome) {
            is AppendFrameOutcome.ReachedBottom -> {
                if (!nextFrame.isRecycled) nextFrame.recycle()
                finishAndOpenEditor(reachedEnd = true, allowResume = false, toastMessage = "已滑到底部")
            }
            is AppendFrameOutcome.Mismatch -> {
                if (!nextFrame.isRecycled) nextFrame.recycle()
                finishAndOpenEditor(
                    reachedEnd = false,
                    allowResume = false,
                    toastMessage = "画面变动过大，已保留前 ${outcome.screenCount} 屏"
                )
            }
            is AppendFrameOutcome.Appended -> {
                if (outcome.trimmedPrevBottomPx > 0) {
                    val bodyBeforeNew = outcome.newTile.topPx
                    accumulatedItems = IncrementalPrivacyScanner
                        .trimItemsBelowY(accumulatedItems, bodyBeforeNew)
                        .toMutableList()
                }

                sliceCounter += 1
                val scanResult = try {
                    IncrementalPrivacyScanner.scanAndMergeSlice(
                        detector = PrivacyDetectorRegistry.activeDetector,
                        sliceBitmap = outcome.haloCropBitmap,
                        sliceOriginY = outcome.haloCropOriginY,
                        sliceIndex = sliceCounter,
                        existingItems = accumulatedItems
                    )
                } finally {
                    if (!outcome.haloCropBitmap.isRecycled) {
                        outcome.haloCropBitmap.recycle()
                    }
                }
                accumulatedItems = scanResult.mergedItems.toMutableList()

                if (outcome.hitLimit) {
                    finishAndOpenEditor(
                        reachedEnd = true,
                        allowResume = false,
                        toastMessage = "已达长截图上限（${outcome.screenCount} 屏）"
                    )
                    return
                }

                // Wait out any tiny remaining Android screenshot cooldown BEFORE unlocking button
                // so the user can never hit ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT even on fast taps
                val remainingCooldown = getRemainingCooldownMs()
                if (remainingCooldown > 0L) {
                    delay(remainingCooldown)
                }

                val previewBmp = withContext(Dispatchers.Default) {
                    activeStitcher.buildMiniPreviewBitmap()
                }
                isStepBusy.set(false)
                overlayCtrl.setReadyWithCountdown(
                    previewBitmap = previewBmp,
                    screenCount = outcome.screenCount,
                    maxScreens = LongScreenshotStitcher.DEFAULT_MAX_SCREENS,
                    maskedCount = accumulatedItems.count { it.isEnabled },
                    newlyMaskedDelta = scanResult.newlyAddedCount,
                    countdownMs = LongCaptureOverlayController.DEFAULT_COUNTDOWN_MS
                )
            }
        }
    }

    private suspend fun waitForUiSettleAndCooldown() {
        val startMs = SystemClock.elapsedRealtime()
        delay(MIN_SETTLE_WAIT_MS)
        while (true) {
            val now = SystemClock.elapsedRealtime()
            val elapsed = now - startMs
            if (elapsed >= MAX_SETTLE_WAIT_MS) break
            val quietFor = now - lastContentChangeElapsedMs.get()
            if (quietFor >= CONTENT_QUIET_DEBOUNCE_MS) break
            delay(30L)
        }
        val remainingCooldown = getRemainingCooldownMs()
        if (remainingCooldown > OVERLAY_HIDE_SHUTTER_MS) {
            delay(remainingCooldown - OVERLAY_HIDE_SHUTTER_MS)
        }
    }

    private fun requestFinish(reachedEnd: Boolean, allowResume: Boolean, toastMessage: String?) {
        if (!isSessionActive.get()) return
        if (!isFinalizing.compareAndSet(false, true)) return
        val inFlight = activeJob
        activeJob = scope.launch {
            inFlight?.cancelAndJoin()
            finishAndOpenEditor(
                reachedEnd = reachedEnd,
                allowResume = allowResume,
                toastMessage = toastMessage
            )
        }
    }

    private suspend fun finishAndOpenEditor(
        reachedEnd: Boolean,
        allowResume: Boolean,
        toastMessage: String?
    ) {
        isFinalizing.set(true)
        val activeStitcher = stitcher
        val req = currentRequest
        overlay?.setBusyLocked("正在收尾…")
        overlay?.dismiss()
        overlay = null

        if (activeStitcher == null || req == null) {
            cleanupInternal()
            return
        }

        val (finalTiles, footerTile) = withContext(Dispatchers.Default) {
            activeStitcher.finalizeTiles()
        }

        // Scan final footer strip once if present so footer sensitive info (if any) isn't missed
        if (footerTile != null && footerTile.height >= 24) {
            val footerScan = IncrementalPrivacyScanner.scanAndMergeSlice(
                detector = PrivacyDetectorRegistry.activeDetector,
                sliceBitmap = footerTile.bitmap,
                sliceOriginY = footerTile.topPx,
                sliceIndex = sliceCounter + 1,
                existingItems = accumulatedItems,
                timeoutMs = 1500L
            )
            accumulatedItems = footerScan.mergedItems.toMutableList()
        }

        val completedAt = System.currentTimeMillis()
        val isMultiScreen = activeStitcher.screenCount > 1 || finalTiles.size > 1
        val canResumeLater = allowResume &&
            !reachedEnd &&
            activeStitcher.screenCount < LongScreenshotStitcher.DEFAULT_MAX_SCREENS &&
            activeStitcher.estimatedTotalHeightPx < LongScreenshotStitcher.DEFAULT_MAX_TOTAL_HEIGHT_PX

        lastResumableSession = if (canResumeLater) {
            ResumableLongSession(
                capturedAtMillis = completedAt,
                snapshot = activeStitcher.snapshotResumeState()
            )
        } else {
            null
        }

        val finalDoc = EditorDocument(
            cropStatusBar = cropStatusBar,
            items = accumulatedItems.toList()
        )
        val result = CaptureResult(
            bitmap = finalTiles.firstOrNull()?.bitmap,
            source = req.source,
            capturedAtMillis = completedAt,
            elapsedMs = (SystemClock.elapsedRealtime() - sessionStartElapsedMs).coerceAtLeast(0L),
            appliedDelayMs = 0L,
            statusBarHeightPx = req.statusBarHeightPx,
            initialDocument = finalDoc,
            tiles = finalTiles,
            isLongCapture = isMultiScreen,
            screenCount = activeStitcher.screenCount,
            reachedScrollEnd = reachedEnd || !canResumeLater,
            skipTransitionAnimation = true,
            preservedDarkTheme = req.isDarkTheme
        )

        CaptureSessionStore.update(result, service.applicationContext, persistToDisk = true)

        cleanupInternal()

        onLaunchEditor()
        if (!toastMessage.isNullOrBlank()) {
            mainHandler.postDelayed({
                Toast.makeText(service, toastMessage, Toast.LENGTH_SHORT).show()
            }, 180L)
        }
    }

    fun cancelAll() {
        isFinalizing.set(false)
        activeJob?.cancel()
        activeJob = null
        overlay?.dismiss()
        overlay = null
        cleanupInternal()
        clearResumeCache()
    }

    private fun cleanupInternal() {
        isSessionActive.set(false)
        isStepBusy.set(false)
        isFinalizing.set(false)
        awaitingTargetResume = false
        targetPackageName = null
        stitcher = null
        currentRequest = null
    }

    private fun queryDisplaySize(): Pair<Int, Int> {
        return try {
            val wm = service.getSystemService(AccessibilityService.WINDOW_SERVICE) as WindowManager
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width().coerceAtLeast(1) to bounds.height().coerceAtLeast(1)
        } catch (_: Throwable) {
            val dm = service.resources.displayMetrics
            dm.widthPixels.coerceAtLeast(1) to dm.heightPixels.coerceAtLeast(1)
        }
    }

    companion object {
        private const val EDITOR_DISMISS_WAIT_MAX_MS = 450L
        private const val POST_RESUME_SETTLE_MS = 120L
        private const val MIN_SETTLE_WAIT_MS = 220L
        private const val MAX_SETTLE_WAIT_MS = 650L
        private const val CONTENT_QUIET_DEBOUNCE_MS = 220L
        private const val OVERLAY_HIDE_SHUTTER_MS = 55L
    }
}
