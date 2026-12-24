package com.safeshot.app.editor

import android.graphics.Bitmap
import android.graphics.RectF
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.exponentialDecay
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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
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
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.safeshot.app.animation.RedactionMistBox
import com.safeshot.app.animation.RedactionMistOverlay
import com.safeshot.app.animation.RedactionMistSnapshotState
import com.safeshot.app.model.CaptureTile
import com.safeshot.app.model.EditorDocument
import com.safeshot.app.model.RedactionItem
import com.safeshot.app.model.RedactionSource
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private enum class ResizeHandle { NW, NE, SW, SE, N, S }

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
        val handle: ResizeHandle,
        val startScreenPt: Offset,
        val startImagePt: Offset,
        val origBounds: RectF,
        val tapInsideBox: Boolean,
        var resizing: Boolean = false
    ) : ActiveGesture()

    data class PressSelectedItem(
        val itemId: String,
        val startScreenPt: Offset,
        val startImagePt: Offset,
        val origBounds: RectF,
        var dragging: Boolean = false
    ) : ActiveGesture()

    data class PressUnselectedItem(
        val itemId: String,
        val wasEnabled: Boolean,
        val startScreenPt: Offset,
        val startImagePt: Offset,
        val origBounds: RectF,
        var lastScreenPt: Offset = startScreenPt,
        var mode: UnselectedMode = UnselectedMode.PENDING
    ) : ActiveGesture()

    data class PendingEmptySpace(
        val startScreenPt: Offset,
        val startImagePt: Offset,
        val canDrawAtStart: Boolean,
        var lastScreenPt: Offset = startScreenPt,
        var currentImagePt: Offset = startImagePt,
        var mode: EmptyMode = EmptyMode.PENDING
    ) : ActiveGesture()

    data class DrawManual(
        val startScreenPt: Offset,
        val startImagePt: Offset,
        var currentImagePt: Offset
    ) : ActiveGesture()

    data class PinchZoomPan(
        var lastCentroid: Offset,
        var lastSpan: Float
    ) : ActiveGesture()
}

private enum class UnselectedMode { PENDING, SCROLL, MOVE_BOX }
private enum class EmptyMode { PENDING, SCROLL, DRAW }

private fun LongScrollGestureMath.CanvasViewportTransform.screenToImageOffset(
    pt: Offset,
    imgW: Int,
    imgH: Int
): Offset = Offset(screenToImageX(pt.x, imgW), screenToImageY(pt.y, imgH))

/**
 * Single-bitmap backwards-compatible wrapper around tiled `EditorCanvas`.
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
    val singleTile = remember(bitmap) { listOf(CaptureTile(bitmap = bitmap, topPx = 0)) }
    EditorCanvas(
        tiles = singleTile,
        document = document,
        selectedId = selectedId,
        statusBarHeightPx = statusBarHeightPx,
        isPreviewSolid = isPreviewSolid,
        isDarkTheme = isDarkTheme,
        isVeilPlaying = isVeilPlaying,
        onSelectItem = onSelectItem,
        onToggleItem = onToggleItem,
        onAddManualItem = onAddManualItem,
        onPreviewBoundsChange = onPreviewBoundsChange,
        onCommitBoundsChange = onCommitBoundsChange,
        onRevertBoundsPreview = onRevertBoundsPreview,
        modifier = modifier
    )
}

/**
 * Layer 2 LumaVeil Editor Canvas (Single & Tiled Long Screenshots):
 * - Renders only tiles overlapping the active viewport at crisp 1:1 native resolution (avoids
 *   Android's 100MB RecordingCanvas limit and GL_MAX_TEXTURE_SIZE blackouts).
 * - In scrollable long-image mode, applies a `±25°` narrow vertical scroll cone (`12dp` sample
 *   distance) so vertical swipes scroll smoothly with momentum while outer-fan horizontal AND
 *   diagonal strokes directly draw single-line or multi-line redaction boxes.
 * - Selected boxes expose 4 corners + top/bottom edge resize handles; unselected boxes yield to
 *   vertical-cone scrolling while preserving tap-to-toggle.
 * - Dual-finger pinch-to-zoom & pan work globally in both single and long-screenshot modes.
 */
@Composable
fun EditorCanvas(
    tiles: List<CaptureTile>,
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
    animateIntroScrollToTop: Boolean = false,
    introReplayKey: Int = 0,
    modifier: Modifier = Modifier
) {
    val cachedTiles = remember(tiles) {
        tiles.filter { !it.bitmap.isRecycled && it.width > 0 && it.height > 0 }
            .map { tile -> tile to tile.bitmap.asImageBitmap() }
    }
    val imgW = remember(tiles) { tiles.firstOrNull()?.width?.coerceAtLeast(1) ?: 1 }
    val imgH = remember(tiles) { tiles.maxOfOrNull { it.bottomPx }?.coerceAtLeast(1) ?: 1 }

    val density = LocalDensity.current
    val densityScalar = density.density
    val tapSlopPx = with(density) { 8.dp.toPx() }
    val coneSampleSlopPx = with(density) { 12.dp.toPx() }
    val drawMinSlopPx = with(density) { 10.dp.toPx() }
    val handleHitRadiusPx = with(density) { 24.dp.toPx() }
    val edgeHandleHitRadiusPx = with(density) { 20.dp.toPx() }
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
    var mistGlReady by remember(tiles) { mutableStateOf(false) }

    // Viewport pan / zoom / scroll state (always clamped against current canvasSize & image size)
    var zoom by remember(tiles) { mutableFloatStateOf(1f) }
    var panX by remember(tiles) { mutableFloatStateOf(0f) }
    var scrollY by remember(tiles) { mutableFloatStateOf(0f) }
    var lastScrollInteractionMs by remember(tiles) { mutableLongStateOf(0L) }
    val scrollbarAlpha = remember(tiles) { Animatable(0f) }

    val uiScope = rememberCoroutineScope()
    var activeMotionJob by remember(tiles) { mutableStateOf<Job?>(null) }
    var introPlayedKey by remember(tiles) { mutableStateOf(-1) }

    fun cancelActiveViewportMotion() {
        activeMotionJob?.cancel()
        activeMotionJob = null
    }

    fun markScrollActivity() {
        lastScrollInteractionMs = System.currentTimeMillis()
        uiScope.launch {
            if (scrollbarAlpha.value < 0.95f) {
                scrollbarAlpha.snapTo(1f)
            }
        }
    }

    LaunchedEffect(lastScrollInteractionMs) {
        if (lastScrollInteractionMs <= 0L) return@LaunchedEffect
        delay(850L)
        scrollbarAlpha.animateTo(0f, tween(durationMillis = 280, easing = LinearEasing))
    }

    // Smooth 400ms FastOutSlowIn scroll-to-top when entering from finished long capture / sandbox
    LaunchedEffect(tiles, animateIntroScrollToTop, introReplayKey, canvasSize) {
        if (!animateIntroScrollToTop || canvasSize.width <= 0 || canvasSize.height <= 0) return@LaunchedEffect
        if (introPlayedKey == introReplayKey) return@LaunchedEffect
        val initTransform = LongScrollGestureMath.computeViewportTransform(
            canvasW = canvasSize.width,
            canvasH = canvasSize.height,
            imgW = imgW,
            imgH = imgH,
            zoom = 1f,
            panX = 0f,
            scrollY = 0f
        )
        introPlayedKey = introReplayKey
        if (initTransform.maxScrollY <= 1f) return@LaunchedEffect

        cancelActiveViewportMotion()
        zoom = 1f
        panX = 0f
        scrollY = initTransform.maxScrollY
        markScrollActivity()

        val anim = Animatable(initTransform.maxScrollY)
        activeMotionJob = uiScope.launch {
            try {
                anim.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(
                        durationMillis = 400,
                        easing = FastOutSlowInEasing
                    )
                ) {
                    scrollY = value.coerceIn(0f, initTransform.maxScrollY)
                }
                scrollY = 0f
            } finally {
                markScrollActivity()
            }
        }
    }

    LaunchedEffect(isPreviewSolid) {
        if (isPreviewSolid) {
            mistGlReady = false
        }
    }

    val boxAnimMap = remember(tiles) {
        mutableStateMapOf<String, BoxAnimState>()
    }
    var initializedFirstBatch by remember(tiles) { mutableStateOf(false) }

    DisposableEffect(tiles) {
        onDispose {
            cancelActiveViewportMotion()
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
                    created.animJob = uiScope.launch {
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
                existing.animJob = uiScope.launch {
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

    val effectiveStatusBarPx = if (statusBarHeightPx in 1 until (imgH / 3)) statusBarHeightPx else 0

    fun currentTransform(): LongScrollGestureMath.CanvasViewportTransform {
        return LongScrollGestureMath.computeViewportTransform(
            canvasW = canvasSize.width,
            canvasH = canvasSize.height,
            imgW = imgW,
            imgH = imgH,
            zoom = zoom,
            panX = panX,
            scrollY = scrollY
        )
    }

    val transform = currentTransform()
    val viewportRect = RectF(
        transform.left,
        transform.top,
        transform.left + transform.width,
        transform.top + transform.height
    )

    SideEffect {
        if (canvasSize.width > 0 && canvasSize.height > 0 && transform.baseScale > 0.05f) {
            RedactionMistSnapshotState.lastScreenScale = transform.baseScale
            RedactionMistSnapshotState.lastBitmapWidth = imgW
            RedactionMistSnapshotState.lastBitmapHeight = imgH
        }
    }

    // Collect ONLY visible active Phase 1 or mid-Apparition Phase 2 boxes for the GLES30 mist layer
    val cullPadPx = 36f * densityScalar
    val mistBoxes = if (!isPreviewSolid && canvasSize.width > 0 && canvasSize.height > 0) {
        val viewW = canvasSize.width.toFloat()
        val viewH = canvasSize.height.toFloat()
        document.items.mapNotNull { item ->
            val anim = boxAnimMap[item.id]
            val isPhase2 = anim?.isPhase2 ?: !item.isEnabled
            val prog = anim?.progress?.value ?: if (initializedFirstBatch && item.isEnabled) 0f else 1f
            if (isPhase2 && prog >= 0.995f) return@mapNotNull null

            val sr = transform.imageRectToScreen(item.bounds)
            if (sr.bottom < -cullPadPx || sr.top > viewH + cullPadPx ||
                sr.right < -cullPadPx || sr.left > viewW + cullPadPx
            ) {
                return@mapNotNull null
            }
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
        // Layer A: Tiled base screenshot (viewport-culled) + status bar crop overlay + static mist fallback
        Canvas(modifier = Modifier.fillMaxSize()) {
            val drawTransform = LongScrollGestureMath.computeViewportTransform(
                canvasW = size.width.roundToInt(),
                canvasH = size.height.roundToInt(),
                imgW = imgW,
                imgH = imgH,
                zoom = zoom,
                panX = panX,
                scrollY = scrollY
            )

            val dstLeft = drawTransform.left.roundToInt()
            val dstRight = (drawTransform.left + drawTransform.width).roundToInt()
            val dstWidth = (dstRight - dstLeft).coerceAtLeast(1)

            for ((tile, tileImageBitmap) in cachedTiles) {
                if (tile.bitmap.isRecycled) continue
                val tileTopScreen = drawTransform.top + tile.topPx * drawTransform.scale
                val tileBottomScreen = drawTransform.top + tile.bottomPx * drawTransform.scale
                if (tileBottomScreen < -2f || tileTopScreen > size.height + 2f) continue

                val dstTop = tileTopScreen.roundToInt()
                val dstBottom = tileBottomScreen.roundToInt()
                val dstH = (dstBottom - dstTop).coerceAtLeast(1)
                drawImage(
                    image = tileImageBitmap,
                    dstOffset = IntOffset(dstLeft, dstTop),
                    dstSize = IntSize(dstWidth, dstH)
                )
            }

            if (document.cropStatusBar && effectiveStatusBarPx > 0) {
                val cropScreenH = effectiveStatusBarPx * drawTransform.scale
                val cropBottom = drawTransform.top + cropScreenH
                if (cropBottom > 0f && drawTransform.top < size.height) {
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
                            start = Offset(drawTransform.left, cropBottom),
                            end = Offset(drawTransform.left + drawTransform.width, cropBottom),
                            strokeWidth = 2.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 10f), 0f)
                        )
                    }
                }
            }

            if (!isPreviewSolid && !mistGlReady) {
                val nativeCanvas = drawContext.canvas.nativeCanvas
                document.items.forEach { item ->
                    if (!item.isEnabled) return@forEach
                    val sr = drawTransform.imageRectToScreen(item.bounds)
                    if (sr.bottom < -cullPadPx || sr.top > size.height + cullPadPx) return@forEach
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

        // Layer B: Shared transparent OpenGL ES 3.0 Phase 1 flowing mist + viewport-sliced Phase 2 Apparition
        if (!isPreviewSolid) {
            RedactionMistOverlay(
                tiles = tiles,
                viewportRect = viewportRect,
                boxes = mistBoxes,
                isDarkTheme = isDarkTheme,
                paused = isVeilPlaying,
                onFirstFrameReady = { mistGlReady = true },
                modifier = Modifier.fillMaxSize()
            )
        }

        // Layer C: Unified gesture layer + frosted glass chrome + subtle edge scrollbar
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(tiles, effectiveStatusBarPx) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (latestPreviewSolid) return@awaitEachGesture

                        cancelActiveViewportMotion()

                        val initialTransform = currentTransform()
                        if (!initialTransform.containsScreenPoint(down.position.x, down.position.y)) {
                            return@awaitEachGesture
                        }

                        val doc = latestDoc
                        val minImageY = if (doc.cropStatusBar) effectiveStatusBarPx.toFloat() else 0f
                        val startScreenPt = down.position
                        val startImagePt = initialTransform.screenToImageOffset(startScreenPt, imgW, imgH)
                        val canScrollV = initialTransform.canScrollVertically

                        // 1. Check 4 corner handles + top/bottom edge midpoint handles of currently selected active box
                        var activeGesture: ActiveGesture? = null
                        val selectedItem = doc.items.firstOrNull { it.id == latestSelectedId && it.isEnabled }
                        if (selectedItem != null) {
                            val sr = initialTransform.imageRectToScreen(selectedItem.bounds)
                            val dynamicCornerRadius = min(
                                handleHitRadiusPx,
                                max(minHandleHitRadiusPx, min(sr.width(), sr.height()) * 0.34f)
                            )
                            val corners = listOf(
                                ResizeHandle.NW to Offset(sr.left - bracketOutsetSelectedPx, sr.top - bracketOutsetSelectedPx),
                                ResizeHandle.NE to Offset(sr.right + bracketOutsetSelectedPx, sr.top - bracketOutsetSelectedPx),
                                ResizeHandle.SW to Offset(sr.left - bracketOutsetSelectedPx, sr.bottom + bracketOutsetSelectedPx),
                                ResizeHandle.SE to Offset(sr.right + bracketOutsetSelectedPx, sr.bottom + bracketOutsetSelectedPx)
                            )
                            val hitCorner = corners.minByOrNull { (_, pos) ->
                                hypot(startScreenPt.x - pos.x, startScreenPt.y - pos.y)
                            }
                            val hitHandle: ResizeHandle? = when {
                                hitCorner != null &&
                                    hypot(startScreenPt.x - hitCorner.second.x, startScreenPt.y - hitCorner.second.y) <= dynamicCornerRadius -> {
                                    hitCorner.first
                                }
                                sr.width() >= 44f * densityScalar -> {
                                    val edgeRadius = min(edgeHandleHitRadiusPx, max(minHandleHitRadiusPx, sr.height() * 0.28f))
                                    val topMid = Offset(sr.centerX(), sr.top - bracketOutsetSelectedPx * 0.5f)
                                    val botMid = Offset(sr.centerX(), sr.bottom + bracketOutsetSelectedPx * 0.5f)
                                    val dTop = hypot(startScreenPt.x - topMid.x, startScreenPt.y - topMid.y)
                                    val dBot = hypot(startScreenPt.x - botMid.x, startScreenPt.y - botMid.y)
                                    when {
                                        dTop <= edgeRadius && dTop <= dBot -> ResizeHandle.N
                                        dBot <= edgeRadius -> ResizeHandle.S
                                        else -> null
                                    }
                                }
                                else -> null
                            }

                            if (hitHandle != null) {
                                val tapInsideBox = startScreenPt.x in (sr.left - 8f)..(sr.right + 8f) &&
                                    startScreenPt.y in (sr.top - 8f)..(sr.bottom + 8f)
                                activeGesture = ActiveGesture.Resize(
                                    itemId = selectedItem.id,
                                    handle = hitHandle,
                                    startScreenPt = startScreenPt,
                                    startImagePt = startImagePt,
                                    origBounds = RectF(selectedItem.bounds),
                                    tapInsideBox = tapInsideBox
                                )
                            }
                        }

                        // 2. Check hit on any existing redaction block (top-most first)
                        if (activeGesture == null) {
                            val hitItem = doc.items.asReversed().firstOrNull { item ->
                                val sr = initialTransform.imageRectToScreen(item.bounds)
                                startScreenPt.x in (sr.left - 8f)..(sr.right + 8f) &&
                                    startScreenPt.y in (sr.top - 8f)..(sr.bottom + 8f)
                            }
                            if (hitItem != null) {
                                activeGesture = if (hitItem.id == latestSelectedId && hitItem.isEnabled) {
                                    ActiveGesture.PressSelectedItem(
                                        itemId = hitItem.id,
                                        startScreenPt = startScreenPt,
                                        startImagePt = startImagePt,
                                        origBounds = RectF(hitItem.bounds)
                                    )
                                } else {
                                    ActiveGesture.PressUnselectedItem(
                                        itemId = hitItem.id,
                                        wasEnabled = hitItem.isEnabled,
                                        startScreenPt = startScreenPt,
                                        startImagePt = startImagePt,
                                        origBounds = RectF(hitItem.bounds)
                                    )
                                }
                            }
                        }

                        // 3. Empty space -> vertical cone scroll arbitration (when scrollable) or direct draw
                        if (activeGesture == null) {
                            val canDrawAtStart = !(doc.cropStatusBar && startImagePt.y < minImageY)
                            activeGesture = if (canScrollV) {
                                ActiveGesture.PendingEmptySpace(
                                    startScreenPt = startScreenPt,
                                    startImagePt = startImagePt,
                                    canDrawAtStart = canDrawAtStart
                                )
                            } else {
                                if (!canDrawAtStart) return@awaitEachGesture
                                ActiveGesture.DrawManual(
                                    startScreenPt = startScreenPt,
                                    startImagePt = startImagePt,
                                    currentImagePt = startImagePt
                                )
                            }
                        }

                        var gesture: ActiveGesture = activeGesture
                        down.consume()

                        val velocityTracker = VelocityTracker()
                        velocityTracker.addPosition(down.uptimeMillis, down.position)

                        val minBoxW = max(60f, imgW * 0.06f)
                        val minBoxH = max(40f, imgW * 0.032f)
                        var completedNormally = false

                        fun launchVerticalFling(velocityY: Float) {
                            val t = currentTransform()
                            if (t.maxScrollY <= 1f || abs(velocityY) < 140f) return
                            cancelActiveViewportMotion()
                            val anim = Animatable(scrollY)
                            activeMotionJob = uiScope.launch {
                                try {
                                    anim.animateDecay(
                                        initialVelocity = -velocityY,
                                        animationSpec = exponentialDecay(frictionMultiplier = 1.65f)
                                    ) {
                                        val maxY = currentTransform().maxScrollY
                                        val clamped = value.coerceIn(0f, maxY)
                                        scrollY = clamped
                                        if ((clamped <= 0f && velocity < 0f) || (clamped >= maxY && velocity > 0f)) {
                                            cancelActiveViewportMotion()
                                        }
                                    }
                                } finally {
                                    markScrollActivity()
                                }
                            }
                        }

                        fun revertPendingPreviewIfAny(g: ActiveGesture) {
                            when (g) {
                                is ActiveGesture.Resize -> if (g.resizing) latestOnRevertBoundsPreview()
                                is ActiveGesture.PressSelectedItem -> if (g.dragging) latestOnRevertBoundsPreview()
                                is ActiveGesture.PressUnselectedItem -> if (g.mode == UnselectedMode.MOVE_BOX) latestOnRevertBoundsPreview()
                                else -> Unit
                            }
                        }

                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val pressedChanges = event.changes.filter { it.pressed }

                                // Global 2-finger pinch-to-zoom + pan takes precedence over any single-finger state
                                if (pressedChanges.size >= 2) {
                                    val (centroid, span) = computeCentroidAndSpan(pressedChanges)
                                    if (gesture !is ActiveGesture.PinchZoomPan) {
                                        draftRectImage = null
                                        revertPendingPreviewIfAny(gesture)
                                        gesture = ActiveGesture.PinchZoomPan(
                                            lastCentroid = centroid,
                                            lastSpan = span
                                        )
                                    } else {
                                        val g = gesture as ActiveGesture.PinchZoomPan
                                        val zoomFactor = if (g.lastSpan > 12f && span > 12f) {
                                            (span / g.lastSpan).coerceIn(0.6f, 1.6f)
                                        } else {
                                            1f
                                        }
                                        val panDelta = centroid - g.lastCentroid
                                        val curT = currentTransform()
                                        val updated = LongScrollGestureMath.applyPinchZoomPan(
                                            current = curT,
                                            canvasW = canvasSize.width,
                                            canvasH = canvasSize.height,
                                            imgW = imgW,
                                            imgH = imgH,
                                            centroidX = centroid.x,
                                            centroidY = centroid.y,
                                            zoomFactor = zoomFactor,
                                            panDeltaX = panDelta.x,
                                            panDeltaY = panDelta.y
                                        )
                                        zoom = updated.zoom
                                        panX = updated.panX
                                        scrollY = updated.scrollY
                                        g.lastCentroid = centroid
                                        g.lastSpan = span
                                        if (curT.maxScrollY > 1f) markScrollActivity()
                                    }
                                    event.changes.forEach { it.consume() }
                                    continue
                                }

                                // Once entered pinch-zoom, wait until all fingers lift so releasing 1 finger never draws
                                if (gesture is ActiveGesture.PinchZoomPan) {
                                    event.changes.forEach { it.consume() }
                                    if (pressedChanges.isEmpty()) {
                                        completedNormally = true
                                        break
                                    }
                                    continue
                                }

                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                val curScreenPt = change.position
                                val curTransform = currentTransform()
                                val curImagePt = curTransform.screenToImageOffset(curScreenPt, imgW, imgH)
                                velocityTracker.addPosition(change.uptimeMillis, curScreenPt)

                                if (!change.pressed) {
                                    when (val g = gesture) {
                                        is ActiveGesture.Resize -> {
                                            if (g.resizing) {
                                                latestOnCommitBoundsChange()
                                            } else if (g.tapInsideBox) {
                                                latestOnToggleItem(g.itemId)
                                            }
                                        }
                                        is ActiveGesture.PressSelectedItem -> {
                                            if (g.dragging) {
                                                latestOnCommitBoundsChange()
                                            } else {
                                                latestOnToggleItem(g.itemId)
                                            }
                                        }
                                        is ActiveGesture.PressUnselectedItem -> {
                                            when (g.mode) {
                                                UnselectedMode.MOVE_BOX -> latestOnCommitBoundsChange()
                                                UnselectedMode.SCROLL -> launchVerticalFling(velocityTracker.calculateVelocity().y)
                                                UnselectedMode.PENDING -> {
                                                    val moved = hypot(
                                                        curScreenPt.x - g.startScreenPt.x,
                                                        curScreenPt.y - g.startScreenPt.y
                                                    )
                                                    if (moved < coneSampleSlopPx) {
                                                        latestOnToggleItem(g.itemId)
                                                    }
                                                }
                                            }
                                        }
                                        is ActiveGesture.PendingEmptySpace -> {
                                            when (g.mode) {
                                                EmptyMode.SCROLL -> launchVerticalFling(velocityTracker.calculateVelocity().y)
                                                EmptyMode.DRAW -> {
                                                    draftRectImage = null
                                                    val rect = computeManualStrokeRect(
                                                        start = g.startImagePt,
                                                        end = curImagePt,
                                                        imgW = imgW,
                                                        imgH = imgH,
                                                        minY = minImageY
                                                    )
                                                    latestOnAddManualItem(rect)
                                                }
                                                EmptyMode.PENDING -> latestOnSelectItem(null)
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
                                        is ActiveGesture.PinchZoomPan -> Unit
                                    }
                                    completedNormally = true
                                    change.consume()
                                    break
                                }

                                when (val g = gesture) {
                                    is ActiveGesture.Resize -> {
                                        val movedScreen = hypot(
                                            curScreenPt.x - g.startScreenPt.x,
                                            curScreenPt.y - g.startScreenPt.y
                                        )
                                        if (!g.resizing && movedScreen >= tapSlopPx) {
                                            g.resizing = true
                                        }
                                        if (g.resizing) {
                                            val resized = applyHandleResize(
                                                handle = g.handle,
                                                orig = g.origBounds,
                                                dx = curImagePt.x - g.startImagePt.x,
                                                dy = curImagePt.y - g.startImagePt.y,
                                                imgW = imgW,
                                                imgH = imgH,
                                                minBoxW = minBoxW,
                                                minBoxH = minBoxH,
                                                minImageY = minImageY
                                            )
                                            latestOnPreviewBoundsChange(g.itemId, resized)
                                        }
                                    }
                                    is ActiveGesture.PressSelectedItem -> {
                                        val movedScreen = hypot(
                                            curScreenPt.x - g.startScreenPt.x,
                                            curScreenPt.y - g.startScreenPt.y
                                        )
                                        if (!g.dragging && movedScreen >= tapSlopPx) {
                                            g.dragging = true
                                        }
                                        if (g.dragging) {
                                            val moved = applyBoxMove(
                                                orig = g.origBounds,
                                                dx = curImagePt.x - g.startImagePt.x,
                                                dy = curImagePt.y - g.startImagePt.y,
                                                imgW = imgW,
                                                imgH = imgH,
                                                minImageY = minImageY
                                            )
                                            latestOnPreviewBoundsChange(g.itemId, moved)
                                        }
                                    }
                                    is ActiveGesture.PressUnselectedItem -> {
                                        if (g.mode == UnselectedMode.PENDING) {
                                            val dxTotal = curScreenPt.x - g.startScreenPt.x
                                            val dyTotal = curScreenPt.y - g.startScreenPt.y
                                            val dist = hypot(dxTotal, dyTotal)
                                            val threshold = if (canScrollV) coneSampleSlopPx else tapSlopPx
                                            if (dist >= threshold) {
                                                if (canScrollV && LongScrollGestureMath.isWithinVerticalScrollCone(dxTotal, dyTotal)) {
                                                    g.mode = UnselectedMode.SCROLL
                                                    val nextScroll = (scrollY - dyTotal).coerceIn(0f, curTransform.maxScrollY)
                                                    scrollY = nextScroll
                                                    g.lastScreenPt = curScreenPt
                                                    markScrollActivity()
                                                } else if (g.wasEnabled) {
                                                    g.mode = UnselectedMode.MOVE_BOX
                                                    val moved = applyBoxMove(
                                                        orig = g.origBounds,
                                                        dx = curImagePt.x - g.startImagePt.x,
                                                        dy = curImagePt.y - g.startImagePt.y,
                                                        imgW = imgW,
                                                        imgH = imgH,
                                                        minImageY = minImageY
                                                    )
                                                    latestOnPreviewBoundsChange(g.itemId, moved)
                                                } else if (canScrollV) {
                                                    // Disabled box outside cone: ignore move
                                                    g.lastScreenPt = curScreenPt
                                                }
                                            }
                                        } else if (g.mode == UnselectedMode.SCROLL) {
                                            val deltaY = curScreenPt.y - g.lastScreenPt.y
                                            scrollY = (scrollY - deltaY).coerceIn(0f, curTransform.maxScrollY)
                                            if (curTransform.canPanHorizontally) {
                                                val deltaX = curScreenPt.x - g.lastScreenPt.x
                                                panX = (panX - deltaX).coerceIn(0f, curTransform.maxPanX)
                                            }
                                            g.lastScreenPt = curScreenPt
                                            markScrollActivity()
                                        } else if (g.mode == UnselectedMode.MOVE_BOX) {
                                            val moved = applyBoxMove(
                                                orig = g.origBounds,
                                                dx = curImagePt.x - g.startImagePt.x,
                                                dy = curImagePt.y - g.startImagePt.y,
                                                imgW = imgW,
                                                imgH = imgH,
                                                minImageY = minImageY
                                            )
                                            latestOnPreviewBoundsChange(g.itemId, moved)
                                        }
                                    }
                                    is ActiveGesture.PendingEmptySpace -> {
                                        when (g.mode) {
                                            EmptyMode.PENDING -> {
                                                val dxTotal = curScreenPt.x - g.startScreenPt.x
                                                val dyTotal = curScreenPt.y - g.startScreenPt.y
                                                if (hypot(dxTotal, dyTotal) >= coneSampleSlopPx) {
                                                    if (LongScrollGestureMath.isWithinVerticalScrollCone(dxTotal, dyTotal)) {
                                                        g.mode = EmptyMode.SCROLL
                                                        scrollY = (scrollY - dyTotal).coerceIn(0f, curTransform.maxScrollY)
                                                        g.lastScreenPt = curScreenPt
                                                        markScrollActivity()
                                                    } else if (g.canDrawAtStart) {
                                                        g.mode = EmptyMode.DRAW
                                                        g.currentImagePt = curImagePt
                                                        draftRectImage = computeManualStrokeRect(
                                                            start = g.startImagePt,
                                                            end = curImagePt,
                                                            imgW = imgW,
                                                            imgH = imgH,
                                                            minY = minImageY
                                                        )
                                                    } else {
                                                        g.mode = EmptyMode.SCROLL
                                                        scrollY = (scrollY - dyTotal).coerceIn(0f, curTransform.maxScrollY)
                                                        g.lastScreenPt = curScreenPt
                                                        markScrollActivity()
                                                    }
                                                }
                                            }
                                            EmptyMode.SCROLL -> {
                                                val deltaY = curScreenPt.y - g.lastScreenPt.y
                                                scrollY = (scrollY - deltaY).coerceIn(0f, curTransform.maxScrollY)
                                                if (curTransform.canPanHorizontally) {
                                                    val deltaX = curScreenPt.x - g.lastScreenPt.x
                                                    panX = (panX - deltaX).coerceIn(0f, curTransform.maxPanX)
                                                }
                                                g.lastScreenPt = curScreenPt
                                                markScrollActivity()
                                            }
                                            EmptyMode.DRAW -> {
                                                g.currentImagePt = curImagePt
                                                draftRectImage = computeManualStrokeRect(
                                                    start = g.startImagePt,
                                                    end = curImagePt,
                                                    imgW = imgW,
                                                    imgH = imgH,
                                                    minY = minImageY
                                                )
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
                                    is ActiveGesture.PinchZoomPan -> Unit
                                }
                                change.consume()
                            }
                        } finally {
                            draftRectImage = null
                            if (!completedNormally) {
                                revertPendingPreviewIfAny(gesture)
                            }
                        }
                    }
                }
        ) {
            val drawTransform = LongScrollGestureMath.computeViewportTransform(
                canvasW = size.width.roundToInt(),
                canvasH = size.height.roundToInt(),
                imgW = imgW,
                imgH = imgH,
                zoom = zoom,
                panX = panX,
                scrollY = scrollY
            )

            document.items.forEach { item ->
                val sr = drawTransform.imageRectToScreen(item.bounds)
                if (sr.bottom < -cullPadPx || sr.top > size.height + cullPadPx) return@forEach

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
                    sr = sr,
                    isEnabled = item.isEnabled,
                    isSelected = item.id == selectedId && item.isEnabled,
                    showVerticalResizePills = drawTransform.isLongImage,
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

                // Subtle auto-fading vertical scrollbar thumb for long screenshots
                if (drawTransform.maxScrollY > 1f && scrollbarAlpha.value > 0.01f) {
                    val trackTop = 48.dp.toPx()
                    val trackBottom = (size.height - 96.dp.toPx()).coerceAtLeast(trackTop + 40.dp.toPx())
                    val trackH = trackBottom - trackTop
                    val visibleFraction = (size.height / drawTransform.height).coerceIn(0.06f, 0.9f)
                    val thumbH = (trackH * visibleFraction).coerceIn(28.dp.toPx(), trackH)
                    val scrollFraction = (drawTransform.scrollY / drawTransform.maxScrollY).coerceIn(0f, 1f)
                    val thumbTop = trackTop + (trackH - thumbH) * scrollFraction
                    val thumbW = 3.5.dp.toPx()
                    val thumbLeft = size.width - thumbW - 4.dp.toPx()
                    val thumbColor = if (isDarkTheme) {
                        Color.White.copy(alpha = 0.42f * scrollbarAlpha.value)
                    } else {
                        Color(0xFF0F172A).copy(alpha = 0.34f * scrollbarAlpha.value)
                    }
                    drawRoundRect(
                        color = thumbColor,
                        topLeft = Offset(thumbLeft, thumbTop),
                        size = Size(thumbW, thumbH),
                        cornerRadius = CornerRadius(thumbW, thumbW)
                    )
                }
            }
        }
    }
}

private fun computeCentroidAndSpan(changes: List<PointerInputChange>): Pair<Offset, Float> {
    var cx = 0f
    var cy = 0f
    for (c in changes) {
        cx += c.position.x
        cy += c.position.y
    }
    val inv = 1f / changes.size.coerceAtLeast(1)
    val centroid = Offset(cx * inv, cy * inv)
    var spanSum = 0f
    for (c in changes) {
        spanSum += hypot(c.position.x - centroid.x, c.position.y - centroid.y)
    }
    return centroid to (spanSum * inv * 2f)
}

private fun applyHandleResize(
    handle: ResizeHandle,
    orig: RectF,
    dx: Float,
    dy: Float,
    imgW: Int,
    imgH: Int,
    minBoxW: Float,
    minBoxH: Float,
    minImageY: Float
): RectF {
    val safeMinW = min(minBoxW, orig.width().coerceAtLeast(1f))
    val safeMinH = min(minBoxH, orig.height().coerceAtLeast(1f))
    val safeMinY = min(minImageY, orig.top.coerceAtLeast(0f))
    var l = orig.left
    var t = orig.top
    var r = orig.right
    var b = orig.bottom

    val maxL = (orig.right - safeMinW).coerceAtLeast(0f)
    val maxR = max(imgW.toFloat(), orig.right)
    val minR = (orig.left + safeMinW).coerceAtMost(maxR)
    val maxT = (orig.bottom - safeMinH).coerceAtLeast(0f)
    val minT = safeMinY.coerceAtMost(maxT)
    val maxB = max(imgH.toFloat(), orig.bottom)
    val minB = (orig.top + safeMinH).coerceAtMost(maxB)

    when (handle) {
        ResizeHandle.NW -> {
            l = (orig.left + dx).coerceIn(0f, maxL)
            t = (orig.top + dy).coerceIn(minT, maxT)
        }
        ResizeHandle.NE -> {
            r = (orig.right + dx).coerceIn(minR, maxR)
            t = (orig.top + dy).coerceIn(minT, maxT)
        }
        ResizeHandle.SW -> {
            l = (orig.left + dx).coerceIn(0f, maxL)
            b = (orig.bottom + dy).coerceIn(minB, maxB)
        }
        ResizeHandle.SE -> {
            r = (orig.right + dx).coerceIn(minR, maxR)
            b = (orig.bottom + dy).coerceIn(minB, maxB)
        }
        ResizeHandle.N -> {
            t = (orig.top + dy).coerceIn(minT, maxT)
        }
        ResizeHandle.S -> {
            b = (orig.bottom + dy).coerceIn(minB, maxB)
        }
    }
    return RectF(l, t, r, b)
}

private fun applyBoxMove(
    orig: RectF,
    dx: Float,
    dy: Float,
    imgW: Int,
    imgH: Int,
    minImageY: Float
): RectF {
    val w = orig.width().coerceAtLeast(1f)
    val h = orig.height().coerceAtLeast(1f)
    val maxL = (imgW - w).coerceAtLeast(0f)
    val safeMinY = min(minImageY, (imgH - h).coerceAtLeast(0f))
    val maxT = (imgH - h).coerceAtLeast(safeMinY)
    val nl = (orig.left + dx).coerceIn(0f, maxL)
    val nt = (orig.top + dy).coerceIn(safeMinY, maxT)
    return RectF(nl, nt, nl + w, nt + h)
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
    sr: RectF,
    isEnabled: Boolean,
    isSelected: Boolean,
    showVerticalResizePills: Boolean,
    isPreviewSolid: Boolean,
    isDarkTheme: Boolean,
    bracketAlpha: Float,
    cancelledAlpha: Float
) {
    if (isPreviewSolid) {
        if (!isEnabled) return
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
        if (isSelected && showVerticalResizePills && sr.width() >= 44.dp.toPx()) {
            drawVerticalResizeEdgePills(
                sr = sr,
                isDarkTheme = isDarkTheme,
                alpha = bracketAlpha
            )
        }
    }
}

private fun DrawScope.drawVerticalResizeEdgePills(
    sr: RectF,
    isDarkTheme: Boolean,
    alpha: Float
) {
    val pillW = min(20.dp.toPx(), sr.width() * 0.28f)
    val pillH = 2.6.dp.toPx()
    val pillColor = if (isDarkTheme) {
        Color(0xFF60A5FA).copy(alpha = 0.85f * alpha)
    } else {
        Color(0xFF2563EB).copy(alpha = 0.78f * alpha)
    }
    val cx = sr.centerX()
    drawRoundRect(
        color = pillColor,
        topLeft = Offset(cx - pillW * 0.5f, sr.top - pillH * 0.5f),
        size = Size(pillW, pillH),
        cornerRadius = CornerRadius(pillH, pillH)
    )
    drawRoundRect(
        color = pillColor,
        topLeft = Offset(cx - pillW * 0.5f, sr.bottom - pillH * 0.5f),
        size = Size(pillW, pillH),
        cornerRadius = CornerRadius(pillH, pillH)
    )
}

/**
 * Delicate dual-layer frosted-glass rim flush with the redaction box and its rounded corners.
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

    val innerStrokeW = 1.0.dp.toPx()
    val innerInset = innerStrokeW * 0.5f
    val innerW = (w - innerStrokeW).coerceAtLeast(0f)
    val innerH = (h - innerStrokeW).coerceAtLeast(0f)
    val innerCornerR = (cornerR - innerInset).coerceAtLeast(0f)

    val innerColor = if (isDarkTheme) {
        val baseAlpha = if (isSelected) 0.40f else 0.24f
        Color.White.copy(alpha = baseAlpha * alpha)
    } else {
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
