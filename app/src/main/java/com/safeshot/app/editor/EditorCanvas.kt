package com.safeshot.app.editor

import android.graphics.Bitmap
import android.graphics.RectF
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.safeshot.app.animation.RedactionMistBox
import com.safeshot.app.animation.RedactionMistOverlay
import com.safeshot.app.model.EditorDocument
import com.safeshot.app.model.RedactionItem
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private enum class CornerHandle { NW, NE, SW, SE }

/**
 * Per-box LumaVeil animation state:
 * - `isPhase2 = false`: Phase 1 flowing mist (`progress` = entryMix 0f..1f, 1f when steadily active)
 * - `isPhase2 = true`: Phase 2 center-outward Apparition cancel (`progress` = revealProgress 0f..1f)
 */
private class BoxAnimState(
    initialEnabled: Boolean,
    initialProgress: Float = 1f
) {
    var lastEnabled by mutableStateOf(initialEnabled)
    var isPhase2 by mutableStateOf(!initialEnabled)
    val progress: Animatable<Float, AnimationVector1D> = Animatable(initialProgress)
    var animJob: Job? = null
}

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
 * Layer 2 LumaVeil Editor Canvas:
 * - Active redaction boxes play authentic LumaVeil Phase 1 flowing 3-wave mist + honeycomb prism dots.
 * - Tapping an active box triggers full 4-effect center-outward Phase 2 Apparition dissolve (`380ms`)
 *   with real screenshot UV refraction, luminance contour, Color Dodge bloom, and honeycomb pockets.
 * - Tapping a cancelled box to re-redact (or drawing a new manual box) blooms back via Phase 1 (`240ms`).
 * - Minimalist rounded L-shaped viewfinder corner brackets sync with `isDarkTheme` and act as resize handles.
 */
@Composable
fun EditorCanvas(
    bitmap: Bitmap,
    document: EditorDocument,
    selectedId: String?,
    statusBarHeightPx: Int,
    isPreviewSolid: Boolean,
    isDarkTheme: Boolean,
    isVeilPlaying: Boolean,
    onSelectItem: (String?) -> Unit,
    onToggleItem: (String) -> Unit,
    onAddManualItem: (RectF) -> Unit,
    onPreviewBoundsChange: (String, RectF) -> Unit,
    onCommitBoundsChange: () -> Unit,
    modifier: Modifier = Modifier
) {
    val imageBitmap = remember(bitmap) { bitmap.asImageBitmap() }
    val density = LocalDensity.current
    val densityScalar = density.density
    val tapSlopPx = with(density) { 8.dp.toPx() }
    val drawMinSlopPx = with(density) { 10.dp.toPx() }
    val handleHitRadiusPx = with(density) { 24.dp.toPx() }
    val bracketOutsetSelectedPx = with(density) { 4.dp.toPx() }

    val latestDoc by rememberUpdatedState(document)
    val latestSelectedId by rememberUpdatedState(selectedId)
    val latestPreviewSolid by rememberUpdatedState(isPreviewSolid)

    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    var draftRectImage by remember { mutableStateOf<RectF?>(null) }
    var mistGlReady by remember(bitmap) { mutableStateOf(false) }

    val boxAnimMap = remember(bitmap) {
        mutableStateMapOf<String, BoxAnimState>()
    }
    var initializedFirstBatch by remember(bitmap) { mutableStateOf(false) }

    val itemStateSignature = remember(document.items) {
        document.items.map { it.id to it.isEnabled }
    }

    LaunchedEffect(itemStateSignature) {
        val currentIds = document.items.mapTo(HashSet()) { it.id }
        val staleIds = boxAnimMap.keys.filter { it !in currentIds }
        staleIds.forEach { boxAnimMap.remove(it) }

        document.items.forEach { item ->
            val existing = boxAnimMap[item.id]
            if (existing == null) {
                val animateNew = initializedFirstBatch && item.isEnabled
                val created = BoxAnimState(
                    initialEnabled = item.isEnabled,
                    initialProgress = if (animateNew) 0f else 1f
                )
                boxAnimMap[item.id] = created
                if (animateNew) {
                    created.animJob = launch {
                        created.isPhase2 = false
                        created.progress.animateTo(
                            targetValue = 1f,
                            animationSpec = tween(durationMillis = 300, easing = LinearOutSlowInEasing)
                        )
                    }
                }
            } else if (existing.lastEnabled != item.isEnabled) {
                existing.lastEnabled = item.isEnabled
                existing.animJob?.cancel()
                if (!item.isEnabled) {
                    // Tap to cancel -> Authentic 4-effect center-outward Phase 2 Apparition dissolve
                    existing.isPhase2 = true
                    existing.animJob = launch {
                        existing.progress.snapTo(0f)
                        existing.progress.animateTo(
                            targetValue = 1f,
                            animationSpec = tween(durationMillis = 460, easing = LinearEasing)
                        )
                    }
                } else {
                    // Tap to re-enable -> Smooth Phase 1 luminous mist condensation entry
                    existing.isPhase2 = false
                    existing.animJob = launch {
                        existing.progress.snapTo(0f)
                        existing.progress.animateTo(
                            targetValue = 1f,
                            animationSpec = tween(durationMillis = 300, easing = LinearOutSlowInEasing)
                        )
                    }
                }
            }
        }
        if (document.items.isNotEmpty()) {
            initializedFirstBatch = true
        }
    }

    val imgW = bitmap.width
    val imgH = bitmap.height
    val effectiveStatusBarPx = if (statusBarHeightPx in 1 until (imgH / 3)) statusBarHeightPx else 0
    val transform = computeFitTransform(canvasSize, imgW, imgH)
    val viewportRect = RectF(
        transform.left,
        transform.top,
        transform.left + transform.width,
        transform.top + transform.height
    )

    // Collect active Phase 1 or mid-Apparition Phase 2 boxes for the shared GLES30 mist layer
    val mistBoxes = if (!isPreviewSolid && canvasSize.width > 0 && canvasSize.height > 0) {
        document.items.mapNotNull { item ->
            val anim = boxAnimMap[item.id]
            val isPhase2 = anim?.isPhase2 ?: !item.isEnabled
            val prog = anim?.progress?.value ?: if (initializedFirstBatch && item.isEnabled) 0f else 1f
            if (isPhase2 && prog >= 0.995f) return@mapNotNull null

            val sr = transform.imageRectToScreen(item.bounds)
            val cornerR = (min(sr.width(), sr.height()) * 0.24f)
                .coerceIn(4f * densityScalar, 14f * densityScalar)
            RedactionMistBox(
                left = sr.left,
                top = sr.top,
                right = sr.right,
                bottom = sr.bottom,
                mode = if (isPhase2) 1f else 0f,
                progress = prog,
                seed = (abs(item.id.hashCode() % 1000) / 100f),
                cornerRadiusPx = cornerR
            )
        }
    } else {
        emptyList()
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { canvasSize = it }
    ) {
        // Layer A: Base screenshot + status bar crop overlay + zero-flicker static mist fallback
        Canvas(modifier = Modifier.fillMaxSize()) {
            val drawTransform = computeFitTransform(
                IntSize(size.width.roundToInt(), size.height.roundToInt()),
                imgW,
                imgH
            )

            drawImage(
                image = imageBitmap,
                dstOffset = IntOffset(drawTransform.left.roundToInt(), drawTransform.top.roundToInt()),
                dstSize = IntSize(drawTransform.width.roundToInt(), drawTransform.height.roundToInt())
            )

            if (document.cropStatusBar && effectiveStatusBarPx > 0) {
                val cropScreenH = effectiveStatusBarPx * drawTransform.scale
                if (isPreviewSolid) {
                    drawRect(
                        color = Color.Black,
                        topLeft = Offset(drawTransform.left, drawTransform.top),
                        size = Size(drawTransform.width, cropScreenH)
                    )
                } else {
                    drawRect(
                        color = Color(0xA6000000),
                        topLeft = Offset(drawTransform.left, drawTransform.top),
                        size = Size(drawTransform.width, cropScreenH)
                    )
                    drawLine(
                        color = Color(0xFF60A5FA),
                        start = Offset(drawTransform.left, drawTransform.top + cropScreenH),
                        end = Offset(drawTransform.left + drawTransform.width, drawTransform.top + cropScreenH),
                        strokeWidth = 2.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 10f), 0f)
                    )
                }
            }

            if (!isPreviewSolid && !mistGlReady) {
                val nativeCanvas = drawContext.canvas.nativeCanvas
                document.items.forEach { item ->
                    if (!item.isEnabled) return@forEach
                    val sr = drawTransform.imageRectToScreen(item.bounds)
                    RedactionPreviewRenderer.drawStaticMistBox(
                        canvas = nativeCanvas,
                        rect = sr,
                        isDarkTheme = isDarkTheme,
                        density = densityScalar,
                        seed = item.id.hashCode()
                    )
                }
            }
        }

        // Layer B: Shared transparent OpenGL ES 3.0 Phase 1 flowing mist + full 4-effect Phase 2 Apparition
        if (!isPreviewSolid) {
            RedactionMistOverlay(
                bitmap = bitmap,
                viewportRect = viewportRect,
                boxes = mistBoxes,
                isDarkTheme = isDarkTheme,
                paused = isVeilPlaying,
                onFirstFrameReady = { mistGlReady = true },
                modifier = Modifier.fillMaxSize()
            )
        }

        // Layer C: Interactive gesture layer + minimalist L-shaped viewfinder corner brackets
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(bitmap, effectiveStatusBarPx) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (latestPreviewSolid) return@awaitEachGesture

                        val curTransform = computeFitTransform(canvasSize, imgW, imgH)
                        if (!curTransform.containsScreenPoint(down.position)) return@awaitEachGesture

                        val doc = latestDoc
                        val minImageY = if (doc.cropStatusBar) effectiveStatusBarPx.toFloat() else 0f
                        val startScreenPt = down.position
                        val startImagePt = curTransform.screenToImage(startScreenPt, imgW, imgH)

                        // 1. Check 4 L-bracket corner handles of currently selected active block
                        var gesture: ActiveGesture? = null
                        val selectedItem = doc.items.firstOrNull { it.id == latestSelectedId && it.isEnabled }
                        if (selectedItem != null) {
                            val sr = curTransform.imageRectToScreen(selectedItem.bounds)
                            val corners = listOf(
                                CornerHandle.NW to Offset(sr.left - bracketOutsetSelectedPx, sr.top - bracketOutsetSelectedPx),
                                CornerHandle.NE to Offset(sr.right + bracketOutsetSelectedPx, sr.top - bracketOutsetSelectedPx),
                                CornerHandle.SW to Offset(sr.left - bracketOutsetSelectedPx, sr.bottom + bracketOutsetSelectedPx),
                                CornerHandle.SE to Offset(sr.right + bracketOutsetSelectedPx, sr.bottom + bracketOutsetSelectedPx)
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
                                val sr = curTransform.imageRectToScreen(item.bounds)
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
                            val curImagePt = curTransform.screenToImage(curScreenPt, imgW, imgH)

                            if (!change.pressed) {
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
            val drawTransform = computeFitTransform(
                IntSize(size.width.roundToInt(), size.height.roundToInt()),
                imgW,
                imgH
            )

            document.items.forEach { item ->
                val anim = boxAnimMap[item.id]
                val isPhase2 = anim?.isPhase2 ?: !item.isEnabled
                val prog = anim?.progress?.value ?: 1f

                val bracketAlpha = if (isPhase2) {
                    (1f - prog * 1.55f).coerceIn(0f, 1f)
                } else {
                    prog.coerceIn(0f, 1f)
                }
                val cancelledAlpha = if (isPhase2) {
                    ((prog - 0.52f) / 0.48f).coerceIn(0f, 1f)
                } else {
                    (1f - prog * 2.2f).coerceIn(0f, 1f)
                }

                drawRedactionChrome(
                    item = item,
                    transform = drawTransform,
                    isSelected = item.id == selectedId && item.isEnabled,
                    isPreviewSolid = isPreviewSolid,
                    isDarkTheme = isDarkTheme,
                    bracketAlpha = bracketAlpha,
                    cancelledAlpha = cancelledAlpha
                )
            }

            if (!isPreviewSolid) {
                draftRectImage?.let { draft ->
                    val sr = drawTransform.imageRectToScreen(draft)
                    val cornerR = (min(sr.width(), sr.height()) * 0.24f).coerceIn(4.dp.toPx(), 14.dp.toPx())
                    val fillColor = if (isDarkTheme) Color(0x881A202C) else Color(0x99E5EBF3)
                    drawRoundRect(
                        color = fillColor,
                        topLeft = Offset(sr.left, sr.top),
                        size = Size(sr.width(), sr.height()),
                        cornerRadius = CornerRadius(cornerR, cornerR)
                    )
                    drawMinimalCornerBrackets(
                        sr = sr,
                        isSelected = true,
                        isDarkTheme = isDarkTheme,
                        alpha = 1f
                    )
                }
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
    val padX = imgW * 0.018f
    val defaultBarH = imgW * 0.052f
    val minW = imgW * 0.09f

    val rawW = max(minW, dx + padX * 2f)
    val rawH = max(defaultBarH, dy + imgW * 0.016f)

    val left: Float
    val top: Float
    if (dy < defaultBarH * 0.55f) {
        left = min(start.x, end.x) - padX
        top = (start.y + end.y) / 2f - rawH / 2f
    } else {
        left = min(start.x, end.x) - padX
        top = min(start.y, end.y) - imgW * 0.008f
    }

    val clampedL = left.coerceIn(0f, max(0f, imgW - rawW))
    val clampedT = top.coerceIn(minY, max(minY, imgH - rawH))
    val clampedR = (clampedL + rawW).coerceAtMost(imgW.toFloat())
    val clampedB = (clampedT + rawH).coerceAtMost(imgH.toFloat())
    return RectF(clampedL, clampedT, clampedR, clampedB)
}

private fun DrawScope.drawRedactionChrome(
    item: RedactionItem,
    transform: ViewportTransform,
    isSelected: Boolean,
    isPreviewSolid: Boolean,
    isDarkTheme: Boolean,
    bracketAlpha: Float,
    cancelledAlpha: Float
) {
    val sr = transform.imageRectToScreen(item.bounds)

    if (isPreviewSolid) {
        if (!item.isEnabled) return
        val pad = 2.dp.toPx()
        drawRect(
            color = Color.Black,
            topLeft = Offset(sr.left - pad, sr.top - pad),
            size = Size(sr.width() + pad * 2f, sr.height() + pad * 2f)
        )
        return
    }

    if (cancelledAlpha > 0.01f) {
        val dash = PathEffect.dashPathEffect(floatArrayOf(10.dp.toPx(), 7.dp.toPx()), 0f)
        val cr = 6.dp.toPx()
        val outerColor = if (isDarkTheme) {
            Color(0x99000000).copy(alpha = 0.55f * cancelledAlpha)
        } else {
            Color(0x99FFFFFF).copy(alpha = 0.72f * cancelledAlpha)
        }
        val innerColor = if (isDarkTheme) {
            Color(0xFFE5E7EB).copy(alpha = 0.55f * cancelledAlpha)
        } else {
            Color(0xFF64748B).copy(alpha = 0.58f * cancelledAlpha)
        }
        drawRoundRect(
            color = outerColor,
            topLeft = Offset(sr.left, sr.top),
            size = Size(sr.width(), sr.height()),
            cornerRadius = CornerRadius(cr, cr),
            style = Stroke(width = 2.6.dp.toPx(), pathEffect = dash)
        )
        drawRoundRect(
            color = innerColor,
            topLeft = Offset(sr.left, sr.top),
            size = Size(sr.width(), sr.height()),
            cornerRadius = CornerRadius(cr, cr),
            style = Stroke(width = 1.4.dp.toPx(), pathEffect = dash)
        )
    }

    if (bracketAlpha > 0.01f) {
        drawMinimalCornerBrackets(
            sr = sr,
            isSelected = isSelected,
            isDarkTheme = isDarkTheme,
            alpha = bracketAlpha
        )
    }
}

/**
 * Minimalist rounded L-shaped viewfinder corner brackets with soft floating shadow.
 */
private fun DrawScope.drawMinimalCornerBrackets(
    sr: RectF,
    isSelected: Boolean,
    isDarkTheme: Boolean,
    alpha: Float
) {
    val outset = (if (isSelected) 4.0.dp else 3.0.dp).toPx()
    val left = sr.left - outset
    val top = sr.top - outset
    val right = sr.right + outset
    val bottom = sr.bottom + outset

    val armLen = (min(sr.width(), sr.height()) * 0.26f)
        .coerceIn(9.dp.toPx(), 16.dp.toPx())
    val cornerR = (4.0.dp.toPx()).coerceAtMost(armLen * 0.45f)
    val strokeW = (if (isSelected) 2.7.dp else 2.2.dp).toPx()

    val bracketPath = Path().apply {
        moveTo(left, top + armLen)
        lineTo(left, top + cornerR)
        quadraticTo(left, top, left + cornerR, top)
        lineTo(left + armLen, top)

        moveTo(right - armLen, top)
        lineTo(right - cornerR, top)
        quadraticTo(right, top, right, top + cornerR)
        lineTo(right, top + armLen)

        moveTo(left, bottom - armLen)
        lineTo(left, bottom - cornerR)
        quadraticTo(left, bottom, left + cornerR, bottom)
        lineTo(left + armLen, bottom)

        moveTo(right - armLen, bottom)
        lineTo(right - cornerR, bottom)
        quadraticTo(right, bottom, right, bottom - cornerR)
        lineTo(right, bottom - armLen)
    }

    val shadowColor = if (isDarkTheme) {
        Color(0x99000000).copy(alpha = 0.62f * alpha)
    } else {
        Color(0xFF0F172A).copy(alpha = 0.28f * alpha)
    }

    val mainColor = when {
        isSelected -> Color.White.copy(alpha = alpha)
        isDarkTheme -> Color(0xFFF1F5F9).copy(alpha = 0.90f * alpha)
        else -> Color.White.copy(alpha = 0.96f * alpha)
    }

    translate(left = 0f, top = 0.9.dp.toPx()) {
        drawPath(
            path = bracketPath,
            color = shadowColor,
            style = Stroke(
                width = strokeW + 2.0.dp.toPx(),
                cap = StrokeCap.Round,
                join = StrokeJoin.Round
            )
        )
    }

    if (!isDarkTheme) {
        drawPath(
            path = bracketPath,
            color = Color(0xFF334155).copy(alpha = 0.18f * alpha),
            style = Stroke(
                width = strokeW + 1.0.dp.toPx(),
                cap = StrokeCap.Round,
                join = StrokeJoin.Round
            )
        )
    }

    drawPath(
        path = bracketPath,
        color = mainColor,
        style = Stroke(
            width = strokeW,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round
        )
    )
}
