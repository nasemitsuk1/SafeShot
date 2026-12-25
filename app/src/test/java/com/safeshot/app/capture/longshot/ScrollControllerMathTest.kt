package com.safeshot.app.capture.longshot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrollControllerMathTest {

    @Test
    fun buildScrollGesturePlan_producesEaseOutAndMicroBrakeSegments() {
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

        assertEquals(3, nonNullPlan.segments.size)
        val seg0 = nonNullPlan.segments[0]
        val seg1 = nonNullPlan.segments[1]
        val seg2 = nonNullPlan.segments[2]

        // Contiguous upward swipe coordinates
        assertTrue(seg0.startY > seg0.endY)
        assertEquals(seg0.endY, seg1.startY, 1e-3f)
        assertTrue(seg1.startY > seg1.endY)
        assertEquals(seg1.endY, seg2.startY, 1e-3f)
        assertTrue(seg2.startY > seg2.endY)

        // Conservative distance keeping ~55% overlap
        assertTrue(
            "Expected totalDistancePx (${nonNullPlan.totalDistancePx}) in [28%, 44%] of 2340",
            nonNullPlan.totalDistancePx in (2340f * 0.28f)..(2340f * 0.44f)
        )

        // Strictly decreasing velocity across cruise -> decel -> micro-brake
        assertTrue(
            "Expected cruise (${seg0.velocityPxPerSec}) > decel (${seg1.velocityPxPerSec})",
            seg0.velocityPxPerSec > seg1.velocityPxPerSec
        )
        assertTrue(
            "Expected decel (${seg1.velocityPxPerSec}) > brake (${seg2.velocityPxPerSec})",
            seg1.velocityPxPerSec > seg2.velocityPxPerSec
        )

        // Brake exceeds Android VelocityTracker's 100ms window and moves gently below fling threshold
        assertTrue("Expected brake duration >= 140ms, got ${seg2.durationMs}", seg2.durationMs >= 140L)
        assertTrue("Expected non-zero brake distance >= 1px, got ${seg2.distancePx}", seg2.distancePx >= 1f)
        assertTrue("Expected brake velocity <= 25 px/s, got ${seg2.velocityPxPerSec}", seg2.velocityPxPerSec <= 25f)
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
