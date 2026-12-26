package com.safeshot.app.capture.longshot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class LongStitchAlgorithmTest {

    /**
     * Generates a realistic synthetic long chat document (mostly flat light background with
     * distinct alternating chat bubbles, text bars, and avatars) so flat-band ambiguity is tested.
     */
    private fun buildSyntheticLongDocument(width: Int, totalHeight: Int, seed: Int = 42): ByteArray {
        val rng = Random(seed)
        val doc = ByteArray(width * totalHeight) { 244.toByte() } // light chat background

        var y = 10
        var bubbleIdx = 0
        while (y + 38 < totalHeight) {
            val isIncoming = bubbleIdx % 2 == 0
            val bubbleH = 26 + rng.nextInt(18)
            val left = if (isIncoming) 8 else width / 3 + rng.nextInt(16)
            val right = if (isIncoming) width * 2 / 3 + rng.nextInt(24) else width - 8
            val fill = if (isIncoming) 255 else (110 + (bubbleIdx * 17) % 60)

            for (row in y until minOf(totalHeight, y + bubbleH)) {
                val base = row * width
                for (x in left until minOf(width, right)) {
                    doc[base + x] = fill.toByte()
                }
                // Simulate horizontal text strokes inside bubble with unique per-bubble pattern
                if ((row - y) % 7 in 2..4) {
                    val textEnd = minOf(right - 4, left + 14 + ((bubbleIdx * 13 + row * 5) % maxOf(10, (right - left - 18))))
                    val ink = if (isIncoming) 32 else 248
                    for (x in (left + 6) until textEnd) {
                        if ((x + bubbleIdx * 3 + row) % 4 != 0) {
                            doc[base + x] = ink.toByte()
                        }
                    }
                }
            }
            // Leave realistic blank whitespace gap between messages
            y += bubbleH + 14 + rng.nextInt(16)
            bubbleIdx++
        }
        return doc
    }

    private fun renderViewportFrame(
        doc: ByteArray,
        width: Int,
        frameHeight: Int,
        fixedTop: Int,
        fixedBottom: Int,
        scrollOffset: Int,
        statusClockJitter: Boolean = false
    ): GrayFrame {
        val out = ByteArray(width * frameHeight)
        val contentH = frameHeight - fixedTop - fixedBottom

        // Fixed top bar (status bar + app title bar)
        for (y in 0 until fixedTop) {
            val base = y * width
            val tone = if (y < 16) 220 else 235
            for (x in 0 until width) {
                var v = tone
                if (y in 18..28 && x in 20..70) v = 40 // fixed header title
                if (statusClockJitter && y in 4..10 && x in 4..10) {
                    // Simulate status bar minute tick changing a few pixels
                    v = (40 + (scrollOffset % 120))
                }
                out[base + x] = v.toByte()
            }
        }

        // Scrollable content window
        for (r in 0 until contentH) {
            val srcY = scrollOffset + r
            val dstBase = (fixedTop + r) * width
            val srcBase = srcY * width
            System.arraycopy(doc, srcBase, out, dstBase, width)
        }

        // Fixed bottom bar (chat input box + nav bar)
        for (y in (frameHeight - fixedBottom) until frameHeight) {
            val base = y * width
            for (x in 0 until width) {
                out[base + x] = if (x in 12..(width - 20) && y < frameHeight - 12) 250.toByte() else 210.toByte()
            }
        }

        return GrayFrame(width = width, height = frameHeight, luma = out)
    }

    @Test
    fun alignFrames_recoversExactShiftAndStripsFixedChrome() {
        val w = 128
        val h = 600
        val fixedTop = 64
        val fixedBottom = 72
        val trueShift = 228
        val doc = buildSyntheticLongDocument(w, totalHeight = 2000)

        val prev = renderViewportFrame(doc, w, h, fixedTop, fixedBottom, scrollOffset = 0, statusClockJitter = true)
        val curr = renderViewportFrame(doc, w, h, fixedTop, fixedBottom, scrollOffset = trueShift, statusClockJitter = true)

        val decision = LongStitchAlgorithm.alignFrames(prev, curr)
        assertTrue("Expected Aligned, got $decision", decision is StitchDecision.Aligned)
        val aligned = decision as StitchDecision.Aligned
        assertTrue(
            "Expected shift near $trueShift, got ${aligned.shiftRows}",
            abs(aligned.shiftRows - trueShift) <= 1
        )
        assertTrue("Expected fixedTop >= $fixedTop, got ${aligned.fixedTopRows}", aligned.fixedTopRows >= fixedTop - 2)
        assertTrue("Expected fixedBottom >= $fixedBottom, got ${aligned.fixedBottomRows}", aligned.fixedBottomRows >= fixedBottom - 2)
        assertTrue("Expected low MAE, got ${aligned.mae}", aligned.mae < 3.0f)
    }

    @Test
    fun alignFrames_detectsReachedBottomWhenNoMovement() {
        val w = 128
        val h = 500
        val doc = buildSyntheticLongDocument(w, totalHeight = 1200)
        val prev = renderViewportFrame(doc, w, h, fixedTop = 50, fixedBottom = 60, scrollOffset = 300)
        val curr = renderViewportFrame(doc, w, h, fixedTop = 50, fixedBottom = 60, scrollOffset = 300, statusClockJitter = true)

        val decision = LongStitchAlgorithm.alignFrames(prev, curr)
        assertTrue("Expected ReachedBottom, got $decision", decision is StitchDecision.ReachedBottom)
    }

    @Test
    fun alignFrames_rejectsUnrelatedAbruptPageJump() {
        val w = 128
        val h = 500
        val docA = buildSyntheticLongDocument(w, totalHeight = 1000, seed = 1)
        val docB = buildSyntheticLongDocument(w, totalHeight = 1000, seed = 999)
        // Invert docB brightness to mimic switching from a light screen to a completely different dark screen
        for (i in docB.indices) {
            docB[i] = (255 - (docB[i].toInt() and 0xFF)).toByte()
        }

        val prev = renderViewportFrame(docA, w, h, fixedTop = 48, fixedBottom = 48, scrollOffset = 0)
        val curr = renderViewportFrame(docB, w, h, fixedTop = 48, fixedBottom = 48, scrollOffset = 180)

        val decision = LongStitchAlgorithm.alignFrames(prev, curr)
        assertTrue("Expected Mismatch, got $decision", decision is StitchDecision.Mismatch)
    }

    @Test
    fun alignFrames_handlesMultiStepChainedScrollsAccurately() {
        val w = 128
        val h = 640
        val fixedTop = 56
        val fixedBottom = 64
        val doc = buildSyntheticLongDocument(w, totalHeight = 3200, seed = 7)
        val shifts = listOf(210, 245, 195, 260)

        var offset = 0
        var prev = renderViewportFrame(doc, w, h, fixedTop, fixedBottom, scrollOffset = offset)
        for (expectedShift in shifts) {
            offset += expectedShift
            val curr = renderViewportFrame(doc, w, h, fixedTop, fixedBottom, scrollOffset = offset)
            val decision = LongStitchAlgorithm.alignFrames(prev, curr)
            assertTrue("Step shift=$expectedShift failed: $decision", decision is StitchDecision.Aligned)
            val aligned = decision as StitchDecision.Aligned
            assertEquals("Shift mismatch at offset=$offset", expectedShift.toDouble(), aligned.shiftRows.toDouble(), 1.5)
            prev = curr
        }
    }

    private fun buildDarkArticleDocument(width: Int, totalHeight: Int, seed: Int = 101): ByteArray {
        val rng = Random(seed)
        val doc = ByteArray(width * totalHeight) { 10.toByte() } // OLED dark background
        var y = 12
        var lineIdx = 0
        while (y + 12 < totalHeight) {
            val lineH = 4
            val left = 10 + (lineIdx % 3) * 2
            val right = width - 12 - rng.nextInt(32)
            for (row in y until minOf(totalHeight, y + lineH)) {
                val base = row * width
                for (x in left until right) {
                    if ((x + lineIdx * 5 + row) % 5 != 0) {
                        doc[base + x] = 240.toByte()
                    }
                }
            }
            val paragraphBreak = if (lineIdx % 6 == 5) 14 else 6
            y += lineH + paragraphBreak
            lineIdx++
        }
        return doc
    }

    private fun renderDarkViewportFrame(
        doc: ByteArray,
        width: Int,
        frameHeight: Int,
        fixedTop: Int,
        fixedBottom: Int,
        scrollOffset: Int,
        disappearingOverlayRange: IntRange? = null,
        floatingBackButton: Boolean = false
    ): GrayFrame {
        val out = ByteArray(width * frameHeight)
        val contentH = frameHeight - fixedTop - fixedBottom

        // Fixed dark top status/header bar
        for (y in 0 until fixedTop) {
            val base = y * width
            for (x in 0 until width) {
                out[base + x] = if (y in 8..16 && x in 24..64) 220.toByte() else 14.toByte()
            }
        }

        // Scrollable dark article body
        for (r in 0 until contentH) {
            val dstBase = (fixedTop + r) * width
            val srcBase = (scrollOffset + r) * width
            System.arraycopy(doc, srcBase, out, dstBase, width)
        }

        // Optional static floating top-left back icon overlapping the scrollable area
        if (floatingBackButton) {
            for (y in (fixedTop + 4) until minOf(frameHeight - fixedBottom, fixedTop + 20)) {
                val base = y * width
                for (x in 6 until 22) {
                    out[base + x] = if (x in 10..18 && y in (fixedTop + 9)..(fixedTop + 15)) 235.toByte() else 28.toByte()
                }
            }
        }

        // Optional disappearing high-contrast card/pill present only in `prev`
        if (disappearingOverlayRange != null) {
            for (y in disappearingOverlayRange) {
                if (y !in fixedTop until (frameHeight - fixedBottom)) continue
                val base = y * width
                for (x in 10 until (width - 10)) {
                    val isInnerText = (y - disappearingOverlayRange.first) in 8..16 && x in 22 until (width - 24)
                    out[base + x] = if (isInnerText && x % 3 != 0) 24.toByte() else 242.toByte()
                }
            }
        }

        // Fixed dark bottom bar
        for (y in (frameHeight - fixedBottom) until frameHeight) {
            val base = y * width
            for (x in 0 until width) {
                out[base + x] = if (y in (frameHeight - 24)..(frameHeight - 16) && x in 20..(width - 20)) {
                    180.toByte()
                } else {
                    18.toByte()
                }
            }
        }

        return GrayFrame(width = width, height = frameHeight, luma = out)
    }

    @Test
    fun alignFrames_handlesDisappearingBottomOverlayAndRaisesSeam() {
        val w = 128
        val h = 600
        val fixedTop = 52
        val fixedBottom = 42
        val trueShift = 185
        val overlayTopRow = h - fixedBottom - 70 // bottom ~11.7% above fixedBottom
        val doc = buildDarkArticleDocument(w, totalHeight = 2000, seed = 101)

        val prev = renderDarkViewportFrame(
            doc = doc,
            width = w,
            frameHeight = h,
            fixedTop = fixedTop,
            fixedBottom = fixedBottom,
            scrollOffset = 0,
            disappearingOverlayRange = overlayTopRow until (h - fixedBottom),
            floatingBackButton = true
        )
        val curr = renderDarkViewportFrame(
            doc = doc,
            width = w,
            frameHeight = h,
            fixedTop = fixedTop,
            fixedBottom = fixedBottom,
            scrollOffset = trueShift,
            disappearingOverlayRange = null,
            floatingBackButton = true
        )

        val decision = LongStitchAlgorithm.alignFrames(prev, curr)
        assertTrue("Expected Aligned despite disappearing overlay, got $decision", decision is StitchDecision.Aligned)
        val aligned = decision as StitchDecision.Aligned
        assertTrue("Expected shift near $trueShift, got ${aligned.shiftRows}", abs(aligned.shiftRows - trueShift) <= 2)
        assertTrue(
            "Expected seam (${aligned.seamRowInPrev}) placed at or above disappearing overlay ($overlayTopRow)",
            aligned.seamRowInPrev in (fixedTop + aligned.shiftRows + 1)..overlayTopRow
        )
    }

    @Test
    fun alignFrames_handlesFloatingPillWithGapBelowAndRaisesSeamAbovePill() {
        val w = 128
        val h = 600
        val fixedTop = 50
        val fixedBottom = 48
        val trueShift = 180
        val pillTop = (h * 0.76f).toInt() // 456
        val pillBottom = (h * 0.84f).toInt() // 504 (leaving clean rows 504..552 below it)
        val doc = buildDarkArticleDocument(w, totalHeight = 2000, seed = 202)

        val prev = renderDarkViewportFrame(
            doc = doc,
            width = w,
            frameHeight = h,
            fixedTop = fixedTop,
            fixedBottom = fixedBottom,
            scrollOffset = 0,
            disappearingOverlayRange = pillTop until pillBottom
        )
        val curr = renderDarkViewportFrame(
            doc = doc,
            width = w,
            frameHeight = h,
            fixedTop = fixedTop,
            fixedBottom = fixedBottom,
            scrollOffset = trueShift,
            disappearingOverlayRange = null
        )

        val decision = LongStitchAlgorithm.alignFrames(prev, curr)
        assertTrue("Expected Aligned despite floating pill, got $decision", decision is StitchDecision.Aligned)
        val aligned = decision as StitchDecision.Aligned
        assertTrue("Expected shift near $trueShift, got ${aligned.shiftRows}", abs(aligned.shiftRows - trueShift) <= 2)
        assertTrue(
            "Expected seam (${aligned.seamRowInPrev}) raised above floating pill ($pillTop), not fooled by clean gap below",
            aligned.seamRowInPrev in (fixedTop + aligned.shiftRows + 1)..pillTop
        )
    }

    @Test
    fun alignFrames_rejectsUnrelatedDarkModePageJump() {
        val w = 128
        val h = 600
        val docA = buildDarkArticleDocument(w, totalHeight = 1400, seed = 101)
        val docB = buildDarkArticleDocument(w, totalHeight = 1400, seed = 777)

        val prev = renderDarkViewportFrame(docA, w, h, fixedTop = 48, fixedBottom = 48, scrollOffset = 0)
        val curr = renderDarkViewportFrame(docB, w, h, fixedTop = 48, fixedBottom = 48, scrollOffset = 180)

        val decision = LongStitchAlgorithm.alignFrames(prev, curr)
        assertTrue("Expected Mismatch for unrelated dark-mode pages, got $decision", decision is StitchDecision.Mismatch)
    }

    @Test
    fun isSameViewport_distinguishesStaticScreenFromScrolledScreen() {
        val w = 128
        val h = 600
        val doc = buildSyntheticLongDocument(w, totalHeight = 1600, seed = 33)
        val prev = renderViewportFrame(doc, w, h, fixedTop = 50, fixedBottom = 50, scrollOffset = 120)
        val sameWithClockJitter = renderViewportFrame(
            doc, w, h, fixedTop = 50, fixedBottom = 50, scrollOffset = 120, statusClockJitter = true
        )
        val scrolled = renderViewportFrame(doc, w, h, fixedTop = 50, fixedBottom = 50, scrollOffset = 300)

        assertTrue(LongStitchAlgorithm.isSameViewport(prev, sameWithClockJitter))
        assertFalse(LongStitchAlgorithm.isSameViewport(prev, scrolled))
    }

    @Test
    fun alignFrames_detectsReachedBottomDespiteAnimatedBannerAtBottom() {
        val w = 128
        val h = 600
        val fixedTop = 50
        val fixedBottom = 50
        val doc = buildSyntheticLongDocument(w, totalHeight = 1600, seed = 42)
        val prev = renderViewportFrame(doc, w, h, fixedTop, fixedBottom, scrollOffset = 300)
        val curr = renderViewportFrame(doc, w, h, fixedTop, fixedBottom, scrollOffset = 300)

        // Simulate an animated ad banner / overscroll effect occupying ~12% of content area
        for (y in 480 until 540) {
            val base = y * w
            for (x in 8 until (w - 8)) {
                curr.luma[base + x] = (255 - (curr.luma[base + x].toInt() and 0xFF)).toByte()
            }
        }

        val decision = LongStitchAlgorithm.alignFrames(prev, curr)
        assertTrue("Expected ReachedBottom despite animated banner, got $decision", decision is StitchDecision.ReachedBottom)
    }

    @Test
    fun alignFrames_alignsAcrossGlobalBrightnessShiftViaZnccFallback() {
        val w = 128
        val h = 600
        val fixedTop = 50
        val fixedBottom = 50
        val trueShift = 200
        val doc = buildSyntheticLongDocument(w, totalHeight = 1600, seed = 17)
        val prev = renderViewportFrame(doc, w, h, fixedTop, fixedBottom, scrollOffset = 0)
        val curr = renderViewportFrame(doc, w, h, fixedTop, fixedBottom, scrollOffset = trueShift)

        // Apply -28 luma brightness dimming across curr's scrollable region (> MAX_ALLOWED_MAE=14.5)
        for (y in fixedTop until (h - fixedBottom)) {
            val base = y * w
            for (x in 0 until w) {
                val orig = curr.luma[base + x].toInt() and 0xFF
                curr.luma[base + x] = (orig - 28).coerceIn(0, 255).toByte()
            }
        }

        val decision = LongStitchAlgorithm.alignFrames(prev, curr)
        assertTrue("Expected Aligned via ZNCC brightness fallback, got $decision", decision is StitchDecision.Aligned)
        val aligned = decision as StitchDecision.Aligned
        assertTrue("Expected shift near $trueShift, got ${aligned.shiftRows}", abs(aligned.shiftRows - trueShift) <= 1)
        assertTrue("Expected usedZnccFallback=true in diagnostics", aligned.diagnostics?.usedZnccFallback == true)
    }

    @Test
    fun alignFrames_rejectsSparseTextWrongShiftLoophole() {
        val w = 128
        val h = 600
        val fixedTop = 48
        val fixedBottom = 48
        val prevLuma = ByteArray(w * h) { 245.toByte() }
        val currLuma = ByteArray(w * h) { 245.toByte() }

        // Fixed top/bottom chrome
        for (y in 0 until fixedTop) {
            val base = y * w
            for (x in 16..56) prevLuma[base + x] = 40.toByte()
            for (x in 16..56) currLuma[base + x] = 40.toByte()
        }
        for (y in (h - fixedBottom) until h) {
            val base = y * w
            for (x in 20..100) prevLuma[base + x] = 200.toByte()
            for (x in 20..100) currLuma[base + x] = 200.toByte()
        }

        // 7 subtle matching dotted rows at shift=200 (would pass post-trim minKeptTextured=6 loophole)
        for (r in 0 until 7) {
            val py = 300 + r
            val cy = 100 + r
            for (x in 16 until 112 step 2) {
                prevLuma[py * w + x] = 210.toByte()
                currLuma[cy * w + x] = 210.toByte()
            }
        }
        // 18 completely mismatched dark text bars in prev[350..386) vs curr[150..186)
        for (r in 0 until 18) {
            val py = 350 + r * 2
            val cy = 150 + r * 2
            for (x in 10 until 70) prevLuma[py * w + x] = 20.toByte()
            for (x in 55 until 118) currLuma[cy * w + x] = 20.toByte()
        }

        val prev = GrayFrame(w, h, prevLuma)
        val curr = GrayFrame(w, h, currLuma)
        val decision = LongStitchAlgorithm.alignFrames(prev, curr)
        assertTrue("Expected Mismatch when majority of textured rows fail to align, got $decision", decision is StitchDecision.Mismatch)
    }

    @Test
    fun alignFrames_handlesLarge89PercentScrollShift() {
        val w = 128
        val h = 600
        val fixedTop = 48
        val fixedBottom = 48
        val trueShift = 448 // 88.9% of contentH=504 (exceeds previous 86% limit)
        val doc = buildDarkArticleDocument(w, totalHeight = 1600, seed = 88)

        val prev = renderDarkViewportFrame(doc, w, h, fixedTop, fixedBottom, scrollOffset = 0)
        val curr = renderDarkViewportFrame(doc, w, h, fixedTop, fixedBottom, scrollOffset = trueShift)

        val decision = LongStitchAlgorithm.alignFrames(prev, curr)
        assertTrue("Expected Aligned at 88.9% shift, got $decision", decision is StitchDecision.Aligned)
        val aligned = decision as StitchDecision.Aligned
        assertTrue("Expected shift near $trueShift, got ${aligned.shiftRows}", abs(aligned.shiftRows - trueShift) <= 1)
    }

    @Test
    fun isSameViewport_detectsScrollOnSparseTextScreen() {
        val w = 128
        val h = 600
        val prevLuma = ByteArray(w * h) { 250.toByte() }
        val currLuma = ByteArray(w * h) { 250.toByte() }

        // Single sparse text block (~3.3% of viewport pixels) that scrolled up by 120 rows
        for (y in 260 until 276) {
            val base = y * w
            for (x in 20 until 80) {
                if (x % 3 != 0) prevLuma[base + x] = 100.toByte()
            }
        }
        for (y in 140 until 156) {
            val base = y * w
            for (x in 20 until 80) {
                if (x % 3 != 0) currLuma[base + x] = 100.toByte()
            }
        }

        val prev = GrayFrame(w, h, prevLuma)
        val curr = GrayFrame(w, h, currLuma)
        assertFalse("Sparse text scroll must not falsely match isSameViewport()", LongStitchAlgorithm.isSameViewport(prev, curr))
    }
}
