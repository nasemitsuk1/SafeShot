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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.safeshot.app.animation.RedactionMistBox
import com.safeshot.app.animation.RedactionMistOverlay
import com.safeshot.app.animation.RedactionMistSnapshotState
import com.safeshot.app.model.EditorDocument
import com.safeshot.app.model.RedactionItem
import com.safeshot.app.model.RedactionSource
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
        val startScreenPt: Offset,
        val startImagePt: Offset,
        val origBounds: RectF,
        val tapInsideBox: Boolean,
        var resizing: Boolean = false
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
    onRevertBoundsPreview: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val imageBitmap = remember(bitmap) { bitmap.asImageBitmap() }
    val density = LocalDensity.current
    val densityScalar = density.density
    val tapSlopPx = with(density) { 8.dp.toPx() }
    val drawMinSlopPx = with(density) { 10.dp.toPx() }
    val handleHitRadiusPx = with(density) { 24.dp.toPx() }
    val minHandleHitRadiusPx = with(density) { 10.dp.toPx() }
    val bracketOutsetSelectedPx = with(density) { 4.dp.toPx() }

    val latestDoc by rememberUpdatedState(document)
    val latestSelectedId by rememberUpdatedState(selectedId)
    val latestPreviewSolid by rememberUpdatedState(isPreviewSolid)
    val latestOnSelectItem by rememberUpdatedState(onSelectItem)
    val latestOnToggleItem by rememberUpdatedState(onToggleItem)
    val latestOnAddManualItem by rememberUpdatedState(onAddManualItem)
    val latestOnPreviewBoundsChange by rememberUpdatedState(onPreviewBoundsChange)
    val latestOnCommitBoundsChange by rememberUpdatedState(onCommitBoundsChange)
    val latestOnRevertBoundsPreview by rememberUpdatedState(onRevertBoundsPreview)

    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    var draftRectImage by remember { mutableStateOf<RectF?>(null) }
    var mistGlReady by remember(bitmap) { mutableStateOf(false) }

    LaunchedEffect(isPreviewSolid) {
        if (isPreviewSolid) {
            mistGlReady = false
        }
    }

    val boxAnimScope = rememberCoroutineScope()
    val boxAnimMap = remember(bitmap) {
        mutableStateMapOf<String, BoxAnimState>()
    }
    var initializedFirstBatch by remember(bitmap) { mutableStateOf(false) }

    DisposableEffect(bitmap) {
        onDispose {
            boxAnimMap.values.forEach { it.animJob?.cancel() }
            boxAnimMap.clear()
        }
    }

    val itemStateSignature = remember(document.items) {
        document.items.map { it.id to it.isEnabled }
    }

    LaunchedEffect(itemStateSignature) {
        val currentIds = document.items.mapTo(HashSet()) { it.id }
        val staleIds = boxAnimMap.keys.filter { it !in currentIds }
        staleIds.forEach { id ->
            boxAnimMap.remove(id)?.animJob?.cancel()
        }

        document.items.forEach { item ->
            val existing = boxAnimMap[item.id]
            if (existing == null) {
                val animateNew = (initializedFirstBatch || item.source == RedactionSource.MANUAL) && item.isEnabled
                val created = BoxAnimState(
                    initialEnabled = item.isEnabled,
                    initialProgress = if (animateNew) 0f else 1f
                )
                boxAnimMap[item.id] = created
                if (animateNew) {
                    created.animJob = boxAnimScope.launch {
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
                val targetPhase2 = !item.isEnabled
                existing.animJob = boxAnimScope.launch {
                    // Reset progress before flipping phase so Compose never renders a 1-frame pop/blink
                    existing.progress.snapTo(0f)
                    existing.isPhase2 = targetPhase2
                    existing.progress.animateTo(
                        targetValue = 1f,
                        animationSpec = if (targetPhase2) {
                            tween(durationMillis = 460, easing = LinearEasing)
                        } else {
                            tween(durationMillis = 300, easing = LinearOutSlowInEasing)
                        }
                    )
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

    SideEffect {
        if (canvasSize.width > 0 && canvasSize.height > 0 && transform.scale > 0.05f) {
            RedactionMistSnapshotState.lastScreenScale = transform.scale
            RedactionMistSnapshotState.lastBitmapWidth = imgW
            RedactionMistSnapshotState.lastBitmapHeight = imgH
        }
    }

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

                        // 1. Check 4 corner resize handles of currently selected active block
                        var gesture: ActiveGesture? = null
                        val selectedItem = doc.items.firstOrNull { it.id == latestSelectedId && it.isEnabled }
                        if (selectedItem != null) {
                            val sr = curTransform.imageRectToScreen(selectedItem.bounds)
                            val dynamicHandleRadius = min(
                                handleHitRadiusPx,
                                max(minHandleHitRadiusPx, min(sr.width(), sr.height()) * 0.32f)
                            )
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
                                hypot(startScreenPt.x - hitCorner.second.x, startScreenPt.y - hitCorner.second.y) <= dynamicHandleRadius
                            ) {
                                val tapInsideBox = startScreenPt.x in (sr.left - 8f)..(sr.right + 8f) &&
                                    startScreenPt.y in (sr.top - 8f)..(sr.bottom + 8f)
                                gesture = ActiveGesture.Resize(
                                    itemId = selectedItem.id,
                                    handle = hitCorner.first,
                                    startScreenPt = startScreenPt,
                                    startImagePt = startImagePt,
                                    origBounds = RectF(selectedItem.bounds),
                                    tapInsideBox = tapInsideBox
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
                        var completedNormally = false

                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                val curScreenPt = change.position
                                val curImagePt = curTransform.screenToImage(curScreenPt, imgW, imgH)

                                if (!change.pressed) {
                                    when (val g = activeGesture) {
                                        is ActiveGesture.Resize -> {
                                            if (g.resizing) {
                                                latestOnCommitBoundsChange()
                                            } else if (g.tapInsideBox) {
                                                latestOnToggleItem(g.itemId)
                                            }
                                        }
                                        is ActiveGesture.PressItem -> {
                                            if (g.dragging) {
                                                latestOnCommitBoundsChange()
                                            } else {
                                                latestOnToggleItem(g.itemId)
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
                                                latestOnAddManualItem(rect)
                                            } else {
                                                latestOnSelectItem(null)
                                            }
                                        }
                                    }
                                    completedNormally = true
                                    change.consume()
                                    break
                                }

                                when (val g = activeGesture) {
                                    is ActiveGesture.Resize -> {
                                        val movedScreen = hypot(
                                            curScreenPt.x - g.startScreenPt.x,
                                            curScreenPt.y - g.startScreenPt.y
                                        )
                                        if (!g.resizing && movedScreen >= tapSlopPx) {
                                            g.resizing = true
                                        }
                                        if (g.resizing) {
                                            val dx = curImagePt.x - g.startImagePt.x
                                            val dy = curImagePt.y - g.startImagePt.y
                                            val o = g.origBounds
                                            val safeMinW = min(minBoxW, o.width().coerceAtLeast(1f))
                                            val safeMinH = min(minBoxH, o.height().coerceAtLeast(1f))
                                            val safeMinY = min(minImageY, o.top.coerceAtLeast(0f))
                                            var l = o.left
                                            var t = o.top
                                            var r = o.right
                                            var b = o.bottom

                                            when (g.handle) {
                                                CornerHandle.NW -> {
                                                    val maxL = (o.right - safeMinW).coerceAtLeast(0f)
                                                    val maxT = (o.bottom - safeMinH).coerceAtLeast(0f)
                                                    val minT = safeMinY.coerceAtMost(maxT)
                                                    l = (o.left + dx).coerceIn(0f, maxL)
                                                    t = (o.top + dy).coerceIn(minT, maxT)
                                                }
                                                CornerHandle.NE -> {
                                                    val maxR = max(imgW.toFloat(), o.right)
                                                    val minR = (o.left + safeMinW).coerceAtMost(maxR)
                                                    val maxT = (o.bottom - safeMinH).coerceAtLeast(0f)
                                                    val minT = safeMinY.coerceAtMost(maxT)
                                                    r = (o.right + dx).coerceIn(minR, maxR)
                                                    t = (o.top + dy).coerceIn(minT, maxT)
                                                }
                                                CornerHandle.SW -> {
                                                    val maxL = (o.right - safeMinW).coerceAtLeast(0f)
                                                    val maxB = max(imgH.toFloat(), o.bottom)
                                                    val minB = (o.top + safeMinH).coerceAtMost(maxB)
                                                    l = (o.left + dx).coerceIn(0f, maxL)
                                                    b = (o.bottom + dy).coerceIn(minB, maxB)
                                                }
                                                CornerHandle.SE -> {
                                                    val maxR = max(imgW.toFloat(), o.right)
                                                    val minR = (o.left + safeMinW).coerceAtMost(maxR)
                                                    val maxB = max(imgH.toFloat(), o.bottom)
                                                    val minB = (o.top + safeMinH).coerceAtMost(maxB)
                                                    r = (o.right + dx).coerceIn(minR, maxR)
                                                    b = (o.bottom + dy).coerceIn(minB, maxB)
                                                }
                                            }
                                            latestOnPreviewBoundsChange(g.itemId, RectF(l, t, r, b))
                                        }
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
                                                val w = g.origBounds.width().coerceAtLeast(1f)
                                                val h = g.origBounds.height().coerceAtLeast(1f)
                                                val maxL = (imgW - w).coerceAtLeast(0f)
                                                val safeMinY = min(minImageY, (imgH - h).coerceAtLeast(0f))
                                                val maxT = (imgH - h).coerceAtLeast(safeMinY)
                                                val nl = (g.origBounds.left + dx).coerceIn(0f, maxL)
                                                val nt = (g.origBounds.top + dy).coerceIn(safeMinY, maxT)
                                                latestOnPreviewBoundsChange(g.itemId, RectF(nl, nt, nl + w, nt + h))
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
                        } finally {
                            if (activeGesture is ActiveGesture.DrawManual) {
                                draftRectImage = null
                            }
                            if (!completedNormally) {
                                val hadPreview = (activeGesture is ActiveGesture.Resize && activeGesture.resizing) ||
                                    (activeGesture is ActiveGesture.PressItem && activeGesture.dragging)
                                if (hadPreview) {
                                    latestOnRevertBoundsPreview()
                                }
                            }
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
                    drawDelicateGlassBorder(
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
        drawRect(
            color = Color.Black,
            topLeft = Offset(sr.left, sr.top),
            size = Size(sr.width(), sr.height())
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
        drawDelicateGlassBorder(
            sr = sr,
            isSelected = isSelected,
            isDarkTheme = isDarkTheme,
            alpha = bracketAlpha
        )
    }
}

/**
 * Delicate dual-layer frosted-glass rim flush with the redaction box and its rounded corners.
 * Replaces corner brackets with a subtle inner specular highlight + hair-thin contrast rim
 * tuned separately for Light and Dark themes so dense blocks stay clean and legible.
 */
private fun DrawScope.drawDelicateGlassBorder(
    sr: RectF,
    isSelected: Boolean,
    isDarkTheme: Boolean,
    alpha: Float
) {
    val w = sr.width()
    val h = sr.height()
    if (w <= 1f || h <= 1f) return

    val cornerR = (min(w, h) * 0.24f).coerceIn(4.dp.toPx(), 14.dp.toPx())

    // 1. Inner 1dp specular highlight stroke (strictly inside sr, hugging the mist edge)
    val innerStrokeW = 1.0.dp.toPx()
    val innerInset = innerStrokeW * 0.5f
    val innerW = (w - innerStrokeW).coerceAtLeast(0f)
    val innerH = (h - innerStrokeW).coerceAtLeast(0f)
    val innerCornerR = (cornerR - innerInset).coerceAtLeast(0f)

    val innerColor = if (isDarkTheme) {
        // Dark mode: gentle frosted rim so it frames the dark mist without harsh glare
        val baseAlpha = if (isSelected) 0.40f else 0.24f
        Color.White.copy(alpha = baseAlpha * alpha)
    } else {
        // Light mode: 1dp #B3FFFFFF (70% pure white) inner bevel lifting edge depth
        val baseAlpha = if (isSelected) 0.82f else 0.70f
        Color.White.copy(alpha = baseAlpha * alpha)
    }

    drawRoundRect(
        color = innerColor,
        topLeft = Offset(sr.left + innerInset, sr.top + innerInset),
        size = Size(innerW, innerH),
        cornerRadius = CornerRadius(innerCornerR, innerCornerR),
        style = Stroke(width = innerStrokeW)
    )

    // 2. Hair-thin outer contrast rim so the glass edge stays subtly defined on any background
    val outerStrokeW = (if (isSelected) 1.0.dp else 0.6.dp).toPx()
    val outerOutset = outerStrokeW * 0.5f
    val outerCornerR = cornerR + outerOutset

    val outerColor = when {
        isSelected && isDarkTheme -> Color(0xFF3979FF).copy(alpha = 0.34f * alpha)
        isSelected -> Color(0xFF357AFF).copy(alpha = 0.35f * alpha)
        isDarkTheme -> Color.Black.copy(alpha = 0.32f * alpha)
        else -> Color(0xFF0F172A).copy(alpha = 0.13f * alpha)
    }

    drawRoundRect(
        color = outerColor,
        topLeft = Offset(sr.left - outerOutset, sr.top - outerOutset),
        size = Size(w + outerStrokeW, h + outerStrokeW),
        cornerRadius = CornerRadius(outerCornerR, outerCornerR),
        style = Stroke(width = outerStrokeW)
    )
}
