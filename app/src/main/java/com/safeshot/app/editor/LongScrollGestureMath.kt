package com.safeshot.app.editor

import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.min

/**
 * Pure geometry and gesture-arbitration math for normal and long-screenshot canvas interaction.
 */
object LongScrollGestureMath {
    /**
     * In scrollable long-image mode, single-finger strokes must start predominantly horizontal
     * (`|dx| > |dy| * 1.2f`, within ~39.8° of horizontal) to enter manual redaction drawing.
     * Any vertical or steep-diagonal gesture scrolls the long screenshot instead.
     * Once locked into drawing, pulling down/up in the same stroke still expands height across
     * multiple lines or square regions.
     */
    const val HORIZONTAL_DRAW_RATIO = 1.2f
    const val MIN_ZOOM = 1f
    const val MAX_ZOOM = 4f
    private const val LONG_ASPECT_THRESHOLD = 1.12f

    /**
     * Returns true when `(dx, dy)` is clearly horizontal-dominant (`|dx| > |dy| * ratio`)
     * and should lock into manual redaction drawing rather than scrolling.
     */
    fun isHorizontalRedactionStroke(
        dx: Float,
        dy: Float,
        ratio: Float = HORIZONTAL_DRAW_RATIO
    ): Boolean {
        val adx = abs(dx)
        if (adx <= 1e-4f) return false
        return adx > abs(dy) * ratio
    }

    /**
     * Returns true when a scrollable gesture should lock to vertical scrolling
     * (all vertical and steep-diagonal movements outside the horizontal redaction band).
     */
    fun shouldLockToVerticalScroll(
        dx: Float,
        dy: Float,
        horizontalRatio: Float = HORIZONTAL_DRAW_RATIO
    ): Boolean = !isHorizontalRedactionStroke(dx, dy, horizontalRatio)

    /**
     * Determines whether an image should open in fit-width vertical scrolling mode rather than
     * fit-inside centered mode.
     */
    fun isLongAspect(canvasW: Int, canvasH: Int, imgW: Int, imgH: Int): Boolean {
        if (canvasW <= 0 || canvasH <= 0 || imgW <= 0 || imgH <= 0) return false
        val imgAspectH = imgH.toFloat() / imgW.toFloat()
        val canvasAspectH = canvasH.toFloat() / canvasW.toFloat()
        return imgAspectH > canvasAspectH * LONG_ASPECT_THRESHOLD
    }

    data class CanvasViewportTransform(
        val left: Float,
        val top: Float,
        val width: Float,
        val height: Float,
        val scale: Float,
        val baseScale: Float,
        val zoom: Float,
        val panX: Float,
        val scrollY: Float,
        val maxPanX: Float,
        val maxScrollY: Float,
        val isLongImage: Boolean
    ) {
        val canScrollVertically: Boolean
            get() = maxScrollY > 1f

        val canPanHorizontally: Boolean
            get() = maxPanX > 1f

        fun screenToImageX(screenX: Float, imgW: Int): Float {
            return ((screenX - left) / scale).coerceIn(0f, imgW.toFloat())
        }

        fun screenToImageY(screenY: Float, imgH: Int): Float {
            return ((screenY - top) / scale).coerceIn(0f, imgH.toFloat())
        }

        fun imageRectToScreen(r: RectF): RectF {
            return RectF(
                left + r.left * scale,
                top + r.top * scale,
                left + r.right * scale,
                top + r.bottom * scale
            )
        }

        fun containsScreenPoint(screenX: Float, screenY: Float): Boolean {
            return screenX in left..(left + width) && screenY in top..(top + height)
        }
    }

    fun computeViewportTransform(
        canvasW: Int,
        canvasH: Int,
        imgW: Int,
        imgH: Int,
        zoom: Float = 1f,
        panX: Float = 0f,
        scrollY: Float = 0f
    ): CanvasViewportTransform {
        if (canvasW <= 0 || canvasH <= 0 || imgW <= 0 || imgH <= 0) {
            return CanvasViewportTransform(
                left = 0f,
                top = 0f,
                width = 1f,
                height = 1f,
                scale = 1f,
                baseScale = 1f,
                zoom = 1f,
                panX = 0f,
                scrollY = 0f,
                maxPanX = 0f,
                maxScrollY = 0f,
                isLongImage = false
            )
        }

        val longImg = isLongAspect(canvasW, canvasH, imgW, imgH)
        val baseScale = if (longImg) {
            canvasW.toFloat() / imgW.toFloat()
        } else {
            min(canvasW.toFloat() / imgW.toFloat(), canvasH.toFloat() / imgH.toFloat())
        }
        val clampedZoom = zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        val scale = baseScale * clampedZoom
        val drawW = imgW * scale
        val drawH = imgH * scale

        val maxPanX = (drawW - canvasW.toFloat()).coerceAtLeast(0f)
        val maxScrollY = (drawH - canvasH.toFloat()).coerceAtLeast(0f)

        val clampedPanX = if (maxPanX > 0f) panX.coerceIn(0f, maxPanX) else 0f
        val clampedScrollY = if (maxScrollY > 0f) scrollY.coerceIn(0f, maxScrollY) else 0f

        val left = if (maxPanX > 0f) -clampedPanX else (canvasW - drawW) * 0.5f
        val top = if (maxScrollY > 0f) -clampedScrollY else (canvasH - drawH) * 0.5f

        return CanvasViewportTransform(
            left = left,
            top = top,
            width = drawW,
            height = drawH,
            scale = scale,
            baseScale = baseScale,
            zoom = clampedZoom,
            panX = clampedPanX,
            scrollY = clampedScrollY,
            maxPanX = maxPanX,
            maxScrollY = maxScrollY,
            isLongImage = longImg
        )
    }

    data class ZoomPanState(
        val zoom: Float,
        val panX: Float,
        val scrollY: Float
    )

    /**
     * Applies a pinch scale change and pan delta anchored around `centroidX, centroidY` in screen space.
     */
    fun applyPinchZoomPan(
        current: CanvasViewportTransform,
        canvasW: Int,
        canvasH: Int,
        imgW: Int,
        imgH: Int,
        centroidX: Float,
        centroidY: Float,
        zoomFactor: Float,
        panDeltaX: Float,
        panDeltaY: Float
    ): ZoomPanState {
        if (current.scale <= 1e-5f || imgW <= 0 || imgH <= 0) {
            return ZoomPanState(current.zoom, current.panX, current.scrollY)
        }
        val anchorImgX = (centroidX - current.left) / current.scale
        val anchorImgY = (centroidY - current.top) / current.scale

        val nextZoom = (current.zoom * zoomFactor).coerceIn(MIN_ZOOM, MAX_ZOOM)
        val nextScale = current.baseScale * nextZoom
        val nextDrawW = imgW * nextScale
        val nextDrawH = imgH * nextScale
        val nextMaxPanX = (nextDrawW - canvasW.toFloat()).coerceAtLeast(0f)
        val nextMaxScrollY = (nextDrawH - canvasH.toFloat()).coerceAtLeast(0f)

        val desiredLeft = centroidX + panDeltaX - anchorImgX * nextScale
        val desiredTop = centroidY + panDeltaY - anchorImgY * nextScale

        val nextPanX = if (nextMaxPanX > 0f) (-desiredLeft).coerceIn(0f, nextMaxPanX) else 0f
        val nextScrollY = if (nextMaxScrollY > 0f) (-desiredTop).coerceIn(0f, nextMaxScrollY) else 0f
        return ZoomPanState(zoom = nextZoom, panX = nextPanX, scrollY = nextScrollY)
    }
}
