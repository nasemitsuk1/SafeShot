package com.safeshot.app.capture.longshot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrollControllerMathTest {

    @Test
    fun buildScrollGesturePlan_producesDragAndZeroVelocityStationaryHoldSegments() {
        val plan = ControlledScrollDriver.buildScrollGesturePlan(
            targetLeft = 0,
            targetTop = 180,
            targetRight = 1080,
            targetBottom = 2180,
            screenW = 1080,
            screenH = 2340
        )
        assertNotNull(plan)
        val nonNullPlan = plan!!

        assertEquals(2, nonNullPlan.segments.size)
        val dragSeg = nonNullPlan.segments[0]
        val holdSeg = nonNullPlan.segments[1]

        // Segment 0: upward drag covering totalDistancePx
        assertTrue(dragSeg.startY > dragSeg.endY)
        assertEquals(nonNullPlan.totalDistancePx, dragSeg.distancePx, 1e-3f)
        assertTrue("Expected drag velocity > 0, got ${dragSeg.velocityPxPerSec}", dragSeg.velocityPxPerSec > 0f)

        // Segment 1: stationary hold at endY for >= 120ms so LSQ2 and Impulse both flush to zero
        assertEquals(dragSeg.endY, holdSeg.startY, 1e-3f)
        assertEquals(holdSeg.startY, holdSeg.endY, 1e-3f)
        assertEquals(0f, holdSeg.distancePx, 1e-3f)
        assertEquals(0f, holdSeg.velocityPxPerSec, 1e-3f)
        assertTrue("Expected stationary hold duration >= 120ms, got ${holdSeg.durationMs}", holdSeg.durationMs >= 120L)

        // Conservative distance keeping ~55% overlap
        assertTrue(
            "Expected totalDistancePx (${nonNullPlan.totalDistancePx}) in [28%, 44%] of 2340",
            nonNullPlan.totalDistancePx in (2340f * 0.28f)..(2340f * 0.44f)
        )
    }

    @Test
    fun buildScrollGesturePlan_respectsExcludeBottomPxOverlayClearance() {
        val screenW = 1080
        val screenH = 2340
        val excludeBottomPx = 520 // leaves top [0..1820] clear of bottom overlay

        val plan = ControlledScrollDriver.buildScrollGesturePlan(
            targetLeft = 0,
            targetTop = 800,
            targetRight = screenW,
            targetBottom = 2250,
            screenW = screenW,
            screenH = screenH,
            excludeBottomPx = excludeBottomPx
        )
        assertNotNull(plan)
        val nonNullPlan = plan!!
        val startY = nonNullPlan.segments.first().startY
        val endY = nonNullPlan.segments.last().endY
        assertTrue(
            "Expected startY ($startY) <= screenH - excludeBottomPx (${screenH - excludeBottomPx})",
            startY <= (screenH - excludeBottomPx).toFloat()
        )
        assertTrue("Expected startY > endY", startY > endY)
    }

    @Test
    fun buildScrollGesturePlan_fallsBackGracefullyWhenOverlayExclusionWouldShrinkBelowMinimumUsableHeight() {
        val screenW = 1080
        val screenH = 2340
        // targetTop=1700 -> safeTop=1794; excludeBottomPx=520 would cap bottom at 1820 (usableH=26 < 160),
        // so driver must fall back to baseSafeBottom (1966 -> usableH=172) rather than returning null.
        val plan = ControlledScrollDriver.buildScrollGesturePlan(
            targetLeft = 0,
            targetTop = 1700,
            targetRight = screenW,
            targetBottom = 2300,
            screenW = screenW,
            screenH = screenH,
            excludeBottomPx = 520
        )
        assertNotNull(plan)
        assertTrue(plan!!.totalDistancePx >= 100f)
    }

    @Test
    fun buildScrollGesturePlan_returnsNullForTinyUnscrollableBounds() {
        val plan = ControlledScrollDriver.buildScrollGesturePlan(
            targetLeft = 0,
            targetTop = 900,
            targetRight = 1080,
            targetBottom = 1000,
            screenW = 1080,
            screenH = 2340
        )
        assertNull(plan)
    }
}
