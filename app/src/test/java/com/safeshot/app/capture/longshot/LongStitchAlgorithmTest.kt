package com.safeshot.app.capture.longshot

import org.junit.Assert.assertEquals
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
}
