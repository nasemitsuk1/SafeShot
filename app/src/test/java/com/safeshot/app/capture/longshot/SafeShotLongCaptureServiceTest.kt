package com.safeshot.app.capture.longshot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PathMeasure
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ApplicationProvider
import com.safeshot.app.capture.CaptureSessionStore
import com.safeshot.app.capture.LongShotFrameResult
import com.safeshot.app.capture.LongShotScreenshotHandle
import com.safeshot.app.capture.SafeShotAccessibilityService
import com.safeshot.app.model.CaptureError
import com.safeshot.app.model.CaptureResult
import com.safeshot.app.model.CaptureSource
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SafeShotLongCaptureServiceTest {

    private val createdBitmaps = mutableListOf<Bitmap>()

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        CaptureSessionStore.clear(ctx)
    }

    @After
    fun tearDown() {
        unmockkAll()
        ControlledScrollDriver.setNextOverlayExcludeBottomPx(0)
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        CaptureSessionStore.clear(ctx)
        createdBitmaps.forEach { if (!it.isRecycled) it.recycle() }
        createdBitmaps.clear()
    }

    private fun track(bmp: Bitmap): Bitmap {
        createdBitmaps.add(bmp)
        return bmp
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
    // Direct-to-Editor delivery tests
    // -------------------------------------------------------------------------

    @Test
    fun deliverResult_alwaysRoutesDirectlyToTargetActivityAndUpdatesSessionStore() {
        val service = Robolectric.buildService(TestCaptureAccessibilityService::class.java).create().get()
        service.resetLongShotStateForTest()
        val frame = track(Bitmap.createBitmap(120, 240, Bitmap.Config.ARGB_8888)).apply {
            eraseColor(Color.WHITE)
        }

        val finished = AtomicBoolean(false)
        val okResult = CaptureResult(
            bitmap = frame,
            source = CaptureSource.OHO_SHORTCUT,
            capturedAtMillis = 10_001L,
            elapsedMs = 45L,
            appliedDelayMs = 0L,
            statusBarHeightPx = 0
        )
        service.deliverResultForTest(okResult) { finished.set(true) }

        assertTrue(finished.get())
        assertEquals(1, service.launchedTargetResults.size)
        assertEquals(10_001L, service.launchedTargetResults.single().capturedAtMillis)
        assertEquals(10_001L, CaptureSessionStore.latestResult.value?.capturedAtMillis)

        val errResult = CaptureResult(
            bitmap = null,
            source = CaptureSource.OHO_SHORTCUT,
            capturedAtMillis = 10_002L,
            elapsedMs = 10L,
            appliedDelayMs = 0L,
            statusBarHeightPx = 0,
            error = CaptureError("ERR", "Err", "Detail")
        )
        service.deliverResultForTest(errResult)
        assertEquals(2, service.launchedTargetResults.size)
        assertEquals("ERR", service.launchedTargetResults.last().error?.code)
    }

    private class FakeScreenshotHandle(
        private val onExtract: () -> Bitmap?,
        private val onClose: () -> Unit
    ) : LongShotScreenshotHandle {
        override fun extractSoftwareBitmap(): Bitmap? = onExtract()
        override fun closeBuffer() = onClose()
    }

    open class TestCaptureAccessibilityService : SafeShotAccessibilityService() {
        internal var dispatchHandler: (((LongShotScreenshotHandle) -> Unit, (Int) -> Unit) -> Unit)? = null
        val launchedTargetResults = mutableListOf<CaptureResult>()

        override fun dispatchLongShotScreenshot(
            onSuccess: (LongShotScreenshotHandle) -> Unit,
            onFailure: (Int) -> Unit
        ) {
            dispatchHandler?.invoke(onSuccess, onFailure)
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
