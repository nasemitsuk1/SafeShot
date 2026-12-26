package com.safeshot.app.ui

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.safeshot.app.animation.EditorTransitionBitmapBuilder
import com.safeshot.app.animation.LumaVeilOverlay
import com.safeshot.app.animation.LumaVeilThemeMode
import com.safeshot.app.capture.CaptureSessionStore
import com.safeshot.app.capture.CaptureSettingsStore
import com.safeshot.app.capture.Frame1ScanOutcome
import com.safeshot.app.capture.SafeShotAccessibilityService
import com.safeshot.app.capture.longshot.LongCaptureStartRequest
import com.safeshot.app.capture.longshot.LongScreenshotStitcher
import com.safeshot.app.detection.PrivacyDetectorRegistry
import com.safeshot.app.editor.DefaultEditorStateController
import com.safeshot.app.editor.EditorCanvas
import com.safeshot.app.export.MediaStoreSafeExporter
import com.safeshot.app.model.CaptureResult
import com.safeshot.app.model.CaptureSource
import com.safeshot.app.model.EditorDocument
import com.safeshot.app.model.RedactionItem
import com.safeshot.app.notification.LiveCaptureCapsuleManager
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.random.Random

class EditorActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION") overridePendingTransition(0, 0)
        }

        super.onCreate(savedInstanceState)
        PrivacyDetectorRegistry.configure(applicationContext)
        PrivacyDetectorRegistry.ensureInitialized(applicationContext)
        CaptureSessionStore.restoreIfEmpty(applicationContext)
        requestHighRefreshRate()
        enableEdgeToEdge()
        setContent {
            SafeShotTheme {
                val result by CaptureSessionStore.latestResult.collectAsState()
                val capture = result
                if (capture == null || !capture.hasValidImage) {
                    EmptyCaptureFallback(
                        onOpenDebug = {
                            startActivity(Intent(this, CaptureDebugActivity::class.java))
                            finish()
                        },
                        onClose = { finishSilently() }
                    )
                } else {
                    key(capture.capturedAtMillis) {
                        EditorScreen(
                            capture = capture,
                            onClose = { finishSilently() },
                            onLaunchShare = { redactedUri ->
                                startActivity(MediaStoreSafeExporter.buildShareIntent(redactedUri))
                            }
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        disableOpenTransition()
        super.onNewIntent(intent)
    }

    private fun finishSilently() {
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun disableOpenTransition() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun requestHighRefreshRate() {
        val activeDisplay = display ?: return
        val currentMode = activeDisplay.mode
        val bestMode = activeDisplay.supportedModes
            .filter {
                it.physicalWidth == currentMode.physicalWidth &&
                        it.physicalHeight == currentMode.physicalHeight
            }
            .maxByOrNull { it.refreshRate }
            ?: return
        val attrs = window.attributes
        if (attrs.preferredDisplayModeId != bestMode.modeId || attrs.preferredRefreshRate != bestMode.refreshRate) {
            attrs.preferredDisplayModeId = bestMode.modeId
            attrs.preferredRefreshRate = bestMode.refreshRate
            window.attributes = attrs
        }
    }
}

@Composable
private fun EditorScreen(
    capture: CaptureResult,
    onClose: () -> Unit,
    onLaunchShare: (Uri) -> Unit
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val systemDark = isSystemInDarkTheme()
    val tiles = capture.effectiveTiles
    val bitmap = tiles.firstOrNull()?.bitmap ?: return
    val isLongCapture = capture.isLongCapture
    val serviceRunning by SafeShotAccessibilityService.isRunning.collectAsState()

    val exporter = remember(context) { MediaStoreSafeExporter(context.applicationContext) }

    val initialBaseDocument = remember(capture.capturedAtMillis) {
        val shouldCropStatusBar = CaptureSettingsStore.getAutoCropStatusBar(context) &&
                capture.source != CaptureSource.SYSTEM_SHARE &&
                capture.statusBarHeightPx > 0
        capture.initialDocument ?: EditorDocument(
            cropStatusBar = shouldCropStatusBar,
            items = emptyList()
        )
    }

    val controller = remember(capture.capturedAtMillis) {
        DefaultEditorStateController(initialDocument = initialBaseDocument)
    }

    val uiState by controller.uiState.collectAsState()

    // LumaVeil transition settings & hoisted 4-layer session Light/Dark theme
    val animEnabled = remember(capture.capturedAtMillis) {
        CaptureSettingsStore.getAnimationEnabled(context)
    }
    val animDurationMs = remember(capture.capturedAtMillis) {
        CaptureSettingsStore.getAnimationDurationMs(context)
    }
    val animThemeMode = remember(capture.capturedAtMillis) {
        CaptureSettingsStore.getAnimationThemeMode(context)
    }
    val exportStyle = remember(capture.capturedAtMillis) {
        CaptureSettingsStore.getRedactionExportStyle(context)
    }

    var replayGeneration by remember(capture.capturedAtMillis) { mutableIntStateOf(0) }
    var longReplayGeneration by remember(capture.capturedAtMillis) { mutableIntStateOf(0) }

    // Resolved ONCE per capture/replay so all 4 layers (transition veil, mist boxes, glass rims,
    // bottom capsule) + exported PNG stay 100% synchronized even in Alternate / Random modes.
    val systemDarkKey = if (animThemeMode == LumaVeilThemeMode.SYSTEM) systemDark else false
    val sessionIsDark = remember(capture.capturedAtMillis, replayGeneration, animThemeMode, systemDarkKey) {
        if (replayGeneration == 0 && capture.preservedDarkTheme != null) {
            capture.preservedDarkTheme
        } else {
            when (animThemeMode) {
                LumaVeilThemeMode.SYSTEM -> systemDarkKey
                LumaVeilThemeMode.DARK -> true
                LumaVeilThemeMode.LIGHT -> false
                LumaVeilThemeMode.ALTERNATE -> CaptureSettingsStore.consumeNextAlternatingDark(context)
                LumaVeilThemeMode.RANDOM -> Random.nextBoolean()
            }
        }
    }

    // Long captures (and return-from-session aborts) skip full-screen LumaVeil so returning to
    // the editor feels seamless without flashing black/white.
    val shouldSkipVeil = isLongCapture || capture.skipTransitionAnimation
    var isPlayingVeil by remember(capture.capturedAtMillis) { mutableStateOf(animEnabled && !shouldSkipVeil) }
    var isScanning by remember(capture.capturedAtMillis) { mutableStateOf(capture.initialDocument == null) }
    // Unpause RedactionMistOverlay right when Phase 2 starts (via onPhase2Start) so Phase 1 has
    // dedicated GPU bandwidth and live GL mist is already flowing as Phase 2's cutout opens.
    var mistFlowActive by remember(capture.capturedAtMillis) { mutableStateOf(!animEnabled || shouldSkipVeil) }
    var targetPreviewBitmap by remember(capture.capturedAtMillis) { mutableStateOf<Bitmap?>(null) }
    var detectionCompleted by remember(capture.capturedAtMillis) {
        mutableStateOf(capture.initialDocument != null)
    }
    val shouldAnimateCapsuleIn = isLongCapture || (animEnabled && !capture.skipTransitionAnimation)
    val capsuleEntrance = remember(capture.capturedAtMillis) {
        Animatable(if (shouldAnimateCapsuleIn) 0f else 1f)
    }

    var initialScanJob by remember(capture.capturedAtMillis) { mutableStateOf<Job?>(null) }
    var launchingLongCapture by remember(capture.capturedAtMillis) { mutableStateOf(false) }

    // Run offline privacy detection ONCE per capture without ever wiping manual edits or re-running on theme changes.
    LaunchedEffect(capture.capturedAtMillis) {
        if (capture.initialDocument == null) {
            initialScanJob = coroutineContext[Job]
            isScanning = true
            try {
                val pending = CaptureSessionStore.getPendingInitialScan(capture.capturedAtMillis)
                var resolvedDoc: EditorDocument? = null
                var detected: List<RedactionItem>? = null
                if (pending != null) {
                    val outcome = try {
                        pending.await()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Frame1ScanOutcome.Failed(t.message ?: "pending scan failed")
                    }
                    if (outcome is Frame1ScanOutcome.Completed) {
                        resolvedDoc = outcome.document
                        detected = outcome.document.items
                    }
                }
                if (resolvedDoc == null) {
                    detected = withContext(Dispatchers.Default) {
                        try {
                            withTimeoutOrNull(3000L) {
                                PrivacyDetectorRegistry.activeDetector?.detect(bitmap)
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            null
                        }
                    }
                }
                if (resolvedDoc != null &&
                    !controller.uiState.value.canUndo &&
                    controller.uiState.value.document.cropStatusBar != resolvedDoc.cropStatusBar
                ) {
                    controller.toggleCropStatusBar()
                }
                if (!detected.isNullOrEmpty()) {
                    controller.applyInitialDetection(detected)
                }
                if (isActive) {
                    detectionCompleted = true
                }
            } finally {
                isScanning = false
                initialScanJob = null
            }
        }
    }

    // Prepare pixel-matched transition target bitmap only while LumaVeil transition is active.
    LaunchedEffect(capture.capturedAtMillis, replayGeneration, sessionIsDark, detectionCompleted, isPlayingVeil) {
        if (!isPlayingVeil || !detectionCompleted) return@LaunchedEffect
        val densityScalar = density.density
        val dm = context.resources.displayMetrics
        val viewportScale = if (bitmap.width > 0 && bitmap.height > 0 && dm.widthPixels > 0 && dm.heightPixels > 0) {
            min(
                dm.widthPixels.toFloat() / bitmap.width.toFloat(),
                dm.heightPixels.toFloat() / bitmap.height.toFloat()
            )
        } else {
            1f
        }
        val docSnapshot = controller.uiState.value.document
        val preparedBitmap = withContext(Dispatchers.Default) {
            EditorTransitionBitmapBuilder.buildTargetBitmap(
                original = bitmap,
                document = docSnapshot,
                statusBarHeightPx = capture.statusBarHeightPx,
                density = densityScalar,
                isDarkTheme = sessionIsDark,
                viewportScale = viewportScale
            )
        }
        if (isPlayingVeil) {
            targetPreviewBitmap = preparedBitmap
        }
    }

    var documentRevision by remember(capture.capturedAtMillis) { mutableIntStateOf(0) }
    var lastObservedDocument by remember(capture.capturedAtMillis) { mutableStateOf(uiState.document) }
    var savedRevision by remember(capture.capturedAtMillis) { mutableIntStateOf(-1) }
    var lastRedactedUri by remember(capture.capturedAtMillis) { mutableStateOf<Uri?>(null) }
    var shareCacheRevision by remember(capture.capturedAtMillis) { mutableIntStateOf(-1) }
    var lastShareCacheUri by remember(capture.capturedAtMillis) { mutableStateOf<Uri?>(null) }
    var lastShareCacheFilePath by remember(capture.capturedAtMillis) { mutableStateOf<String?>(null) }

    var isSaving by remember { mutableStateOf(false) }
    var isSharing by remember { mutableStateOf(false) }
    val isBusy = isSaving || isSharing

    LaunchedEffect(uiState.document) {
        if (uiState.document != lastObservedDocument) {
            lastObservedDocument = uiState.document
            documentRevision += 1
        }
    }

    // Safe area insets for magnetic top/bottom docking
    val topInsetsPx = with(density) {
        WindowInsets.statusBars.union(WindowInsets.displayCutout)
            .asPaddingValues()
            .calculateTopPadding()
            .toPx()
    }
    val bottomInsetsPx = with(density) {
        WindowInsets.navigationBars
            .asPaddingValues()
            .calculateBottomPadding()
            .toPx()
    }
    val topMarginPx = with(density) { 12.dp.toPx() }
    val bottomMarginPx = with(density) { 10.dp.toPx() }
    val capsuleSlideDistancePx = with(density) { 84.dp.toPx() }
    val snapTriggerDistancePx = with(density) { 48.dp.toPx() }

    var containerHeightPx by remember { mutableIntStateOf(0) }
    var capsuleHeightPx by remember { mutableIntStateOf(0) }
    var dockedToBottom by remember(capture.capturedAtMillis) { mutableStateOf(true) }
    var isDraggingCapsule by remember(capture.capturedAtMillis) { mutableStateOf(false) }
    var initializedOffset by remember(capture.capturedAtMillis) { mutableStateOf(false) }
    val offsetY = remember(capture.capturedAtMillis) { Animatable(0f) }

    val topAnchorY = topInsetsPx + topMarginPx
    val bottomAnchorY = (containerHeightPx - bottomInsetsPx - bottomMarginPx - capsuleHeightPx)
        .coerceAtLeast(topAnchorY)

    LaunchedEffect(containerHeightPx, capsuleHeightPx, topAnchorY, bottomAnchorY) {
        if (containerHeightPx > 0 && capsuleHeightPx > 0 && !isDraggingCapsule) {
            val targetY = if (dockedToBottom) bottomAnchorY else topAnchorY
            offsetY.snapTo(targetY)
            initializedOffset = true
        }
    }

    fun triggerCapsuleSpringEntrance() {
        scope.launch {
            capsuleEntrance.animateTo(
                targetValue = 1f,
                animationSpec = spring(
                    dampingRatio = 0.76f,
                    stiffness = Spring.StiffnessMediumLow
                )
            )
        }
    }

    // Hard watchdog strictly above LumaVeilOverlay's watchdog (+2100ms): guarantees isPlayingVeil
    // can never stay stuck true while never aborting a legitimate slow-detection Phase 2 reveal.
    LaunchedEffect(capture.capturedAtMillis, replayGeneration, isPlayingVeil) {
        if (isPlayingVeil) {
            delay(animDurationMs.coerceIn(450L, 3000L) + 2500L)
            if (isPlayingVeil) {
                mistFlowActive = true
                isPlayingVeil = false
                targetPreviewBitmap = null
                if (capsuleEntrance.value < 0.99f) {
                    triggerCapsuleSpringEntrance()
                }
            }
        }
    }

    // Self-healing toolbar guard: once the veil is inactive and layout insets are ready,
    // ensure the floating capsule always springs into view even if a cue callback was dropped.
    LaunchedEffect(capture.capturedAtMillis, replayGeneration, isPlayingVeil, initializedOffset) {
        if (!isPlayingVeil && initializedOffset && capsuleEntrance.value < 0.99f) {
            triggerCapsuleSpringEntrance()
        }
    }

    fun triggerSandboxReplay() {
        dockedToBottom = true
        scope.launch {
            offsetY.snapTo(bottomAnchorY)
            capsuleEntrance.snapTo(0f)
            targetPreviewBitmap = null
            replayGeneration += 1
            mistFlowActive = false
            isPlayingVeil = true
        }
    }

    fun maybePostLiveCapsule(
        docSnapshot: EditorDocument,
        shareUri: Uri,
        shareFilePath: String?,
        isGallerySaved: Boolean
    ) {
        if (!CaptureSettingsStore.getLiveCapsuleModeEnabled(context) ||
            !LiveCaptureCapsuleManager.hasPostNotificationsPermission(context)
        ) {
            return
        }
        val appContext = context.applicationContext
        // Persist latest manual edits so tapping Edit on the capsule restores them.
        CaptureSessionStore.update(capture.copy(initialDocument = docSnapshot), appContext)
        LiveCaptureCapsuleManager.showCountdownCapsule(
            context = appContext,
            shareFilePath = shareFilePath,
            shareUri = shareUri,
            maskedCount = docSnapshot.items.count { it.isEnabled },
            isGallerySaved = isGallerySaved
        )
    }

    val showScrollCaptureAction = serviceRunning &&
        capture.source != CaptureSource.SYSTEM_SHARE &&
        capture.source != CaptureSource.ANIMATION_SANDBOX &&
        capture.source != CaptureSource.LONG_SANDBOX &&
        !capture.reachedScrollEnd &&
        capture.screenCount < LongScreenshotStitcher.DEFAULT_MAX_SCREENS

    fun handleStartLongCapture() {
        if (isBusy || isPlayingVeil || launchingLongCapture) return
        val service = SafeShotAccessibilityService.instance
        if (service == null || !SafeShotAccessibilityService.isRunning.value) {
            Toast.makeText(context, "Accessibility service is not active", Toast.LENGTH_SHORT).show()
            return
        }
        launchingLongCapture = true
        val needScan = !detectionCompleted
        val started = service.startLongCaptureFromEditor(
            LongCaptureStartRequest(
                source = capture.source,
                capturedAtMillis = capture.capturedAtMillis,
                statusBarHeightPx = capture.statusBarHeightPx,
                initialTiles = tiles,
                initialDocument = uiState.document,
                frame1NeedsScan = needScan,
                isDarkTheme = sessionIsDark,
                screenCountSoFar = capture.screenCount
            )
        )
        if (started) {
            if (needScan) {
                initialScanJob?.cancel()
            }
            onClose()
        } else {
            launchingLongCapture = false
            Toast.makeText(context, "无法启动长截图，请稍后重试", Toast.LENGTH_SHORT).show()
        }
    }

    fun handleSave() {
        if (isScanning) {
            Toast.makeText(context, "Scanning for sensitive info…", Toast.LENGTH_SHORT).show()
            return
        }
        if (isBusy) return
        val cachedSavedUri = lastRedactedUri
        if (savedRevision == documentRevision && cachedSavedUri != null) {
            maybePostLiveCapsule(
                docSnapshot = uiState.document,
                shareUri = cachedSavedUri,
                shareFilePath = null,
                isGallerySaved = true
            )
            Toast.makeText(context, "Saved", Toast.LENGTH_SHORT).show()
            onClose()
            return
        }
        val revSnapshot = documentRevision
        val docSnapshot = uiState.document
        isSaving = true
        scope.launch {
            val result = exporter.exportTiles(
                tiles = tiles,
                document = docSnapshot,
                statusBarHeightPx = capture.statusBarHeightPx,
                saveOriginal = CaptureSettingsStore.getSaveOriginalEnabled(context),
                exportStyle = exportStyle,
                isDarkTheme = sessionIsDark
            )
            isSaving = false
            result.onSuccess { exportResult ->
                savedRevision = revSnapshot
                lastRedactedUri = exportResult.redactedUri
                maybePostLiveCapsule(
                    docSnapshot = docSnapshot,
                    shareUri = exportResult.redactedUri,
                    shareFilePath = null,
                    isGallerySaved = true
                )
                Toast.makeText(context, "Saved", Toast.LENGTH_SHORT).show()
                onClose()
            }.onFailure {
                Toast.makeText(context, "Failed to save", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun handleShare() {
        if (isScanning) {
            Toast.makeText(context, "Scanning for sensitive info…", Toast.LENGTH_SHORT).show()
            return
        }
        if (isBusy) return

        val shareOnly = CaptureSettingsStore.getShareOnlyDefault(context)
        if (shareOnly) {
            val cachedShareUri = lastShareCacheUri
            val cachedSharePath = lastShareCacheFilePath
            if (shareCacheRevision == documentRevision &&
                cachedShareUri != null &&
                cachedSharePath != null &&
                File(cachedSharePath).isFile
            ) {
                maybePostLiveCapsule(
                    docSnapshot = uiState.document,
                    shareUri = cachedShareUri,
                    shareFilePath = cachedSharePath,
                    isGallerySaved = false
                )
                onLaunchShare(cachedShareUri)
                return
            }
            val revSnapshot = documentRevision
            val docSnapshot = uiState.document
            isSharing = true
            scope.launch {
                val result = exporter.exportTilesToCacheForShare(
                    tiles = tiles,
                    document = docSnapshot,
                    statusBarHeightPx = capture.statusBarHeightPx,
                    exportStyle = exportStyle,
                    isDarkTheme = sessionIsDark
                )
                isSharing = false
                result.onSuccess { cacheResult ->
                    shareCacheRevision = revSnapshot
                    lastShareCacheUri = cacheResult.uri
                    lastShareCacheFilePath = cacheResult.file.absolutePath
                    maybePostLiveCapsule(
                        docSnapshot = docSnapshot,
                        shareUri = cacheResult.uri,
                        shareFilePath = cacheResult.file.absolutePath,
                        isGallerySaved = false
                    )
                    onLaunchShare(cacheResult.uri)
                }.onFailure {
                    Toast.makeText(context, "Failed to prepare share", Toast.LENGTH_SHORT).show()
                }
            }
            return
        }

        val cachedUri = lastRedactedUri
        if (savedRevision == documentRevision && cachedUri != null) {
            maybePostLiveCapsule(
                docSnapshot = uiState.document,
                shareUri = cachedUri,
                shareFilePath = null,
                isGallerySaved = true
            )
            onLaunchShare(cachedUri)
            return
        }
        val revSnapshot = documentRevision
        val docSnapshot = uiState.document
        isSharing = true
        scope.launch {
            val result = exporter.exportTiles(
                tiles = tiles,
                document = docSnapshot,
                statusBarHeightPx = capture.statusBarHeightPx,
                saveOriginal = CaptureSettingsStore.getSaveOriginalEnabled(context),
                exportStyle = exportStyle,
                isDarkTheme = sessionIsDark
            )
            isSharing = false
            result.onSuccess { exportResult ->
                savedRevision = revSnapshot
                lastRedactedUri = exportResult.redactedUri
                maybePostLiveCapsule(
                    docSnapshot = docSnapshot,
                    shareUri = exportResult.redactedUri,
                    shareFilePath = null,
                    isGallerySaved = true
                )
                onLaunchShare(exportResult.redactedUri)
            }.onFailure {
                Toast.makeText(context, "Failed to save", Toast.LENGTH_SHORT).show()
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onSizeChanged { containerHeightPx = it.height }
    ) {
        // Full-screen edge-to-edge interactive redaction canvas (single or tiled long screenshot)
        EditorCanvas(
            tiles = tiles,
            document = uiState.document,
            selectedId = uiState.selectedId,
            statusBarHeightPx = capture.statusBarHeightPx,
            isPreviewSolid = false,
            isDarkTheme = sessionIsDark,
            isVeilPlaying = isPlayingVeil && !mistFlowActive,
            onSelectItem = { controller.selectItem(it) },
            onToggleItem = { controller.toggleItemEnabled(it) },
            onAddManualItem = { controller.addManualItem(it) },
            onPreviewBoundsChange = { id, rect -> controller.updateItemBoundsPreview(id, rect) },
            onCommitBoundsChange = { controller.commitBoundsChange() },
            onRevertBoundsPreview = { controller.revertBoundsPreview() },
            animateIntroScrollToTop = isLongCapture,
            introReplayKey = longReplayGeneration
        )

        // Gemini LumaVeil OpenGL ES 3.0 transition overlay (Phase 1 wave -> Phase 2 Apparition reveal)
        if (isPlayingVeil) {
            key(capture.capturedAtMillis, replayGeneration, sessionIsDark, animDurationMs) {
                LumaVeilOverlay(
                    rawBitmap = bitmap,
                    targetBitmap = targetPreviewBitmap,
                    useDarkVeil = sessionIsDark,
                    totalDurationMs = animDurationMs,
                    onPhase2Start = {
                        mistFlowActive = true
                    },
                    onBottomBarCue = {
                        mistFlowActive = true
                        triggerCapsuleSpringEntrance()
                    },
                    onFinished = {
                        mistFlowActive = true
                        isPlayingVeil = false
                        targetPreviewBitmap = null
                        if (capsuleEntrance.value < 0.99f) {
                            triggerCapsuleSpringEntrance()
                        }
                    }
                )
            }
        }

        // Sandbox-only quick replay pill (synced to session Light/Dark theme)
        if (capture.source == CaptureSource.ANIMATION_SANDBOX && !isPlayingVeil) {
            val secsLabel = String.format(Locale.US, "%.2fs", animDurationMs / 1000f)
            val replayBg = if (sessionIsDark) Color(0xD923252A) else Color(0xF0F7F8FA)
            val replayBorder = if (sessionIsDark) Color.White.copy(alpha = 0.16f) else Color(0x1F0F172A)
            val replayText = if (sessionIsDark) Color.White else Color(0xFF181A1F)
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = with(density) { (topAnchorY).toDp() }, end = 16.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(replayBg)
                    .border(0.8.dp, replayBorder, RoundedCornerShape(999.dp))
                    .clickable { triggerSandboxReplay() }
                    .padding(horizontal = 14.dp, vertical = 8.dp)
            ) {
                Text(
                    text = "↻ Replay ($secsLabel)",
                    color = replayText,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        // Long-screenshot sandbox quick replay pill (re-runs 400ms smooth scroll-to-top)
        if (capture.source == CaptureSource.LONG_SANDBOX) {
            val replayBg = if (sessionIsDark) Color(0xD923252A) else Color(0xF0F7F8FA)
            val replayBorder = if (sessionIsDark) Color.White.copy(alpha = 0.16f) else Color(0x1F0F172A)
            val replayText = if (sessionIsDark) Color.White else Color(0xFF181A1F)
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = with(density) { (topAnchorY).toDp() }, end = 16.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(replayBg)
                    .border(0.8.dp, replayBorder, RoundedCornerShape(999.dp))
                    .clickable { longReplayGeneration += 1 }
                    .padding(horizontal = 14.dp, vertical = 8.dp)
            ) {
                Text(
                    text = "↻ Replay Scroll (${capture.screenCount}屏)",
                    color = replayText,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        // Draggable Samsung One UI-style floating pill capsule (synced Light/Dark theme)
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .offset { IntOffset(x = 0, y = offsetY.value.roundToInt()) }
                .graphicsLayer {
                    val progress = capsuleEntrance.value
                    alpha = if (initializedOffset) progress.coerceIn(0f, 1f) else 0f
                    translationY = (1f - progress) * capsuleSlideDistancePx
                }
                .then(
                    if (!isDraggingCapsule && !isPlayingVeil) Modifier.systemGestureExclusion() else Modifier
                )
                .onSizeChanged { capsuleHeightPx = it.height }
        ) {
            OneUiFloatingCapsule(
                currentOffsetY = { offsetY.value },
                isDarkTheme = sessionIsDark,
                canUndo = uiState.canUndo && !isBusy && !isPlayingVeil,
                canRedo = uiState.canRedo && !isBusy && !isPlayingVeil,
                showScrollCapture = showScrollCaptureAction,
                isSaving = isSaving,
                isSharing = isSharing,
                isScanning = isScanning,
                isBusy = isBusy || isPlayingVeil,
                onScrollCapture = { handleStartLongCapture() },
                onUndo = { controller.undo() },
                onRedo = { controller.redo() },
                onSave = { handleSave() },
                onShare = { handleShare() },
                onDelete = { if (!isBusy) onClose() },
                onDragDelta = { deltaY ->
                    if (!isPlayingVeil) {
                        isDraggingCapsule = true
                        scope.launch {
                            offsetY.snapTo((offsetY.value + deltaY).coerceIn(topAnchorY, bottomAnchorY))
                        }
                    }
                },
                onDragRelease = { totalDragY, lastDeltaY ->
                    if (!isPlayingVeil) {
                        scope.launch {
                            val snapToTop = if (dockedToBottom) {
                                lastDeltaY < -6f || totalDragY < -snapTriggerDistancePx
                            } else {
                                !(lastDeltaY > 6f || totalDragY > snapTriggerDistancePx)
                            }
                            dockedToBottom = !snapToTop
                            val targetY = if (snapToTop) topAnchorY else bottomAnchorY
                            offsetY.animateTo(
                                targetValue = targetY,
                                animationSpec = spring(
                                    dampingRatio = 0.80f,
                                    stiffness = 750f
                                )
                            )
                            isDraggingCapsule = false
                        }
                    }
                }
            )
        }
    }
}

@Composable
private fun OneUiFloatingCapsule(
    currentOffsetY: () -> Float,
    isDarkTheme: Boolean,
    canUndo: Boolean,
    canRedo: Boolean,
    showScrollCapture: Boolean,
    isSaving: Boolean,
    isSharing: Boolean,
    isScanning: Boolean,
    isBusy: Boolean,
    onScrollCapture: () -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onSave: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
    onDragDelta: (Float) -> Unit,
    onDragRelease: (totalDragY: Float, lastDeltaY: Float) -> Unit
) {
    val capsuleShape = RoundedCornerShape(999.dp)
    val surfaceColor = if (isDarkTheme) Color(0xEB23252A) else Color(0xF0F7F8FA)
    val borderColor = if (isDarkTheme) Color.White.copy(alpha = 0.14f) else Color(0x1F0F172A)
    val iconBaseColor = if (isDarkTheme) Color.White else Color(0xFF181A1F)

    Surface(
        shape = capsuleShape,
        color = surfaceColor,
        shadowElevation = 10.dp,
        modifier = Modifier
            .border(
                width = 0.8.dp,
                color = borderColor,
                shape = capsuleShape
            )
            .pointerInput(Unit) {
                val touchSlop = viewConfiguration.touchSlop
                awaitEachGesture {
                    val down = awaitFirstDown(
                        requireUnconsumed = false,
                        pass = PointerEventPass.Initial
                    )
                    val startRootY = currentOffsetY() + down.position.y
                    var lastRootY = startRootY
                    var lastDeltaY = 0f
                    var dragging = false

                    while (true) {
                        val event = awaitPointerEvent(pass = PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            if (dragging) {
                                change.consume()
                                onDragRelease(lastRootY - startRootY, lastDeltaY)
                            }
                            break
                        }

                        val curRootY = currentOffsetY() + change.position.y
                        val totalMove = abs(curRootY - startRootY)
                        if (!dragging && totalMove > touchSlop) {
                            dragging = true
                            lastRootY = curRootY
                            change.consume()
                        } else if (dragging) {
                            val deltaY = curRootY - lastRootY
                            lastDeltaY = deltaY
                            lastRootY = curRootY
                            change.consume()
                            onDragDelta(deltaY)
                        }
                    }
                }
            }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (showScrollCapture) {
                CapsuleIconButton(
                    enabled = !isBusy,
                    baseColor = iconBaseColor,
                    contentDescription = "Scroll capture",
                    onClick = onScrollCapture
                ) { tint ->
                    OneUiScrollCaptureIcon(tint = tint)
                }
            }

            CapsuleIconButton(
                enabled = canUndo,
                baseColor = iconBaseColor,
                contentDescription = "Undo",
                onClick = onUndo
            ) { tint ->
                OneUiUndoIcon(tint = tint)
            }

            CapsuleIconButton(
                enabled = canRedo,
                baseColor = iconBaseColor,
                contentDescription = "Redo",
                onClick = onRedo
            ) { tint ->
                OneUiRedoIcon(tint = tint)
            }

            CapsuleIconButton(
                enabled = !isBusy && !isScanning,
                baseColor = iconBaseColor,
                contentDescription = "Save",
                onClick = onSave
            ) { tint ->
                if (isSaving) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        color = iconBaseColor,
                        strokeWidth = 2.dp
                    )
                } else {
                    OneUiSaveIcon(tint = tint)
                }
            }

            CapsuleIconButton(
                enabled = !isBusy && !isScanning,
                baseColor = iconBaseColor,
                contentDescription = "Share",
                onClick = onShare
            ) { tint ->
                if (isSharing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        color = iconBaseColor,
                        strokeWidth = 2.dp
                    )
                } else {
                    OneUiShareIcon(tint = tint)
                }
            }

            CapsuleIconButton(
                enabled = !isBusy,
                baseColor = iconBaseColor,
                contentDescription = "Delete",
                onClick = onDelete
            ) { tint ->
                OneUiDeleteIcon(tint = tint)
            }
        }
    }
}

@Composable
private fun CapsuleIconButton(
    enabled: Boolean,
    baseColor: Color,
    contentDescription: String,
    onClick: () -> Unit,
    icon: @Composable (Color) -> Unit
) {
    val tint = if (enabled) baseColor else baseColor.copy(alpha = 0.32f)
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .size(46.dp)
            .semantics { this.contentDescription = contentDescription }
    ) {
        icon(tint)
    }
}

/**
 * Unified Samsung One UI thin-stroke icon set (22dp, ~1.9dp rounded stroke).
 */
@Composable
private fun OneUiScrollCaptureIcon(tint: Color) {
    Canvas(modifier = Modifier.size(22.dp)) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(width = 1.9.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val frame = Path().apply {
            // Rounded open-bottom capture frame
            moveTo(w * 0.22f, h * 0.62f)
            lineTo(w * 0.22f, h * 0.28f)
            cubicTo(w * 0.22f, h * 0.20f, w * 0.26f, h * 0.16f, w * 0.34f, h * 0.16f)
            lineTo(w * 0.66f, h * 0.16f)
            cubicTo(w * 0.74f, h * 0.16f, w * 0.78f, h * 0.20f, w * 0.78f, h * 0.28f)
            lineTo(w * 0.78f, h * 0.62f)
        }
        drawPath(path = frame, color = tint, style = stroke)

        val chevrons = Path().apply {
            moveTo(w * 0.36f, h * 0.44f)
            lineTo(w * 0.50f, h * 0.58f)
            lineTo(w * 0.64f, h * 0.44f)

            moveTo(w * 0.36f, h * 0.68f)
            lineTo(w * 0.50f, h * 0.82f)
            lineTo(w * 0.64f, h * 0.68f)
        }
        drawPath(path = chevrons, color = tint, style = stroke)
    }
}

@Composable
private fun OneUiUndoIcon(tint: Color) {
    Canvas(modifier = Modifier.size(22.dp)) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(width = 1.9.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val path = Path().apply {
            moveTo(w * 0.36f, h * 0.22f)
            lineTo(w * 0.16f, h * 0.42f)
            lineTo(w * 0.36f, h * 0.62f)
            moveTo(w * 0.18f, h * 0.42f)
            lineTo(w * 0.62f, h * 0.42f)
            cubicTo(w * 0.80f, h * 0.42f, w * 0.84f, h * 0.78f, w * 0.60f, h * 0.78f)
            lineTo(w * 0.44f, h * 0.78f)
        }
        drawPath(path = path, color = tint, style = stroke)
    }
}

@Composable
private fun OneUiRedoIcon(tint: Color) {
    Canvas(modifier = Modifier.size(22.dp)) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(width = 1.9.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val path = Path().apply {
            moveTo(w * 0.64f, h * 0.22f)
            lineTo(w * 0.84f, h * 0.42f)
            lineTo(w * 0.64f, h * 0.62f)
            moveTo(w * 0.82f, h * 0.42f)
            lineTo(w * 0.38f, h * 0.42f)
            cubicTo(w * 0.20f, h * 0.42f, w * 0.16f, h * 0.78f, w * 0.40f, h * 0.78f)
            lineTo(w * 0.56f, h * 0.78f)
        }
        drawPath(path = path, color = tint, style = stroke)
    }
}

@Composable
private fun OneUiSaveIcon(tint: Color) {
    Canvas(modifier = Modifier.size(22.dp)) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(width = 1.9.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val path = Path().apply {
            moveTo(w * 0.50f, h * 0.16f)
            lineTo(w * 0.50f, h * 0.62f)
            moveTo(w * 0.31f, h * 0.44f)
            lineTo(w * 0.50f, h * 0.63f)
            lineTo(w * 0.69f, h * 0.44f)
            moveTo(w * 0.19f, h * 0.66f)
            lineTo(w * 0.19f, h * 0.75f)
            cubicTo(w * 0.19f, h * 0.82f, w * 0.24f, h * 0.84f, w * 0.30f, h * 0.84f)
            lineTo(w * 0.70f, h * 0.84f)
            cubicTo(w * 0.76f, h * 0.84f, w * 0.81f, h * 0.82f, w * 0.81f, h * 0.75f)
            lineTo(w * 0.81f, h * 0.66f)
        }
        drawPath(path = path, color = tint, style = stroke)
    }
}

@Composable
private fun OneUiShareIcon(tint: Color) {
    Canvas(modifier = Modifier.size(22.dp)) {
        val w = size.width
        val h = size.height
        val strokeWidth = 1.9.dp.toPx()
        val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)

        val r = w * 0.115f
        val left = Offset(w * 0.24f, h * 0.50f)
        val topRight = Offset(w * 0.74f, h * 0.24f)
        val bottomRight = Offset(w * 0.74f, h * 0.76f)

        val topLen = kotlin.math.hypot(topRight.x - left.x, topRight.y - left.y)
        val topUx = (topRight.x - left.x) / topLen
        val topUy = (topRight.y - left.y) / topLen
        drawLine(
            color = tint,
            start = Offset(left.x + topUx * r, left.y + topUy * r),
            end = Offset(topRight.x - topUx * r, topRight.y - topUy * r),
            strokeWidth = strokeWidth,
            cap = StrokeCap.Round
        )

        val botLen = kotlin.math.hypot(bottomRight.x - left.x, bottomRight.y - left.y)
        val botUx = (bottomRight.x - left.x) / botLen
        val botUy = (bottomRight.y - left.y) / botLen
        drawLine(
            color = tint,
            start = Offset(left.x + botUx * r, left.y + botUy * r),
            end = Offset(bottomRight.x - botUx * r, bottomRight.y - botUy * r),
            strokeWidth = strokeWidth,
            cap = StrokeCap.Round
        )

        drawCircle(color = tint, radius = r, center = left, style = stroke)
        drawCircle(color = tint, radius = r, center = topRight, style = stroke)
        drawCircle(color = tint, radius = r, center = bottomRight, style = stroke)
    }
}

@Composable
private fun OneUiDeleteIcon(tint: Color) {
    Canvas(modifier = Modifier.size(22.dp)) {
        val w = size.width
        val h = size.height
        val strokeWidth = 1.9.dp.toPx()
        val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)

        drawLine(
            color = tint,
            start = Offset(w * 0.18f, h * 0.27f),
            end = Offset(w * 0.82f, h * 0.27f),
            strokeWidth = strokeWidth,
            cap = StrokeCap.Round
        )
        drawRoundRect(
            color = tint,
            topLeft = Offset(w * 0.39f, h * 0.15f),
            size = Size(w * 0.22f, h * 0.12f),
            cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx()),
            style = stroke
        )
        val body = Path().apply {
            moveTo(w * 0.26f, h * 0.28f)
            lineTo(w * 0.29f, h * 0.77f)
            cubicTo(w * 0.30f, h * 0.84f, w * 0.34f, h * 0.86f, w * 0.40f, h * 0.86f)
            lineTo(w * 0.60f, h * 0.86f)
            cubicTo(w * 0.66f, h * 0.86f, w * 0.70f, h * 0.84f, w * 0.71f, h * 0.77f)
            lineTo(w * 0.74f, h * 0.28f)
        }
        drawPath(path = body, color = tint, style = stroke)

        drawLine(
            color = tint,
            start = Offset(w * 0.43f, h * 0.44f),
            end = Offset(w * 0.44f, h * 0.72f),
            strokeWidth = 1.7.dp.toPx(),
            cap = StrokeCap.Round
        )
        drawLine(
            color = tint,
            start = Offset(w * 0.57f, h * 0.44f),
            end = Offset(w * 0.56f, h * 0.72f),
            strokeWidth = 1.7.dp.toPx(),
            cap = StrokeCap.Round
        )
    }
}

@Composable
private fun EmptyCaptureFallback(
    onOpenDebug: () -> Unit,
    onClose: () -> Unit
) {
    Scaffold(containerColor = MaterialTheme.colorScheme.background) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "No Screenshot Ready",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "Trigger SafeShot via Side + Volume Up, Quick Settings Tile, or System Share.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(18.dp))
            Button(onClick = onOpenDebug, shape = RoundedCornerShape(999.dp)) {
                Text("Open Capture Debug")
            }
            Spacer(modifier = Modifier.height(8.dp))
            FilledTonalButton(onClick = onClose, shape = RoundedCornerShape(999.dp)) {
                Text("Close")
            }
        }
    }
}
