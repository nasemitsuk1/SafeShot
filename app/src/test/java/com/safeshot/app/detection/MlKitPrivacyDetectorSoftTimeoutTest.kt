package com.safeshot.app.detection

import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import com.google.mlkit.vision.text.Text
import com.safeshot.app.model.RedactionItem
import com.safeshot.app.model.RedactionSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MlKitPrivacyDetectorSoftTimeoutTest {

    private val createdBitmaps = mutableListOf<Bitmap>()

    @After
    fun tearDown() {
        createdBitmaps.forEach { if (!it.isRecycled) it.recycle() }
        createdBitmaps.clear()
    }

    private fun testBitmap(): Bitmap =
        Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888).also { createdBitmaps.add(it) }

    private fun buildOcrTextWithPhoneAndKeyword(): Text {
        val lineText = "联系手机 13812345678 秘密代号"
        val box = Rect(40, 400, 900, 460)
        val corners = listOf(
            Point(box.left, box.top),
            Point(box.right, box.top),
            Point(box.right, box.bottom),
            Point(box.left, box.bottom)
        )
        val elem = Text.Element(
            lineText,
            box,
            corners,
            "zh",
            null,
            1.0f,
            0.0f,
            emptyList<Text.Symbol>()
        )
        val line = Text.Line(
            lineText,
            box,
            corners,
            "zh",
            null,
            listOf(elem),
            1.0f,
            0.0f
        )
        val block = Text.TextBlock(
            lineText,
            box,
            corners,
            "zh",
            null,
            listOf(line)
        )
        return Text(lineText, listOf(block))
    }

    @Test
    fun detect_blockingNerTimeoutReturnsPromptlyAndPreservesRegexKeywordFaceAndBarcode() = runBlocking {
        val releaseBlockedNer = CountDownLatch(1)
        val detector = MlKitPrivacyDetector(
            customKeywordsProvider = { listOf("秘密代号") }
        ).apply {
            nerSoftTimeoutMs = 150L
            ocrProviderOverride = { buildOcrTextWithPhoneAndKeyword() }
            faceProviderOverride = {
                listOf(
                    RedactionItem(
                        id = "auto_face_1",
                        bounds = RectF(100f, 100f, 220f, 220f),
                        label = "Face",
                        source = RedactionSource.AUTO_VISION,
                        isEnabled = true
                    )
                )
            }
            barcodeProviderOverride = {
                listOf(
                    RedactionItem(
                        id = "auto_code_1",
                        bounds = RectF(700f, 100f, 860f, 260f),
                        label = "QR Code",
                        source = RedactionSource.AUTO_VISION,
                        isEnabled = true
                    )
                )
            }
            nerExtractorOverride = { _, _, _, _ ->
                // Simulate a long blocking native JNI call that ignores coroutine cancellation
                releaseBlockedNer.await(5, TimeUnit.SECONDS)
                listOf(
                    RedactionItem(
                        id = "auto_ner_late",
                        bounds = RectF(40f, 600f, 200f, 650f),
                        label = "Name",
                        source = RedactionSource.AUTO_OCR,
                        isEnabled = true
                    )
                )
            }
        }

        val startMs = System.nanoTime() / 1_000_000L
        val items = try {
            detector.detect(testBitmap())
        } finally {
            releaseBlockedNer.countDown()
        }
        val elapsedMs = System.nanoTime() / 1_000_000L - startMs

        assertTrue(
            "detect() should finish near nerSoftTimeoutMs instead of waiting for 5s blocking NER (took ${elapsedMs}ms)",
            elapsedMs < 1_500L
        )
        val labels = items.map { it.label }.toSet()
        assertTrue("Expected Phone Number preserved, got $labels", "Phone Number" in labels)
        assertTrue("Expected Custom Keyword preserved, got $labels", SensitiveTextRuleEngine.CUSTOM_KEYWORD_LABEL in labels)
        assertTrue("Expected Face preserved, got $labels", "Face" in labels)
        assertTrue("Expected QR Code preserved, got $labels", "QR Code" in labels)
        assertTrue("Timed-out NER item must not appear, got $labels", "Name" !in labels)
    }

    @Test
    fun detect_fastNerMergesWithRegexAndVisionNormally() = runBlocking {
        val detector = MlKitPrivacyDetector(
            customKeywordsProvider = { emptyList() }
        ).apply {
            nerSoftTimeoutMs = 1_000L
            ocrProviderOverride = { buildOcrTextWithPhoneAndKeyword() }
            faceProviderOverride = { emptyList() }
            barcodeProviderOverride = { emptyList() }
            nerExtractorOverride = { _, _, _, deadlineNanos ->
                assertTrue("Expected non-null monotonic deadline", deadlineNanos != null)
                listOf(
                    RedactionItem(
                        id = "auto_ner_1",
                        bounds = RectF(40f, 700f, 220f, 750f),
                        label = "Name",
                        source = RedactionSource.AUTO_OCR,
                        isEnabled = true
                    )
                )
            }
        }

        val items = detector.detect(testBitmap())
        val labels = items.map { it.label }.toSet()
        assertEquals(setOf("Phone Number", "Name"), labels)
    }

    @Test
    fun detect_nerFailureStillReturnsRegexAndVisionItems() = runBlocking {
        val detector = MlKitPrivacyDetector(
            customKeywordsProvider = { emptyList() }
        ).apply {
            nerSoftTimeoutMs = 500L
            ocrProviderOverride = { buildOcrTextWithPhoneAndKeyword() }
            faceProviderOverride = { emptyList() }
            barcodeProviderOverride = { emptyList() }
            nerExtractorOverride = { _, _, _, _ ->
                throw IllegalStateException("Simulated ONNX failure")
            }
        }

        val items = detector.detect(testBitmap())
        assertEquals(listOf("Phone Number"), items.map { it.label })
    }

    @Test
    fun detect_propagatesExternalCancellationWhileNerInFlight() = runBlocking {
        val nerStarted = CountDownLatch(1)
        val releaseNer = CountDownLatch(1)
        val detector = MlKitPrivacyDetector(
            customKeywordsProvider = { emptyList() }
        ).apply {
            nerSoftTimeoutMs = 5_000L
            ocrProviderOverride = { buildOcrTextWithPhoneAndKeyword() }
            faceProviderOverride = { emptyList() }
            barcodeProviderOverride = { emptyList() }
            nerExtractorOverride = { _, _, _, _ ->
                nerStarted.countDown()
                releaseNer.await(5, TimeUnit.SECONDS)
                emptyList()
            }
        }

        val job = async(Dispatchers.Default) {
            detector.detect(testBitmap())
        }
        assertTrue(nerStarted.await(2, TimeUnit.SECONDS))
        delay(20L)
        job.cancel()
        releaseNer.countDown()

        var caughtCancellation = false
        try {
            job.await()
        } catch (_: CancellationException) {
            caughtCancellation = true
        }
        assertTrue("Expected CancellationException to propagate", caughtCancellation)
    }
}
