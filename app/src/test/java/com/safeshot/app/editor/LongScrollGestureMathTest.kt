package com.safeshot.app.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class LongScrollGestureMathTest {

    private fun vectorAtAngleFromVertical(angleDeg: Double, length: Float = 100f): Pair<Float, Float> {
        val rad = Math.toRadians(angleDeg)
        val dx = (sin(rad) * length).toFloat()
        val dy = (cos(rad) * length).toFloat()
        return dx to dy
    }

    @Test
    fun verticalScrollCone_allowsStraightAndNaturalThumbArcsWithin25Deg() {
        // Straight up and straight down
        assertTrue(LongScrollGestureMath.isWithinVerticalScrollCone(0f, -100f))
        assertTrue(LongScrollGestureMath.isWithinVerticalScrollCone(0f, 100f))

        // 15° and 24° tilts in all 4 vertical quadrants -> Scroll
        for (angle in listOf(10.0, 18.0, 24.5)) {
            val (dx, dy) = vectorAtAngleFromVertical(angle)
            assertTrue("+$angle deg down", LongScrollGestureMath.isWithinVerticalScrollCone(dx, dy))
            assertTrue("-$angle deg down", LongScrollGestureMath.isWithinVerticalScrollCone(-dx, dy))
            assertTrue("+$angle deg up", LongScrollGestureMath.isWithinVerticalScrollCone(dx, -dy))
            assertTrue("-$angle deg up", LongScrollGestureMath.isWithinVerticalScrollCone(-dx, -dy))
        }
    }

    @Test
    fun verticalScrollCone_releasesDiagonalAndHorizontalStrokesForDrawing() {
        // Horizontal bars
        assertFalse(LongScrollGestureMath.isWithinVerticalScrollCone(100f, 0f))
        assertFalse(LongScrollGestureMath.isWithinVerticalScrollCone(-100f, 8f))

        // 26°, 35°, 45° (avatar/QR diagonal box!), and 65° strokes -> outside cone -> Direct Draw
        for (angle in listOf(26.0, 35.0, 45.0, 65.0)) {
            val (dx, dy) = vectorAtAngleFromVertical(angle)
            assertFalse("+$angle deg should draw", LongScrollGestureMath.isWithinVerticalScrollCone(dx, dy))
            assertFalse("-$angle deg should draw", LongScrollGestureMath.isWithinVerticalScrollCone(-dx, -dy))
        }
    }

    @Test
    fun computeViewportTransform_usesFitWidthForLongImagesAndFitInsideForSingleShots() {
        // Normal single screenshot matching screen ratio (1080x2400 on 1080x2400 canvas)
        val single = LongScrollGestureMath.computeViewportTransform(
            canvasW = 1080,
            canvasH = 2400,
            imgW = 1080,
            imgH = 2400
        )
        assertFalse(single.isLongImage)
        assertFalse(single.canScrollVertically)
        assertEquals(1f, single.scale, 1e-4f)

        // 5-screen long screenshot (1440x15000 on 1080x2400 canvas) -> fit-width & scrollable
        val longT = LongScrollGestureMath.computeViewportTransform(
            canvasW = 1080,
            canvasH = 2400,
            imgW = 1440,
            imgH = 15000
        )
        assertTrue(longT.isLongImage)
        assertTrue(longT.canScrollVertically)
        assertEquals(1080f / 1440f, longT.scale, 1e-4f)
        assertEquals(15000f * (1080f / 1440f) - 2400f, longT.maxScrollY, 1e-2f)
    }

    @Test
    fun applyPinchZoomPan_keepsImagePointAnchoredUnderPinchCentroid() {
        val canvasW = 1080
        val canvasH = 2400
        val imgW = 1080
        val imgH = 10000
        val before = LongScrollGestureMath.computeViewportTransform(
            canvasW = canvasW,
            canvasH = canvasH,
            imgW = imgW,
            imgH = imgH,
            zoom = 1f,
            panX = 0f,
            scrollY = 2500f
        )
        val centroidX = 540f
        val centroidY = 1200f
        val anchorImgX = before.screenToImageX(centroidX, imgW)
        val anchorImgY = before.screenToImageY(centroidY, imgH)

        val nextState = LongScrollGestureMath.applyPinchZoomPan(
            current = before,
            canvasW = canvasW,
            canvasH = canvasH,
            imgW = imgW,
            imgH = imgH,
            centroidX = centroidX,
            centroidY = centroidY,
            zoomFactor = 2.0f,
            panDeltaX = 0f,
            panDeltaY = 0f
        )
        val after = LongScrollGestureMath.computeViewportTransform(
            canvasW = canvasW,
            canvasH = canvasH,
            imgW = imgW,
            imgH = imgH,
            zoom = nextState.zoom,
            panX = nextState.panX,
            scrollY = nextState.scrollY
        )

        assertEquals(anchorImgX, after.screenToImageX(centroidX, imgW), 0.5f)
        assertEquals(anchorImgY, after.screenToImageY(centroidY, imgH), 0.5f)
    }
}
