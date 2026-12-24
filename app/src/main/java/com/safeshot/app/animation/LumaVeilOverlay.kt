package com.safeshot.app.animation

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay

/**
 * Full-screen Compose wrapper around LumaVeilGlRenderer:
 * - Uses the session-synced `useDarkVeil` resolved once by EditorActivity so all 4 visual layers
 *   (transition veil, redaction mist, corner brackets, floating capsule) always match.
 * - Holds a zero-latency frozen raw screenshot frame until OpenGL ES 3.0 swaps its very first frame.
 * - Smoothly dissolves over 85ms once apparition reaches 1.0 onto the underlying live EditorCanvas,
 *   then tears down the EGL context so idle editing consumes 0% GPU.
 */
@Composable
fun LumaVeilOverlay(
    rawBitmap: Bitmap,
    targetBitmap: Bitmap?,
    useDarkVeil: Boolean,
    totalDurationMs: Long,
    onPhase2Start: () -> Unit = {},
    onBottomBarCue: () -> Unit,
    onFinished: () -> Unit,
    modifier: Modifier = Modifier
) {
    val preset = remember(useDarkVeil) {
        if (useDarkVeil) LumaVeilPreset.DARK else LumaVeilPreset.LIGHT
    }

    val latestOnPhase2Start by rememberUpdatedState(onPhase2Start)
    val latestOnBottomBarCue by rememberUpdatedState(onBottomBarCue)
    val latestOnFinished by rememberUpdatedState(onFinished)

    val rawImageBitmap = remember(rawBitmap) { rawBitmap.asImageBitmap() }

    var firstGlFrameReady by remember(rawBitmap, preset, totalDurationMs) { mutableStateOf(false) }
    var glAnimDone by remember(rawBitmap, preset, totalDurationMs) { mutableStateOf(false) }
    var finishedDispatched by remember(rawBitmap, preset, totalDurationMs) { mutableStateOf(false) }
    val overlayAlpha = remember(rawBitmap, preset, totalDurationMs) { Animatable(1f) }

    val renderer = remember(rawBitmap, preset, totalDurationMs) {
        LumaVeilGlRenderer(
            rawBitmap = rawBitmap,
            initialTargetBitmap = targetBitmap,
            preset = preset,
            totalDurationMs = totalDurationMs,
            onFirstFrameRendered = { firstGlFrameReady = true },
            onPhase2Start = { latestOnPhase2Start() },
            onBottomBarCue = { latestOnBottomBarCue() },
            onAnimationComplete = { glAnimDone = true }
        )
    }

    fun finishOverlayOnce() {
        if (finishedDispatched) return
        finishedDispatched = true
        latestOnPhase2Start()
        latestOnBottomBarCue()
        renderer.release()
        latestOnFinished()
    }

    LaunchedEffect(renderer, targetBitmap) {
        if (targetBitmap != null) {
            renderer.submitTargetBitmap(targetBitmap)
        }
    }

    // Fail-safe watchdog strictly longer than renderer's max wait (totalDurationMs + 1600ms)
    // so slow OCR/NER detection never gets aborted mid-Phase-2 reveal.
    LaunchedEffect(renderer, totalDurationMs) {
        val firstFrameTimeoutMs = 950L
        delay(firstFrameTimeoutMs)
        if (!firstGlFrameReady && !glAnimDone) {
            glAnimDone = true
            return@LaunchedEffect
        }
        val remainingMs = (totalDurationMs.coerceIn(450L, 3000L) + 2100L - firstFrameTimeoutMs)
            .coerceAtLeast(1000L)
        delay(remainingMs)
        if (!glAnimDone) {
            glAnimDone = true
        }
    }

    LaunchedEffect(renderer, glAnimDone) {
        if (glAnimDone) {
            overlayAlpha.animateTo(
                targetValue = 0f,
                animationSpec = tween(durationMillis = 45, easing = LinearOutSlowInEasing)
            )
            finishOverlayOnce()
        }
    }

    DisposableEffect(renderer) {
        onDispose {
            renderer.release()
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .graphicsLayer { alpha = overlayAlpha.value }
            // Absorb stray touches while the veil transition is actively playing
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        event.changes.forEach { it.consume() }
                    }
                }
            }
    ) {
        // Frame-0 instant frozen screenshot shield until TextureView swaps its first GL frame
        if (!firstGlFrameReady) {
            Image(
                bitmap = rawImageBitmap,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
            )
        }

        key(renderer) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    TextureView(ctx).apply {
                        isOpaque = false
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(
                                surface: SurfaceTexture,
                                width: Int,
                                height: Int
                            ) {
                                renderer.start(surface, width, height)
                            }

                            override fun onSurfaceTextureSizeChanged(
                                surface: SurfaceTexture,
                                width: Int,
                                height: Int
                            ) {
                                renderer.updateSize(width, height)
                            }

                            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                                renderer.release()
                                if (!glAnimDone) {
                                    glAnimDone = true
                                }
                                return true
                            }

                            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                        }
                    }
                }
            )
        }
    }
}
