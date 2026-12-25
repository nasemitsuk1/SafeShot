package com.safeshot.app.capture.longshot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt

data class ScrollSegment(
    val startY: Float,
    val endY: Float,
    val durationMs: Long
) {
    val distancePx: Float get() = abs(startY - endY)
    val velocityPxPerSec: Float get() = if (durationMs > 0L) distancePx * 1000f / durationMs else 0f
}

data class ScrollGesturePlan(
    val swipeX: Float,
    val segments: List<ScrollSegment>,
    val totalDistancePx: Float
)

data class ScrollTargetInfo(
    val bounds: Rect,
    val usedAccessibilityNode: Boolean
)

/**
 * Locates the primary vertically scrollable container in the active window using the Accessibility
 * node tree so controlled drag gestures swipe strictly inside the scrollable viewport (avoiding
 * fixed headers, bottom chat input bars, and nested horizontal carousels).
 */
object ScrollTargetLocator {
    private const val MAX_TRAVERSAL_NODES = 220

    fun findScrollBounds(
        root: AccessibilityNodeInfo?,
        screenW: Int,
        screenH: Int
    ): ScrollTargetInfo {
        val fallback = defaultSafeBounds(screenW, screenH)
        if (root == null || screenW <= 0 || screenH <= 0) {
            return ScrollTargetInfo(fallback, usedAccessibilityNode = false)
        }

        val minWidth = (screenW * 0.45f).roundToInt()
        val minHeight = (screenH * 0.25f).roundToInt()
        var bestRect: Rect? = null
        var bestScore = -1L

        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        var visited = 0

        while (stack.isNotEmpty() && visited < MAX_TRAVERSAL_NODES) {
            val node = stack.removeLast()
            visited++
            try {
                if (!node.isVisibleToUser) continue

                val rect = Rect()
                node.getBoundsInScreen(rect)
                rect.intersect(0, 0, screenW, screenH)

                val w = rect.width()
                val h = rect.height()
                if (w >= minWidth && h >= minHeight && isVerticallyScrollableCandidate(node, w, h)) {
                    // Favor tall, large vertical containers and reward explicit ACTION_SCROLL_DOWN
                    val areaScore = w.toLong() * h.toLong()
                    val verticalBonus = if (h > w) 1.25 else 0.90
                    val explicitDownBonus = if (hasVerticalScrollDownAction(node)) 1.35 else 1.0
                    val score = (areaScore * verticalBonus * explicitDownBonus).toLong()
                    if (score > bestScore) {
                        bestScore = score
                        bestRect = Rect(rect)
                    }
                }

                val childCount = node.childCount
                for (i in 0 until childCount) {
                    val child = node.getChild(i) ?: continue
                    stack.addLast(child)
                }
            } catch (_: Throwable) {
                // Ignore stale accessibility node exceptions during window transitions
            }
        }

        return if (bestRect != null) {
            ScrollTargetInfo(bestRect, usedAccessibilityNode = true)
        } else {
            ScrollTargetInfo(fallback, usedAccessibilityNode = false)
        }
    }

    private fun isVerticallyScrollableCandidate(
        node: AccessibilityNodeInfo,
        width: Int,
        height: Int
    ): Boolean {
        if (hasVerticalScrollDownAction(node)) return true
        if (!node.isScrollable) return false
        val className = node.className?.toString().orEmpty()
        // Skip explicitly horizontal widgets
        if (className.contains("HorizontalScrollView", ignoreCase = true) ||
            className.contains("ViewPager", ignoreCase = true)
        ) {
            return false
        }
        // Check CollectionInfo if present (reject single-row horizontal lists)
        val collection = node.collectionInfo
        if (collection != null && collection.rowCount == 1 && collection.columnCount > 1) {
            return false
        }
        return height >= width * 0.55f
    }

    private fun hasVerticalScrollDownAction(node: AccessibilityNodeInfo): Boolean {
        val actions = node.actionList ?: return false
        return actions.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id }
    }

    private fun defaultSafeBounds(screenW: Int, screenH: Int): Rect {
        return Rect(
            (screenW * 0.08f).roundToInt(),
            (screenH * 0.16f).roundToInt(),
            (screenW * 0.92f).roundToInt(),
            (screenH * 0.84f).roundToInt()
        )
    }
}

/**
 * Dispatches a precision-calibrated ease-out vertical drag followed by a >100ms micro-brake
 * segment so Android's VelocityTracker flushes fling momentum (yielding crisp frames and ~55% overlap).
 */
object ControlledScrollDriver {
    private const val CRUISE_DURATION_MS = 260L
    private const val DECEL_DURATION_MS = 150L
    private const val BRAKE_DURATION_MS = 150L
    private const val BRAKE_MICRO_MOVE_PX = 2f

    fun buildScrollGesturePlan(
        targetBounds: Rect,
        screenW: Int,
        screenH: Int
    ): ScrollGesturePlan? = buildScrollGesturePlan(
        targetLeft = targetBounds.left,
        targetTop = targetBounds.top,
        targetRight = targetBounds.right,
        targetBottom = targetBounds.bottom,
        screenW = screenW,
        screenH = screenH
    )

    fun buildScrollGesturePlan(
        targetLeft: Int,
        targetTop: Int,
        targetRight: Int,
        targetBottom: Int,
        screenW: Int,
        screenH: Int
    ): ScrollGesturePlan? {
        if (screenW <= 0 || screenH <= 0) return null

        // Keep swipe comfortably inside target bounds AND safely clear of system edge bars
        val safeTop = maxOf(targetTop + (screenH * 0.04f).roundToInt(), (screenH * 0.14f).roundToInt())
        val safeBottom = minOf(targetBottom - (screenH * 0.04f).roundToInt(), (screenH * 0.84f).roundToInt())
        val usableH = safeBottom - safeTop
        if (usableH < 160) return null

        // Conservative overlap-preserving distance (~45% scroll, retaining ~55% overlap)
        val dragDistance = (usableH * 0.50f).coerceIn(screenH * 0.28f, screenH * 0.44f)
        val centerY = (safeTop + safeBottom) * 0.5f
        val startY = (centerY + dragDistance * 0.5f).coerceIn(safeTop.toFloat(), safeBottom.toFloat())
        val endY = (centerY - dragDistance * 0.5f).coerceIn(safeTop.toFloat(), safeBottom.toFloat())
        val actualDist = startY - endY
        if (actualDist < 100f) return null

        // Center horizontally inside the scrollable container (avoiding left/right edge back gestures)
        val targetCenterX = (targetLeft + targetRight) * 0.5f
        val swipeX = targetCenterX.coerceIn(screenW * 0.22f, screenW * 0.78f)

        val y1 = startY - actualDist * 0.78f
        val y2 = (endY + BRAKE_MICRO_MOVE_PX).coerceAtMost(y1 - 4f)

        val segments = listOf(
            ScrollSegment(startY = startY, endY = y1, durationMs = CRUISE_DURATION_MS),
            ScrollSegment(startY = y1, endY = y2, durationMs = DECEL_DURATION_MS),
            ScrollSegment(startY = y2, endY = endY, durationMs = BRAKE_DURATION_MS)
        )
        return ScrollGesturePlan(
            swipeX = swipeX,
            segments = segments,
            totalDistancePx = actualDist
        )
    }

    suspend fun performControlledScrollDown(
        service: AccessibilityService,
        targetBounds: Rect,
        screenW: Int,
        screenH: Int
    ): Boolean {
        val plan = buildScrollGesturePlan(targetBounds, screenW, screenH) ?: return false
        var prevStroke: GestureDescription.StrokeDescription? = null

        for ((index, seg) in plan.segments.withIndex()) {
            val willContinue = index < plan.segments.lastIndex
            val path = Path().apply {
                moveTo(plan.swipeX, seg.startY)
                lineTo(plan.swipeX, seg.endY)
            }
            val stroke = if (prevStroke == null) {
                GestureDescription.StrokeDescription(path, 0L, seg.durationMs, willContinue)
            } else {
                prevStroke.continueStroke(path, 0L, seg.durationMs, willContinue)
            }
            val ok = dispatchSingleStroke(service, stroke)
            if (!ok) return false
            prevStroke = stroke
        }
        return true
    }

    private suspend fun dispatchSingleStroke(
        service: AccessibilityService,
        stroke: GestureDescription.StrokeDescription
    ): Boolean = suspendCancellableCoroutine { cont ->
        val desc = GestureDescription.Builder()
            .addStroke(stroke)
            .build()
        val dispatched = try {
            service.dispatchGesture(
                desc,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null
            )
        } catch (_: Throwable) {
            false
        }
        if (!dispatched && cont.isActive) {
            cont.resume(false)
        }
    }
}
