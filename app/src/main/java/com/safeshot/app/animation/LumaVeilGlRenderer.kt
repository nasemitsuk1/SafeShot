package com.safeshot.app.animation

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLUtils
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Choreographer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Dedicated VSync-driven OpenGL ES 3.0 renderer executing Gemini's 4-pass LumaVeil pipeline.
 */
class LumaVeilGlRenderer(
    private val rawBitmap: Bitmap,
    initialTargetBitmap: Bitmap?,
    private val preset: LumaVeilPreset,
    private val totalDurationMs: Long,
    private val onFirstFrameRendered: () -> Unit,
    private val onPhase2Start: () -> Unit = {},
    private val onBottomBarCue: () -> Unit,
    private val onAnimationComplete: () -> Unit
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    @Volatile
    private var pendingTargetBitmap: Bitmap? = initialTargetBitmap

    @Volatile
    private var released = false

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var viewportWidth = 1
    private var viewportHeight = 1

    private var quadVao = 0
    private var posVbo = 0
    private var uvVbo = 0

    private var rawPhotoTex = 0
    private var targetPhotoTex = 0
    private var hasUploadedTarget = false
    private var needsBlurBake = false
    private var hasBakedBlurOnce = false
    private var photoAspect = 1f

    private var fieldLutFbo: GlRenderTarget? = null
    private var reveal1dFbo: GlRenderTarget? = null
    private var blurFboA: GlRenderTarget? = null
    private var blurFboB: GlRenderTarget? = null

    private var blurProgram: GlProgram? = null
    private var revealLutProgram: GlProgram? = null
    private var fieldLutProgram: GlProgram? = null
    private var loaderSingleProgram: GlProgram? = null
    private var loaderRgbSplitProgram: GlProgram? = null
    private var revealCompositeProgram: GlProgram? = null

    // Animation state machine
    private var startTimeNanos = 0L
    private var lastFrameNanos = 0L
    private var waveClock = INITIAL_WAVE_CLOCK_SEC
    private var revealStartElapsedSec = -1f
    private var lastBakedRevealProgress = -1f
    private var notifiedFirstFrame = false
    private var notifiedPhase2Start = false
    private var notifiedBottomBar = false
    private var notifiedComplete = false
    private var completed = false

    // Pre-allocated uniform arrays for 3-wave field LUT pass (zero per-frame allocations)
    private val waveDirs = FloatArray(12)
    private val wavePreA = FloatArray(12)
    private val wavePreB = FloatArray(12)
    private val wavePreC = FloatArray(12)
    private val waveOctaves = FloatArray(3)

    private var choreographer: Choreographer? = null
    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (released || completed) return
            renderFrame(frameTimeNanos)
            if (!released && !completed) {
                choreographer?.postFrameCallback(this)
            }
        }
    }

    fun start(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        if (released) return
        val thread = HandlerThread("SafeShotLumaVeilGL").apply { start() }
        val handler = Handler(thread.looper)
        glThread = thread
        glHandler = handler

        handler.post {
            if (released) return@post
            try {
                initEgl(surfaceTexture)
                viewportWidth = max(1, width)
                viewportHeight = max(1, height)
                initGlResources()
                choreographer = Choreographer.getInstance()
                val now = System.nanoTime()
                renderFrame(now)
                if (!completed && !released) {
                    choreographer?.postFrameCallback(frameCallback)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "LumaVeil GL init failed; falling back to direct editor handoff", t)
                choreographer?.removeFrameCallback(frameCallback)
                choreographer = null
                runCatching { destroyGlResources() }
                runCatching { destroyEgl() }
                notifyFirstFrameOnce()
                notifyPhase2StartOnce()
                notifyBottomBarOnce()
                notifyCompleteOnce()
            }
        }
    }

    fun updateSize(width: Int, height: Int) {
        val handler = glHandler ?: return
        handler.post {
            if (released) return@post
            viewportWidth = max(1, width)
            viewportHeight = max(1, height)
        }
    }

    fun submitTargetBitmap(bitmap: Bitmap) {
        pendingTargetBitmap = bitmap
        glHandler?.post {
            if (released) return@post
            uploadPendingTargetIfNeeded()
        }
    }

    fun release() {
        if (released) return
        released = true
        val handler = glHandler
        val thread = glThread
        glHandler = null
        glThread = null
        if (handler != null && thread != null) {
            val doneLatch = CountDownLatch(1)
            val posted = handler.post {
                try {
                    choreographer?.removeFrameCallback(frameCallback)
                    choreographer = null
                    destroyGlResources()
                    destroyEgl()
                } finally {
                    doneLatch.countDown()
                    thread.quitSafely()
                }
            }
            // Wait briefly for EGL surface teardown before TextureView destroys its SurfaceTexture
            if (posted && Thread.currentThread() !== thread) {
                try {
                    doneLatch.await(300L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                }
            }
        }
    }

    private fun initEgl(surfaceTexture: SurfaceTexture) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) error("Unable to obtain EGL14 display")

        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            error("Unable to initialize EGL14")
        }

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0) ||
            numConfigs[0] <= 0 || configs[0] == null
        ) {
            error("Unable to choose OpenGL ES 3.0 EGLConfig")
        }
        val config = configs[0]!!

        val contextAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
            EGL14.EGL_NONE
        )
        eglContext = EGL14.eglCreateContext(
            eglDisplay,
            config,
            EGL14.EGL_NO_CONTEXT,
            contextAttribs,
            0
        )
        if (eglContext == EGL14.EGL_NO_CONTEXT) error("Unable to create OpenGL ES 3.0 context")

        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, surfaceTexture, surfaceAttribs, 0)
        if (eglSurface == EGL14.EGL_NO_SURFACE) error("Unable to create EGLWindowSurface")

        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            error("eglMakeCurrent failed")
        }
        EGL14.eglSwapInterval(eglDisplay, 1)
    }

    private fun initGlResources() {
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)

        val extensions = GLES30.glGetString(GLES30.GL_EXTENSIONS).orEmpty()
        val supportsHalfFloatFbo = extensions.contains("GL_EXT_color_buffer_half_float") ||
                extensions.contains("GL_EXT_color_buffer_float")

        // Fullscreen quad VAO
        val vaos = IntArray(1)
        GLES30.glGenVertexArrays(1, vaos, 0)
        quadVao = vaos[0]

        val vbos = IntArray(2)
        GLES30.glGenBuffers(2, vbos, 0)
        posVbo = vbos[0]
        uvVbo = vbos[1]

        GLES30.glBindVertexArray(quadVao)

        val posBuf = floatBufferOf(
            -1f, -1f, 0f,
            1f, -1f, 0f,
            -1f, 1f, 0f,
            1f, 1f, 0f
        )
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, posVbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, 12 * 4, posBuf, GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 0, 0)

        val uvBuf = floatBufferOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f
        )
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, uvVbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, 8 * 4, uvBuf, GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 0, 0)

        GLES30.glBindVertexArray(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)

        // Upload raw frozen screenshot texture
        rawPhotoTex = createBitmapTexture(rawBitmap)
        photoAspect = rawBitmap.width.toFloat() / max(1, rawBitmap.height).toFloat()

        // Create placeholder 1x1 target texture until target bitmap uploads
        val texIds = IntArray(1)
        GLES30.glGenTextures(1, texIds, 0)
        targetPhotoTex = texIds[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, targetPhotoTex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        val dummyPixel = ByteBuffer.allocateDirect(4).put(byteArrayOf(18, 22, 30, -1)).apply { position(0) }
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, 1, 1, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, dummyPixel
        )
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)

        // Offscreen LUT & blur FBOs
        fieldLutFbo = GlRenderTarget(192, 416, supportsHalfFloatFbo)
        reveal1dFbo = GlRenderTarget(1024, 1, supportsHalfFloatFbo)
        blurFboA = GlRenderTarget(512, 512, supportsHalfFloatFbo)
        blurFboB = GlRenderTarget(512, 512, supportsHalfFloatFbo)

        // Compile 6 specialized programs
        blurProgram = GlProgram(LumaVeilShaders.QUAD_VERT, LumaVeilShaders.BLUR_LUMA_FRAG).apply {
            use()
            setVec4("u_uvSubRect", 0f, 0f, 1f, 1f)
            setInt("u_texture", 0)
        }
        revealLutProgram = GlProgram(LumaVeilShaders.QUAD_VERT, LumaVeilShaders.REVEAL_1D_LUT_FRAG).apply {
            use()
            setVec4("u_uvSubRect", 0f, 0f, 1f, 1f)
        }
        fieldLutProgram = GlProgram(LumaVeilShaders.QUAD_VERT, LumaVeilShaders.FIELD_LUT_FRAG).apply {
            use()
            setVec4("u_uvSubRect", 0f, 0f, 1f, 1f)
            setInt("u_lumaImageTexture", 1)
            setInt("u_reveal1DLut", 2)
        }
        loaderSingleProgram = buildCompositeProgram(specPhase = 0, specClusterSplit = 0)
        loaderRgbSplitProgram = buildCompositeProgram(specPhase = 0, specClusterSplit = 1)
        revealCompositeProgram = buildCompositeProgram(specPhase = 1, specClusterSplit = 0)
        GLES30.glUseProgram(0)

        uploadPendingTargetIfNeeded()
    }

    private fun buildCompositeProgram(specPhase: Int, specClusterSplit: Int): GlProgram {
        return GlProgram(
            LumaVeilShaders.QUAD_VERT,
            LumaVeilShaders.buildCompositeFrag(specPhase, specClusterSplit)
        ).apply {
            use()
            setVec4("u_uvSubRect", 0f, 0f, 1f, 1f)
            setInt("u_fieldLutTexture", 0)
            setInt("u_lumaImageTexture", 1)
            setInt("u_photoTexture", 2)
            setInt("u_reveal1DLut", 3)
            setInt("u_rawPhotoTexture", 4)
        }
    }

    private fun uploadPendingTargetIfNeeded() {
        val bmp = pendingTargetBitmap ?: return
        if (bmp.isRecycled) return
        pendingTargetBitmap = null

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, targetPhotoTex)
        val uploaded = uploadBitmapToBoundTexture(bmp)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        if (!uploaded) return

        photoAspect = bmp.width.toFloat() / max(1, bmp.height).toFloat()
        hasUploadedTarget = true
        needsBlurBake = true
    }

    private fun renderFrame(frameTimeNanos: Long) {
        uploadPendingTargetIfNeeded()

        if (startTimeNanos == 0L || frameTimeNanos < startTimeNanos) {
            startTimeNanos = frameTimeNanos
            lastFrameNanos = frameTimeNanos
        }
        val dtSec = ((frameTimeNanos - lastFrameNanos) / 1_000_000_000.0).toFloat().coerceIn(0f, 0.08f)
        lastFrameNanos = frameTimeNanos
        val elapsedSec = ((frameTimeNanos - startTimeNanos) / 1_000_000_000.0).toFloat().coerceAtLeast(0f)

        val totalSec = (totalDurationMs.coerceIn(450L, 3000L)) / 1000f
        val phase1MinSec = totalSec * 0.36f
        val phase2Sec = (totalSec * 0.64f).coerceAtLeast(0.28f)

        // Smoothly cross-veil from frozen raw screenshot into LumaVeil wave during first ~85ms
        val entryDurSec = min(0.09f, phase1MinSec * 0.32f).coerceAtLeast(0.03f)
        val entryMix = smoothstep01(elapsedSec / entryDurSec)

        if (revealStartElapsedSec < 0f &&
            elapsedSec >= phase1MinSec &&
            (hasUploadedTarget || elapsedSec >= phase1MinSec + 1.6f)
        ) {
            revealStartElapsedSec = elapsedSec
            notifyPhase2StartOnce()
        }

        val loaderGain: Float
        val revealProgress: Float
        val geminiRevT: Float
        var finishedThisFrame = false

        if (revealStartElapsedSec < 0f) {
            waveClock += dtSec * WAVE_CLOCK_SPEED
            loaderGain = 1f
            revealProgress = 0f
            geminiRevT = 0f
        } else {
            val revElapsed = (elapsedSec - revealStartElapsedSec).coerceAtLeast(0f)
            geminiRevT = ((revElapsed / phase2Sec) * 1.6f).coerceIn(0f, 1.6f)
            waveClock += dtSec * 1.2f

            val p = (geminiRevT / 0.2f).coerceIn(0f, 1f)
            loaderGain = 1f - p * p * (3f - 2f * p)

            val q = ((geminiRevT - 0.2f) / 1.4f).coerceIn(0f, 1f)
            revealProgress = 1f - (1f - q).pow(1.65f)

            if (revealProgress >= 0.42f) {
                notifyBottomBarOnce()
            }
            if (geminiRevT >= 1.6f) {
                finishedThisFrame = true
            }
        }

        val isApparition = revealProgress > 0.0005f

        // Compute virtual stage & fitted box matching EditorCanvas.computeFitTransform
        val viewW = viewportWidth.toFloat()
        val viewH = viewportHeight.toFloat()
        val stageW = VIRTUAL_STAGE_WIDTH
        val stageH = (VIRTUAL_STAGE_WIDTH * (viewH / max(1f, viewW))).coerceAtLeast(120f)

        val imgW = max(1, rawBitmap.width).toFloat()
        val imgH = max(1, rawBitmap.height).toFloat()
        val fitScale = min(viewW / imgW, viewH / imgH)
        val drawWFraction = ((imgW * fitScale) / viewW).coerceIn(0.05f, 1f)
        val drawHFraction = ((imgH * fitScale) / viewH).coerceIn(0.05f, 1f)

        val boxW = stageW * drawWFraction
        val boxH = stageH * drawHFraction
        val boxAspect = (boxW / max(1f, boxH)).coerceAtLeast(0.05f)

        val halfSpanX = stageW * 0.05f + 4.0f
        val halfSpanY = stageH * 0.05f + 4.0f

        // Synchronized outer edge feather & corner tightening envelope (Gemini c9b)
        val releaseProgress = (geminiRevT / 1.45f).coerceIn(0f, 1f)
        val releaseDecay = 1f - releaseProgress * releaseProgress * (3f - 2f * releaseProgress)
        val edgeEnvelope = entryMix * releaseDecay
        val dynamicCornerRadius = preset.cornerRadiusVirtualPx * edgeEnvelope
        val edgeFeatherSoftness = 0.002f + (preset.featherWidthVirtualPx / 600f) * edgeEnvelope

        val isLightCard = (preset.insideBaseColor[0] * 0.299f +
                preset.insideBaseColor[1] * 0.587f +
                preset.insideBaseColor[2] * 0.114f) > 0.5f

        // Pass 1: 3-iteration (6-pass H/V) separable Gaussian blur + center-weighted luma bake
        // Also guarantees baking from rawPhotoTex if Phase 2 starts via target-bitmap timeout fallback.
        if (isApparition && (needsBlurBake || !hasBakedBlurOnce)) {
            needsBlurBake = false
            hasBakedBlurOnce = true
            bakeBlurredLumaTexture()
        }

        // Pass 2: 1024x1 1D luminance reveal curve LUT
        if (isApparition && kotlin.math.abs(revealProgress - lastBakedRevealProgress) > 1e-5f) {
            lastBakedRevealProgress = revealProgress
            bakeReveal1dLut(revealProgress, isLightCard)
        }

        // Pass 3: 192x416 RGBA16F field & wave LUT
        val particlesVis = if (isApparition) 1.0f else preset.particlesVisibility
        val shouldUpdateFieldLut = if (isApparition) {
            revealProgress < 0.988f && particlesVis > 1e-4f
        } else {
            loaderGain > 2e-4f
        }
        if (shouldUpdateFieldLut) {
            renderFieldLutPass(
                isApparition = isApparition,
                geminiRevT = geminiRevT,
                stageW = stageW,
                stageH = stageH,
                boxW = boxW,
                boxAspect = boxAspect,
                cornerRadius = max(0f, dynamicCornerRadius),
                halfSpanX = halfSpanX,
                halfSpanY = halfSpanY
            )
        }

        // Pass 4: Final full-screen composite
        renderCompositePass(
            isApparition = isApparition,
            entryMix = entryMix,
            loaderGain = loaderGain,
            revealProgress = revealProgress,
            particlesVis = particlesVis,
            stageW = stageW,
            stageH = stageH,
            boxW = boxW,
            boxAspect = boxAspect,
            dynamicCornerRadius = dynamicCornerRadius,
            edgeFeatherSoftness = edgeFeatherSoftness,
            halfSpanX = halfSpanX,
            halfSpanY = halfSpanY
        )

        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        notifyFirstFrameOnce()

        if (finishedThisFrame) {
            completed = true
            notifyBottomBarOnce()
            notifyCompleteOnce()
        }
    }

    private fun bakeBlurredLumaTexture() {
        val prog = blurProgram ?: return
        val fboA = blurFboA ?: return
        val fboB = blurFboB ?: return

        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        prog.use()
        GLES30.glBindVertexArray(quadVao)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)

        val blurRadius = (13.0 / sqrt(3.0)).toFloat()
        prog.setVec2("u_resolution", fboA.width.toFloat(), fboA.height.toFloat())
        prog.setFloat("u_blurRadius", blurRadius)
        prog.setFloat("u_lumaGain", 1.0f)
        prog.setFloat("u_photoAspect", photoAspect)
        prog.setVec2("u_lumaCenterGradient", 0.54f, 1.0f)
        GLES30.glViewport(0, 0, fboA.width, fboA.height)

        var inputTex = if (hasUploadedTarget) targetPhotoTex else rawPhotoTex
        for (iter in 0 until 3) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboA.fboId)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inputTex)
            prog.setVec2("u_direction", 1f, 0f)
            prog.setInt("u_packPhotoLuma", 0)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboB.fboId)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboA.textureId)
            prog.setVec2("u_direction", 0f, 1f)
            prog.setInt("u_packPhotoLuma", if (iter == 2) 1 else 0)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

            inputTex = fboB.textureId
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glBindVertexArray(0)
    }

    private fun bakeReveal1dLut(revealProgress: Float, isLightCard: Boolean) {
        val prog = revealLutProgram ?: return
        val lut = reveal1dFbo ?: return

        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, lut.fboId)
        GLES30.glViewport(0, 0, lut.width, lut.height)
        prog.use()
        GLES30.glBindVertexArray(quadVao)

        prog.setInt("u_isLightCard", if (isLightCard) 1 else 0)
        prog.setFloat("u_revealProgress", revealProgress)
        prog.setFloat("u_sweepEasing", 0.85f)
        prog.setFloat("u_scanBandWidth", 0.105f)
        prog.setFloat("u_scanBandFeather", 0.35f)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun renderFieldLutPass(
        isApparition: Boolean,
        geminiRevT: Float,
        stageW: Float,
        stageH: Float,
        boxW: Float,
        boxAspect: Float,
        cornerRadius: Float,
        halfSpanX: Float,
        halfSpanY: Float
    ) {
        val prog = fieldLutProgram ?: return
        val lut = fieldLutFbo ?: return
        val lumaFbo = blurFboB ?: return
        val rev1d = reveal1dFbo ?: return

        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, lut.fboId)
        GLES30.glViewport(0, 0, lut.width, lut.height)
        prog.use()
        GLES30.glBindVertexArray(quadVao)

        var liveWaveCount = 0
        if (!isApparition) {
            val cornerMask = smoothstepRange(1f, 0.45f, (cornerRadius / 186f).coerceIn(0f, 1f))
            val minWidthTerm = 7.5f * 0.52f / 186f
            val waves = LumaWaveSpec.DEFAULT_WAVES

            for (idx in waves.indices) {
                val w = waves[idx]
                if (w.peakIntensity <= 0.001f || w.speed <= 1e-4f) continue
                val dur = max(0.1f, w.durationSec)
                val activeWindow = dur / w.speed
                var localT = waveClock - w.startDelaySec
                localT -= LumaWaveSpec.CYCLE_PERIOD_SEC * floor(localT / LumaWaveSpec.CYCLE_PERIOD_SEC)
                if (activeWindow < LumaWaveSpec.CYCLE_PERIOD_SEC && localT > activeWindow) continue

                val sweepNorm = ((localT * w.speed) / dur).coerceIn(0f, 1f)
                val phaseSec = sweepNorm * dur
                val fadeInEnv = if (w.fadeInDurationSec > 5e-4f) {
                    ((phaseSec - w.fadeInStartSec) / w.fadeInDurationSec).coerceIn(0f, 1f)
                } else {
                    1f
                }
                val fadeOutEnv = if (w.fadeOutDurationSec > 5e-4f) {
                    (1f - (phaseSec - w.fadeOutStartSec) / w.fadeOutDurationSec).coerceIn(0f, 1f)
                } else {
                    1f
                }
                val env = fadeInEnv * fadeOutEnv
                if (env <= 2e-4f) continue

                val rad = (w.angleDeg * PI / 180.0).toFloat()
                val dirX = sin(rad)
                val dirY = -cos(rad)
                val base = liveWaveCount * 4

                waveDirs[base] = dirX
                waveDirs[base + 1] = dirY
                waveDirs[base + 2] = (dirX + dirY) * INV_SQRT_2
                waveDirs[base + 3] = (dirY - dirX) * INV_SQRT_2

                val driftDir = if (w.reverse) -1f else 1f
                val driftOffset = driftDir * waveClock * w.turbulenceSpeed * 0.34f * max(w.turbulenceScale, 0.35f)
                val phaseSweep = if (w.reverse) (1f - sweepNorm) else sweepNorm

                wavePreA[base] = phaseSweep * LumaWaveSpec.REF_DUR
                wavePreA[base + 1] = w.peakIntensity * env
                wavePreA[base + 2] = driftOffset
                wavePreA[base + 3] = w.edgeHug

                wavePreB[base] = 1f / max(w.edgeWidth, 0.015f)
                wavePreB[base + 1] = w.edgePower
                wavePreB[base + 2] = w.cornerBoost * cornerMask
                wavePreB[base + 3] = w.edgeAsym

                val bw = max(0.16f, w.bandWidth * preset.veilSoftness * 0.68f)
                val bwWide = bw * 1.65f
                wavePreC[base] = -0.5f / (bw * bw + minWidthTerm * minWidthTerm)
                wavePreC[base + 1] = -0.5f / (bwWide * bwWide + minWidthTerm * minWidthTerm)
                wavePreC[base + 2] = w.turbulence
                wavePreC[base + 3] = w.turbulenceScale

                waveOctaves[liveWaveCount] = idx * 16f + w.octaves.coerceIn(1f, 4f)
                liveWaveCount++
                if (liveWaveCount >= 3) break
            }
        }

        prog.setInt("uEvalVeil", if (isApparition) 0 else 1)
        prog.setInt("uLiveWaveCount", liveWaveCount)
        prog.setFloat("uTime", waveClock)
        prog.setVec2("uCanvasRes", stageW, stageH)
        prog.setFloat("uSquareSize", boxW)
        prog.setFloat("uCornerRadius", cornerRadius)
        prog.setFloat("uBoxCenterYOffset", 0f)
        prog.setVec4(
            "uVeilShape",
            preset.veilDepth,
            preset.veilSoftness,
            preset.veilWander,
            preset.veilSpeed
        )
        prog.setFloat("uVeilEdge", 0.36f)

        if (liveWaveCount > 0) {
            prog.setVec4Array("uWaveDirs", 3, waveDirs)
            prog.setVec4Array("uWavePreA", 3, wavePreA)
            prog.setVec4Array("uWavePreB", 3, wavePreB)
            prog.setVec4Array("uWavePreC", 3, wavePreC)
            prog.setFloatArray("uWaveOctaves", 3, waveOctaves)
        }

        val dispForce = if (isApparition) 2.1f else preset.dispForce
        val uvSpace = if (isApparition) 0.004f else preset.uvSpace
        val turbSmoothMax = if (isApparition) 0.74f else preset.turbSmoothMax
        val turbAccum = (if (isApparition) geminiRevT else waveClock) *
                (if (isApparition) 0.05f else preset.turbDriftSpeed) * 3f
        val visibleWaveAffect = if (isApparition) 0.96f else 0f
        val waveDirStep = if (isApparition) geminiRevT * 0.07f * 5f else 0f

        prog.setVec2("u_noiseFieldHalfSpan", halfSpanX, halfSpanY)
        prog.setFloat("u_dispForce", dispForce)
        prog.setFloat("u_uvSpace", uvSpace)
        prog.setFloat("u_turbSmoothMax", turbSmoothMax)
        prog.setVec2("u_accumulatedTurbulence", turbAccum, turbAccum)
        prog.setFloat("u_visibleWaveAffect", visibleWaveAffect)
        prog.setFloat("u_visibleWaveFrequency", 0.00115f)
        prog.setFloat("u_noise3DContrast", 2.8f)
        prog.setVec3("u_visibleWaveDirection", waveDirStep * 0.79f, waveDirStep * 0.74f, waveDirStep)
        prog.setFloat("u_particleLumaSmoothMin", preset.particleLumaSmoothMin)
        prog.setFloat("u_particleLumaSmoothMax", preset.particleLumaSmoothMax)
        prog.setFloat("u_squareAspect", boxAspect)
        prog.setFloat("u_photoAspect", photoAspect)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lumaFbo.textureId)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rev1d.textureId)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun renderCompositePass(
        isApparition: Boolean,
        entryMix: Float,
        loaderGain: Float,
        revealProgress: Float,
        particlesVis: Float,
        stageW: Float,
        stageH: Float,
        boxW: Float,
        boxAspect: Float,
        dynamicCornerRadius: Float,
        edgeFeatherSoftness: Float,
        halfSpanX: Float,
        halfSpanY: Float
    ) {
        val fieldLut = fieldLutFbo ?: return
        val lumaFbo = blurFboB ?: return
        val rev1d = reveal1dFbo ?: return

        val useClusterSplit = !isApparition &&
                (max(0f, preset.loaderRgbShift) * 0.1f * smoothstep01(max(0f, preset.loaderRgbOpacity) / 0.05f) > 0.65f)

        val prog = when {
            isApparition -> revealCompositeProgram
            useClusterSplit -> loaderRgbSplitProgram
            else -> loaderSingleProgram
        } ?: return

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glViewport(0, 0, viewportWidth, viewportHeight)
        GLES30.glClearColor(0f, 0f, 0f, 0f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        prog.use()
        GLES30.glBindVertexArray(quadVao)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fieldLut.textureId)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lumaFbo.textureId)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (hasUploadedTarget) targetPhotoTex else rawPhotoTex)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rev1d.textureId)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE4)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawPhotoTex)

        prog.setVec4("u_uvSubRect", 0f, 0f, 1f, 1f)
        prog.setVec2("u_fragCoordOffset", 0f, 0f)
        prog.setInt("u_phase", if (isApparition) 1 else 0)
        prog.setFloat("u_canvasWidth", stageW)
        prog.setFloat("u_canvasHeight", stageH)
        prog.setFloat("u_squareSize", boxW)
        prog.setFloat("u_squareAspect", boxAspect)
        prog.setFloat("u_cornerRadius", if (dynamicCornerRadius >= 0.25f) dynamicCornerRadius else -1f)
        prog.setFloat("u_edgeFeatherSoftness", edgeFeatherSoftness)
        prog.setFloat("u_boxCenterYOffset", 0f)
        // Match EditorActivity's black letterbox background outside the fitted screenshot rectangle
        prog.setVec3("u_bgColor", 0f, 0f, 0f)
        prog.setVec3(
            "u_insideBaseColor",
            preset.insideBaseColor[0],
            preset.insideBaseColor[1],
            preset.insideBaseColor[2]
        )
        prog.setFloat("u_loaderGain", loaderGain)
        prog.setFloat("u_entryMix", entryMix)
        prog.setVec2("u_noiseFieldHalfSpan", halfSpanX, halfSpanY)
        prog.setFloat("u_photoAspect", photoAspect)
        prog.setFloat("u_lumaWarp", 8.5f)
        prog.setFloat("u_lumaGain", 1.0f)
        prog.setFloat("u_particlesVisibility", particlesVis)
        prog.setFloat("u_dotSize", if (isApparition) 64f else preset.dotSize)
        prog.setFloat("u_dotSpacing", if (isApparition) 0.56f else preset.dotSpacing)
        prog.setFloat("u_edgeRadius", if (isApparition) 0.99f else preset.edgeRadius)
        prog.setFloat("u_rotationAngle", 135f)
        prog.setVec3("u_particleColor", 1f, 1f, 1f)
        prog.setFloat("u_particleBoost", 1.18f)

        if (isApparition) {
            prog.setFloat("u_revealProgress", revealProgress)
            prog.setFloat("u_gradientOpacity", 1.0f)
            prog.setFloat("u_dodgeBurn", 0.94f)
            prog.setFloat("u_dispForce", 2.1f)
            prog.setFloat("u_visibleWaveAffect", 0.96f)
            prog.setVec3("u_dotMatteCurve", DOT_MATTE_CURVE_MIN, DOT_MATTE_CURVE_MAX, 1.105f)
        } else {
            prog.setFloat("u_veilDepth", preset.veilDepth)
            prog.setVec3("u_veilTint", 1f, 1f, 1f)
            prog.setFloat("u_grainStrength", 0.02f)
            prog.setVec4("u_filmGrainA", 1.6f, 1.0f, 0.38f, 0.45f)
            prog.setVec3("u_filmGrainB", 0.65f, 0.22f, 24f)
            prog.setFloat("u_timer", waveClock)
            prog.setFloat("u_dispForce", preset.dispForce)
            prog.setFloat("u_loaderRgbShift", preset.loaderRgbShift)
            prog.setFloat("u_loaderRgbAngle", preset.loaderRgbAngle)
            prog.setFloat("u_loaderRgbOpacity", preset.loaderRgbOpacity)
            prog.setVec3("u_loaderRgbColorA", 1f, 0f, 0f)
            prog.setVec3("u_loaderRgbColorB", 0f, 1f, 0f)
            prog.setVec3("u_loaderRgbColorC", 0f, 0f, 1f)
        }

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)
    }

    private fun notifyFirstFrameOnce() {
        if (notifiedFirstFrame) return
        notifiedFirstFrame = true
        mainHandler.post { onFirstFrameRendered() }
    }

    private fun notifyPhase2StartOnce() {
        if (notifiedPhase2Start) return
        notifiedPhase2Start = true
        mainHandler.post { onPhase2Start() }
    }

    private fun notifyBottomBarOnce() {
        if (notifiedBottomBar) return
        notifiedBottomBar = true
        mainHandler.post { onBottomBarCue() }
    }

    private fun notifyCompleteOnce() {
        if (notifiedComplete) return
        notifiedComplete = true
        mainHandler.post { onAnimationComplete() }
    }

    private fun createBitmapTexture(bitmap: Bitmap): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        val texId = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        if (!uploadBitmapToBoundTexture(bitmap)) {
            val fallback = ByteBuffer.allocateDirect(4).put(byteArrayOf(0, 0, 0, -1)).apply { position(0) }
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, 1, 1, 0,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, fallback
            )
        }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        return texId
    }

    private fun uploadBitmapToBoundTexture(bitmap: Bitmap): Boolean {
        if (bitmap.isRecycled) return false
        val maxTexArr = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxTexArr, 0)
        val maxTexSize = maxTexArr[0].takeIf { it >= 1024 } ?: 4096

        val softwareBmp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            bitmap.config == Bitmap.Config.HARDWARE
        ) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            bitmap
        } ?: return false
        if (softwareBmp.isRecycled) return false

        val uploadBmp = if (softwareBmp.width > maxTexSize || softwareBmp.height > maxTexSize) {
            val downScale = min(
                maxTexSize.toFloat() / softwareBmp.width.toFloat(),
                maxTexSize.toFloat() / softwareBmp.height.toFloat()
            )
            val scaledW = (softwareBmp.width * downScale).roundToInt().coerceIn(1, maxTexSize)
            val scaledH = (softwareBmp.height * downScale).roundToInt().coerceIn(1, maxTexSize)
            Bitmap.createScaledBitmap(softwareBmp, scaledW, scaledH, true)
        } else {
            softwareBmp
        }
        return try {
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, uploadBmp, 0)
            true
        } finally {
            if (uploadBmp !== softwareBmp && !uploadBmp.isRecycled) {
                uploadBmp.recycle()
            }
            if (softwareBmp !== bitmap && !softwareBmp.isRecycled) {
                softwareBmp.recycle()
            }
        }
    }

    private fun destroyGlResources() {
        fieldLutFbo?.dispose()
        reveal1dFbo?.dispose()
        blurFboA?.dispose()
        blurFboB?.dispose()
        fieldLutFbo = null
        reveal1dFbo = null
        blurFboA = null
        blurFboB = null

        blurProgram?.dispose()
        revealLutProgram?.dispose()
        fieldLutProgram?.dispose()
        loaderSingleProgram?.dispose()
        loaderRgbSplitProgram?.dispose()
        revealCompositeProgram?.dispose()
        blurProgram = null
        revealLutProgram = null
        fieldLutProgram = null
        loaderSingleProgram = null
        loaderRgbSplitProgram = null
        revealCompositeProgram = null

        val tex = intArrayOf(rawPhotoTex, targetPhotoTex)
        GLES30.glDeleteTextures(2, tex, 0)
        rawPhotoTex = 0
        targetPhotoTex = 0

        val bufs = intArrayOf(posVbo, uvVbo)
        GLES30.glDeleteBuffers(2, bufs, 0)
        posVbo = 0
        uvVbo = 0

        if (quadVao != 0) {
            GLES30.glDeleteVertexArrays(1, intArrayOf(quadVao), 0)
            quadVao = 0
        }
    }

    private fun destroyEgl() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(
                eglDisplay,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT
            )
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, eglSurface)
                eglSurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            // Never call eglTerminate() on Android's process-wide EGL_DEFAULT_DISPLAY:
            // terminating it tears down RedactionMistOverlay's concurrent GL context.
            EGL14.eglReleaseThread()
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }

    private class GlRenderTarget(w: Int, h: Int, preferHalfFloat: Boolean) {
        val width = max(1, w)
        val height = max(1, h)
        val textureId: Int
        val fboId: Int

        init {
            val tex = IntArray(1)
            val fbo = IntArray(1)
            GLES30.glGenTextures(1, tex, 0)
            GLES30.glGenFramebuffers(1, fbo, 0)
            textureId = tex[0]
            fboId = fbo[0]

            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

            allocateStorage(preferHalfFloat)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER,
                GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D,
                textureId,
                0
            )
            if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE && preferHalfFloat) {
                allocateStorage(false)
                GLES30.glFramebufferTexture2D(
                    GLES30.GL_FRAMEBUFFER,
                    GLES30.GL_COLOR_ATTACHMENT0,
                    GLES30.GL_TEXTURE_2D,
                    textureId,
                    0
                )
            }
            if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                error("Incomplete framebuffer (${width}x${height})")
            }
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        }

        private fun allocateStorage(halfFloat: Boolean) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
            val internalFormat = if (halfFloat) GLES30.GL_RGBA16F else GLES30.GL_RGBA8
            val type = if (halfFloat) GLES30.GL_HALF_FLOAT else GLES30.GL_UNSIGNED_BYTE
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D,
                0,
                internalFormat,
                width,
                height,
                0,
                GLES30.GL_RGBA,
                type,
                null
            )
        }

        fun dispose() {
            GLES30.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
            GLES30.glDeleteTextures(1, intArrayOf(textureId), 0)
        }
    }

    private class GlProgram(vertSrc: String, fragSrc: String) {
        val programId: Int
        private val uniformLocations = HashMap<String, Int>()

        init {
            val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertSrc)
            val fs = try {
                compileShader(GLES30.GL_FRAGMENT_SHADER, fragSrc)
            } catch (t: Throwable) {
                GLES30.glDeleteShader(vs)
                throw t
            }
            val prog = GLES30.glCreateProgram()
            if (prog == 0) {
                GLES30.glDeleteShader(vs)
                GLES30.glDeleteShader(fs)
                error("glCreateProgram returned 0")
            }
            GLES30.glAttachShader(prog, vs)
            GLES30.glAttachShader(prog, fs)
            GLES30.glLinkProgram(prog)
            val linkStatus = IntArray(1)
            GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, linkStatus, 0)
            GLES30.glDeleteShader(vs)
            GLES30.glDeleteShader(fs)
            if (linkStatus[0] == 0) {
                val info = GLES30.glGetProgramInfoLog(prog)
                GLES30.glDeleteProgram(prog)
                error("Program link failed: $info")
            }
            programId = prog
        }

        fun use() {
            GLES30.glUseProgram(programId)
        }

        private fun loc(name: String): Int {
            return uniformLocations.getOrPut(name) {
                GLES30.glGetUniformLocation(programId, name)
            }
        }

        fun setInt(name: String, v: Int) {
            val l = loc(name)
            if (l >= 0) GLES30.glUniform1i(l, v)
        }

        fun setFloat(name: String, v: Float) {
            val l = loc(name)
            if (l >= 0) GLES30.glUniform1f(l, v)
        }

        fun setVec2(name: String, x: Float, y: Float) {
            val l = loc(name)
            if (l >= 0) GLES30.glUniform2f(l, x, y)
        }

        fun setVec3(name: String, x: Float, y: Float, z: Float) {
            val l = loc(name)
            if (l >= 0) GLES30.glUniform3f(l, x, y, z)
        }

        fun setVec4(name: String, x: Float, y: Float, z: Float, w: Float) {
            val l = loc(name)
            if (l >= 0) GLES30.glUniform4f(l, x, y, z, w)
        }

        fun setVec4Array(name: String, count: Int, values: FloatArray) {
            val l = loc(name)
            if (l >= 0) GLES30.glUniform4fv(l, count, values, 0)
        }

        fun setFloatArray(name: String, count: Int, values: FloatArray) {
            val l = loc(name)
            if (l >= 0) GLES30.glUniform1fv(l, count, values, 0)
        }

        fun dispose() {
            GLES30.glDeleteProgram(programId)
        }

        companion object {
            private fun compileShader(type: Int, src: String): Int {
                val shader = GLES30.glCreateShader(type)
                if (shader == 0) error("glCreateShader returned 0")
                GLES30.glShaderSource(shader, src)
                GLES30.glCompileShader(shader)
                val status = IntArray(1)
                GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
                if (status[0] == 0) {
                    val log = GLES30.glGetShaderInfoLog(shader)
                    GLES30.glDeleteShader(shader)
                    error("Shader compile error: $log")
                }
                return shader
            }
        }
    }

    companion object {
        private const val TAG = "LumaVeilGlRenderer"
        private const val EGL_OPENGL_ES3_BIT = 0x0040
        private const val VIRTUAL_STAGE_WIDTH = 456f
        private const val INITIAL_WAVE_CLOCK_SEC = 0.85f
        private const val WAVE_CLOCK_SPEED = 2.35f
        private const val INV_SQRT_2 = 0.70710677f

        // Gemini Phase 2 dotMatteCurve constants (ELi / FLi)
        private const val DOT_MATTE_CURVE_MIN = 0.16f * (1f - 0.94f * 0.35f)
        private const val DOT_MATTE_CURVE_MAX = 0.54f + 0.65f * 0.35f * (0.88f - 0.54f)

        private fun smoothstep01(x: Float): Float {
            val t = x.coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        private fun smoothstepRange(edge0: Float, edge1: Float, x: Float): Float {
            val denom = edge1 - edge0
            if (kotlin.math.abs(denom) < 1e-6f) return 0f
            return smoothstep01((x - edge0) / denom)
        }

        private fun floatBufferOf(vararg values: Float): FloatBuffer {
            return ByteBuffer.allocateDirect(values.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(values)
                    position(0)
                }
        }
    }
}