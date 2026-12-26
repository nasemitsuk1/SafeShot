package com.safeshot.app.capture.longshot

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowMetrics
import android.view.accessibility.AccessibilityEvent
import androidx.test.core.app.ApplicationProvider
import com.safeshot.app.capture.CaptureSessionStore
import com.safeshot.app.capture.LongShotFrameResult
import com.safeshot.app.capture.PersistedLongResumeState
import com.safeshot.app.detection.PrivacyDetector
import com.safeshot.app.detection.PrivacyDetectorRegistry
import com.safeshot.app.model.CaptureResult
import com.safeshot.app.model.CaptureSource
import com.safeshot.app.model.CaptureTile
import com.safeshot.app.model.EditorDocument
import com.safeshot.app.model.RedactionItem
import com.safeshot.app.model.RedactionSource
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LongCaptureHardeningTest {

    private var savedDetector: PrivacyDetector? = null
    private lateinit var service: HardeningAccessibilityService
    private val createdBitmaps = mutableListOf<Bitmap>()
    private var activeCoordinator: LongCaptureSessionCoordinator? = null

    @Before
    fun setUp() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        savedDetector = PrivacyDetectorRegistry.activeDetector
        CaptureSessionStore.clear(ApplicationProvider.getApplicationContext())
        service = Robolectric.buildService(HardeningAccessibilityService::class.java).create().get()
        mockkObject(ControlledScrollDriver)
        coEvery {
            ControlledScrollDriver.performControlledScrollDown(any(), any(), any(), any())
        } returns true
    }

    @After
    fun tearDown() {
        activeCoordinator?.cancelAll()
        activeCoordinator = null
        PrivacyDetectorRegistry.activeDetector = savedDetector
        CaptureSessionStore.clear(ApplicationProvider.getApplicationContext())
        ShadowChoreographer.reset()
        unmockkAll()
        createdBitmaps.forEach { if (!it.isRecycled) it.recycle() }
        createdBitmaps.clear()
    }

    private fun track(bitmap: Bitmap): Bitmap {
        createdBitmaps.add(bitmap)
        return bitmap
    }

    @Test
    fun startFromEditor_returnsFalseOnEmptyRecycledOrAlreadyRunningSession() {
        val coordinator = LongCaptureSessionCoordinator(
            service = service,
            captureFrameBitmap = { null },
            getRemainingCooldownMs = { 0L },
            onLaunchEditor = {}
        ).also { activeCoordinator = it }

        val emptyReq = LongCaptureStartRequest(
            source = CaptureSource.OHO_SHORTCUT,
            capturedAtMillis = 100L,
            statusBarHeightPx = 0,
            initialTiles = emptyList(),
            initialDocument = EditorDocument(),
            frame1NeedsScan = false,
            isDarkTheme = false,
            screenCountSoFar = 1
        )
        assertFalse(coordinator.startFromEditor(emptyReq))
        assertFalse(coordinator.isRunning)

        val recycled = Bitmap.createBitmap(128, 256, Bitmap.Config.ARGB_8888)
        recycled.recycle()
        val recycledReq = emptyReq.copy(
            initialTiles = listOf(CaptureTile(bitmap = recycled, topPx = 0))
        )
        assertFalse(coordinator.startFromEditor(recycledReq))
        assertFalse(coordinator.isRunning)

        val valid = track(Bitmap.createBitmap(256, 1000, Bitmap.Config.ARGB_8888))
        val validReq = emptyReq.copy(
            initialTiles = listOf(CaptureTile(bitmap = valid, topPx = 0))
        )
        assertTrue(coordinator.startFromEditor(validReq))
        assertTrue(coordinator.isRunning)
        assertFalse(coordinator.startFromEditor(validReq))
    }

    @Test
    fun cancelAll_duringFooterScan_doesNotOverwriteStoreOrLaunchEditor() {
        val w = 256
        val h = 1000
        val fixedTop = 100
        val fixedBottom = 120
        val shift = 400

        val headerRows = buildRichTexturedRows(w, fixedTop, seed = 401, tintBlue = 210)
        val bodyDoc = buildRichTexturedRows(w, 2000, seed = 402, tintBlue = 175)
        val footerRows = buildRichTexturedRows(w, fixedBottom, seed = 403, tintBlue = 200)

        val f1 = track(composeFrame(w, h, headerRows, bodyDoc, 0, footerRows, h - fixedBottom))
        val f2 = track(composeFrame(w, h, headerRows, bodyDoc, shift, footerRows, h - fixedBottom))

        val stepDone = AtomicBoolean(false)
        val footerScanStarted = AtomicBoolean(false)
        val footerGate = CompletableDeferred<List<RedactionItem>>()

        PrivacyDetectorRegistry.activeDetector = object : PrivacyDetector {
            override suspend fun detect(bitmap: Bitmap): List<RedactionItem> {
                return if (bitmap.height <= fixedBottom + 10) {
                    footerScanStarted.set(true)
                    footerGate.await()
                } else {
                    stepDone.set(true)
                    emptyList()
                }
            }
        }

        val sentinelBitmap = track(Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888))
        val sentinelResult = CaptureResult(
            bitmap = sentinelBitmap,
            source = CaptureSource.OHO_SHORTCUT,
            capturedAtMillis = 9999L,
            elapsedMs = 10L,
            appliedDelayMs = 0L,
            statusBarHeightPx = 0
        )

        val editorLaunches = AtomicInteger(0)
        val coordinator = LongCaptureSessionCoordinator(
            service = service,
            captureFrameBitmap = { f2 },
            getRemainingCooldownMs = { 0L },
            onLaunchEditor = { editorLaunches.incrementAndGet() }
        ).also { activeCoordinator = it }

        assertTrue(
            coordinator.startFromEditor(
                LongCaptureStartRequest(
                    source = CaptureSource.OHO_SHORTCUT,
                    capturedAtMillis = 1000L,
                    statusBarHeightPx = 0,
                    initialTiles = listOf(CaptureTile(bitmap = f1, topPx = 0)),
                    initialDocument = EditorDocument(cropStatusBar = false, items = emptyList()),
                    frame1NeedsScan = false,
                    isDarkTheme = false,
                    screenCountSoFar = 1
                )
            )
        )
        coordinator.onWindowStateChanged("com.target.chat")
        pumpMainLooperUntil { stepDone.get() && findFinishButton(service.lastOverlayView) != null }
        pumpMainLooperFor(100L)

        findFinishButton(service.lastOverlayView)!!.performClick()
        pumpMainLooperUntil { footerScanStarted.get() }

        coordinator.cancelAll()
        CaptureSessionStore.update(sentinelResult, service.applicationContext, persistToDisk = false)

        footerGate.complete(
            listOf(
                RedactionItem(
                    id = "stale_footer",
                    bounds = RectF(10f, 10f, 100f, 40f),
                    label = "Account ID",
                    source = RedactionSource.AUTO_REGEX
                )
            )
        )
        pumpMainLooperFor(200L)

        assertEquals(0, editorLaunches.get())
        assertEquals(9999L, CaptureSessionStore.latestResult.value?.capturedAtMillis)
    }

    @Test
    fun failedResumeVerifyFrame_preservesOriginalSessionAndDoesNotForceReachedEnd() {
        val w = 256
        val h = 1000
        val fixedTop = 100
        val fixedBottom = 100
        val shift = 400

        val headerRows = buildRichTexturedRows(w, fixedTop, seed = 501, tintBlue = 210)
        val bodyDoc = buildRichTexturedRows(w, 2000, seed = 502, tintBlue = 175)
        val footerRows = buildRichTexturedRows(w, fixedBottom, seed = 503, tintBlue = 200)

        val f1 = track(composeFrame(w, h, headerRows, bodyDoc, 0, footerRows, h - fixedBottom))
        val f2 = track(composeFrame(w, h, headerRows, bodyDoc, shift, footerRows, h - fixedBottom))
        val completelyDifferentFrame = track(
            Bitmap.createBitmap(
                buildRichTexturedRows(w, h, seed = 999, tintBlue = 40),
                w,
                h,
                Bitmap.Config.ARGB_8888
            )
        )

        val step1Done = AtomicBoolean(false)
        val footerScanCount = AtomicInteger(0)
        PrivacyDetectorRegistry.activeDetector = object : PrivacyDetector {
            override suspend fun detect(bitmap: Bitmap): List<RedactionItem> {
                if (bitmap.height <= fixedBottom + 10) {
                    footerScanCount.incrementAndGet()
                } else {
                    step1Done.set(true)
                }
                return emptyList()
            }
        }

        val frameQueue = ArrayDeque<Bitmap>(listOf(f2, completelyDifferentFrame))
        val editorLaunches = AtomicInteger(0)
        val coordinator = LongCaptureSessionCoordinator(
            service = service,
            captureFrameBitmap = { frameQueue.removeFirstOrNull() },
            getRemainingCooldownMs = { 0L },
            onLaunchEditor = { editorLaunches.incrementAndGet() }
        ).also { activeCoordinator = it }

        assertTrue(
            coordinator.startFromEditor(
                LongCaptureStartRequest(
                    source = CaptureSource.OHO_SHORTCUT,
                    capturedAtMillis = 5000L,
                    statusBarHeightPx = 0,
                    initialTiles = listOf(CaptureTile(bitmap = f1, topPx = 0)),
                    initialDocument = EditorDocument(cropStatusBar = false, items = emptyList()),
                    frame1NeedsScan = false,
                    isDarkTheme = false,
                    screenCountSoFar = 1
                )
            )
        )
        coordinator.onWindowStateChanged("com.target.chat")
        pumpMainLooperUntil { step1Done.get() && findFinishButton(service.lastOverlayView) != null }
        pumpMainLooperFor(100L)
        findFinishButton(service.lastOverlayView)!!.performClick()
        pumpMainLooperUntil { editorLaunches.get() == 1 && !coordinator.isRunning }

        val res1 = CaptureSessionStore.latestResult.value!!
        assertFalse(res1.reachedScrollEnd)
        assertEquals(2, res1.screenCount)
        assertEquals(1, footerScanCount.get())

        // Session 2: verifyFrame mismatches completelyDifferentFrame
        assertTrue(
            coordinator.startFromEditor(
                LongCaptureStartRequest(
                    source = res1.source,
                    capturedAtMillis = res1.capturedAtMillis,
                    statusBarHeightPx = res1.statusBarHeightPx,
                    initialTiles = res1.effectiveTiles,
                    initialDocument = res1.initialDocument!!,
                    frame1NeedsScan = false,
                    isDarkTheme = false,
                    screenCountSoFar = res1.screenCount
                )
            )
        )
        coordinator.onWindowStateChanged("com.target.chat")
        pumpMainLooperUntil { editorLaunches.get() == 2 && !coordinator.isRunning }

        val resAfterMismatch = CaptureSessionStore.latestResult.value!!
        assertEquals(res1.capturedAtMillis, resAfterMismatch.capturedAtMillis)
        assertFalse(resAfterMismatch.reachedScrollEnd)
        assertEquals(res1.screenCount, resAfterMismatch.screenCount)
        assertEquals(1, footerScanCount.get())
    }

    @Test
    fun onWindowContentChanged_ignoresSelfPackageSystemUiAndNonTargetPackages() {
        val w = 256
        val h = 1000
        val fixedTop = 100
        val fixedBottom = 100
        val shift = 400

        val headerRows = buildRichTexturedRows(w, fixedTop, seed = 601, tintBlue = 210)
        val bodyDoc = buildRichTexturedRows(w, 2000, seed = 602, tintBlue = 175)
        val footerRows = buildRichTexturedRows(w, fixedBottom, seed = 603, tintBlue = 200)

        val f1 = track(composeFrame(w, h, headerRows, bodyDoc, 0, footerRows, h - fixedBottom))
        val f2 = track(composeFrame(w, h, headerRows, bodyDoc, shift, footerRows, h - fixedBottom))

        PrivacyDetectorRegistry.activeDetector = object : PrivacyDetector {
            override suspend fun detect(bitmap: Bitmap): List<RedactionItem> = emptyList()
        }

        val scrollDispatchedAtMs = AtomicLong(0L)
        coEvery {
            ControlledScrollDriver.performControlledScrollDown(any(), any(), any(), any())
        } coAnswers {
            scrollDispatchedAtMs.set(SystemClock.elapsedRealtime())
            true
        }

        val captureAtMs = AtomicLong(0L)
        val coordinator = LongCaptureSessionCoordinator(
            service = service,
            captureFrameBitmap = {
                captureAtMs.set(SystemClock.elapsedRealtime())
                f2
            },
            getRemainingCooldownMs = { 0L },
            onLaunchEditor = {}
        ).also { activeCoordinator = it }

        assertTrue(
            coordinator.startFromEditor(
                LongCaptureStartRequest(
                    source = CaptureSource.OHO_SHORTCUT,
                    capturedAtMillis = 6000L,
                    statusBarHeightPx = 0,
                    initialTiles = listOf(CaptureTile(bitmap = f1, topPx = 0)),
                    initialDocument = EditorDocument(cropStatusBar = false, items = emptyList()),
                    frame1NeedsScan = false,
                    isDarkTheme = false,
                    screenCountSoFar = 1
                )
            )
        )
        coordinator.onWindowStateChanged("com.target.chat")
        pumpMainLooperUntil { scrollDispatchedAtMs.get() > 0L }

        // Spam self, SystemUI, and unrelated package content changes: settle must NOT stall to MAX_SETTLE_WAIT_MS (650ms)
        val mainLooper = shadowOf(Looper.getMainLooper())
        val deadline = System.currentTimeMillis() + 5_000L
        while (captureAtMs.get() == 0L && System.currentTimeMillis() < deadline) {
            coordinator.onWindowContentChanged(service.packageName)
            coordinator.onWindowContentChanged("com.android.systemui")
            coordinator.onWindowContentChanged("com.unrelated.widget")
            mainLooper.idleFor(50, TimeUnit.MILLISECONDS)
            Thread.sleep(5)
        }

        assertTrue("Capture must complete", captureAtMs.get() > 0L)
        val settleSpanMs = captureAtMs.get() - scrollDispatchedAtMs.get()
        assertTrue(
            "Self/SystemUI/non-target events must not extend settle to MAX_SETTLE_WAIT_MS (650ms), got ${settleSpanMs}ms",
            settleSpanMs < 450L
        )
    }

    @Test
    fun diskPersistedResumeState_survivesInMemoryLossAndResumesToScreen3() {
        val w = 256
        val h = 1000
        val fixedTop = 100
        val fixedBottom = 100
        val shift = 400

        val headerRows = buildRichTexturedRows(w, fixedTop, seed = 701, tintBlue = 210)
        val bodyDoc = buildRichTexturedRows(w, 2600, seed = 702, tintBlue = 175)
        val footerRows = buildRichTexturedRows(w, fixedBottom, seed = 703, tintBlue = 200)

        val f1 = track(composeFrame(w, h, headerRows, bodyDoc, 0, footerRows, h - fixedBottom))
        val f2 = track(composeFrame(w, h, headerRows, bodyDoc, shift, footerRows, h - fixedBottom))
        val f2Verify = track(f2.copy(Bitmap.Config.ARGB_8888, false))
        val f3 = track(composeFrame(w, h, headerRows, bodyDoc, shift * 2, footerRows, h - fixedBottom))

        val stitcher = LongScreenshotStitcher(initialFrame = f1)
        assertTrue(stitcher.appendFrame(f2) is AppendFrameOutcome.Appended)
        val snap = stitcher.snapshotResumeState()
        val (finalTiles, _) = stitcher.finalizeTiles()

        val ts = 7000L
        val appCtx = ApplicationProvider.getApplicationContext<Context>()
        val storedRes = CaptureResult(
            bitmap = finalTiles.first().bitmap,
            source = CaptureSource.OHO_SHORTCUT,
            capturedAtMillis = ts,
            elapsedMs = 100L,
            appliedDelayMs = 0L,
            statusBarHeightPx = 0,
            initialDocument = EditorDocument(cropStatusBar = false, items = emptyList()),
            tiles = finalTiles,
            isLongCapture = true,
            screenCount = 2,
            reachedScrollEnd = false
        )
        CaptureSessionStore.update(
            result = storedRes,
            context = appCtx,
            persistToDisk = true,
            resumeState = PersistedLongResumeState(
                capturedAtMillis = ts,
                bodyTileCount = snap.bodyTiles.size,
                lastBodyEndInLastFrame = snap.lastBodyEndInLastFrame,
                screenCount = snap.screenCount,
                lastFullFrame = snap.lastFullFrame
            )
        )

        val deadline = System.currentTimeMillis() + 3000L
        var diskReady = false
        while (System.currentTimeMillis() < deadline) {
            CaptureSessionStore.clearResumeState(null)
            if (CaptureSessionStore.loadResumeState(appCtx, ts) != null) {
                diskReady = true
                break
            }
            Thread.sleep(25L)
        }
        assertTrue("Persisted resume snapshot must flush to disk", diskReady)
        CaptureSessionStore.clearResumeState(null)

        val stepDone = AtomicBoolean(false)
        PrivacyDetectorRegistry.activeDetector = object : PrivacyDetector {
            override suspend fun detect(bitmap: Bitmap): List<RedactionItem> {
                if (bitmap.height > fixedBottom + 10) {
                    stepDone.set(true)
                }
                return emptyList()
            }
        }

        val frameQueue = ArrayDeque<Bitmap>(listOf(f2Verify, f3))
        val editorLaunches = AtomicInteger(0)
        val coordinator = LongCaptureSessionCoordinator(
            service = service,
            captureFrameBitmap = { frameQueue.removeFirstOrNull() },
            getRemainingCooldownMs = { 0L },
            onLaunchEditor = { editorLaunches.incrementAndGet() }
        ).also { activeCoordinator = it }

        assertTrue(
            coordinator.startFromEditor(
                LongCaptureStartRequest(
                    source = CaptureSource.OHO_SHORTCUT,
                    capturedAtMillis = ts,
                    statusBarHeightPx = 0,
                    initialTiles = finalTiles,
                    initialDocument = EditorDocument(cropStatusBar = false, items = emptyList()),
                    frame1NeedsScan = false,
                    isDarkTheme = false,
                    screenCountSoFar = 2
                )
            )
        )
        coordinator.onWindowStateChanged("com.target.chat")
        pumpMainLooperUntil { stepDone.get() && findFinishButton(service.lastOverlayView) != null }
        pumpMainLooperFor(100L)
        findFinishButton(service.lastOverlayView)!!.performClick()
        pumpMainLooperUntil { editorLaunches.get() == 1 && !coordinator.isRunning }

        val res3 = CaptureSessionStore.latestResult.value!!
        assertEquals(3, res3.screenCount)
        assertTrue(res3.imageHeight >= 1800)
    }

    @Test
    fun overlayController_flagSecureToastAndOverlayClearance_workCleanly() {
        val overlay = LongCaptureOverlayController(
            context = service,
            isDarkTheme = false,
            onScrollNextClicked = {},
            onFinishClicked = {},
            onCountdownExpired = {}
        )
        try {
            assertTrue(overlay.show(null, screenCount = 1, maxScreens = 12, maskedCount = 0))
            assertTrue(overlay.estimatedOverlayOccupiedBottomPx() > 0)

            val f1 = track(Bitmap.createBitmap(256, 1000, Bitmap.Config.ARGB_8888))
            val editorLaunches = AtomicInteger(0)
            val coordinator = LongCaptureSessionCoordinator(
                service = service,
                captureFrameBitmap = { null },
                getRemainingCooldownMs = { 0L },
                onLaunchEditor = { editorLaunches.incrementAndGet() },
                captureFrameResult = {
                    LongShotFrameResult.Failure(
                        errorCode = AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW,
                        isRetryable = false
                    )
                }
            ).also { activeCoordinator = it }

            assertTrue(
                coordinator.startFromEditor(
                    LongCaptureStartRequest(
                        source = CaptureSource.OHO_SHORTCUT,
                        capturedAtMillis = 8000L,
                        statusBarHeightPx = 0,
                        initialTiles = listOf(CaptureTile(bitmap = f1, topPx = 0)),
                        initialDocument = EditorDocument(cropStatusBar = false, items = emptyList()),
                        frame1NeedsScan = false,
                        isDarkTheme = false,
                        screenCountSoFar = 1
                    )
                )
            )
            coordinator.onWindowStateChanged("com.target.bank")
            pumpMainLooperUntil { editorLaunches.get() == 1 && !coordinator.isRunning }
        } finally {
            overlay.dismiss()
        }
    }

    @Test
    fun incrementalPrivacyScanner_propagatesCancellationExceptionWithoutSwallowing() = runBlocking {
        val sliceBmp = track(Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888))
        val cancellingDetector = object : PrivacyDetector {
            override suspend fun detect(bitmap: Bitmap): List<RedactionItem> {
                throw CancellationException("Downstream detector cancelled")
            }
        }

        val threwCancellation = AtomicBoolean(false)
        val returnedNormally = AtomicBoolean(false)

        try {
            withContext(Dispatchers.Default) {
                IncrementalPrivacyScanner.scanAndMergeSlice(
                    detector = cancellingDetector,
                    sliceBitmap = sliceBmp,
                    sliceOriginY = 0,
                    sliceIndex = 2,
                    existingItems = emptyList(),
                    timeoutMs = 10_000L
                )
            }
            returnedNormally.set(true)
        } catch (_: CancellationException) {
            threwCancellation.set(true)
        }

        assertTrue(
            "CAND-23: IncrementalPrivacyScanner.scanAndMergeSlice must propagate CancellationException",
            threwCancellation.get() && !returnedNormally.get()
        )
    }

    private fun pumpMainLooperUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        val mainLooper = shadowOf(Looper.getMainLooper())
        while (!condition() && System.currentTimeMillis() < deadline) {
            mainLooper.idleFor(50, TimeUnit.MILLISECONDS)
            Thread.sleep(5)
        }
        assertTrue("Timed out waiting for condition", condition())
    }

    private fun pumpMainLooperFor(virtualMs: Long) {
        val mainLooper = shadowOf(Looper.getMainLooper())
        val steps = (virtualMs / 50L).coerceAtLeast(1L)
        repeat(steps.toInt()) {
            mainLooper.idleFor(50, TimeUnit.MILLISECONDS)
            Thread.sleep(5)
        }
    }

    private fun findFinishButton(root: View?): View? {
        if (root == null) return null
        if (root.contentDescription == "立即完成长截图") return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val found = findFinishButton(root.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    private fun buildRichTexturedRows(width: Int, height: Int, seed: Int, tintBlue: Int): IntArray {
        val rng = Random(seed)
        val pixels = IntArray(width * height)
        var y = 0
        while (y < height) {
            val blockH = (8 + rng.nextInt(14)).coerceAtMost(height - y)
            val baseLuma = 35 + rng.nextInt(185)
            val phase = rng.nextInt(width)
            val stride = 5 + rng.nextInt(13)
            for (dy in 0 until blockH) {
                val row = y + dy
                val base = row * width
                for (x in 0 until width) {
                    val wave = if (((x + phase + dy * 3) / stride) % 2 == 0) baseLuma else (245 - baseLuma).coerceIn(15, 245)
                    val g = (wave + (row * 7) % 25).coerceIn(10, 245)
                    val b = ((wave + tintBlue) / 2).coerceIn(10, 245)
                    pixels[base + x] = Color.rgb(wave, g, b)
                }
            }
            y += blockH
        }
        return pixels
    }

    private fun composeFrame(
        width: Int,
        height: Int,
        headerRows: IntArray,
        bodyDoc: IntArray,
        topDocOffset: Int,
        bottomRows: IntArray,
        bottomStartY: Int
    ): Bitmap {
        val headerH = headerRows.size / width
        val bodyH = (bottomStartY - headerH).coerceAtLeast(0)
        val bottomH = (height - bottomStartY).coerceAtLeast(0)
        val pixels = IntArray(width * height)
        System.arraycopy(headerRows, 0, pixels, 0, headerH * width)
        System.arraycopy(bodyDoc, topDocOffset * width, pixels, headerH * width, bodyH * width)
        System.arraycopy(bottomRows, 0, pixels, bottomStartY * width, bottomH * width)
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    class HardeningAccessibilityService : AccessibilityService() {
        private val overlayRef = AtomicReference<View?>(null)
        val lastOverlayView: View? get() = overlayRef.get()

        private val mockWm: WindowManager by lazy {
            mockk<WindowManager>(relaxed = true).also { wm ->
                every { wm.currentWindowMetrics } returns WindowMetrics(
                    Rect(0, 0, 256, 1000),
                    WindowInsets.CONSUMED
                )
                every { wm.addView(any(), any()) } answers {
                    overlayRef.set(firstArg())
                }
            }
        }

        override fun getSystemService(name: String): Any? {
            return if (name == Context.WINDOW_SERVICE) mockWm else super.getSystemService(name)
        }

        override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
        override fun onInterrupt() = Unit
    }
}
