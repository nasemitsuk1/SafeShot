package com.safeshot.app.editor

import android.graphics.Bitmap
import android.graphics.RectF
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.safeshot.app.model.EditorDocument
import com.safeshot.app.model.RedactionItem
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private enum class CornerHandle { NW, NE, SW, SE }

private sealed class ActiveGesture {
    data class Resize(
        val itemId: String,
        val handle: CornerHandle,
        val startImagePt: Offset,
        val origBounds: RectF,
        var changed: Boolean = false
    ) : ActiveGesture()

    data class PressItem(
        val itemId: String,
        val wasEnabled: Boolean,
        val startScreenPt: Offset,
        val startImagePt: Offset,
        val origBounds: RectF,
        var dragging: Boolean = false
    ) : ActiveGesture()

    data class DrawManual(
        val startScreenPt: Offset,
        val startImagePt: Offset,
        var currentImagePt: Offset
    ) : ActiveGesture()
}

private data class ViewportTransform(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
    val scale: Float
) {
    fun screenToImage(pt: Offset, imgW: Int, imgH: Int): Offset {
        val ix = ((pt.x - left) / scale).coerceIn(0f, imgW.toFloat())
        val iy = ((pt.y - top) / scale).coerceIn(0f, imgH.toFloat())
        return Offset(ix, iy)
    }

    fun imageRectToScreen(r: RectF): RectF {
        return RectF(
            left + r.left * scale,
            top + r.top * scale,
            left + r.right * scale,
            top + r.bottom * scale
        )
    }

    fun containsScreenPoint(pt: Offset): Boolean {
        return pt.x in left..(left + width) && pt.y in top..(top + height)
    }
}

private fun computeFitTransform(canvasSize: IntSize, imgW: Int, imgH: Int): ViewportTransform {
    if (canvasSize.width <= 0 || canvasSize.height <= 0 || imgW <= 0 || imgH <= 0) {
        return ViewportTransform(0f, 0f, 1f, 1f, 1f)
    }
    val scale = min(
        canvasSize.width.toFloat() / imgW.toFloat(),
        canvasSize.height.toFloat() / imgH.toFloat()
    )
    val drawW = imgW * scale
    val drawH = imgH * scale
    val left = (canvasSize.width - drawW) / 2f
    val top = (canvasSize.height - drawH) / 2f
    return ViewportTransform(left, top, drawW, drawH, scale)
}

/**
 * Layer 2 Lean One UI Editor Canvas:
 * - No zoom/pan, no circle-to-redact, no auto-snap, no horizontal/vertical split.
 * - Unselected active mask: static red+white dual-stroke dashed border + 12% faint red tint.
 * - Selected active mask: animated marching-ants + outward 4-corner resize handles.
 * - Tap (< 8dp) on mask: cancels to faint gray dashed outline; tap again restores.
 * - Drag (>= 8dp) on active mask: nudges block position.
 * - Swipe on empty area: directly creates a slightly wider manual block.
 * - Hold-to-preview: renders 100% opaque FBI sharp-corner #000000 bars + crops status bar.
 */
@Composable
fun EditorCanvas(
    bitmap: Bitmap,
    document: EditorDocument,
    selectedId: String?,
    statusBarHeightPx: Int,
    isPreviewSolid: Boolean,
    onSelectItem: (String?) -> Unit,
    onToggleItem: (String) -> Unit,
    onAddManualItem: (RectF) -> Unit,
    onPreviewBoundsChange: (String, RectF) -> Unit,
    onCommitBoundsChange: () -> Unit,
    modifier: Modifier = Modifier
) {
    val imageBitmap = remember(bitmap) { bitmap.asImageBitmap() }
    val density = LocalDensity.current
    val tapSlopPx = with(density) { 8.dp.toPx() }
    val drawMinSlopPx = with(density) { 10.dp.toPx() }
    val handleHitRadiusPx = with(density) { 22.dp.toPx() }
    val handleVisualOffsetPx = with(density) { 4.dp.toPx() }
    val handleVisualRadiusPx = with(density) { 5.5.dp.toPx() }

    val latestDoc by rememberUpdatedState(document)
    val latestSelectedId by rememberUpdatedState(selectedId)
    val latestPreviewSolid by rememberUpdatedState(isPreviewSolid)

    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    var draftRectImage by remember { mutableStateOf<RectF?>(null) }

    val infiniteTransition = rememberInfiniteTransition(label = "marchingAnts")
    val dashPhase by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 32f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 550, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "dashPhase"
    )

    val imgW = bitmap.width
    val imgH = bitmap.height
    val effectiveStatusBarPx = if (statusBarHeightPx in 1 until (imgH / 3)) statusBarHeightPx else 0

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { canvasSize = it }
            .pointerInput(bitmap, effectiveStatusBarPx) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (latestPreviewSolid) return@awaitEachGesture

                    val transform = computeFitTransform(canvasSize, imgW, imgH)
                    if (!transform.containsScreenPoint(down.position)) return@awaitEachGesture

                    val doc = latestDoc
                    val minImageY = if (doc.cropStatusBar) effectiveStatusBarPx.toFloat() else 0f
                    val startScreenPt = down.position
                    val startImagePt = transform.screenToImage(startScreenPt, imgW, imgH)

                    // 1. Check 4 outward corner handles of currently selected active block
                    var gesture: ActiveGesture? = null
                    val selectedItem = doc.items.firstOrNull { it.id == latestSelectedId && it.isEnabled }
                    if (selectedItem != null) {
                        val sr = transform.imageRectToScreen(selectedItem.bounds)
                        val corners = listOf(
                            CornerHandle.NW to Offset(sr.left - handleVisualOffsetPx, sr.top - handleVisualOffsetPx),
                            CornerHandle.NE to Offset(sr.right + handleVisualOffsetPx, sr.top - handleVisualOffsetPx),
                            CornerHandle.SW to Offset(sr.left - handleVisualOffsetPx, sr.bottom + handleVisualOffsetPx),
                            CornerHandle.SE to Offset(sr.right + handleVisualOffsetPx, sr.bottom + handleVisualOffsetPx)
                        )
                        val hitCorner = corners.minByOrNull { (_, pos) ->
                            hypot(startScreenPt.x - pos.x, startScreenPt.y - pos.y)
                        }
                        if (hitCorner != null &&
                            hypot(startScreenPt.x - hitCorner.second.x, startScreenPt.y - hitCorner.second.y) <= handleHitRadiusPx
                        ) {
                            gesture = ActiveGesture.Resize(
                                itemId = selectedItem.id,
                                handle = hitCorner.first,
                                startImagePt = startImagePt,
                                origBounds = RectF(selectedItem.bounds)
                            )
                        }
                    }

                    // 2. Check hit on any existing redaction block (top-most first)
                    if (gesture == null) {
                        val hitItem = doc.items.asReversed().firstOrNull { item ->
                            val sr = transform.imageRectToScreen(item.bounds)
                            startScreenPt.x in (sr.left - 8f)..(sr.right + 8f) &&
                                startScreenPt.y in (sr.top - 8f)..(sr.bottom + 8f)
                        }
                        if (hitItem != null) {
                            gesture = ActiveGesture.PressItem(
                                itemId = hitItem.id,
                                wasEnabled = hitItem.isEnabled,
                                startScreenPt = startScreenPt,
                                startImagePt = startImagePt,
                                origBounds = RectF(hitItem.bounds)
                            )
                        }
                    }

                    // 3. Empty area -> draw new manual block
                    if (gesture == null) {
                        if (doc.cropStatusBar && startImagePt.y < minImageY) {
                            return@awaitEachGesture
                        }
                        gesture = ActiveGesture.DrawManual(
                            startScreenPt = startScreenPt,
                            startImagePt = startImagePt,
                            currentImagePt = startImagePt
                        )
                    }

                    val activeGesture = gesture ?: return@awaitEachGesture
                    down.consume()

                    val minBoxW = max(60f, imgW * 0.06f)
                    val minBoxH = max(40f, imgW * 0.032f)

                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        val curScreenPt = change.position
                        val curImagePt = transform.screenToImage(curScreenPt, imgW, imgH)

                        if (!change.pressed) {
                            // Pointer UP
                            when (val g = activeGesture) {
                                is ActiveGesture.Resize -> {
                                    if (g.changed) onCommitBoundsChange()
                                }
                                is ActiveGesture.PressItem -> {
                                    if (g.dragging) {
                                        onCommitBoundsChange()
                                    } else {
                                        onToggleItem(g.itemId)
                                    }
                                }
                                is ActiveGesture.DrawManual -> {
                                    draftRectImage = null
                                    val movedScreen = hypot(
                                        curScreenPt.x - g.startScreenPt.x,
                                        curScreenPt.y - g.startScreenPt.y
                                    )
                                    if (movedScreen >= drawMinSlopPx) {
                                        val rect = computeManualStrokeRect(
                                            start = g.startImagePt,
                                            end = curImagePt,
                                            imgW = imgW,
                                            imgH = imgH,
                                            minY = minImageY
                                        )
                                        onAddManualItem(rect)
                                    } else {
                                        onSelectItem(null)
                                    }
                                }
                            }
                            change.consume()
                            break
                        }

                        // Pointer MOVE
                        when (val g = activeGesture) {
                            is ActiveGesture.Resize -> {
                                val dx = curImagePt.x - g.startImagePt.x
                                val dy = curImagePt.y - g.startImagePt.y
                                val o = g.origBounds
                                var l = o.left
                                var t = o.top
                                var r = o.right
                                var b = o.bottom

                                when (g.handle) {
                                    CornerHandle.NW -> {
                                        l = (o.left + dx).coerceIn(0f, o.right - minBoxW)
                                        t = (o.top + dy).coerceIn(minImageY, o.bottom - minBoxH)
                                    }
                                    CornerHandle.NE -> {
                                        r = (o.right + dx).coerceIn(o.left + minBoxW, imgW.toFloat())
                                        t = (o.top + dy).coerceIn(minImageY, o.bottom - minBoxH)
                                    }
                                    CornerHandle.SW -> {
                                        l = (o.left + dx).coerceIn(0f, o.right - minBoxW)
                                        b = (o.bottom + dy).coerceIn(o.top + minBoxH, imgH.toFloat())
                                    }
                                    CornerHandle.SE -> {
                                        r = (o.right + dx).coerceIn(o.left + minBoxW, imgW.toFloat())
                                        b = (o.bottom + dy).coerceIn(o.top + minBoxH, imgH.toFloat())
                                    }
                                }
                                g.changed = true
                                onPreviewBoundsChange(g.itemId, RectF(l, t, r, b))
                            }
                            is ActiveGesture.PressItem -> {
                                if (g.wasEnabled) {
                                    val movedScreen = hypot(
                                        curScreenPt.x - g.startScreenPt.x,
                                        curScreenPt.y - g.startScreenPt.y
                                    )
                                    if (!g.dragging && movedScreen >= tapSlopPx) {
                                        g.dragging = true
                                    }
                                    if (g.dragging) {
                                        val dx = curImagePt.x - g.startImagePt.x
                                        val dy = curImagePt.y - g.startImagePt.y
                                        val w = g.origBounds.width()
                                        val h = g.origBounds.height()
                                        val nl = (g.origBounds.left + dx).coerceIn(0f, imgW - w)
                                        val nt = (g.origBounds.top + dy).coerceIn(minImageY, imgH - h)
                                        onPreviewBoundsChange(g.itemId, RectF(nl, nt, nl + w, nt + h))
                                    }
                                }
                            }
                            is ActiveGesture.DrawManual -> {
                                g.currentImagePt = curImagePt
                                val movedScreen = hypot(
                                    curScreenPt.x - g.startScreenPt.x,
                                    curScreenPt.y - g.startScreenPt.y
                                )
                                draftRectImage = if (movedScreen >= drawMinSlopPx) {
                                    computeManualStrokeRect(
                                        start = g.startImagePt,
                                        end = curImagePt,
                                        imgW = imgW,
                                        imgH = imgH,
                                        minY = minImageY
                                    )
                                } else {
                                    null
                                }
                            }
                        }
                        change.consume()
                    }
                }
            }
    ) {
        val transform = computeFitTransform(
            IntSize(size.width.roundToInt(), size.height.roundToInt()),
            imgW,
            imgH
        )

        // 1. Draw base screenshot
        drawImage(
            image = imageBitmap,
            dstOffset = IntOffset(transform.left.roundToInt(), transform.top.roundToInt()),
            dstSize = IntSize(transform.width.roundToInt(), transform.height.roundToInt())
        )

        // 2. Draw status bar crop overlay (or hide cleanly in solid preview)
        if (document.cropStatusBar && effectiveStatusBarPx > 0) {
            val cropScreenH = effectiveStatusBarPx * transform.scale
            if (isPreviewSolid) {
                drawRect(
                    color = Color(0xFF000000),
                    topLeft = Offset(transform.left, transform.top),
                    size = Size(transform.width, cropScreenH)
                )
            } else {
                drawRect(
                    color = Color(0xA6000000),
                    topLeft = Offset(transform.left, transform.top),
                    size = Size(transform.width, cropScreenH)
                )
                drawLine(
                    color = Color(0xFF60A5FA),
                    start = Offset(transform.left, transform.top + cropScreenH),
                    end = Offset(transform.left + transform.width, transform.top + cropScreenH),
                    strokeWidth = 2.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 10f), 0f)
                )
            }
        }

        // 3. Draw all redaction items
        document.items.forEach { item ->
            drawRedactionItem(
                item = item,
                transform = transform,
                isSelected = item.id == selectedId && item.isEnabled,
                isPreviewSolid = isPreviewSolid,
                dashPhase = dashPhase,
                handleOffsetPx = handleVisualOffsetPx,
                handleRadiusPx = handleVisualRadiusPx
            )
        }

        // 4. Draw live manual stroke preview
        if (!isPreviewSolid) {
            draftRectImage?.let { draft ->
                val sr = transform.imageRectToScreen(draft)
                val dash = PathEffect.dashPathEffect(floatArrayOf(14f, 10f), 0f)
                drawRoundRect(
                    color = Color(0x293B82F6),
                    topLeft = Offset(sr.left, sr.top),
                    size = Size(sr.width(), sr.height()),
                    cornerRadius = CornerRadius(6f, 6f)
                )
                drawRoundRect(
                    color = Color.White,
                    topLeft = Offset(sr.left, sr.top),
                    size = Size(sr.width(), sr.height()),
                    cornerRadius = CornerRadius(6f, 6f),
                    style = Stroke(width = 3.dp.toPx(), pathEffect = dash)
                )
                drawRoundRect(
                    color = Color(0xFF3B82F6),
                    topLeft = Offset(sr.left, sr.top),
                    size = Size(sr.width(), sr.height()),
                    cornerRadius = CornerRadius(6f, 6f),
                    style = Stroke(width = 1.8.dp.toPx(), pathEffect = dash)
                )
            }
        }
    }
}

private fun computeManualStrokeRect(
    start: Offset,
    end: Offset,
    imgW: Int,
    imgH: Int,
    minY: Float
): RectF {
    val dx = abs(end.x - start.x)
    val dy = abs(end.y - start.y)
    // Slightly wider & taller than typical body text for edge safety margin (no auto-snap)
    val padX = imgW * 0.018f
    val defaultBarH = imgW * 0.052f
    val minW = imgW * 0.09f

    val rawW = max(minW, dx + padX * 2f)
    val rawH = max(defaultBarH, dy + imgW * 0.016f)

    val left: Float
    val top: Float
    if (dy < defaultBarH * 0.55f) {
        // Horizontal-like swipe -> centered vertically on stroke
        left = min(start.x, end.x) - padX
        top = (start.y + end.y) / 2f - rawH / 2f
    } else {
        // Diagonal/area swipe -> directly follows dragged rectangle + subtle safety margin
        left = min(start.x, end.x) - padX
        top = min(start.y, end.y) - imgW * 0.008f
    }

    val clampedL = left.coerceIn(0f, max(0f, imgW - rawW))
    val clampedT = top.coerceIn(minY, max(minY, imgH - rawH))
    val clampedR = (clampedL + rawW).coerceAtMost(imgW.toFloat())
    val clampedB = (clampedT + rawH).coerceAtMost(imgH.toFloat())
    return RectF(clampedL, clampedT, clampedR, clampedB)
}

private fun DrawScope.drawRedactionItem(
    item: RedactionItem,
    transform: ViewportTransform,
    isSelected: Boolean,
    isPreviewSolid: Boolean,
    dashPhase: Float,
    handleOffsetPx: Float,
    handleRadiusPx: Float
) {
    val sr = transform.imageRectToScreen(item.bounds)

    if (isPreviewSolid) {
        if (!item.isEnabled) return
        // Sharp-corner FBI pitch-black #000000 redaction bar with slight edge padding
        val pad = 2.dp.toPx()
        drawRect(
            color = Color.Black,
            topLeft = Offset(sr.left - pad, sr.top - pad),
            size = Size(sr.width() + pad * 2f, sr.height() + pad * 2f)
        )
        return
    }

    if (!item.isEnabled) {
        // Cancelled state: dual-stroke gray dashed outline (clear on both dark and light screens)
        val grayDash = PathEffect.dashPathEffect(floatArrayOf(12f, 9f), 0f)
        drawRoundRect(
            color = Color(0x246B7280),
            topLeft = Offset(sr.left, sr.top),
            size = Size(sr.width(), sr.height()),
            cornerRadius = CornerRadius(6f, 6f)
        )
        drawRoundRect(
            color = Color(0xB8111827),
            topLeft = Offset(sr.left, sr.top),
            size = Size(sr.width(), sr.height()),
            cornerRadius = CornerRadius(6f, 6f),
            style = Stroke(width = 3.0.dp.toPx(), pathEffect = grayDash)
        )
        drawRoundRect(
            color = Color(0xE6E5E7EB),
            topLeft = Offset(sr.left, sr.top),
            size = Size(sr.width(), sr.height()),
            cornerRadius = CornerRadius(6f, 6f),
            style = Stroke(width = 1.7.dp.toPx(), pathEffect = grayDash)
        )
        return
    }

    val phase = if (isSelected) dashPhase else 0f
    val dash = PathEffect.dashPathEffect(floatArrayOf(16f, 10f), phase)
    val fillColor = if (isSelected) Color(0x29FF3B30) else Color(0x1FFF3B30)

    drawRoundRect(
        color = fillColor,
        topLeft = Offset(sr.left, sr.top),
        size = Size(sr.width(), sr.height()),
        cornerRadius = CornerRadius(6f, 6f)
    )
    // Dual-stroke (white outer + red inner) for clear visibility on dark, light, and red surfaces
    drawRoundRect(
        color = Color.White,
        topLeft = Offset(sr.left, sr.top),
        size = Size(sr.width(), sr.height()),
        cornerRadius = CornerRadius(6f, 6f),
        style = Stroke(width = if (isSelected) 3.2.dp.toPx() else 2.6.dp.toPx(), pathEffect = dash)
    )
    drawRoundRect(
        color = Color(0xFFFF3B30),
        topLeft = Offset(sr.left, sr.top),
        size = Size(sr.width(), sr.height()),
        cornerRadius = CornerRadius(6f, 6f),
        style = Stroke(width = if (isSelected) 2.0.dp.toPx() else 1.5.dp.toPx(), pathEffect = dash)
    )

    if (isSelected) {
        val corners = listOf(
            Offset(sr.left - handleOffsetPx, sr.top - handleOffsetPx),
            Offset(sr.right + handleOffsetPx, sr.top - handleOffsetPx),
            Offset(sr.left - handleOffsetPx, sr.bottom + handleOffsetPx),
            Offset(sr.right + handleOffsetPx, sr.bottom + handleOffsetPx)
        )
        corners.forEach { center ->
            drawCircle(
                color = Color.White,
                radius = handleRadiusPx + 1.8.dp.toPx(),
                center = center
            )
            drawCircle(
                color = Color(0xFFFF3B30),
                radius = handleRadiusPx,
                center = center
            )
        }
    }
}
