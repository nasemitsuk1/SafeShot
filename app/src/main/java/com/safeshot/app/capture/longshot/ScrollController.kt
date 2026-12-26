package com.safeshot.app.capture.longshot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicInteger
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

data class ScrollDispatchResult(
    val success: Boolean,
    val method: String,
    val cancelledAtSegment: Int? = null,
    val plan: ScrollGesturePlan? = null
)

/**
 * Locates the primary vertically scrollable container in the active window using bounded BFS over
 * the Accessibility node tree so controlled drag gestures swipe strictly inside the visible
 * scrollable viewport (avoiding off-screen containers, fixed headers, bottom bars, and
 * horizontal carousels).
 */
object ScrollTargetLocator {
    private const val LOG_TAG = "SafeShotLongCap"
    private const val MAX_TRAVERSAL_NODES = 800
    private const val MAX_TRAVERSAL_TIME_NS = 12_000_000L

    private enum class CandidateTier {
        NONE,
        SCROLLABLE_FALLBACK,
        EXPLICIT_DOWN
    }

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
        var bestTier1Rect: Rect? = null
        var bestTier1Score = -1L
        var bestTier2Rect: Rect? = null
        var bestTier2Score = -1L

        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.addLast(root)
        var visited = 0
        val startNs = System.nanoTime()

        try {
            while (queue.isNotEmpty() && visited < MAX_TRAVERSAL_NODES) {
                if (visited >= 64 && (visited and 31) == 0 &&
                    System.nanoTime() - startNs > MAX_TRAVERSAL_TIME_NS
                ) {
                    break
                }
                val node = queue.removeFirst()
                visited++
                try {
                    if (!node.isVisibleToUser) continue

                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    val onScreen = rect.intersect(0, 0, screenW, screenH)

                    if (onScreen) {
                        val w = rect.width()
                        val h = rect.height()
                        if (w >= minWidth && h >= minHeight) {
                            when (classifyCandidate(node, w, h)) {
                                CandidateTier.EXPLICIT_DOWN -> {
                                    val score = computeCandidateScore(w, h)
                                    if (score > bestTier1Score) {
                                        bestTier1Score = score
                                        bestTier1Rect = Rect(rect)
                                    }
                                }
                                CandidateTier.SCROLLABLE_FALLBACK -> {
                                    val score = computeCandidateScore(w, h)
                                    if (score > bestTier2Score) {
                                        bestTier2Score = score
                                        bestTier2Rect = Rect(rect)
                                    }
                                }
                                CandidateTier.NONE -> Unit
                            }
                        }
                    }

                    val childCount = node.childCount
                    for (i in 0 until childCount) {
                        val child = node.getChild(i) ?: continue
                        queue.addLast(child)
                    }
                } catch (_: Throwable) {
                    // Ignore stale accessibility node exceptions during window transitions
                } finally {
                    recycleNodeIfNeeded(node, root)
                }
            }
        } finally {
            while (queue.isNotEmpty()) {
                recycleNodeIfNeeded(queue.removeFirst(), root)
            }
        }

        val chosen = bestTier1Rect ?: bestTier2Rect
        val tierLabel = when {
            bestTier1Rect != null -> "tier1_explicit_down"
            bestTier2Rect != null -> "tier2_scrollable"
            else -> "fallback_default"
        }
        safeLogD("ScrollTargetLocator visited=$visited tier=$tierLabel bounds=${chosen ?: fallback}")

        return if (chosen != null) {
            ScrollTargetInfo(chosen, usedAccessibilityNode = true)
        } else {
            ScrollTargetInfo(fallback, usedAccessibilityNode = false)
        }
    }

    private fun computeCandidateScore(width: Int, height: Int): Long {
        val areaScore = width.toLong() * height.toLong()
        val verticalBonus = if (height > width) 1.25 else 0.90
        return (areaScore * verticalBonus).toLong()
    }

    private fun classifyCandidate(
        node: AccessibilityNodeInfo,
        width: Int,
        height: Int
    ): CandidateTier {
        val className = node.className?.toString().orEmpty()
        if (className.contains("HorizontalScrollView", ignoreCase = true) ||
            className.contains("ViewPager", ignoreCase = true)
        ) {
            return CandidateTier.NONE
        }

        val collection = node.collectionInfo
        if (collection != null && collection.rowCount == 1 && collection.columnCount > 1) {
            return CandidateTier.NONE
        }

        val actions = node.actionList.orEmpty()
        var hasScrollDown = false
        var hasScrollUp = false
        var hasScrollLeft = false
        var hasScrollRight = false
        for (action in actions) {
            when (action.id) {
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id -> hasScrollDown = true
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id -> hasScrollUp = true
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id -> hasScrollLeft = true
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id -> hasScrollRight = true
            }
        }

        if ((hasScrollLeft || hasScrollRight) && !hasScrollDown && !hasScrollUp) {
            return CandidateTier.NONE
        }

        if (hasScrollDown) {
            return CandidateTier.EXPLICIT_DOWN
        }

        if (!node.isScrollable) {
            return CandidateTier.NONE
        }

        return if (height >= width * 0.70f) {
            CandidateTier.SCROLLABLE_FALLBACK
        } else {
            CandidateTier.NONE
        }
    }

    private fun recycleNodeIfNeeded(node: AccessibilityNodeInfo, root: AccessibilityNodeInfo) {
        if (node === root) return
        if (Build.VERSION.SDK_INT in 1 until Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                @Suppress("DEPRECATION")
                node.recycle()
            }
        }
    }

    private fun defaultSafeBounds(screenW: Int, screenH: Int): Rect {
        return Rect(
            (screenW * 0.08f).roundToInt(),
            (screenH * 0.16f).roundToInt(),
            (screenW * 0.92f).roundToInt(),
            (screenH * 0.84f).roundToInt()
        )
    }

    private fun safeLogD(msg: String) {
        runCatching { Log.d(LOG_TAG, msg) }
    }
}

/**
 * Dispatches a 2-segment controlled vertical drag + stationary brake hold via `continueStroke` on
 * a dedicated gesture handler thread so Android's `VelocityTracker` (`LSQ2` and `Impulse`)
 * flushes fling momentum to zero while minimizing IPC round-trips.
 */
object ControlledScrollDriver {
    private const val LOG_TAG = "SafeShotLongCap"
    private const val DRAG_DURATION_MS = 300L
    private const val HOLD_BRAKE_DURATION_MS = 140L
    private const val FALLBACK_SINGLE_STROKE_DURATION_MS = 900L
    private const val RELEASE_TAP_DURATION_MS = 1L

    private val nextOverlayExcludeBottomPx = AtomicInteger(0)

    @Volatile
    var lastDispatchResult: ScrollDispatchResult? = null
        private set

    private val gestureHandler: Handler? by lazy {
        runCatching {
            HandlerThread("SafeShotGesture").apply { start() }.let { Handler(it.looper) }
        }.getOrNull()
    }

    fun setNextOverlayExcludeBottomPx(px: Int) {
        lastDispatchResult = null
        nextOverlayExcludeBottomPx.set(px.coerceAtLeast(0))
    }

    fun buildScrollGesturePlan(
        targetBounds: Rect,
        screenW: Int,
        screenH: Int,
        excludeBottomPx: Int = 0
    ): ScrollGesturePlan? = buildScrollGesturePlan(
        targetLeft = targetBounds.left,
        targetTop = targetBounds.top,
        targetRight = targetBounds.right,
        targetBottom = targetBounds.bottom,
        screenW = screenW,
        screenH = screenH,
        excludeBottomPx = excludeBottomPx
    )

    fun buildScrollGesturePlan(
        targetLeft: Int,
        targetTop: Int,
        targetRight: Int,
        targetBottom: Int,
        screenW: Int,
        screenH: Int,
        excludeBottomPx: Int = 0
    ): ScrollGesturePlan? {
        if (screenW <= 0 || screenH <= 0) return null

        val safeTop = maxOf(targetTop + (screenH * 0.04f).roundToInt(), (screenH * 0.14f).roundToInt())
        val baseSafeBottom = minOf(
            targetBottom - (screenH * 0.04f).roundToInt(),
            (screenH * 0.84f).roundToInt()
        )
        val safeBottom = if (excludeBottomPx > 0) {
            val clearedBottom = minOf(baseSafeBottom, screenH - excludeBottomPx)
            if (clearedBottom - safeTop >= 160) clearedBottom else baseSafeBottom
        } else {
            baseSafeBottom
        }

        val usableH = safeBottom - safeTop
        if (usableH < 160) return null

        val dragDistance = (usableH * 0.50f).coerceIn(screenH * 0.28f, screenH * 0.44f)
        val centerY = (safeTop + safeBottom) * 0.5f
        val startY = (centerY + dragDistance * 0.5f).coerceIn(safeTop.toFloat(), safeBottom.toFloat())
        val endY = (centerY - dragDistance * 0.5f).coerceIn(safeTop.toFloat(), safeBottom.toFloat())
        val actualDist = startY - endY
        if (actualDist < 100f) return null

        val targetCenterX = (targetLeft + targetRight) * 0.5f
        val swipeX = targetCenterX.coerceIn(screenW * 0.22f, screenW * 0.78f)

        val segments = listOf(
            ScrollSegment(startY = startY, endY = endY, durationMs = DRAG_DURATION_MS),
            ScrollSegment(startY = endY, endY = endY, durationMs = HOLD_BRAKE_DURATION_MS)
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
        val excludePx = nextOverlayExcludeBottomPx.getAndSet(0)
        return performControlledScrollDownDetailed(
            service = service,
            targetBounds = targetBounds,
            screenW = screenW,
            screenH = screenH,
            excludeBottomPx = excludePx
        ).success
    }

    suspend fun performControlledScrollDown(
        service: AccessibilityService,
        targetBounds: Rect,
        screenW: Int,
        screenH: Int,
        excludeBottomPx: Int
    ): Boolean {
        return performControlledScrollDownDetailed(
            service = service,
            targetBounds = targetBounds,
            screenW = screenW,
            screenH = screenH,
            excludeBottomPx = excludeBottomPx
        ).success
    }

    suspend fun performControlledScrollDownDetailed(
        service: AccessibilityService,
        targetBounds: Rect,
        screenW: Int,
        screenH: Int,
        excludeBottomPx: Int = 0
    ): ScrollDispatchResult {
        val plan = buildScrollGesturePlan(
            targetBounds = targetBounds,
            screenW = screenW,
            screenH = screenH,
            excludeBottomPx = excludeBottomPx
        )
        if (plan == null) {
            val res = ScrollDispatchResult(
                success = false,
                method = "plan_null",
                cancelledAtSegment = null,
                plan = null
            )
            lastDispatchResult = res
            safeLogW("ControlledScrollDriver plan_null bounds=$targetBounds screen=${screenW}x$screenH excludeBottomPx=$excludeBottomPx")
            return res
        }

        var prevStroke: GestureDescription.StrokeDescription? = null
        var openStroke: GestureDescription.StrokeDescription? = null
        var openY = plan.segments.first().startY
        var cancelledAtSegment: Int? = null

        try {
            for ((index, seg) in plan.segments.withIndex()) {
                val willContinue = index < plan.segments.lastIndex
                val path = Path().apply {
                    moveTo(plan.swipeX, seg.startY)
                    if (seg.startY != seg.endY) {
                        lineTo(plan.swipeX, seg.endY)
                    }
                }
                val stroke = if (prevStroke == null) {
                    GestureDescription.StrokeDescription(path, 0L, seg.durationMs, willContinue)
                } else {
                    prevStroke.continueStroke(path, 0L, seg.durationMs, willContinue)
                }

                val outcome = dispatchSingleStroke(
                    service = service,
                    stroke = stroke,
                    onAccepted = {
                        if (willContinue) {
                            openStroke = stroke
                            openY = seg.endY
                        } else {
                            openStroke = null
                        }
                    },
                    onTerminatedBySystem = {
                        openStroke = null
                    }
                )

                if (!outcome) {
                    cancelledAtSegment = index
                    val pending = openStroke
                    if (pending != null) {
                        releaseOpenStroke(service, pending, plan.swipeX, openY)
                        openStroke = null
                    }
                    break
                }

                prevStroke = stroke
            }
        } catch (ce: CancellationException) {
            val pending = openStroke
            if (pending != null) {
                releaseOpenStroke(service, pending, plan.swipeX, openY)
                openStroke = null
            }
            throw ce
        } finally {
            val pending = openStroke
            if (pending != null) {
                releaseOpenStroke(service, pending, plan.swipeX, openY)
                openStroke = null
            }
        }

        if (cancelledAtSegment == null) {
            val res = ScrollDispatchResult(
                success = true,
                method = "2seg_continue_hold",
                cancelledAtSegment = null,
                plan = plan
            )
            lastDispatchResult = res
            safeLogD("ControlledScrollDriver success method=2seg_continue_hold dist=${plan.totalDistancePx} swipeX=${plan.swipeX}")
            return res
        }

        safeLogW("ControlledScrollDriver 2-seg failed at segment=$cancelledAtSegment; trying single_stroke_fallback")

        val fallbackPlan = buildSingleStrokeFallbackPlan(plan, screenH)
        if (fallbackPlan != null) {
            val seg = fallbackPlan.segments.first()
            val fallbackPath = Path().apply {
                moveTo(fallbackPlan.swipeX, seg.startY)
                lineTo(fallbackPlan.swipeX, seg.endY)
            }
            val fallbackStroke = GestureDescription.StrokeDescription(
                fallbackPath,
                0L,
                seg.durationMs,
                false
            )
            val fallbackOk = dispatchSingleStroke(
                service = service,
                stroke = fallbackStroke,
                onAccepted = {},
                onTerminatedBySystem = {}
            )
            if (fallbackOk) {
                val res = ScrollDispatchResult(
                    success = true,
                    method = "single_stroke_fallback",
                    cancelledAtSegment = cancelledAtSegment,
                    plan = fallbackPlan
                )
                lastDispatchResult = res
                safeLogD("ControlledScrollDriver recovered via single_stroke_fallback dist=${fallbackPlan.totalDistancePx}")
                return res
            }
        }

        val failedRes = ScrollDispatchResult(
            success = false,
            method = "failed",
            cancelledAtSegment = cancelledAtSegment,
            plan = plan
        )
        lastDispatchResult = failedRes
        safeLogW("ControlledScrollDriver failed after fallback cancelledAtSegment=$cancelledAtSegment")
        return failedRes
    }

    private fun buildSingleStrokeFallbackPlan(
        primaryPlan: ScrollGesturePlan,
        screenH: Int
    ): ScrollGesturePlan? {
        val primaryStartY = primaryPlan.segments.firstOrNull()?.startY ?: return null
        val primaryEndY = primaryPlan.segments.lastOrNull()?.endY ?: return null
        val centerY = (primaryStartY + primaryEndY) * 0.5f
        val gentleDist = (primaryPlan.totalDistancePx * 0.55f)
            .coerceIn(100f, (screenH * 0.28f).coerceAtLeast(100f))
            .coerceAtMost(primaryPlan.totalDistancePx)
        if (gentleDist < 100f) return null
        val startY = centerY + gentleDist * 0.5f
        val endY = centerY - gentleDist * 0.5f
        return ScrollGesturePlan(
            swipeX = primaryPlan.swipeX,
            segments = listOf(
                ScrollSegment(
                    startY = startY,
                    endY = endY,
                    durationMs = FALLBACK_SINGLE_STROKE_DURATION_MS
                )
            ),
            totalDistancePx = gentleDist
        )
    }

    private fun releaseOpenStroke(
        service: AccessibilityService,
        openStroke: GestureDescription.StrokeDescription,
        x: Float,
        y: Float
    ) {
        runCatching {
            val releasePath = Path().apply { moveTo(x, y) }
            val releaseStroke = openStroke.continueStroke(
                releasePath,
                0L,
                RELEASE_TAP_DURATION_MS,
                false
            )
            val desc = GestureDescription.Builder()
                .addStroke(releaseStroke)
                .build()
            service.dispatchGesture(desc, null, gestureHandler)
        }
    }

    private suspend fun dispatchSingleStroke(
        service: AccessibilityService,
        stroke: GestureDescription.StrokeDescription,
        onAccepted: () -> Unit,
        onTerminatedBySystem: () -> Unit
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
                        onTerminatedBySystem()
                        if (cont.isActive) cont.resume(false)
                    }
                },
                gestureHandler
            )
        } catch (_: Throwable) {
            false
        }
        if (dispatched) {
            onAccepted()
        } else if (cont.isActive) {
            cont.resume(false)
        }
    }

    private fun safeLogD(msg: String) {
        runCatching { Log.d(LOG_TAG, msg) }
    }

    private fun safeLogW(msg: String) {
        runCatching { Log.w(LOG_TAG, msg) }
    }
}
