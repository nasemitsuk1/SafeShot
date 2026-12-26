package com.safeshot.app.capture.longshot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PathMeasure
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ApplicationProvider
import com.safeshot.app.animation.RedactionExportStyle
import com.safeshot.app.capture.CaptureSessionStore
import com.safeshot.app.capture.CaptureSettingsStore
import com.safeshot.app.capture.LongShotFrameResult
import com.safeshot.app.capture.LongShotScreenshotHandle
import com.safeshot.app.capture.SafeShotAccessibilityService
import com.safeshot.app.detection.PrivacyDetector
import com.safeshot.app.detection.PrivacyDetectorRegistry
import com.safeshot.app.export.ExportResult
import com.safeshot.app.export.SafeExporter
import com.safeshot.app.export.ShareCacheExportResult
import com.safeshot.app.model.CaptureError
import com.safeshot.app.model.CaptureResult
import com.safeshot.app.model.CaptureSource
import com.safeshot.app.model.CaptureTile
import com.safeshot.app.model.EditorDocument
import com.safeshot.app.model.RedactionItem
import com.safeshot.app.model.RedactionSource
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SafeShotLongCaptureServiceTest {

    private val createdBitmaps = mutableListOf<Bitmap>()
    private var savedDetector: PrivacyDetector? = null

    @Before
    fun setUp() {
        savedDetector = PrivacyDetectorRegistry.activeDetector
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        CaptureSessionStore.clear(ctx)
        CaptureSettingsStore.setFloatingBarFirstEnabled(ctx, CaptureSettingsStore.DEFAULT_FLOATING_BAR_FIRST_ENABLED)
    }

    @After
    fun tearDown() {
        unmockkAll()
        ControlledScrollDriver.setNextOverlayExcludeBottomPx(0)
        PrivacyDetectorRegistry.activeDetector = savedDetector
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        CaptureSessionStore.clear(ctx)
        CaptureSettingsStore.setFloatingBarFirstEnabled(ctx, CaptureSettingsStore.DEFAULT_FLOATING_BAR_FIRST_ENABLED)
        createdBitmaps.forEach { if (!it.isRecycled) it.recycle() }
        createdBitmaps.clear()
    }

    private fun track(bmp: Bitmap): Bitmap {
        createdBitmaps.add(bmp)
        return bmp
    }

    private fun pumpMainLooperUntil(timeoutMs: Long = 4_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        val mainLooper = shadowOf(Looper.getMainLooper())
        while (!condition() && System.currentTimeMillis() < deadline) {
            mainLooper.idleFor(25, TimeUnit.MILLISECONDS)
            Thread.sleep(5)
        }
        assertTrue("Timed out waiting for condition", condition())
    }

    // -------------------------------------------------------------------------
    // ScrollTargetLocator tests
    // -------------------------------------------------------------------------

    @Test
    fun scrollTargetLocator_bfsFindsShallowPrimaryScrollerEvenWhenSiblingSubtreeExceedsNodeBudget() {
        val screenW = 1080
        val screenH = 2400

        val root = AccessibilityNodeInfo.obtain().apply {
            isVisibleToUser = true
            isScrollable = false
            setBoundsInScreen(Rect(0, 0, screenW, screenH))
        }

        val heavySubtree = AccessibilityNodeInfo.obtain().apply {
            isVisibleToUser = true
            isScrollable = false
            setBoundsInScreen(Rect(0, 20, screenW, 220))
        }
        shadowOf(root).addChild(heavySubtree)
        for (b in 0 until 30) {
            val branch = AccessibilityNodeInfo.obtain().apply {
                isVisibleToUser = true
                isScrollable = false
                setBoundsInScreen(Rect(10, 30, 200, 200))
            }
            shadowOf(heavySubtree).addChild(branch)
            for (l in 0 until 30) {
                val leaf = AccessibilityNodeInfo.obtain().apply {
                    isVisibleToUser = true
                    isScrollable = false
                    setBoundsInScreen(Rect(12, 32, 180, 180))
                }
                shadowOf(branch).addChild(leaf)
            }
        }

        val primaryList = AccessibilityNodeInfo.obtain().apply {
            isVisibleToUser = true
            isScrollable = true
            className = "androidx.recyclerview.widget.RecyclerView"
            setBoundsInScreen(Rect(0, 220, screenW, 2100))
            addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN)
        }
        shadowOf(root).addChild(primaryList)

        val target = ScrollTargetLocator.findScrollBounds(root, screenW, screenH)
        assertTrue(target.usedAccessibilityNode)
        assertEquals(Rect(0, 220, screenW, 2100), target.bounds)
    }

    @Test
    fun scrollTargetLocator_rejectsComposeHorizontalPagerAndPrefersVerticalScroller() {
        val screenW = 1080
        val screenH = 2400

        val root = AccessibilityNodeInfo.obtain().apply {
            isVisibleToUser = true
            isScrollable = false
            setBoundsInScreen(Rect(0, 0, screenW, screenH))
        }

        val horizontalPager = AccessibilityNodeInfo.obtain().apply {
            isVisibleToUser = true
            isScrollable = true
            className = "android.view.View"
            setBoundsInScreen(Rect(0, 200, screenW, 1800))
            addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT)
        }
        val verticalFeed = AccessibilityNodeInfo.obtain().apply {
            isVisibleToUser = true
            isScrollable = true
            className = "android.view.View"
            setBoundsInScreen(Rect(0, 500, screenW, 1700))
            addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN)
        }
        shadowOf(root).addChild(horizontalPager)
        shadowOf(root).addChild(verticalFeed)

        val target = ScrollTargetLocator.findScrollBounds(root, screenW, screenH)
        assertTrue(target.usedAccessibilityNode)
        assertEquals(Rect(0, 500, screenW, 1700), target.bounds)
    }

    @Test
    fun scrollTargetLocator_prefersTier1ExplicitScrollDownOverLargerTier2Wrapper() {
        val screenW = 1080
        val screenH = 2400

        val root = AccessibilityNodeInfo.obtain().apply {
            isVisibleToUser = true
            isScrollable = false
            setBoundsInScreen(Rect(0, 0, screenW, screenH))
        }
        val inactiveOuterWrapper = AccessibilityNodeInfo.obtain().apply {
            isVisibleToUser = true
            isScrollable = true
            className = "androidx.core.widget.NestedScrollView"
            setBoundsInScreen(Rect(0, 120, screenW, 2280))
        }
        val activeInnerList = AccessibilityNodeInfo.obtain().apply {
            isVisibleToUser = true
            isScrollable = true
            className = "androidx.recyclerview.widget.RecyclerView"
            setBoundsInScreen(Rect(0, 600, screenW, 1700))
            addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN)
        }
        shadowOf(root).addChild(inactiveOuterWrapper)
        shadowOf(inactiveOuterWrapper).addChild(activeInnerList)

        val target = ScrollTargetLocator.findScrollBounds(root, screenW, screenH)
        assertTrue(target.usedAccessibilityNode)
        assertEquals(Rect(0, 600, screenW, 1700), target.bounds)
    }

    // -------------------------------------------------------------------------
    // ControlledScrollDriver tests
    // -------------------------------------------------------------------------

    @Test
    fun controlledScrollDriver_dispatches2SegmentDragPlusZeroLengthStationaryHold() = runTest {
        val service = mockk<AccessibilityService>()
        val dispatchedGestures = mutableListOf<GestureDescription>()

        every { service.dispatchGesture(any(), any(), any()) } answers {
            val desc = firstArg<GestureDescription>()
            val cb = secondArg<AccessibilityService.GestureResultCallback?>()
            dispatchedGestures.add(desc)
            cb?.onCompleted(desc)
            true
        }

        val result = ControlledScrollDriver.performControlledScrollDownDetailed(
            service = service,
            targetBounds = Rect(0, 180, 1080, 2180),
            screenW = 1080,
            screenH = 2340,
            excludeBottomPx = 360
        )

        assertTrue(result.success)
        assertEquals("2seg_continue_hold", result.method)
        assertEquals(2, dispatchedGestures.size)

        val stroke0 = dispatchedGestures[0].getStroke(0)
        val stroke1 = dispatchedGestures[1].getStroke(0)
        assertTrue("Segment 0 must set willContinue=true", stroke0.willContinue())
        assertEquals(300L, stroke0.duration)
        assertTrue("Segment 0 path must have positive length", PathMeasure(stroke0.path, false).length > 100f)

        assertFalse("Segment 1 must set willContinue=false", stroke1.willContinue())
        assertEquals(140L, stroke1.duration)
        assertEquals("Segment 1 must be 0px stationary hold", 0f, PathMeasure(stroke1.path, false).length, 1e-3f)
    }

    @Test
    fun controlledScrollDriver_releasesOpenStrokeAndFallsBackToSingleStrokeOnSegment1Cancel() = runTest {
        val service = mockk<AccessibilityService>()
        val dispatchedGestures = mutableListOf<GestureDescription>()
        val callIndex = AtomicInteger(0)

        every { service.dispatchGesture(any(), any(), any()) } answers {
            val idx = callIndex.getAndIncrement()
            val desc = firstArg<GestureDescription>()
            val cb = secondArg<AccessibilityService.GestureResultCallback?>()
            dispatchedGestures.add(desc)
            when (idx) {
                0 -> {
                    cb?.onCompleted(desc)
                    true
                }
                1 -> false
                else -> {
                    cb?.onCompleted(desc)
                    true
                }
            }
        }

        val result = ControlledScrollDriver.performControlledScrollDownDetailed(
            service = service,
            targetBounds = Rect(0, 180, 1080, 2180),
            screenW = 1080,
            screenH = 2340
        )

        assertTrue(result.success)
        assertEquals("single_stroke_fallback", result.method)
        assertEquals(1, result.cancelledAtSegment)
        assertEquals(4, dispatchedGestures.size)
        val releaseStroke = dispatchedGestures[2].getStroke(0)
        assertFalse(releaseStroke.willContinue())
        assertEquals(1L, releaseStroke.duration)
        assertEquals(0f, PathMeasure(releaseStroke.path, false).length, 1e-3f)

        val fallbackStroke = dispatchedGestures[3].getStroke(0)
        assertFalse(fallbackStroke.willContinue())
        assertEquals(900L, fallbackStroke.duration)
    }

    @Test
    fun controlledScrollDriver_releasesOpenStrokeWhenCancelledMidSegment0() = runTest {
        val service = mockk<AccessibilityService>()
        val dispatchedGestures = mutableListOf<GestureDescription>()
        val seg0Started = CompletableDeferred<Unit>()

        every { service.dispatchGesture(any(), any(), any()) } answers {
            val desc = firstArg<GestureDescription>()
            dispatchedGestures.add(desc)
            if (dispatchedGestures.size == 1) {
                seg0Started.complete(Unit)
            }
            true
        }

        val job = launch {
            ControlledScrollDriver.performControlledScrollDownDetailed(
                service = service,
                targetBounds = Rect(0, 180, 1080, 2180),
                screenW = 1080,
                screenH = 2340
            )
        }
        seg0Started.await()
        job.cancel()
        job.join()

        assertEquals(2, dispatchedGestures.size)
        assertTrue(dispatchedGestures[0].getStroke(0).willContinue())
        assertFalse(dispatchedGestures[1].getStroke(0).willContinue())
        assertEquals(1L, dispatchedGestures[1].getStroke(0).duration)
    }

    // -------------------------------------------------------------------------
    // SafeShotAccessibilityService longshot frame capture & event filtering tests
    // -------------------------------------------------------------------------

    @Test
    fun service_acceptsOledPureBlackFrameWithoutDroppingOrRecycling() = runTest {
        val service = Robolectric.buildService(TestCaptureAccessibilityService::class.java).create().get()
        service.resetLongShotStateForTest()
        val pureBlack = track(Bitmap.createBitmap(108, 240, Bitmap.Config.ARGB_8888)).apply {
            eraseColor(Color.BLACK)
        }
        service.dispatchHandler = { onSuccess, _ ->
            onSuccess(
                FakeScreenshotHandle(
                    onExtract = { pureBlack },
                    onClose = {}
                )
            )
        }

        val result = service.captureSingleFrameForLongShotResult()
        assertTrue("Expected Success even on pure-black OLED frame, got $result", result is LongShotFrameResult.Success)
        val success = result as LongShotFrameResult.Success
        assertTrue(success.isLikelyPureBlack)
        assertFalse(success.bitmap.isRecycled)
        assertTrue(service.getLastCaptureTimestampForTest() > 0L)
    }

    @Test
    fun service_retriesIntervalTimeShortAndEscalatesCooldown() = runTest {
        val service = Robolectric.buildService(TestCaptureAccessibilityService::class.java).create().get()
        service.resetLongShotStateForTest()
        val recoveredBmp = track(Bitmap.createBitmap(108, 240, Bitmap.Config.ARGB_8888)).apply {
            eraseColor(Color.WHITE)
        }
        val attempts = AtomicInteger(0)
        service.dispatchHandler = { onSuccess, onFailure ->
            val n = attempts.incrementAndGet()
            if (n == 1) {
                onFailure(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT)
            } else {
                onSuccess(
                    FakeScreenshotHandle(
                        onExtract = { recoveredBmp },
                        onClose = {}
                    )
                )
            }
        }

        val result = service.captureSingleFrameForLongShotResult()
        assertTrue("Expected retry recovery after INTERVAL_TIME_SHORT, got $result", result is LongShotFrameResult.Success)
        assertEquals(2, attempts.get())
        assertEquals(1100L, service.getEffectiveLongShotCooldownMsForTest())
    }

    @Test
    fun service_failsFastWithoutRetryOnSecureWindow() = runTest {
        val service = Robolectric.buildService(TestCaptureAccessibilityService::class.java).create().get()
        service.resetLongShotStateForTest()
        val attempts = AtomicInteger(0)
        service.dispatchHandler = { _, onFailure ->
            attempts.incrementAndGet()
            onFailure(AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW)
        }

        val result = service.captureSingleFrameForLongShotResult()
        assertTrue(result is LongShotFrameResult.Failure)
        val failure = result as LongShotFrameResult.Failure
        assertEquals(AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW, failure.errorCode)
        assertFalse(failure.isRetryable)
        assertEquals(1, attempts.get())
        assertEquals(0L, service.getLastCaptureTimestampForTest())
    }

    @Test
    fun service_cancelledTakeScreenshotSkipsBitmapCopyAndClosesHardwareBuffer() = runTest {
        val service = Robolectric.buildService(TestCaptureAccessibilityService::class.java).create().get()
        service.resetLongShotStateForTest()

        val extractCalls = AtomicInteger(0)
        val closeCalls = AtomicInteger(0)
        var pendingOnSuccess: ((LongShotScreenshotHandle) -> Unit)? = null
        val callDispatched = CompletableDeferred<Unit>()
        service.dispatchHandler = { onSuccess, _ ->
            pendingOnSuccess = onSuccess
            callDispatched.complete(Unit)
        }

        val job = launch {
            service.captureSingleFrameForLongShotResult()
        }
        callDispatched.await()
        job.cancel()
        job.join()

        pendingOnSuccess!!.invoke(
            FakeScreenshotHandle(
                onExtract = {
                    extractCalls.incrementAndGet()
                    null
                },
                onClose = { closeCalls.incrementAndGet() }
            )
        )

        assertEquals(0, extractCalls.get())
        assertEquals(1, closeCalls.get())
    }

    @Test
    fun service_copyAndReleaseHardwareBitmapRecyclesWrappedBitmapBeforeClosingBuffer() {
        val service = Robolectric.buildService(TestCaptureAccessibilityService::class.java).create().get()
        val wrappedBmp = track(Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)).apply {
            eraseColor(Color.BLUE)
        }
        val wasWrappedRecycledBeforeClose = AtomicBoolean(false)
        val bufferClosed = AtomicBoolean(false)

        val copied = service.copyAndReleaseHardwareBitmap(
            wrap = { wrappedBmp },
            closeBuffer = {
                wasWrappedRecycledBeforeClose.set(wrappedBmp.isRecycled)
                bufferClosed.set(true)
            }
        )

        assertNotNull(copied)
        track(copied!!)
        assertFalse("Returned software copy must remain unrecycled", copied.isRecycled)
        assertTrue("Wrapped hardware bitmap must be recycled", wrappedBmp.isRecycled)
        assertTrue("Wrapped bitmap must be recycled BEFORE buffer.close()", wasWrappedRecycledBeforeClose.get())
        assertTrue("Buffer must be closed", bufferClosed.get())
    }

    @Test
    fun service_onAccessibilityEventFiltersSelfAndSystemUiContentChanges() {
        val service = Robolectric.buildService(TestCaptureAccessibilityService::class.java).create().get()
        val coordinator = mockk<LongCaptureSessionCoordinator>(relaxed = true)
        every { coordinator.isRunning } returns true
        service.setLongCaptureCoordinatorForTest(coordinator)

        val selfEvent = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED).apply {
            packageName = service.packageName
        }
        val sysUiEvent = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED).apply {
            packageName = "com.android.systemui"
        }
        val targetScrollEvent = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_SCROLLED).apply {
            packageName = "com.target.chat"
        }
        val stateEvent = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
            packageName = "com.target.chat"
        }

        service.onAccessibilityEvent(selfEvent)
        service.onAccessibilityEvent(sysUiEvent)
        service.onAccessibilityEvent(targetScrollEvent)
        service.onAccessibilityEvent(stateEvent)

        verify(exactly = 0) { coordinator.onWindowContentChanged(service.packageName) }
        verify(exactly = 0) { coordinator.onWindowContentChanged("com.android.systemui") }
        verify(exactly = 1) { coordinator.onWindowContentChanged("com.target.chat") }
        verify(exactly = 1) { coordinator.onWindowStateChanged("com.target.chat") }
    }

    // -------------------------------------------------------------------------
    // P2 Post-Capture Floating Preview Bar First tests
    // -------------------------------------------------------------------------

    @Test
    fun deliverResult_routesToFloatingBarWhenEnabledAndRegistersPendingScan() {
        val service = Robolectric.buildService(TestCaptureAccessibilityService::class.java).create().get()
        service.resetLongShotStateForTest()
        CaptureSettingsStore.setFloatingBarFirstEnabled(service, true)

        val detectedItem = RedactionItem(
            id = "phone_1",
            bounds = RectF(10f, 20f, 90f, 50f),
            label = "Phone Number",
            source = RedactionSource.AUTO_REGEX,
            isEnabled = true
        )
        val scanGate = CompletableDeferred<List<RedactionItem>>()
        PrivacyDetectorRegistry.activeDetector = object : PrivacyDetector {
            override suspend fun detect(bitmap: Bitmap): List<RedactionItem> = scanGate.await()
        }

        val frame = track(Bitmap.createBitmap(120, 240, Bitmap.Config.ARGB_8888)).apply {
            eraseColor(Color.WHITE)
        }
        val finished = AtomicBoolean(false)
        val result = CaptureResult(
            bitmap = frame,
            source = CaptureSource.OHO_SHORTCUT,
            capturedAtMillis = 10_001L,
            elapsedMs = 45L,
            appliedDelayMs = 0L,
            statusBarHeightPx = 0
        )

        service.deliverResultForTest(result) { finished.set(true) }

        val bar = service.lastFloatingBar
        assertNotNull("Expected PostCaptureFloatingBarController to be created", bar)
        assertEquals(1, bar!!.showCalls)
        assertTrue(finished.get())
        assertTrue("Direct target activity must NOT launch when floating bar succeeds", service.launchedTargetResults.isEmpty())
        assertTrue(bar.lastIsScanning)
        assertNotNull(CaptureSessionStore.getPendingInitialScan(10_001L))

        scanGate.complete(listOf(detectedItem))
        pumpMainLooperUntil {
            CaptureSessionStore.latestResult.value?.initialDocument != null && !bar.lastIsScanning
        }
        assertEquals(1, bar.lastMaskedCount)
        assertFalse(bar.lastScanFailed)
    }

    @Test
    fun deliverResult_bypassesFloatingBarWhenDisabledOrErrorOrSystemShareOrShowFails() {
        val service = Robolectric.buildService(TestCaptureAccessibilityService::class.java).create().get()
        val frame = track(Bitmap.createBitmap(120, 240, Bitmap.Config.ARGB_8888))

        // 1. Setting disabled -> direct editor
        service.resetLongShotStateForTest()
        CaptureSettingsStore.setFloatingBarFirstEnabled(service, false)
        service.deliverResultForTest(
            CaptureResult(
                bitmap = frame,
                source = CaptureSource.OHO_SHORTCUT,
                capturedAtMillis = 20_001L,
                elapsedMs = 10L,
                appliedDelayMs = 0L,
                statusBarHeightPx = 0
            )
        )
        assertEquals(1, service.launchedTargetResults.size)
        assertEquals(0, service.createdFloatingBarsCount)

        // 2. Error result -> debug activity even when floating bar enabled
        service.resetLongShotStateForTest()
        CaptureSettingsStore.setFloatingBarFirstEnabled(service, true)
        service.deliverResultForTest(
            CaptureResult(
                bitmap = null,
                source = CaptureSource.OHO_SHORTCUT,
                capturedAtMillis = 20_002L,
                elapsedMs = 10L,
                appliedDelayMs = 0L,
                statusBarHeightPx = 0,
                error = CaptureError("ERR", "Err", "Detail")
            )
        )
        assertEquals(2, service.launchedTargetResults.size)
        assertEquals(0, service.createdFloatingBarsCount)

        // 3. SYSTEM_SHARE -> never intercepted by floating bar
        service.resetLongShotStateForTest()
        service.deliverResultForTest(
            CaptureResult(
                bitmap = frame,
                source = CaptureSource.SYSTEM_SHARE,
                capturedAtMillis = 20_003L,
                elapsedMs = 10L,
                appliedDelayMs = 0L,
                statusBarHeightPx = 0
            )
        )
        assertEquals(3, service.launchedTargetResults.size)
        assertEquals(0, service.createdFloatingBarsCount)

        // 4. FloatingBar.show() returns false -> immediate fallback to target activity
        service.resetLongShotStateForTest()
        service.nextShowResult = false
        service.deliverResultForTest(
            CaptureResult(
                bitmap = frame,
                source = CaptureSource.QUICK_SETTINGS_TILE,
                capturedAtMillis = 20_004L,
                elapsedMs = 10L,
                appliedDelayMs = 0L,
                statusBarHeightPx = 0
            )
        )
        assertEquals(4, service.launchedTargetResults.size)
    }

    @Test
    fun floatingBar_shareAwaitsScanAndLaunchesChooserWithNewTaskFlag() {
        val service = Robolectric.buildService(TestCaptureAccessibilityService::class.java).create().get()
        service.resetLongShotStateForTest()
        CaptureSettingsStore.setFloatingBarFirstEnabled(service, true)
        CaptureSettingsStore.setShareOnlyDefault(service, true)

        val scanGate = CompletableDeferred<List<RedactionItem>>()
        PrivacyDetectorRegistry.activeDetector = object : PrivacyDetector {
            override suspend fun detect(bitmap: Bitmap): List<RedactionItem> = scanGate.await()
        }

        val frame = track(Bitmap.createBitmap(120, 240, Bitmap.Config.ARGB_8888)).apply {
            eraseColor(Color.WHITE)
        }
        service.deliverResultForTest(
            CaptureResult(
                bitmap = frame,
                source = CaptureSource.OHO_SHORTCUT,
                capturedAtMillis = 30_001L,
                elapsedMs = 20L,
                appliedDelayMs = 0L,
                statusBarHeightPx = 0
            )
        )

        val bar = service.lastFloatingBar!!
        bar.triggerShare()
        assertTrue("Expected busy hint while awaiting scan", bar.busyHints.isNotEmpty())
        assertEquals(0, service.fakeExporter.shareCacheExportCalls)

        scanGate.complete(
            listOf(
                RedactionItem(
                    id = "pii_1",
                    bounds = RectF(10f, 10f, 60f, 30f),
                    label = "ID Card",
                    source = RedactionSource.AUTO_REGEX,
                    isEnabled = true
                )
            )
        )

        pumpMainLooperUntil { service.launchedExternalIntents.isNotEmpty() }

        assertEquals(1, service.fakeExporter.shareCacheExportCalls)
        assertEquals(1, service.fakeExporter.lastDocument?.items?.size)
        assertFalse(bar.isShowing)
        val shareIntent = service.launchedExternalIntents.single()
        assertEquals(Intent.ACTION_CHOOSER, shareIntent.action)
        assertTrue(
            "Share chooser from AccessibilityService MUST include FLAG_ACTIVITY_NEW_TASK",
            (shareIntent.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0
        )
    }

    @Test
    fun floatingBar_saveRefusesUnredactedExportOnScanFailureAndFallsBackToEditor() {
        val service = Robolectric.buildService(TestCaptureAccessibilityService::class.java).create().get()
        service.resetLongShotStateForTest()
        CaptureSettingsStore.setFloatingBarFirstEnabled(service, true)

        PrivacyDetectorRegistry.activeDetector = object : PrivacyDetector {
            override suspend fun detect(bitmap: Bitmap): List<RedactionItem> {
                throw IllegalStateException("Simulated OCR/NER failure")
            }
        }

        val frame = track(Bitmap.createBitmap(120, 240, Bitmap.Config.ARGB_8888)).apply {
            eraseColor(Color.WHITE)
        }
        service.deliverResultForTest(
            CaptureResult(
                bitmap = frame,
                source = CaptureSource.OHO_SHORTCUT,
                capturedAtMillis = 40_001L,
                elapsedMs = 20L,
                appliedDelayMs = 0L,
                statusBarHeightPx = 0
            )
        )

        val bar = service.lastFloatingBar!!
        bar.triggerSave()
        pumpMainLooperUntil { service.editorDirectLaunchCalls == 1 }

        assertEquals(0, service.fakeExporter.galleryExportCalls)
        assertEquals(0, service.fakeExporter.shareCacheExportCalls)
        assertFalse(bar.isShowing)
    }

    @Test
    fun floatingBar_scrollCaptureHandoffCallsStartOverActiveTargetWithPendingScan() {
        val service = Robolectric.buildService(TestCaptureAccessibilityService::class.java).create().get()
        service.resetLongShotStateForTest()
        CaptureSettingsStore.setFloatingBarFirstEnabled(service, true)

        val coordinator = mockk<LongCaptureSessionCoordinator>(relaxed = true)
        every { coordinator.startOverActiveTarget(any(), any(), any()) } returns true
        service.setLongCaptureCoordinatorForTest(coordinator)

        val scanGate = CompletableDeferred<List<RedactionItem>>()
        PrivacyDetectorRegistry.activeDetector = object : PrivacyDetector {
            override suspend fun detect(bitmap: Bitmap): List<RedactionItem> = scanGate.await()
        }

        val frame = track(Bitmap.createBitmap(120, 240, Bitmap.Config.ARGB_8888))
        service.deliverResultForTest(
            CaptureResult(
                bitmap = frame,
                source = CaptureSource.OHO_SHORTCUT,
                capturedAtMillis = 50_001L,
                elapsedMs = 20L,
                appliedDelayMs = 0L,
                statusBarHeightPx = 0
            )
        )

        val bar = service.lastFloatingBar!!
        bar.triggerScrollCapture()

        assertFalse(bar.isShowing)
        verify(exactly = 1) {
            coordinator.startOverActiveTarget(
                request = match { it.capturedAtMillis == 50_001L && it.frame1NeedsScan },
                activeTargetPackage = any(),
                pendingFrame1Scan = match { it != null }
            )
        }
        scanGate.complete(emptyList())
    }

    @Test
    fun requestCapture_dismissesVisibleFloatingBarWithAtLeast65msShutterClearance() {
        val service = Robolectric.buildService(TestCaptureAccessibilityService::class.java).create().get()
        service.resetLongShotStateForTest()
        CaptureSettingsStore.setFloatingBarFirstEnabled(service, true)

        PrivacyDetectorRegistry.activeDetector = object : PrivacyDetector {
            override suspend fun detect(bitmap: Bitmap): List<RedactionItem> = emptyList()
        }

        // Advance Robolectric clock past 1100ms MIN_CAPTURE_INTERVAL_MS so cooldownWait == 0ms
        shadowOf(Looper.getMainLooper()).idleFor(1500, TimeUnit.MILLISECONDS)

        val frame = track(Bitmap.createBitmap(120, 240, Bitmap.Config.ARGB_8888))
        service.deliverResultForTest(
            CaptureResult(
                bitmap = frame,
                source = CaptureSource.OHO_SHORTCUT,
                capturedAtMillis = 60_001L,
                elapsedMs = 20L,
                appliedDelayMs = 0L,
                statusBarHeightPx = 0
            )
        )
        val bar = service.lastFloatingBar!!
        assertTrue(bar.isShowing)

        val takeScreenshotCount = AtomicInteger(0)
        service.rawTakeScreenshotHook = { takeScreenshotCount.incrementAndGet() }

        service.requestCapture(source = CaptureSource.OHO_SHORTCUT, delayMs = 0L)

        assertFalse("Floating bar must be dismissed immediately on new capture", bar.isShowing)
        assertEquals(1, bar.dismissCalls)

        shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
        assertEquals("takeScreenshot must wait >= 65ms after dismissing floating bar", 0, takeScreenshotCount.get())

        shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
        assertEquals(1, takeScreenshotCount.get())
    }

    private class FakeScreenshotHandle(
        private val onExtract: () -> Bitmap?,
        private val onClose: () -> Unit
    ) : LongShotScreenshotHandle {
        override fun extractSoftwareBitmap(): Bitmap? = onExtract()
        override fun closeBuffer() = onClose()
    }

    class FakePostCaptureFloatingBarController(
        context: Context,
        isDarkTheme: Boolean,
        private val scrollClick: () -> Unit,
        private val editClick: () -> Unit,
        private val shareClick: () -> Unit,
        private val saveClick: () -> Unit,
        private val dismissClick: () -> Unit,
        private val autoDismissClick: () -> Unit
    ) : PostCaptureFloatingBarController(
        context = context,
        isDarkTheme = isDarkTheme,
        onScrollCaptureClicked = scrollClick,
        onEditClicked = editClick,
        onShareClicked = shareClick,
        onSaveClicked = saveClick,
        onDismissClicked = dismissClick,
        onAutoDismissed = autoDismissClick
    ) {
        private var showing = false
        var showCalls = 0
        var dismissCalls = 0
        var lastIsScanning = false
        var lastMaskedCount = 0
        var lastScanFailed = false
        val busyHints = mutableListOf<String>()

        override val isShowing: Boolean
            get() = showing

        var returnOnShow = true

        override fun show(previewBitmap: Bitmap?, autoDismissMs: Long): Boolean {
            showCalls++
            showing = returnOnShow
            return returnOnShow
        }

        override fun updateScanState(isScanning: Boolean, maskedCount: Int, scanFailed: Boolean) {
            lastIsScanning = isScanning
            lastMaskedCount = maskedCount
            lastScanFailed = scanFailed
        }

        override fun setActionBusy(statusHint: String) {
            busyHints.add(statusHint)
        }

        override fun clearActionBusy(statusHint: String?, restartAutoDismissMs: Long) = Unit

        override fun dismiss() {
            dismissCalls++
            showing = false
        }

        fun triggerScrollCapture() = scrollClick()
        fun triggerEdit() = editClick()
        fun triggerShare() = shareClick()
        fun triggerSave() = saveClick()
    }

    class FakeSafeExporter : SafeExporter {
        var galleryExportCalls = 0
        var shareCacheExportCalls = 0
        var lastDocument: EditorDocument? = null

        override suspend fun export(
            original: Bitmap,
            document: EditorDocument,
            statusBarHeightPx: Int,
            saveOriginal: Boolean,
            exportStyle: RedactionExportStyle,
            isDarkTheme: Boolean
        ): Result<ExportResult> {
            galleryExportCalls++
            lastDocument = document
            val uri = Uri.parse("content://media/external/images/media/101")
            return Result.success(ExportResult(originalUri = uri, redactedUri = uri))
        }

        override suspend fun exportTiles(
            tiles: List<CaptureTile>,
            document: EditorDocument,
            statusBarHeightPx: Int,
            saveOriginal: Boolean,
            exportStyle: RedactionExportStyle,
            isDarkTheme: Boolean
        ): Result<ExportResult> {
            galleryExportCalls++
            lastDocument = document
            val uri = Uri.parse("content://media/external/images/media/102")
            return Result.success(ExportResult(originalUri = uri, redactedUri = uri))
        }

        override suspend fun exportToCacheForShare(
            original: Bitmap,
            document: EditorDocument,
            statusBarHeightPx: Int,
            exportStyle: RedactionExportStyle,
            isDarkTheme: Boolean
        ): Result<ShareCacheExportResult> {
            shareCacheExportCalls++
            lastDocument = document
            return Result.success(
                ShareCacheExportResult(
                    uri = Uri.parse("content://com.safeshot.app.fileprovider/shared/test.png"),
                    file = File("test.png")
                )
            )
        }

        override suspend fun exportTilesToCacheForShare(
            tiles: List<CaptureTile>,
            document: EditorDocument,
            statusBarHeightPx: Int,
            exportStyle: RedactionExportStyle,
            isDarkTheme: Boolean
        ): Result<ShareCacheExportResult> {
            shareCacheExportCalls++
            lastDocument = document
            return Result.success(
                ShareCacheExportResult(
                    uri = Uri.parse("content://com.safeshot.app.fileprovider/shared/test_tiles.png"),
                    file = File("test_tiles.png")
                )
            )
        }
    }

    open class TestCaptureAccessibilityService : SafeShotAccessibilityService() {
        internal var dispatchHandler: (((LongShotScreenshotHandle) -> Unit, (Int) -> Unit) -> Unit)? = null
        var rawTakeScreenshotHook: (() -> Unit)? = null
        var lastFloatingBar: FakePostCaptureFloatingBarController? = null
        var createdFloatingBarsCount = 0
        var nextShowResult = true
        val fakeExporter = FakeSafeExporter()
        val launchedExternalIntents = mutableListOf<Intent>()
        val launchedTargetResults = mutableListOf<CaptureResult>()
        var editorDirectLaunchCalls = 0

        override fun dispatchLongShotScreenshot(
            onSuccess: (LongShotScreenshotHandle) -> Unit,
            onFailure: (Int) -> Unit
        ) {
            dispatchHandler?.invoke(onSuccess, onFailure)
        }

        override fun takeScreenshot(
            displayId: Int,
            executor: Executor,
            callback: TakeScreenshotCallback
        ) {
            rawTakeScreenshotHook?.invoke()
        }

        override fun createPostCaptureFloatingBar(
            isDarkTheme: Boolean,
            onScrollCaptureClicked: () -> Unit,
            onEditClicked: () -> Unit,
            onShareClicked: () -> Unit,
            onSaveClicked: () -> Unit,
            onDismissClicked: () -> Unit,
            onAutoDismissed: () -> Unit
        ): PostCaptureFloatingBarController {
            createdFloatingBarsCount++
            return FakePostCaptureFloatingBarController(
                context = this,
                isDarkTheme = isDarkTheme,
                scrollClick = onScrollCaptureClicked,
                editClick = onEditClicked,
                shareClick = onShareClicked,
                saveClick = onSaveClicked,
                dismissClick = onDismissClicked,
                autoDismissClick = onAutoDismissed
            ).also {
                it.returnOnShow = nextShowResult
                lastFloatingBar = it
            }
        }

        override fun createSafeExporter(): SafeExporter = fakeExporter

        override fun startExternalActivity(intent: Intent) {
            launchedExternalIntents.add(intent)
        }

        override fun launchEditorDirectly() {
            editorDirectLaunchCalls++
        }

        override fun launchTargetActivityForTest(
            result: CaptureResult,
            onCaptureFinished: (() -> Unit)?
        ) {
            launchedTargetResults.add(result)
            onCaptureFinished?.invoke()
        }

        override fun getSystemService(name: String): Any? {
            return if (name == Context.KEYGUARD_SERVICE || name == Context.POWER_SERVICE) {
                null
            } else {
                super.getSystemService(name)
            }
        }
    }
}
