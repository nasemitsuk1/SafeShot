package com.safeshot.app.capture.longshot

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowMetrics
import android.view.accessibility.AccessibilityEvent
import androidx.test.core.app.ApplicationProvider
import com.safeshot.app.capture.CaptureSessionStore
import com.safeshot.app.capture.Frame1ScanOutcome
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
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PostCaptureFloatingBarTest {

    private var savedDetector: PrivacyDetector? = null
    private lateinit var service: FloatingBarTestAccessibilityService
    private val createdBitmaps = mutableListOf<Bitmap>()
    private var activeCoordinator: LongCaptureSessionCoordinator? = null

    @Before
    fun setUp() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        savedDetector = PrivacyDetectorRegistry.activeDetector
        CaptureSessionStore.clear(ApplicationProvider.getApplicationContext())
        service = Robolectric.buildService(FloatingBarTestAccessibilityService::class.java).create().get()
        mockkObject(ControlledScrollDriver)
        coEvery {
            ControlledScrollDriver.performControlledScrollDown(any(), any(), any(), any())
        } returns true
    }

    @After
    fun tearDown() {
        setAnimatorDurationScale(1f)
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

    private fun setAnimatorDurationScale(scale: Float) {
        val setter = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
        setter.isAccessible = true
        setter.invoke(null, scale)
    }

    @Test
    fun floatingBar_autoDismissIsImmuneToAnimatorScaleZeroAndFiresAfterDuration() {
        setAnimatorDurationScale(0f)
        val autoDismissed = AtomicBoolean(false)
        val bar = PostCaptureFloatingBarController(
            context = service,
            isDarkTheme = false,
            onScrollCaptureClicked = {},
            onEditClicked = {},
            onShareClicked = {},
            onSaveClicked = {},
            onDismissClicked = {},
            onAutoDismissed = { autoDismissed.set(true) }
        )
        try {
            val thumb = track(Bitmap.createBitmap(80, 140, Bitmap.Config.ARGB_8888))
            assertTrue(bar.show(thumb, autoDismissMs = 2000L))
            assertTrue(bar.isShowing)

            shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
            assertFalse("Auto-dismiss must not fire prematurely at scale=0", autoDismissed.get())
            assertTrue(bar.isShowing)

            shadowOf(Looper.getMainLooper()).idleFor(2000, TimeUnit.MILLISECONDS)
            assertTrue("Auto-dismiss must fire after elapsed wall-clock duration", autoDismissed.get())
            assertFalse(bar.isShowing)
        } finally {
            bar.dismiss()
        }
    }

    @Test
    fun floatingBar_setActionBusyPausesAutoDismissAndBlocksActionsUntilCleared() {
        val autoDismissed = AtomicBoolean(false)
        val scrollClicks = AtomicInteger(0)
        val editClicks = AtomicInteger(0)
        val shareClicks = AtomicInteger(0)
        val saveClicks = AtomicInteger(0)
        val closeClicks = AtomicInteger(0)

        val bar = PostCaptureFloatingBarController(
            context = service,
            isDarkTheme = true,
            onScrollCaptureClicked = { scrollClicks.incrementAndGet() },
            onEditClicked = { editClicks.incrementAndGet() },
            onShareClicked = { shareClicks.incrementAndGet() },
            onSaveClicked = { saveClicks.incrementAndGet() },
            onDismissClicked = { closeClicks.incrementAndGet() },
            onAutoDismissed = { autoDismissed.set(true) }
        )

        try {
            assertTrue(bar.show(null, autoDismissMs = 1500L))
            bar.setActionBusy("正在准备分享…")

            // Advance well past autoDismissMs while busy: must stay alive!
            shadowOf(Looper.getMainLooper()).idleFor(3000, TimeUnit.MILLISECONDS)
            assertFalse(autoDismissed.get())
            assertTrue(bar.isShowing)

            val root = service.lastOverlayView
            findByContentDescription(root, "长截图")?.performClick()
            findByContentDescription(root, "编辑打码")?.performClick()
            findByContentDescription(root, "分享")?.performClick()
            findByContentDescription(root, "保存")?.performClick()
            assertEquals(0, scrollClicks.get() + editClicks.get() + shareClicks.get() + saveClicks.get())

            // Clear busy with restart -> actions work again and auto-dismiss restarts
            bar.clearActionBusy(statusHint = null, restartAutoDismissMs = 1200L)
            findByContentDescription(root, "长截图")?.performClick()
            findByContentDescription(root, "编辑打码")?.performClick()
            findByContentDescription(root, "分享")?.performClick()
            findByContentDescription(root, "保存")?.performClick()
            assertEquals(1, scrollClicks.get())
            assertEquals(1, editClicks.get())
            assertEquals(1, shareClicks.get())
            assertEquals(1, saveClicks.get())

            findByContentDescription(root, "关闭")?.performClick()
            assertEquals(1, closeClicks.get())
            assertFalse(bar.isShowing)
        } finally {
            bar.dismiss()
        }
    }

    @Test
    fun floatingBar_addViewFailureReturnsFalseSafely() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val throwingWm = mockk<WindowManager>(relaxed = true)
        every { throwingWm.addView(any(), any()) } throws WindowManager.BadTokenException("no token")
        every { throwingWm.currentWindowMetrics } returns WindowMetrics(Rect(0, 0, 256, 1000), WindowInsets.CONSUMED)
        val wrapped = object : ContextWrapper(baseContext) {
            override fun getSystemService(name: String): Any? {
                return if (name == Context.WINDOW_SERVICE) throwingWm else super.getSystemService(name)
            }
        }

        val bar = PostCaptureFloatingBarController(
            context = wrapped,
            isDarkTheme = false,
            onScrollCaptureClicked = {},
            onEditClicked = {},
            onShareClicked = {},
            onSaveClicked = {},
            onDismissClicked = {},
            onAutoDismissed = {}
        )
        assertFalse(bar.show(null))
        assertFalse(bar.isShowing)
    }

    @Test
    fun startOverActiveTarget_skipsWaitReusesPendingScanWithoutDuplicateScan() {
        val w = 256
        val h = 1000
        val fixedTop = 100
        val fixedBottom = 100
        val shift = 400

        val headerRows = buildRichTexturedRows(w, fixedTop, seed = 801, tintBlue = 210)
        val bodyDoc = buildRichTexturedRows(w, 2000, seed = 802, tintBlue = 175)
        val footerRows = buildRichTexturedRows(w, fixedBottom, seed = 803, tintBlue = 200)

        val f1 = track(composeFrame(w, h, headerRows, bodyDoc, 0, footerRows, h - fixedBottom))
        val f2 = track(composeFrame(w, h, headerRows, bodyDoc, shift, footerRows, h - fixedBottom))

        val detectorCalls = AtomicInteger(0)
        PrivacyDetectorRegistry.activeDetector = object : PrivacyDetector {
            override suspend fun detect(bitmap: Bitmap): List<RedactionItem> {
                detectorCalls.incrementAndGet()
                return emptyList()
            }
        }

        val pendingScan = CompletableDeferred<Frame1ScanOutcome>()
        pendingScan.complete(
            Frame1ScanOutcome.Completed(
                EditorDocument(
                    cropStatusBar = false,
                    items = listOf(
                        RedactionItem(
                            id = "f1_cached_phone",
                            bounds = RectF(20f, 180f, 200f, 240f),
                            label = "Phone Number",
                            source = RedactionSource.AUTO_REGEX,
                            isEnabled = true
                        )
                    )
                )
            )
        )

        val editorLaunches = AtomicInteger(0)
        val coordinator = LongCaptureSessionCoordinator(
            service = service,
            captureFrameBitmap = { f2 },
            getRemainingCooldownMs = { 0L },
            onLaunchEditor = { editorLaunches.incrementAndGet() }
        ).also { activeCoordinator = it }

        val started = coordinator.startOverActiveTarget(
            request = LongCaptureStartRequest(
                source = CaptureSource.OHO_SHORTCUT,
                capturedAtMillis = 9001L,
                statusBarHeightPx = 48,
                initialTiles = listOf(CaptureTile(bitmap = f1, topPx = 0)),
                initialDocument = EditorDocument(cropStatusBar = true, items = emptyList()),
                frame1NeedsScan = true,
                isDarkTheme = false,
                screenCountSoFar = 1
            ),
            activeTargetPackage = "com.target.chat",
            pendingFrame1Scan = pendingScan
        )
        assertTrue(started)

        // Wait for Step 1 (scroll + capture + tile 2 scan) to finish without ANY window-resume event!
        pumpMainLooperUntil { detectorCalls.get() >= 1 && findByContentDescription(service.lastOverlayView, "立即完成长截图") != null }
        pumpMainLooperFor(100L)

        // SystemUI must still be ignored
        coordinator.onWindowStateChanged("com.android.systemui")
        pumpMainLooperFor(100L)
        assertTrue(coordinator.isRunning)

        findByContentDescription(service.lastOverlayView, "立即完成长截图")!!.performClick()
        pumpMainLooperUntil { editorLaunches.get() == 1 && !coordinator.isRunning }

        val res = CaptureSessionStore.latestResult.value!!
        assertEquals(2, res.screenCount)
        assertFalse(res.initialDocument!!.cropStatusBar)
        assertTrue(res.initialDocument!!.items.any { it.id == "f1_cached_phone" })
        // Detector ran for Tile 2 (and optional footer), NEVER re-scanned Frame 1!
        assertTrue("Expected detector not to duplicate Frame 1 scan; calls=${detectorCalls.get()}", detectorCalls.get() <= 2)
    }

    @Test
    fun startOverActiveTarget_earlyFinishDuringInFlightPendingScan_preservesFrame1PiiAndFallbackOnFailed() {
        val w = 256
        val h = 1000
        val f1 = track(Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888))

        val detectorScanCalls = AtomicInteger(0)
        PrivacyDetectorRegistry.activeDetector = object : PrivacyDetector {
            override suspend fun detect(bitmap: Bitmap): List<RedactionItem> {
                detectorScanCalls.incrementAndGet()
                return listOf(
                    RedactionItem(
                        id = "fallback_f1_id",
                        bounds = RectF(20f, 300f, 200f, 350f),
                        label = "ID Card",
                        source = RedactionSource.AUTO_REGEX
                    )
                )
            }
        }

        // Case A: in-flight pending scan completes after Finish (✓) is tapped (CAND-03 safety)
        val pendingGate = CompletableDeferred<Frame1ScanOutcome>()
        val editorLaunches = AtomicInteger(0)
        val coordinator = LongCaptureSessionCoordinator(
            service = service,
            captureFrameBitmap = { null },
            getRemainingCooldownMs = { 0L },
            onLaunchEditor = { editorLaunches.incrementAndGet() }
        ).also { activeCoordinator = it }

        assertTrue(
            coordinator.startOverActiveTarget(
                request = LongCaptureStartRequest(
                    source = CaptureSource.OHO_SHORTCUT,
                    capturedAtMillis = 9002L,
                    statusBarHeightPx = 0,
                    initialTiles = listOf(CaptureTile(bitmap = f1, topPx = 0)),
                    initialDocument = EditorDocument(cropStatusBar = false, items = emptyList()),
                    frame1NeedsScan = true,
                    isDarkTheme = false,
                    screenCountSoFar = 1
                ),
                activeTargetPackage = "com.target.chat",
                pendingFrame1Scan = pendingGate
            )
        )

        pumpMainLooperUntil { findByContentDescription(service.lastOverlayView, "立即完成长截图") != null }
        findByContentDescription(service.lastOverlayView, "立即完成长截图")!!.performClick()

        pendingGate.complete(
            Frame1ScanOutcome.Completed(
                EditorDocument(
                    cropStatusBar = false,
                    items = listOf(
                        RedactionItem(
                            id = "pending_f1_pii",
                            bounds = RectF(10f, 200f, 180f, 250f),
                            label = "Phone Number",
                            source = RedactionSource.AUTO_REGEX
                        )
                    )
                )
            )
        )
        pumpMainLooperUntil { editorLaunches.get() == 1 && !coordinator.isRunning }
        val resA = CaptureSessionStore.latestResult.value!!
        assertTrue(resA.initialDocument!!.items.any { it.id == "pending_f1_pii" })
        assertEquals(0, detectorScanCalls.get())

        // Case B: Failed pendingFrame1Scan falls back to IncrementalPrivacyScanner on Frame 1
        val failedPending = CompletableDeferred<Frame1ScanOutcome>().apply {
            complete(Frame1ScanOutcome.Failed("timeout"))
        }
        assertTrue(
            coordinator.startOverActiveTarget(
                request = LongCaptureStartRequest(
                    source = CaptureSource.OHO_SHORTCUT,
                    capturedAtMillis = 9003L,
                    statusBarHeightPx = 0,
                    initialTiles = listOf(CaptureTile(bitmap = f1, topPx = 0)),
                    initialDocument = EditorDocument(cropStatusBar = false, items = emptyList()),
                    frame1NeedsScan = true,
                    isDarkTheme = false,
                    screenCountSoFar = 1
                ),
                activeTargetPackage = "com.target.chat",
                pendingFrame1Scan = failedPending
            )
        )
        pumpMainLooperUntil { editorLaunches.get() == 2 && !coordinator.isRunning }
        val resB = CaptureSessionStore.latestResult.value!!
        assertTrue(detectorScanCalls.get() >= 1)
        assertTrue(resB.initialDocument!!.items.any { it.label == "ID Card" })
    }

    @Test
    fun captureSessionStore_updateInitialDocumentIfMatching_guardsStaleAndExistingDocuments() {
        val bmp = track(Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888))
        val deferred = CompletableDeferred<Frame1ScanOutcome>()
        CaptureSessionStore.update(
            CaptureResult(
                bitmap = bmp,
                source = CaptureSource.OHO_SHORTCUT,
                capturedAtMillis = 1234L,
                elapsedMs = 10L,
                appliedDelayMs = 0L,
                statusBarHeightPx = 0,
                initialDocument = null
            ),
            persistToDisk = false
        )
        CaptureSessionStore.registerPendingInitialScan(1234L, deferred)
        assertNotNull(CaptureSessionStore.getPendingInitialScan(1234L))

        val doc = EditorDocument(
            cropStatusBar = false,
            items = listOf(
                RedactionItem(
                    id = "item_1",
                    bounds = RectF(1f, 2f, 30f, 40f),
                    label = "Phone Number",
                    source = RedactionSource.AUTO_REGEX
                )
            )
        )

        // Mismatched timestamp must fail
        assertFalse(CaptureSessionStore.updateInitialDocumentIfMatching(9999L, doc))
        assertNotNull(CaptureSessionStore.getPendingInitialScan(1234L))

        // Matching timestamp with null initialDocument succeeds and clears pending scan
        assertTrue(CaptureSessionStore.updateInitialDocumentIfMatching(1234L, doc))
        assertEquals(doc, CaptureSessionStore.latestResult.value?.initialDocument)
        assertNull(CaptureSessionStore.getPendingInitialScan(1234L))

        // Second call now that initialDocument != null must return false
        assertFalse(CaptureSessionStore.updateInitialDocumentIfMatching(1234L, EditorDocument()))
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

    private fun findByContentDescription(root: View?, desc: String): View? {
        if (root == null) return null
        if (root.contentDescription == desc) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val found = findByContentDescription(root.getChildAt(i), desc)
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

    class FloatingBarTestAccessibilityService : AccessibilityService() {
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
