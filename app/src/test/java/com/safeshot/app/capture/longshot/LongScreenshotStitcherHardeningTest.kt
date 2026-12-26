package com.safeshot.app.capture.longshot

import android.graphics.Bitmap
import android.graphics.Color
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LongScreenshotStitcherHardeningTest {

    private val createdBitmaps = mutableListOf<Bitmap>()

    @After
    fun tearDown() {
        createdBitmaps.forEach { if (!it.isRecycled) it.recycle() }
        createdBitmaps.clear()
    }

    private fun track(bitmap: Bitmap): Bitmap {
        createdBitmaps.add(bitmap)
        return bitmap
    }

    @Test
    fun qhdThinText_extractGrayFrameAndFullResRefinement_achievesExactPixelAlignment() {
        val w = 1440
        val h = 3120
        val fixedTop = 180
        val fixedBottom = 180
        val trueShiftPx = 1000 // Not a multiple of yScale=2.6f (1000 / 2.6 = 384.615 rows)

        val rng = Random(3120)
        val docH = 4400
        val doc = IntArray(w * docH) { Color.rgb(248, 248, 248) }
        var y = 20
        var lineIdx = 0
        while (y + 12 < docH) {
            // Render crisp 3px-tall thin dark strokes with unique per-line horizontal patterns
            val segStart = 90 + (lineIdx * 43) % 240
            val segEnd = (w - 140 - rng.nextInt(220)).coerceAtLeast(segStart + 320)
            for (dy in 0 until 3) {
                val base = (y + dy) * w
                for (x in segStart until segEnd) {
                    if (((x + lineIdx * 17) / 14) % 2 == 0) {
                        doc[base + x] = Color.rgb(18, 20, 24)
                    }
                }
            }
            y += if (lineIdx % 5 == 4) 44 else 24
            lineIdx++
        }

        val header = IntArray(w * fixedTop) { Color.rgb(232, 236, 242) }
        for (ry in 60..95) {
            val base = ry * w
            for (x in 120..520) header[base + x] = Color.rgb(25, 30, 40)
        }
        val footer = IntArray(w * fixedBottom) { Color.rgb(228, 232, 238) }
        for (ry in 50..90) {
            val base = ry * w
            for (x in 220..(w - 220)) footer[base + x] = Color.rgb(40, 45, 55)
        }

        val f1 = track(composeQhdFrame(w, h, header, doc, scrollOffset = 0, footer))
        val f2 = track(composeQhdFrame(w, h, header, doc, scrollOffset = trueShiftPx, footer))

        val stitcher = LongScreenshotStitcher(initialFrame = f1)
        val outcome = stitcher.appendFrame(f2)
        assertTrue("Expected QHD+ thin-text frame to append cleanly, got $outcome", outcome is AppendFrameOutcome.Appended)

        val appended = outcome as AppendFrameOutcome.Appended
        assertEquals(
            "1px local refinement should append exact full-res shiftPx=$trueShiftPx without gray quantization drift",
            trueShiftPx,
            appended.newTile.height
        )
        assertTrue(
            "Expected non-zero fineDeltaPx for non-multiple-of-2.6 shift ($trueShiftPx)",
            (appended.diagnostics?.fineDeltaPx ?: 0) != 0
        )

        val (tiles, footerTile) = stitcher.finalizeTiles()
        tiles.forEach { track(it.bitmap) }
        footerTile?.let { track(it.bitmap) }
        val finalH = tiles.maxOf { it.bottomPx }
        assertEquals(
            "Expected exact finalized height ${h + trueShiftPx}",
            h + trueShiftPx,
            finalH
        )
        assertNotNull("Expected footer tile", footerTile)
        assertTrue(
            "Expected footer >= ${fixedBottom - 4}, got ${footerTile?.height}",
            (footerTile?.height ?: 0) in (fixedBottom - 4)..(fixedBottom + 48)
        )
    }

    @Test
    fun appendFrame_rejectsHeightMismatchAbove1200() {
        val w = 256
        val f1 = track(Bitmap.createBitmap(w, 1400, Bitmap.Config.ARGB_8888))
        val f2 = track(Bitmap.createBitmap(w, 1600, Bitmap.Config.ARGB_8888))

        val stitcher = LongScreenshotStitcher(initialFrame = f1)
        assertFalse("Height change >= 1200 must return false in matchesCurrentViewport", stitcher.matchesCurrentViewport(f2))

        val outcome = stitcher.appendFrame(f2)
        assertTrue("Height change >= 1200 must return Mismatch, got $outcome", outcome is AppendFrameOutcome.Mismatch)
    }

    @Test
    fun appendFrame_doesNotMutateBodyTilesWhenBudgetReachedBottomExitsEarly() {
        val w = 256
        val h = 1000
        val fixedTop = 100
        val fixedBottom = 100
        val header = IntArray(w * fixedTop) { Color.rgb(230, 234, 240) }
        for (ry in 30..50) for (x in 24..100) header[ry * w + x] = Color.rgb(30, 30, 30)
        val footer = IntArray(w * fixedBottom) { Color.rgb(220, 224, 230) }
        for (ry in 30..50) for (x in 40..200) footer[ry * w + x] = Color.rgb(60, 60, 60)

        val rng = Random(77)
        val doc = IntArray(w * 2000) { Color.rgb(248, 248, 248) }
        for (row in 0 until 2000) {
            if (row % 20 in 4..10) {
                val base = row * w
                val left = 20 + (row * 13) % 80
                for (x in left until minOf(w - 20, left + 120)) {
                    if ((x + rng.nextInt(3)) % 2 == 0) doc[base + x] = Color.rgb(25, 25, 25)
                }
            }
        }

        val f1 = track(composeQhdFrame(w, h, header, doc, scrollOffset = 0, footer))
        val f2 = track(composeQhdFrame(w, h, header, doc, scrollOffset = 400, footer))

        // remainingBudget = 1015 - 100 (footerReserve) - 900 (body) = 15 (< 24px min strip)
        val stitcher = LongScreenshotStitcher(initialFrame = f1, maxTotalHeightPx = 1015)
        val outcome = stitcher.appendFrame(f2)
        assertTrue("Expected ReachedBottom when remaining budget < 24px, got $outcome", outcome is AppendFrameOutcome.ReachedBottom)
        assertEquals("Early ReachedBottom must NOT mutate initial body height", h, stitcher.totalBodyHeightPx)

        val (tiles, footerTile) = stitcher.finalizeTiles()
        assertEquals("Early ReachedBottom must keep initial single tile intact", 1, tiles.size)
        assertNull("Early ReachedBottom must not emit footer tile", footerTile)
    }

    private fun composeQhdFrame(
        w: Int,
        h: Int,
        header: IntArray,
        doc: IntArray,
        scrollOffset: Int,
        footer: IntArray
    ): Bitmap {
        val headerH = header.size / w
        val footerH = footer.size / w
        val bodyH = h - headerH - footerH
        val pixels = IntArray(w * h)
        System.arraycopy(header, 0, pixels, 0, headerH * w)
        System.arraycopy(doc, scrollOffset * w, pixels, headerH * w, bodyH * w)
        System.arraycopy(footer, 0, pixels, (h - footerH) * w, footerH * w)
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }
}
