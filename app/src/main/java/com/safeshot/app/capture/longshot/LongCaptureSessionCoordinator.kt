package com.safeshot.app.capture.longshot

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import com.safeshot.app.capture.CaptureSessionStore
import com.safeshot.app.capture.Frame1ScanOutcome
import com.safeshot.app.capture.LongShotFrameResult
import com.safeshot.app.capture.PersistedLongResumeState
import com.safeshot.app.detection.PrivacyDetectorRegistry
import com.safeshot.app.model.CaptureResult
import com.safeshot.app.model.CaptureSource
import com.safeshot.app.model.CaptureTile
import com.safeshot.app.model.EditorDocument
import com.safeshot.app.model.RedactionItem
import com.safeshot.app.model.RedactionSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
open class LongCaptureSessionCoordinator(
    private val service: AccessibilityService,
    private val captureFrameBitmap: suspend () -> Bitmap?,
    private val getRemainingCooldownMs: () -> Long,
    private val onLaunchEditor: () -> Unit,
    private val captureFrameResult: (suspend () -> LongShotFrameResult)? = null
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val sessionToken = AtomicLong(0L)
    private val isSessionActive = AtomicBoolean(false)
    private val isStepBusy = AtomicBoolean(false)
    private val isFinalizing = AtomicBoolean(false)
    private val leftTargetAppDuringStep = AtomicBoolean(false)
    private val lastContentChangeElapsedMs = AtomicLong(0L)

    @Volatile
    private var targetPackageName: String? = null

    @Volatile
    private var awaitingTargetResume = false

    @Volatile
    private var hasUnscannedCommittedWork = false

    private var activeJob: Job? = null
    private var activeScanJob: Job? = null
    private var overlay: LongCaptureOverlayController? = null
    private var stitcher: LongScreenshotStitcher? = null
    private var currentRequest: LongCaptureStartRequest? = null
    private var initialStoredResultOnStart: CaptureResult? = null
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

    private data class AppWindowSnapshot(
        val hasWindowList: Boolean,
        val activeAppPackage: String?,
        val visibleAppPackages: Set<String>,
        val imePackages: Set<String>
    )

    open val isRunning: Boolean
        get() = isSessionActive.get()

    open fun clearResumeCache() {
        lastResumableSession = null
        val appCtx = runCatching { service.applicationContext }.getOrNull()
        CaptureSessionStore.clearResumeState(appCtx)
    }

    open fun onWindowStateChanged(packageName: String?) {
        if (!isSessionActive.get() || packageName.isNullOrBlank()) return

        val winSnap = inspectAppWindows()
        if (isIgnoredPackage(packageName, winSnap.imePackages)) return
        if (winSnap.hasWindowList && packageName !in winSnap.visibleAppPackages) {
            return
        }

        if (awaitingTargetResume) {
            targetPackageName = winSnap.activeAppPackage ?: packageName
            awaitingTargetResume = false
            return
        }

        val lockedPkg = targetPackageName
        if (lockedPkg == null) {
            targetPackageName = winSnap.activeAppPackage ?: packageName
            return
        }

        // Ignore sibling split-screen or transient windows as long as target app stays visible
        if (packageName != lockedPkg) {
            if (winSnap.hasWindowList && lockedPkg in winSnap.visibleAppPackages) {
                return
            }
            if (isStepBusy.get()) {
                leftTargetAppDuringStep.set(true)
                logD("target_switch_during_step from=$lockedPkg to=$packageName")
            } else {
                logD("target_switch_countdown from=$lockedPkg to=$packageName")
                requestFinish(
                    expectedToken = sessionToken.get(),
                    reachedEnd = false,
                    allowResume = false,
                    toastMessage = null
                )
            }
        }
    }

    open fun onWindowContentChanged(packageName: String? = null) {
        if (!isSessionActive.get()) return
        if (packageName != null) {
            if (packageName == service.packageName ||
                packageName == "com.android.systemui" ||
                packageName == "android"
            ) {
                return
            }
            val lockedPkg = targetPackageName
            if (lockedPkg != null && packageName != lockedPkg) {
                return
            }
        }
        lastContentChangeElapsedMs.set(SystemClock.elapsedRealtime())
    }

    open fun startFromEditor(request: LongCaptureStartRequest): Boolean {
        val pendingScan = if (request.frame1NeedsScan) {
            CaptureSessionStore.getPendingInitialScan(request.capturedAtMillis)
        } else {
            null
        }
        return startSessionInternal(
            request = request,
            skipEditorDismissWait = false,
            explicitTargetPackage = null,
            pendingFrame1Scan = pendingScan
        )
    }

    open fun startOverActiveTarget(
        request: LongCaptureStartRequest,
        activeTargetPackage: String? = null,
        pendingFrame1Scan: Deferred<Frame1ScanOutcome>? = null
    ): Boolean {
        return startSessionInternal(
            request = request,
            skipEditorDismissWait = true,
            explicitTargetPackage = activeTargetPackage,
            pendingFrame1Scan = pendingFrame1Scan
        )
    }

    private fun startSessionInternal(
        request: LongCaptureStartRequest,
        skipEditorDismissWait: Boolean,
        explicitTargetPackage: String?,
        pendingFrame1Scan: Deferred<Frame1ScanOutcome>?
    ): Boolean {
        if (request.initialTiles.isEmpty() || request.initialTiles.any { it.bitmap.isRecycled }) {
            logW("startSession rejected: initialTiles empty or recycled")
            return false
        }
        if (!isSessionActive.compareAndSet(false, true)) {
            logW("startSession rejected: session already active")
            return false
        }

        val myToken = sessionToken.incrementAndGet()
        activeJob?.cancel()
        activeScanJob?.cancel()
        activeScanJob = null
        hasUnscannedCommittedWork = false
        isFinalizing.set(false)
        isStepBusy.set(true)
        leftTargetAppDuringStep.set(false)
        awaitingTargetResume = !skipEditorDismissWait
        targetPackageName = if (skipEditorDismissWait) {
            explicitTargetPackage?.takeUnless { isIgnoredPackage(it, emptySet()) }
                ?: resolveTargetPackageSnapshot()
        } else {
            null
        }
        currentRequest = request
        initialStoredResultOnStart = CaptureSessionStore.latestResult.value
        cropStatusBar = request.initialDocument.cropStatusBar
        accumulatedItems = request.initialDocument.items
            .map { it.copy(bounds = RectF(it.bounds)) }
            .toMutableList()
        sliceCounter = request.screenCountSoFar.coerceAtLeast(1)
        sessionStartElapsedMs = SystemClock.elapsedRealtime()

        val memResume = if (!skipEditorDismissWait) {
            lastResumableSession?.takeIf {
                it.capturedAtMillis == request.capturedAtMillis &&
                    !it.snapshot.lastFullFrame.isRecycled &&
                    it.snapshot.bodyTiles.none { t -> t.bitmap.isRecycled }
            }
        } else {
            null
        }
        val appCtx = runCatching { service.applicationContext }.getOrNull()
        val diskResume = if (!skipEditorDismissWait && memResume == null && request.initialTiles.size > 1 && appCtx != null) {
            runCatching {
                CaptureSessionStore.loadResumeState(appCtx, request.capturedAtMillis)
            }.getOrNull()
        } else {
            null
        }

        val isResumingSession: Boolean
        val resumeBodyEndY: Int
        val activeStitcher: LongScreenshotStitcher
        when {
            memResume != null -> {
                isResumingSession = true
                val res = memResume.snapshot
                resumeBodyEndY = res.bodyTiles.maxOfOrNull { it.bottomPx } ?: res.lastBodyEndInLastFrame
                activeStitcher = LongScreenshotStitcher(
                    existingTiles = res.bodyTiles,
                    lastFullScreenFrame = res.lastFullFrame,
                    lastBodyEndPx = res.lastBodyEndInLastFrame,
                    existingScreenCount = res.screenCount,
                    lastContentBottomPx = res.lastContentBottomInLastFrame
                )
            }
            diskResume != null && diskResume.bodyTileCount in 1..request.initialTiles.size -> {
                isResumingSession = true
                val bodyTiles = request.initialTiles.take(diskResume.bodyTileCount)
                resumeBodyEndY = bodyTiles.maxOfOrNull { it.bottomPx } ?: diskResume.lastBodyEndInLastFrame
                activeStitcher = LongScreenshotStitcher(
                    existingTiles = bodyTiles,
                    lastFullScreenFrame = diskResume.lastFullFrame,
                    lastBodyEndPx = diskResume.lastBodyEndInLastFrame,
                    existingScreenCount = diskResume.screenCount,
                    lastContentBottomPx = diskResume.lastContentBottomInLastFrame
                )
            }
            request.initialTiles.size > 1 -> {
                // CAND-04 fallback: never discard existing Tiles 1..N when snapshot is unavailable
                isResumingSession = false
                resumeBodyEndY = Int.MAX_VALUE
                val (_, displayH) = queryDisplaySize()
                val fallbackLastFrame = composeTailViewportBitmap(request.initialTiles, displayH)
                activeStitcher = LongScreenshotStitcher(
                    existingTiles = request.initialTiles,
                    lastFullScreenFrame = fallbackLastFrame,
                    lastBodyEndPx = fallbackLastFrame.height,
                    existingScreenCount = request.screenCountSoFar
                )
            }
            else -> {
                isResumingSession = false
                resumeBodyEndY = Int.MAX_VALUE
                activeStitcher = LongScreenshotStitcher(initialFrame = request.initialTiles.first().bitmap)
            }
        }

        if (isResumingSession) {
            accumulatedItems = trimFooterItemsForResume(accumulatedItems, resumeBodyEndY)
        }
        stitcher = activeStitcher

        val overlayCtrl = LongCaptureOverlayController(
            context = service,
            isDarkTheme = request.isDarkTheme,
            onScrollNextClicked = { triggerNextScrollStep(myToken) },
            onFinishClicked = {
                requestFinish(
                    expectedToken = myToken,
                    reachedEnd = false,
                    allowResume = true,
                    toastMessage = null
                )
            },
            onCountdownExpired = {
                requestFinish(
                    expectedToken = myToken,
                    reachedEnd = false,
                    allowResume = true,
                    toastMessage = null
                )
            }
        )
        overlay = overlayCtrl

        activeJob = scope.launch {
            try {
                if (!skipEditorDismissWait) {
                    waitForTargetAppWindow()
                }

                if (sessionToken.get() != myToken) return@launch
                if (leftTargetAppDuringStep.get()) {
                    restorePreviousSessionAndLaunchEditor(myToken, toastMessage = null)
                    return@launch
                }

                val initialThumb = withContext(Dispatchers.Default) {
                    activeStitcher.buildMiniPreviewBitmap()
                }
                val shown = overlayCtrl.show(
                    initialPreview = initialThumb,
                    screenCount = activeStitcher.screenCount,
                    maxScreens = LongScreenshotStitcher.DEFAULT_MAX_SCREENS,
                    maskedCount = accumulatedItems.count { it.isEnabled }
                )
                if (!shown) {
                    if (initialThumb != null && !initialThumb.isRecycled) {
                        initialThumb.recycle()
                    }
                    logW("overlayCtrl.show() failed; aborting back to EditorActivity")
                    restorePreviousSessionAndLaunchEditor(myToken, toastMessage = "无法显示长截图悬浮条")
                    return@launch
                }

                // Reuse in-flight/completed Frame 1 scan if provided, or scan Frame 1 on demand
                if (pendingFrame1Scan != null || request.frame1NeedsScan) {
                    if (pendingFrame1Scan == null || !pendingFrame1Scan.isCompleted) {
                        overlayCtrl.setBusyLocked("正在扫描首屏…")
                    }
                    hasUnscannedCommittedWork = true
                    val scanJob = scope.launch(start = CoroutineStart.LAZY) {
                        try {
                            var resolved = false
                            if (pendingFrame1Scan != null) {
                                val outcome = try {
                                    pendingFrame1Scan.await()
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (t: Throwable) {
                                    Frame1ScanOutcome.Failed(t.message ?: "pending scan error")
                                }
                                if (outcome is Frame1ScanOutcome.Completed) {
                                    if (sessionToken.get() == myToken) {
                                        cropStatusBar = outcome.document.cropStatusBar
                                        val merged = IncrementalPrivacyScanner.mergeIncrementalItems(
                                            existing = accumulatedItems,
                                            incoming = outcome.document.items
                                        )
                                        accumulatedItems = merged.mergedItems.toMutableList()
                                        hasUnscannedCommittedWork = false
                                    }
                                    resolved = true
                                }
                            }
                            if (!resolved) {
                                val firstScan = IncrementalPrivacyScanner.scanAndMergeSlice(
                                    detector = PrivacyDetectorRegistry.activeDetector,
                                    sliceBitmap = request.initialTiles.first().bitmap,
                                    sliceOriginY = 0,
                                    sliceIndex = 1,
                                    existingItems = accumulatedItems
                                )
                                if (sessionToken.get() == myToken) {
                                    accumulatedItems = firstScan.mergedItems.toMutableList()
                                    hasUnscannedCommittedWork = false
                                }
                            }
                        } finally {
                            if (activeScanJob === coroutineContext[Job]) activeScanJob = null
                        }
                    }
                    activeScanJob = scanJob
                    scanJob.start()
                    scanJob.join()
                }

                if (sessionToken.get() != myToken || isFinalizing.get()) return@launch

                // When resuming an existing long capture, verify the underlying app is still at the
                // last stitched viewport BEFORE dispatching any scroll gesture.
                if (isResumingSession) {
                    overlayCtrl.setBusyLocked("校验页面位置…")
                    val remainingCooldown = getRemainingCooldownMs()
                    val syncReserve = VISUAL_SYNC_RESERVE_MS
                    if (remainingCooldown > syncReserve) {
                        delay(remainingCooldown - syncReserve)
                    }
                    overlayCtrl.setOverlayVisibleForCapture(false)
                    overlayCtrl.awaitVisualSync(frames = 2, extraDelayMs = 16L)
                    val frameRes = captureLongShotFrame()
                    overlayCtrl.setOverlayVisibleForCapture(true)

                    val verifyFrame = (frameRes as? LongShotFrameResult.Success)?.bitmap
                    val matches = verifyFrame != null && !verifyFrame.isRecycled &&
                        withContext(Dispatchers.Default) {
                            activeStitcher.matchesCurrentViewport(verifyFrame)
                        }
                    if (verifyFrame != null && !verifyFrame.isRecycled) {
                        verifyFrame.recycle()
                    }
                    if (!matches) {
                        logD("resume_verify_mismatch preserving existing session")
                        restorePreviousSessionAndLaunchEditor(
                            expectedToken = myToken,
                            toastMessage = "原页面位置已变动，已保留当前长截图"
                        )
                        return@launch
                    }
                }

                if (sessionToken.get() != myToken || isFinalizing.get()) return@launch

                // Immediately scroll & capture the next screen (one tap in Editor = scroll right away)
                executeSingleScrollStep(myToken)
            } catch (_: CancellationException) {
                if (sessionToken.get() == myToken && !isFinalizing.get()) {
                    cleanupInternal()
                }
            } catch (t: Throwable) {
                logW("startFromEditor unexpected failure", t)
                if (sessionToken.get() == myToken) {
                    finishAndOpenEditor(
                        expectedToken = myToken,
                        reachedEnd = false,
                        allowResume = false,
                        toastMessage = "长截图发生异常，已保留当前画面"
                    )
                }
            }
        }
        return true
    }

    private fun triggerNextScrollStep(expectedToken: Long) {
        if (!isSessionActive.get() || isFinalizing.get() || sessionToken.get() != expectedToken) return
        if (!isStepBusy.compareAndSet(false, true)) return
        leftTargetAppDuringStep.set(false)
        activeJob?.cancel()
        activeJob = scope.launch {
            try {
                executeSingleScrollStep(expectedToken)
            } catch (_: CancellationException) {
                if (sessionToken.get() == expectedToken && !isFinalizing.get()) {
                    cleanupInternal()
                }
            } catch (t: Throwable) {
                logW("triggerNextScrollStep unexpected failure", t)
                if (sessionToken.get() == expectedToken) {
                    finishAndOpenEditor(
                        expectedToken = expectedToken,
                        reachedEnd = false,
                        allowResume = false,
                        toastMessage = "拼接中断，已保留已截内容"
                    )
                }
            }
        }
    }

    private suspend fun executeSingleScrollStep(expectedToken: Long) {
        val activeStitcher = stitcher ?: return
        val overlayCtrl = overlay ?: return
        if (sessionToken.get() != expectedToken) return
        if (leftTargetAppDuringStep.get()) {
            finishAndOpenEditor(expectedToken, reachedEnd = false, allowResume = false, toastMessage = null)
            return
        }

        isStepBusy.set(true)
        overlayCtrl.setBusyLocked("滚动截屏中…")

        val (screenW, screenH) = queryDisplaySize()
        val scrollTarget = withContext(Dispatchers.Main.immediate) {
            var root = runCatching { service.rootInActiveWindow }.getOrNull()
            if (root?.packageName?.toString() == service.packageName) {
                delay(80L)
                root = runCatching { service.rootInActiveWindow }.getOrNull()
            }
            ScrollTargetLocator.findScrollBounds(root, screenW, screenH)
        }

        // Scope FLAG_NOT_TOUCHABLE strictly to the swipe window so ✓ stays clickable during scans
        val excludeBottomPx = overlayCtrl.estimatedOverlayOccupiedBottomPx()
        overlayCtrl.setPassThroughTouches(true)
        overlayCtrl.awaitVisualSync(frames = 2, extraDelayMs = 16L)
        lastContentChangeElapsedMs.set(SystemClock.elapsedRealtime())

        val scrolled = try {
            runCatching { ControlledScrollDriver.setNextOverlayExcludeBottomPx(excludeBottomPx) }
            ControlledScrollDriver.performControlledScrollDown(
                service = service,
                targetBounds = scrollTarget.bounds,
                screenW = screenW,
                screenH = screenH
            )
        } finally {
            runCatching { ControlledScrollDriver.setNextOverlayExcludeBottomPx(0) }
            overlayCtrl.setPassThroughTouches(false)
        }
        val dispatchDiag = runCatching { ControlledScrollDriver.lastDispatchResult }.getOrNull()

        if (!scrolled) {
            logD("scroll_abort nodeUsed=${scrollTarget.usedAccessibilityNode} method=${dispatchDiag?.method} seg=${dispatchDiag?.cancelledAtSegment}")
            finishAndOpenEditor(
                expectedToken = expectedToken,
                reachedEnd = true,
                allowResume = false,
                toastMessage = "当前页面无法继续滚动"
            )
            return
        }

        // Wait for UI content changes to settle (debounced quiet window) AND screenshot cooldown
        waitForUiSettleAndCooldown()
        if (sessionToken.get() != expectedToken) return
        if (leftTargetAppDuringStep.get()) {
            logD("abort_before_capture left_target_app")
            finishAndOpenEditor(expectedToken, reachedEnd = false, allowResume = false, toastMessage = null)
            return
        }

        // Hide overlay content inside persistent wrapper and sync Choreographer frames before capture
        overlayCtrl.setOverlayVisibleForCapture(false)
        overlayCtrl.awaitVisualSync(frames = 2, extraDelayMs = 16L)
        val frameRes = captureLongShotFrame()
        overlayCtrl.setOverlayVisibleForCapture(true)

        if (frameRes !is LongShotFrameResult.Success) {
            val failure = frameRes as? LongShotFrameResult.Failure
            logW("capture_failed code=${failure?.errorCode} retryable=${failure?.isRetryable}")
            val toast = if (failure?.errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) {
                "当前页面受系统隐私保护（FLAG_SECURE），已保留前面 ${activeStitcher.screenCount} 屏"
            } else {
                "截屏受限，已保留前面 ${activeStitcher.screenCount} 屏"
            }
            finishAndOpenEditor(
                expectedToken = expectedToken,
                reachedEnd = false,
                allowResume = false,
                toastMessage = toast
            )
            return
        }

        val nextFrame = frameRes.bitmap
        if (nextFrame.isRecycled) {
            finishAndOpenEditor(
                expectedToken = expectedToken,
                reachedEnd = false,
                allowResume = false,
                toastMessage = "截屏受限，已保留前面 ${activeStitcher.screenCount} 屏"
            )
            return
        }
        if (leftTargetAppDuringStep.get()) {
            if (!nextFrame.isRecycled) nextFrame.recycle()
            finishAndOpenEditor(expectedToken, reachedEnd = false, allowResume = false, toastMessage = null)
            return
        }
        if (frameRes.isLikelyPureBlack) {
            logD("oled_dark_frame_accepted screen=${activeStitcher.screenCount + 1}")
        }

        overlayCtrl.setBusyLocked("拼接与隐私识别中…")

        val outcome = withContext(Dispatchers.Default + NonCancellable) {
            activeStitcher.appendFrame(
                nextFrame = nextFrame,
                scrollableBoundsHint = if (scrollTarget.usedAccessibilityNode) scrollTarget.bounds else null
            )
        }

        if (sessionToken.get() != expectedToken) {
            if (outcome is AppendFrameOutcome.Appended && !outcome.haloCropBitmap.isRecycled) {
                outcome.haloCropBitmap.recycle()
            } else if (outcome !is AppendFrameOutcome.Appended && !nextFrame.isRecycled) {
                nextFrame.recycle()
            }
            return
        }

        when (outcome) {
            is AppendFrameOutcome.ReachedBottom -> {
                if (!nextFrame.isRecycled) nextFrame.recycle()
                if (isFinalizing.get()) return
                logD("stitch_reached_bottom screen=${outcome.screenCount} diag=${outcome.diagnostics}")
                finishAndOpenEditor(
                    expectedToken = expectedToken,
                    reachedEnd = true,
                    allowResume = false,
                    toastMessage = "已滑到底部"
                )
            }
            is AppendFrameOutcome.Mismatch -> {
                if (!nextFrame.isRecycled) nextFrame.recycle()
                if (isFinalizing.get()) return
                logW("stitch_mismatch screen=${outcome.screenCount} reason=${outcome.reason} diag=${outcome.diagnostics}")
                finishAndOpenEditor(
                    expectedToken = expectedToken,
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
                val currentSliceIdx = sliceCounter
                val haloBitmap = outcome.haloCropBitmap
                val haloOriginY = outcome.haloCropOriginY
                hasUnscannedCommittedWork = true

                var newlyAdded = 0
                val scanJob = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        val scanResult = IncrementalPrivacyScanner.scanAndMergeSlice(
                            detector = PrivacyDetectorRegistry.activeDetector,
                            sliceBitmap = haloBitmap,
                            sliceOriginY = haloOriginY,
                            sliceIndex = currentSliceIdx,
                            existingItems = accumulatedItems
                        )
                        if (sessionToken.get() == expectedToken) {
                            accumulatedItems = scanResult.mergedItems.toMutableList()
                            newlyAdded = scanResult.newlyAddedCount
                            hasUnscannedCommittedWork = false
                        }
                    } finally {
                        if (!haloBitmap.isRecycled) {
                            haloBitmap.recycle()
                        }
                        if (activeScanJob === coroutineContext[Job]) activeScanJob = null
                    }
                }
                activeScanJob = scanJob
                scanJob.start()
                scanJob.join()

                if (sessionToken.get() != expectedToken) return

                logD("step_appended screen=${outcome.screenCount} h=${outcome.estimatedTotalHeightPx} newlyMasked=$newlyAdded diag=${outcome.diagnostics}")

                if (outcome.hitLimit) {
                    finishAndOpenEditor(
                        expectedToken = expectedToken,
                        reachedEnd = true,
                        allowResume = false,
                        toastMessage = "已达长截图上限（${outcome.screenCount} 屏）"
                    )
                    return
                }

                if (leftTargetAppDuringStep.get()) {
                    finishAndOpenEditor(
                        expectedToken = expectedToken,
                        reachedEnd = false,
                        allowResume = false,
                        toastMessage = null
                    )
                    return
                }

                val previewBmp = withContext(Dispatchers.Default) {
                    activeStitcher.buildMiniPreviewBitmap()
                }
                if (sessionToken.get() != expectedToken) {
                    if (previewBmp != null && !previewBmp.isRecycled) previewBmp.recycle()
                    return
                }

                isStepBusy.set(false)
                overlayCtrl.setReadyWithCountdown(
                    previewBitmap = previewBmp,
                    screenCount = outcome.screenCount,
                    maxScreens = LongScreenshotStitcher.DEFAULT_MAX_SCREENS,
                    maskedCount = accumulatedItems.count { it.isEnabled },
                    newlyMaskedDelta = newlyAdded,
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
        if (remainingCooldown > VISUAL_SYNC_RESERVE_MS) {
            delay(remainingCooldown - VISUAL_SYNC_RESERVE_MS)
        }
    }

    private fun requestFinish(
        expectedToken: Long,
        reachedEnd: Boolean,
        allowResume: Boolean,
        toastMessage: String?
    ) {
        if (!isSessionActive.get() || sessionToken.get() != expectedToken) return
        if (!isFinalizing.compareAndSet(false, true)) return
        val inFlight = activeJob
        val earlyPendingScan = activeScanJob
        activeJob = scope.launch {
            inFlight?.cancelAndJoin()
            val pendingScan = activeScanJob ?: earlyPendingScan
            if (pendingScan != null && pendingScan.isActive) {
                val finished = withTimeoutOrNull(SCAN_FINISH_GRACE_MS) {
                    pendingScan.join()
                    true
                } ?: false
                if (!finished) {
                    pendingScan.cancelAndJoin()
                }
            }
            if (sessionToken.get() != expectedToken) return@launch
            finishAndOpenEditor(
                expectedToken = expectedToken,
                reachedEnd = reachedEnd,
                allowResume = allowResume,
                toastMessage = toastMessage
            )
        }
    }

    private suspend fun finishAndOpenEditor(
        expectedToken: Long,
        reachedEnd: Boolean,
        allowResume: Boolean,
        toastMessage: String?
    ) {
        if (sessionToken.get() != expectedToken) return
        isFinalizing.set(true)
        val activeStitcher = stitcher
        val req = currentRequest
        overlay?.setBusyLocked("正在收尾…")

        if (activeStitcher == null || req == null) {
            overlay?.dismiss()
            overlay = null
            if (sessionToken.get() == expectedToken) cleanupInternal()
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
            if (sessionToken.get() != expectedToken) return
            accumulatedItems = footerScan.mergedItems.toMutableList()
        }

        if (sessionToken.get() != expectedToken) return

        val completedAt = System.currentTimeMillis()
        val isMultiScreen = activeStitcher.screenCount > 1 || finalTiles.size > 1
        val canResumeLater = allowResume &&
            !reachedEnd &&
            activeStitcher.screenCount < LongScreenshotStitcher.DEFAULT_MAX_SCREENS &&
            activeStitcher.estimatedTotalHeightPx < LongScreenshotStitcher.DEFAULT_MAX_TOTAL_HEIGHT_PX

        val resumeSnapshot = if (canResumeLater) activeStitcher.snapshotResumeState() else null
        lastResumableSession = resumeSnapshot?.let {
            ResumableLongSession(capturedAtMillis = completedAt, snapshot = it)
        }
        val persistedResume = resumeSnapshot?.let { snap ->
            PersistedLongResumeState(
                capturedAtMillis = completedAt,
                bodyTileCount = snap.bodyTiles.size.coerceAtLeast(1),
                lastBodyEndInLastFrame = snap.lastBodyEndInLastFrame.coerceAtLeast(1),
                screenCount = snap.screenCount.coerceAtLeast(1),
                lastFullFrame = snap.lastFullFrame,
                lastContentBottomInLastFrame = snap.lastContentBottomInLastFrame.coerceAtLeast(1)
            )
        }

        // If an early finish timed out/cancelled any committed tile scan before completion,
        // emit null initialDocument so EditorActivity scans instead of shipping unredacted tiles.
        val finalDoc: EditorDocument? = if (hasUnscannedCommittedWork) {
            null
        } else {
            EditorDocument(
                cropStatusBar = cropStatusBar,
                items = accumulatedItems.toList()
            )
        }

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

        if (sessionToken.get() != expectedToken) return
        val appCtx = runCatching { service.applicationContext }.getOrNull()
        CaptureSessionStore.update(
            result = result,
            context = appCtx,
            persistToDisk = true,
            resumeState = persistedResume
        )

        overlay?.dismiss()
        overlay = null
        cleanupInternal()

        onLaunchEditor()
        if (!toastMessage.isNullOrBlank()) {
            mainHandler.postDelayed({
                Toast.makeText(service, toastMessage, Toast.LENGTH_SHORT).show()
            }, 180L)
        }
    }

    private fun restorePreviousSessionAndLaunchEditor(
        expectedToken: Long,
        toastMessage: String?
    ) {
        if (sessionToken.get() != expectedToken) return
        val preserved = initialStoredResultOnStart
        if (CaptureSessionStore.latestResult.value == null && preserved != null && preserved.hasValidImage) {
            val appCtx = runCatching { service.applicationContext }.getOrNull()
            CaptureSessionStore.update(preserved, appCtx, persistToDisk = false)
        }
        overlay?.dismiss()
        overlay = null
        cleanupInternal()
        onLaunchEditor()
        if (!toastMessage.isNullOrBlank()) {
            mainHandler.postDelayed({
                Toast.makeText(service, toastMessage, Toast.LENGTH_SHORT).show()
            }, 180L)
        }
    }

    open fun cancelAll() {
        sessionToken.incrementAndGet()
        isFinalizing.set(false)
        activeJob?.cancel()
        activeJob = null
        activeScanJob?.cancel()
        activeScanJob = null
        overlay?.dismiss()
        overlay = null
        cleanupInternal()
        clearResumeCache()
    }

    private fun cleanupInternal() {
        isSessionActive.set(false)
        isStepBusy.set(false)
        isFinalizing.set(false)
        leftTargetAppDuringStep.set(false)
        awaitingTargetResume = false
        hasUnscannedCommittedWork = false
        targetPackageName = null
        stitcher = null
        currentRequest = null
        initialStoredResultOnStart = null
    }

    private suspend fun waitForTargetAppWindow() {
        val waitStart = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - waitStart < EDITOR_DISMISS_WAIT_MAX_MS) {
            val activeApp = resolveTargetPackageSnapshot()
            if (activeApp != null) {
                targetPackageName = activeApp
                awaitingTargetResume = false
                break
            }
            if (!awaitingTargetResume && targetPackageName != null) {
                break
            }
            delay(25L)
        }
        awaitingTargetResume = false
        if (targetPackageName == null) {
            targetPackageName = resolveTargetPackageSnapshot()
        }
        lastContentChangeElapsedMs.set(SystemClock.elapsedRealtime())
        delay(POST_RESUME_SETTLE_MS)
        val extraStart = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - extraStart < POST_RESUME_QUIET_EXTRA_MAX_MS) {
            val quietFor = SystemClock.elapsedRealtime() - lastContentChangeElapsedMs.get()
            if (quietFor >= POST_RESUME_QUIET_DEBOUNCE_MS) break
            delay(25L)
        }
    }

    private fun resolveTargetPackageSnapshot(): String? {
        val winSnap = inspectAppWindows()
        if (winSnap.activeAppPackage != null) {
            return winSnap.activeAppPackage
        }
        val rootPkg = runCatching {
            service.rootInActiveWindow?.packageName?.toString()
        }.getOrNull()
        return rootPkg?.takeUnless { isIgnoredPackage(it, winSnap.imePackages) }
    }

    private fun inspectAppWindows(): AppWindowSnapshot {
        val windows = runCatching { service.windows }.getOrNull().orEmpty()
        if (windows.isEmpty()) {
            return AppWindowSnapshot(
                hasWindowList = false,
                activeAppPackage = null,
                visibleAppPackages = emptySet(),
                imePackages = emptySet()
            )
        }
        var activeApp: String? = null
        val visibleApps = HashSet<String>()
        val imePkgs = HashSet<String>()
        for (w in windows) {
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
                    if (pkg != service.packageName && pkg !in IGNORED_PACKAGES) {
                        visibleApps.add(pkg)
                        if (activeApp == null && (w.isActive || w.isFocused)) {
                            activeApp = pkg
                        }
                    }
                }
            }
        }
        return AppWindowSnapshot(
            hasWindowList = true,
            activeAppPackage = activeApp,
            visibleAppPackages = visibleApps,
            imePackages = imePkgs
        )
    }

    private fun isIgnoredPackage(packageName: String?, imePackages: Set<String>): Boolean {
        return packageName.isNullOrBlank() ||
            packageName == service.packageName ||
            packageName in IGNORED_PACKAGES ||
            packageName in imePackages
    }

    private suspend fun captureLongShotFrame(): LongShotFrameResult {
        captureFrameResult?.let { return it.invoke() }
        val bmp = captureFrameBitmap()
        return if (bmp != null && !bmp.isRecycled) {
            LongShotFrameResult.Success(bitmap = bmp, isLikelyPureBlack = false)
        } else {
            LongShotFrameResult.Failure(errorCode = -1, isRetryable = false)
        }
    }

    private fun trimFooterItemsForResume(
        items: MutableList<RedactionItem>,
        resumeBodyEndY: Int
    ): MutableList<RedactionItem> {
        val limit = resumeBodyEndY.toFloat()
        return items.mapNotNull { item ->
            if (item.source == RedactionSource.MANUAL) {
                item
            } else if (item.bounds.top >= limit - 4f) {
                null
            } else if (item.bounds.bottom > limit) {
                item.copy(bounds = RectF(item.bounds.left, item.bounds.top, item.bounds.right, limit))
            } else {
                item
            }
        }.toMutableList()
    }

    private fun composeTailViewportBitmap(tiles: List<CaptureTile>, displayH: Int): Bitmap {
        val width = tiles.first().width.coerceAtLeast(1)
        val totalH = tiles.maxOf { it.bottomPx }.coerceAtLeast(1)
        val targetH = displayH.coerceIn(1, totalH)
        val startY = (totalH - targetH).coerceAtLeast(0)
        val out = Bitmap.createBitmap(width, targetH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val src = Rect()
        val dst = Rect()
        for (tile in tiles) {
            if (tile.bitmap.isRecycled) continue
            val overlapTop = maxOf(startY, tile.topPx)
            val overlapBottom = minOf(totalH, tile.bottomPx)
            if (overlapBottom <= overlapTop) continue
            src.set(0, overlapTop - tile.topPx, tile.width, overlapBottom - tile.topPx)
            dst.set(0, overlapTop - startY, tile.width, overlapBottom - startY)
            canvas.drawBitmap(tile.bitmap, src, dst, null)
        }
        return out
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

    private fun logD(msg: String) {
        runCatching { Log.d(LOG_TAG, msg) }
    }

    private fun logW(msg: String, tr: Throwable? = null) {
        runCatching {
            if (tr != null) Log.w(LOG_TAG, msg, tr) else Log.w(LOG_TAG, msg)
        }
    }

    companion object {
        private const val LOG_TAG = "SafeShotLongCap"
        private const val EDITOR_DISMISS_WAIT_MAX_MS = 600L
        private const val POST_RESUME_SETTLE_MS = 120L
        private const val POST_RESUME_QUIET_DEBOUNCE_MS = 120L
        private const val POST_RESUME_QUIET_EXTRA_MAX_MS = 240L
        private const val MIN_SETTLE_WAIT_MS = 220L
        private const val MAX_SETTLE_WAIT_MS = 650L
        private const val CONTENT_QUIET_DEBOUNCE_MS = 220L
        private const val VISUAL_SYNC_RESERVE_MS = 48L
        private const val SCAN_FINISH_GRACE_MS = 3200L

        private val IGNORED_PACKAGES = setOf(
            "com.android.systemui",
            "android",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.samsung.android.sidegesturepad",
            "com.samsung.android.app.cocktailbarservice",
            "com.google.android.gms"
        )
    }
}
