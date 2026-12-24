package com.safeshot.app.animation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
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
import android.os.Looper
import android.util.Log
import android.view.TextureView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.safeshot.app.model.CaptureTile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Single screen-space redaction box descriptor passed to the shared transparent GLES30 mist layer.
 * - `mode == 0f` (Phase 1): Authentic LumaVeil 3-wave choreographed sweep + 18° rotated honeycomb
 *   SDF particle lattice + pastel RGB prism shift. `progress` is `entryMix` (0f -> 1f on re-enable
 *   or manual draw, 1f when steadily active).
 * - `mode == 1f` (Phase 2 Apparition): Full 4-effect Apparition operating on `u_photoTexture`:
 *   center-outward dome + blurred screenshot luma contour + UV water-ripple refraction +
 *   Gamma-2.2 Linear Color Dodge flash bloom + 3D-wave pure-white honeycomb particle pockets
 *   (`progress`: 0f -> 1f).
 */
/**
 * Shares the live shader clock with offscreen PNG export so Save / Share freezes
 * the exact LumaVeil wave & honeycomb prism frame visible on screen at that moment.
 */
object RedactionMistSnapshotState {
    @Volatile
    var lastTimeSec: Float = 0f

    @Volatile
    var lastScreenScale: Float = 1f

    @Volatile
    var lastBitmapWidth: Int = 0

    @Volatile
    var lastBitmapHeight: Int = 0
}

data class RedactionMistBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val mode: Float,
    val progress: Float,
    val seed: Float,
    val cornerRadiusPx: Float
)

/**
 * Shared transparent OpenGL ES 3.0 overlay that renders each active or animating redaction box
 * as its own lightweight hardware-accelerated quad (no heavy 32-box fragment loop, ~10x lower GPU
 * fill cost, instant Adreno/Mali shader compilation). Automatically pauses when no boxes are
 * active or animating (0% idle GPU).
 */
@Composable
fun RedactionMistOverlay(
    bitmap: Bitmap,
    viewportRect: RectF,
    boxes: List<RedactionMistBox>,
    isDarkTheme: Boolean,
    paused: Boolean,
    onFirstFrameReady: () -> Unit,
    modifier: Modifier = Modifier
) {
    val singleTile = remember(bitmap) { listOf(CaptureTile(bitmap = bitmap, topPx = 0)) }
    RedactionMistOverlay(
        tiles = singleTile,
        viewportRect = viewportRect,
        boxes = boxes,
        isDarkTheme = isDarkTheme,
        paused = paused,
        onFirstFrameReady = onFirstFrameReady,
        modifier = modifier
    )
}

@Composable
fun RedactionMistOverlay(
    tiles: List<CaptureTile>,
    viewportRect: RectF,
    boxes: List<RedactionMistBox>,
    isDarkTheme: Boolean,
    paused: Boolean,
    onFirstFrameReady: () -> Unit,
    modifier: Modifier = Modifier
) {
    val latestOnFirstFrameReady by rememberUpdatedState(onFirstFrameReady)
    val lifecycleOwner = LocalLifecycleOwner.current
    var isLifecycleResumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> isLifecycleResumed = true
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> isLifecycleResumed = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val renderer = remember(tiles) {
        RedactionMistGlRenderer(
            tiles = tiles,
            onFirstFrameReady = { latestOnFirstFrameReady() }
        )
    }

    SideEffect {
        renderer.updateState(
            viewportRect = viewportRect,
            boxes = boxes,
            isDarkTheme = isDarkTheme,
            paused = paused || !isLifecycleResumed
        )
    }

    DisposableEffect(renderer) {
        onDispose {
            renderer.release()
        }
    }

    key(renderer) {
        AndroidView(
            modifier = modifier.fillMaxSize(),
            factory = { ctx ->
                TextureView(ctx).apply {
                    isOpaque = false
                    isClickable = false
                    isFocusable = false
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
                            return true
                        }

                        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                    }
                }
            }
        )
    }
}

private class RedactionMistGlRenderer(
    private val tiles: List<CaptureTile>,
    private val onFirstFrameReady: () -> Unit
) {
    private val totalImgWidth = tiles.firstOrNull()?.width?.coerceAtLeast(1) ?: 1
    private val totalImgHeight = tiles.maxOfOrNull { it.bottomPx }?.coerceAtLeast(1) ?: 1
    private val lock = Object()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var running = false

    private var surfaceTexture: SurfaceTexture? = null
    private var viewWidth = 1
    private var viewHeight = 1

    private var latestViewport = RectF(0f, 0f, 1f, 1f)
    private var latestBoxes: List<RedactionMistBox> = emptyList()
    private var latestIsDark = false
    private var latestPaused = false
    private var needsClearFrame = false
    private var firstFrameNotified = false

    private var renderThread: Thread? = null

    fun start(surface: SurfaceTexture, width: Int, height: Int) {
        synchronized(lock) {
            surfaceTexture = surface
            viewWidth = width.coerceAtLeast(1)
            viewHeight = height.coerceAtLeast(1)
            if (running) {
                lock.notifyAll()
                return
            }
            running = true
            renderThread = Thread(::runLoop, "SafeShot-RedactionMistGL").apply {
                priority = Thread.NORM_PRIORITY + 1
                start()
            }
        }
    }

    fun updateSize(width: Int, height: Int) {
        synchronized(lock) {
            viewWidth = width.coerceAtLeast(1)
            viewHeight = height.coerceAtLeast(1)
            lock.notifyAll()
        }
    }

    fun updateState(
        viewportRect: RectF,
        boxes: List<RedactionMistBox>,
        isDarkTheme: Boolean,
        paused: Boolean
    ) {
        synchronized(lock) {
            val hadBoxes = latestBoxes.isNotEmpty()
            latestViewport = RectF(viewportRect)
            latestBoxes = boxes
            latestIsDark = isDarkTheme
            latestPaused = paused
            if (hadBoxes && boxes.isEmpty()) {
                needsClearFrame = true
            }
            lock.notifyAll()
        }
    }

    fun release() {
        val threadToJoin: Thread?
        synchronized(lock) {
            running = false
            surfaceTexture = null
            threadToJoin = renderThread
            renderThread = null
            lock.notifyAll()
        }
        if (threadToJoin != null && threadToJoin !== Thread.currentThread()) {
            try {
                threadToJoin.join(300L)
            } catch (_: InterruptedException) {
            }
        }
    }

    private fun runLoop() {
        var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var program = 0
        var vaoId = 0
        var vboId = 0
        var photoTexId = 0
        var viewportSliceBitmap: Bitmap? = null
        var lastSliceViewport: RectF? = null
        var lastSliceViewW = -1
        var lastSliceViewH = -1

        try {
            val st = synchronized(lock) { surfaceTexture } ?: return
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
                Log.e(TAG, "eglGetDisplay failed")
                return
            }

            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                Log.e(TAG, "eglInitialize failed")
                return
            }

            val configAttribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, 0x0040, // EGL_OPENGL_ES3_BIT_KHR
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) ||
                numConfigs[0] <= 0
            ) {
                Log.e(TAG, "eglChooseConfig failed")
                return
            }
            val eglConfig = configs[0] ?: return

            val ctxAttribs = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
                EGL14.EGL_NONE
            )
            eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (eglContext == EGL14.EGL_NO_CONTEXT) {
                Log.e(TAG, "eglCreateContext failed")
                return
            }

            val surfAttribs = intArrayOf(EGL14.EGL_NONE)
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, st, surfAttribs, 0)
            if (eglSurface == EGL14.EGL_NO_SURFACE) {
                Log.e(TAG, "eglCreateWindowSurface failed")
                return
            }

            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                Log.e(TAG, "eglMakeCurrent failed")
                return
            }
            EGL14.eglSwapInterval(eglDisplay, 1)

            val maxTexArr = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxTexArr, 0)
            val maxTexSize = maxTexArr[0].takeIf { it >= 1024 } ?: 4096

            program = buildProgram(BOX_QUAD_VERT, REDACTION_BOX_FRAG)
            if (program == 0) {
                Log.e(TAG, "Shader program build failed")
                return
            }

            val singleTile = tiles.singleOrNull()
            val useSinglePhotoTexture = singleTile != null &&
                singleTile.topPx == 0 &&
                !singleTile.bitmap.isRecycled &&
                singleTile.width <= maxTexSize &&
                singleTile.height <= maxTexSize

            val texArr = IntArray(1)
            GLES30.glGenTextures(1, texArr, 0)
            photoTexId = texArr[0]
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, photoTexId)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

            val singlePhotoBitmap = if (useSinglePhotoTexture) singleTile?.bitmap else null
            if (singlePhotoBitmap != null) {
                val uploadBmp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    singlePhotoBitmap.config == Bitmap.Config.HARDWARE
                ) {
                    singlePhotoBitmap.copy(Bitmap.Config.ARGB_8888, false)
                } else {
                    singlePhotoBitmap
                }
                if (uploadBmp != null && !uploadBmp.isRecycled) {
                    GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, uploadBmp, 0)
                    if (uploadBmp !== singlePhotoBitmap) {
                        uploadBmp.recycle()
                    }
                }
            } else {
                // Multi-tile / oversized long image: populate a lightweight 1x1 placeholder now,
                // then upload an exact viewport-scoped slice lazily ONLY during Phase 2 Apparition.
                val placeholder = ByteBuffer.allocateDirect(4)
                    .put(byteArrayOf(30, 34, 42, -1))
                    .apply { position(0) }
                GLES30.glTexImage2D(
                    GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, 1, 1, 0,
                    GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, placeholder
                )
            }
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)

            val vaoArr = IntArray(1)
            val vboArr = IntArray(1)
            GLES30.glGenVertexArrays(1, vaoArr, 0)
            GLES30.glGenBuffers(1, vboArr, 0)
            vaoId = vaoArr[0]
            vboId = vboArr[0]

            // Unit quad [0, 1] x [0, 1] expanded per-box in vertex shader
            val quadData = floatArrayOf(
                0f, 0f,
                1f, 0f,
                0f, 1f,
                1f, 1f
            )
            val fb: FloatBuffer = ByteBuffer.allocateDirect(quadData.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .put(quadData)
            fb.position(0)

            GLES30.glBindVertexArray(vaoId)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboId)
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, quadData.size * 4, fb, GLES30.GL_STATIC_DRAW)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 8, 0)
            GLES30.glBindVertexArray(0)

            val uResolution = GLES30.glGetUniformLocation(program, "u_resolution")
            val uTime = GLES30.glGetUniformLocation(program, "u_time")
            val uIsDark = GLES30.glGetUniformLocation(program, "u_isDark")
            val uPhotoTex = GLES30.glGetUniformLocation(program, "u_photoTexture")
            val uViewportRect = GLES30.glGetUniformLocation(program, "u_viewportRect")
            val uBoxRect = GLES30.glGetUniformLocation(program, "u_boxRect")
            val uBoxMeta = GLES30.glGetUniformLocation(program, "u_boxMeta")
            val uQuadPadPx = GLES30.glGetUniformLocation(program, "u_quadPadPx")

            val startNs = System.nanoTime()

            while (true) {
                var w = 1
                var h = 1
                var vp = RectF(0f, 0f, 1f, 1f)
                var boxes: List<RedactionMistBox> = emptyList()
                var isDark = false
                var paused = false
                var doClearOnly = false
                var shouldStop = false

                var isPrewarmFrame = false
                synchronized(lock) {
                    while (running) {
                        val canPrewarm = latestPaused && !firstFrameNotified && latestBoxes.isNotEmpty()
                        val canRenderActive = !latestPaused && (latestBoxes.isNotEmpty() || needsClearFrame)
                        if (canPrewarm || canRenderActive) break
                        try {
                            lock.wait(250L)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                    if (!running) {
                        shouldStop = true
                    } else {
                        w = viewWidth
                        h = viewHeight
                        vp = latestViewport
                        boxes = latestBoxes
                        isDark = latestIsDark
                        paused = latestPaused
                        isPrewarmFrame = paused && !firstFrameNotified && boxes.isNotEmpty()
                        doClearOnly = !isPrewarmFrame && boxes.isEmpty() && needsClearFrame
                        if (doClearOnly || boxes.isNotEmpty()) {
                            needsClearFrame = false
                        }
                    }
                }

                if (shouldStop) break
                if (paused && !isPrewarmFrame) continue

                GLES30.glViewport(0, 0, w, h)
                GLES30.glDisable(GLES30.GL_DEPTH_TEST)
                GLES30.glClearColor(0f, 0f, 0f, 0f)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

                if (!doClearOnly && boxes.isNotEmpty()) {
                    val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).toFloat()
                    RedactionMistSnapshotState.lastTimeSec = elapsedSec

                    GLES30.glEnable(GLES30.GL_BLEND)
                    GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)

                    GLES30.glUseProgram(program)
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, photoTexId)
                    GLES30.glUniform1i(uPhotoTex, 0)

                    // For multi-tile / oversized long screenshots, lazily upload only the visible
                    // viewport slice when a box is actively dissolving (Phase 2 Apparition).
                    if (!useSinglePhotoTexture && boxes.any { it.mode > 0.5f }) {
                        val prevVp = lastSliceViewport
                        val viewportChanged = prevVp == null ||
                            lastSliceViewW != w ||
                            lastSliceViewH != h ||
                            abs(prevVp.left - vp.left) > 0.5f ||
                            abs(prevVp.top - vp.top) > 0.5f ||
                            abs(prevVp.right - vp.right) > 0.5f ||
                            abs(prevVp.bottom - vp.bottom) > 0.5f
                        if (viewportChanged) {
                            val maxSliceDim = min(maxTexSize, MAX_VIEWPORT_SLICE_DIM)
                            val downScale = min(1f, maxSliceDim.toFloat() / maxOf(w, h).coerceAtLeast(1).toFloat())
                            val sliceW = (w * downScale).roundToInt().coerceIn(1, maxSliceDim)
                            val sliceH = (h * downScale).roundToInt().coerceIn(1, maxSliceDim)
                            val existingSlice = viewportSliceBitmap
                            val sliceBmp = if (existingSlice != null && !existingSlice.isRecycled &&
                                existingSlice.width == sliceW && existingSlice.height == sliceH
                            ) {
                                existingSlice
                            } else {
                                existingSlice?.let { if (!it.isRecycled) it.recycle() }
                                Bitmap.createBitmap(sliceW, sliceH, Bitmap.Config.ARGB_8888).also {
                                    viewportSliceBitmap = it
                                }
                            }
                            renderViewportSlice(
                                target = sliceBmp,
                                viewW = w,
                                viewH = h,
                                viewportRect = vp
                            )
                            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, sliceBmp, 0)
                            lastSliceViewport = RectF(vp)
                            lastSliceViewW = w
                            lastSliceViewH = h
                        }
                    }

                    GLES30.glUniform2f(uResolution, w.toFloat(), h.toFloat())
                    GLES30.glUniform1f(uTime, elapsedSec)
                    GLES30.glUniform1i(uIsDark, if (isDark) 1 else 0)
                    if (useSinglePhotoTexture) {
                        GLES30.glUniform4f(
                            uViewportRect,
                            vp.left,
                            vp.top,
                            vp.width().coerceAtLeast(1f),
                            vp.height().coerceAtLeast(1f)
                        )
                    } else {
                        GLES30.glUniform4f(
                            uViewportRect,
                            0f,
                            0f,
                            w.toFloat().coerceAtLeast(1f),
                            h.toFloat().coerceAtLeast(1f)
                        )
                    }

                    GLES30.glBindVertexArray(vaoId)

                    for (i in boxes.indices) {
                        val b = boxes[i]
                        val minHalf = min((b.right - b.left) * 0.5f, (b.bottom - b.top) * 0.5f)
                        if (minHalf <= 1f) continue
                        val padPx = (minHalf * 0.35f).coerceIn(8f, 22f)

                        GLES30.glUniform4f(uBoxRect, b.left, b.top, b.right, b.bottom)
                        GLES30.glUniform4f(
                            uBoxMeta,
                            b.mode,
                            b.progress.coerceIn(0f, 1f),
                            b.seed,
                            b.cornerRadiusPx.coerceAtLeast(2f)
                        )
                        GLES30.glUniform1f(uQuadPadPx, padPx)
                        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
                    }

                    GLES30.glBindVertexArray(0)
                    GLES30.glDisable(GLES30.GL_BLEND)
                }

                EGL14.eglSwapBuffers(eglDisplay, eglSurface)

                if (!firstFrameNotified && !doClearOnly && boxes.isNotEmpty()) {
                    firstFrameNotified = true
                    mainHandler.post { onFirstFrameReady() }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "RedactionMistGL render loop crashed", t)
        } finally {
            viewportSliceBitmap?.let { if (!it.isRecycled) it.recycle() }
            viewportSliceBitmap = null
            if (program != 0) GLES30.glDeleteProgram(program)
            if (photoTexId != 0) GLES30.glDeleteTextures(1, intArrayOf(photoTexId), 0)
            if (vaoId != 0) GLES30.glDeleteVertexArrays(1, intArrayOf(vaoId), 0)
            if (vboId != 0) GLES30.glDeleteBuffers(1, intArrayOf(vboId), 0)
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT
                )
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                // Keep shared EGL_DEFAULT_DISPLAY alive for other active GL renderers.
                EGL14.eglReleaseThread()
            }
        }
    }

    private fun renderViewportSlice(
        target: Bitmap,
        viewW: Int,
        viewH: Int,
        viewportRect: RectF
    ) {
        val canvas = Canvas(target)
        canvas.drawColor(Color.BLACK)
        if (viewW <= 0 || viewH <= 0 || totalImgWidth <= 0 || totalImgHeight <= 0) return

        val sxScale = target.width.toFloat() / viewW.toFloat()
        val syScale = target.height.toFloat() / viewH.toFloat()
        val imgToScreenScale = viewportRect.width() / totalImgWidth.toFloat()
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val dst = RectF()
        val src = Rect()

        for (tile in tiles) {
            if (tile.bitmap.isRecycled) continue
            val screenTop = viewportRect.top + tile.topPx * imgToScreenScale
            val screenBottom = viewportRect.top + tile.bottomPx * imgToScreenScale
            if (screenBottom <= 0f || screenTop >= viewH.toFloat()) continue

            val screenLeft = viewportRect.left
            val screenRight = viewportRect.left + tile.width * imgToScreenScale
            if (screenRight <= 0f || screenLeft >= viewW.toFloat()) continue

            src.set(0, 0, tile.width, tile.height)
            dst.set(
                screenLeft * sxScale,
                screenTop * syScale,
                screenRight * sxScale,
                screenBottom * syScale
            )
            canvas.drawBitmap(tile.bitmap, src, dst, paint)
        }
    }

    private fun buildProgram(vertSrc: String, fragSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertSrc)
        if (vs == 0) return 0
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragSrc)
        if (fs == 0) {
            GLES30.glDeleteShader(vs)
            return 0
        }
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)

        val linkStatus = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] == 0) {
            val info = GLES30.glGetProgramInfoLog(prog)
            Log.e(TAG, "Program link failed: $info")
            GLES30.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val info = GLES30.glGetShaderInfoLog(shader)
            Log.e(TAG, "Shader compile failed (type=$type): $info")
            GLES30.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    companion object {
        private const val TAG = "RedactionMistGL"
        private const val MAX_VIEWPORT_SLICE_DIM = 1440

        /**
         * Positions each box's tight screen-space quad in NDC (top-left origin matching Compose).
         */
        private const val BOX_QUAD_VERT = """#version 300 es
precision highp float;

layout(location = 0) in vec2 a_unit;

uniform vec2 u_resolution;
uniform vec4 u_boxRect;
uniform float u_quadPadPx;

void main() {
  vec2 minPx = u_boxRect.xy - vec2(u_quadPadPx);
  vec2 maxPx = u_boxRect.zw + vec2(u_quadPadPx);
  vec2 posPx = mix(minPx, maxPx, a_unit);
  vec2 ndc = vec2(
    (posPx.x / max(u_resolution.x, 1.0)) * 2.0 - 1.0,
    1.0 - (posPx.y / max(u_resolution.y, 1.0)) * 2.0
  );
  gl_Position = vec4(ndc, 0.0, 1.0);
}
"""

        /**
         * Per-box authentic LumaVeil OpenGL ES 3.0 fragment shader:
         * - Phase 1 (mode == 0): 3-wave top-to-bottom vertical sweep with soft cloud folds +
         *   0° strictly horizontal-aligned dot lattice (eliminates tilted-bar illusion on thin
         *   horizontal redactions) + vertical pastel RGB prism shift + organic entry.
         * - Phase 2 Apparition (mode == 1): Full 4-effect Apparition on `u_photoTexture`:
         *   1) Center-outward radial dome (65%) + real blurred screenshot luma contour (35%),
         *   2) Real UV water-ripple refraction (`u_lumaWarp = 8.5` scaled to display density),
         *   3) Gamma-2.2 Linear Color Dodge flash-exposure bloom (`u_dodgeBurn = 0.94`),
         *   4) 3D-wave pure-white aligned particle pockets lingering & dissolving off text.
         */
        private const val REDACTION_BOX_FRAG = """#version 300 es
precision highp float;

out vec4 FragColor;

uniform vec2 u_resolution;
uniform float u_time;
uniform int u_isDark;
uniform sampler2D u_photoTexture;
uniform vec4 u_viewportRect;
uniform vec4 u_boxRect;
uniform vec4 u_boxMeta;

float sdRoundedBox(vec2 p, vec2 b, float r) {
  vec2 q = abs(p) - b + r;
  return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
}

vec2 hash22(vec2 p) {
  vec3 p3 = fract(vec3(p.xyx) * vec3(0.1031, 0.1030, 0.0973));
  p3 += dot(p3, p3.yzx + 33.33);
  vec2 h = fract((p3.xx + p3.yz) * p3.zy);
  float angle = h.x * 6.28318530718;
  return vec2(cos(angle), sin(angle));
}

float hash12(vec2 p) {
  vec3 p3 = fract(vec3(p.xyx) * 0.1031);
  p3 += dot(p3, p3.yzx + 33.33);
  return fract((p3.x + p3.y) * p3.z);
}

float gradNoise(vec2 p) {
  vec2 i = floor(p);
  vec2 f = fract(p);
  vec2 u = f * f * f * (f * (f * 6.0 - 15.0) + 10.0);
  float a = dot(hash22(i + vec2(0.0, 0.0)), f - vec2(0.0, 0.0));
  float b = dot(hash22(i + vec2(1.0, 0.0)), f - vec2(1.0, 0.0));
  float c = dot(hash22(i + vec2(0.0, 1.0)), f - vec2(0.0, 1.0));
  float d = dot(hash22(i + vec2(1.0, 1.0)), f - vec2(1.0, 1.0));
  return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

float veilFbm(vec2 p) {
  float n = 0.62 * (gradNoise(p) * 0.5 + 0.5);
  p = mat2(0.8, -0.6, 0.6, 0.8) * p * 2.02 + vec2(17.1, 31.7);
  n += 0.38 * (gradNoise(p) * 0.5 + 0.5);
  return n;
}

vec2 screenPxToPhotoUv(vec2 fragPx) {
  return clamp((fragPx - u_viewportRect.xy) / max(u_viewportRect.zw, vec2(1.0)), 0.0, 1.0);
}

float sampleBlurredPhotoLuma(vec2 photoUv, vec2 texelStep) {
  vec3 c0 = texture(u_photoTexture, photoUv).rgb;
  vec3 c1 = texture(u_photoTexture, clamp(photoUv + vec2(texelStep.x, 0.0), 0.0, 1.0)).rgb;
  vec3 c2 = texture(u_photoTexture, clamp(photoUv - vec2(texelStep.x, 0.0), 0.0, 1.0)).rgb;
  vec3 c3 = texture(u_photoTexture, clamp(photoUv + vec2(0.0, texelStep.y), 0.0, 1.0)).rgb;
  vec3 c4 = texture(u_photoTexture, clamp(photoUv - vec2(0.0, texelStep.y), 0.0, 1.0)).rgb;
  vec3 avg = (c0 * 2.0 + c1 + c2 + c3 + c4) / 6.0;
  return clamp(dot(avg, vec3(0.299, 0.587, 0.114)), 0.0, 1.0);
}

// Single top-to-bottom vertical wave evaluation (no diagonal bias on horizontal bars)
float evalSingleWave(
  vec2 q,
  float dNorm,
  float timeSec,
  float seed,
  vec2 dir,
  float delaySec,
  vec2 phaseSalt
) {
  const float CYCLE_SEC = 3.6;
  const float WAVE_DUR = 2.05;
  const float MODE_PHASE = 1.25;

  float localT = mod(timeSec + seed * 1.37 + delaySec, CYCLE_SEC);
  if (localT > WAVE_DUR) return 0.0;

  float fadeIn = smoothstep(0.0, 0.30, localT);
  float fadeOut = 1.0 - smoothstep(1.32, WAVE_DUR, localT);
  float env = fadeIn * fadeOut;
  if (env <= 0.002) return 0.0;

  float driftT = timeSec * 1.35;
  vec2 wPos = vec2(q.x * 0.65, q.y * 1.15 - driftT * 0.55) + phaseSalt + vec2(seed);
  vec2 warp = vec2(
    veilFbm(wPos + vec2(1.7, 3.1)),
    veilFbm(wPos + vec2(8.3, 4.9))
  ) - 0.5;
  vec2 qEval = vec2(q.x, q.y + warp.y * 0.24);

  float dIn = max(0.0, -dNorm);
  float invEdgeW = 5.8;
  float ef = exp(-pow(dIn * invEdgeW, 1.65));
  float ex = exp(-pow(max(0.0, 1.0 - abs(qEval.x)) * invEdgeW, 1.65));
  float ey = exp(-pow(max(0.0, 1.0 - abs(qEval.y)) * invEdgeW, 1.65));
  float edgeField = ef + 0.55 * ex * ey;

  float uProj = dot(qEval, dir);
  float phiSec = (1.55 + MODE_PHASE * uProj) - edgeField * 0.36;

  float sweepPos = mix(-0.15, 3.25, localT / WAVE_DUR);
  float lateral = ((sweepPos - phiSec) / MODE_PHASE) + warp.y * 0.22;
  float latSq = lateral * lateral;

  float coreCloud = exp(-latSq * 3.8);
  float wideFold = exp(-latSq * 1.15) * 0.30;
  float band = clamp(coreCloud * 0.94 + wideFold, 0.0, 1.0);
  float cornerHug = smoothstep(-0.34, 0.02, dNorm) * 0.28 * smoothstep(0.08, 0.65, band);
  return clamp(band * 0.92 + cornerHug, 0.0, 1.0) * env;
}

float evalBoxVeilShade(vec2 q, float dNorm, float timeSec, float seed) {
  float w0 = evalSingleWave(q, dNorm, timeSec, seed, vec2(0.0, 1.0), 0.0, vec2(0.0, 0.0));
  float w1 = evalSingleWave(q, dNorm, timeSec, seed, vec2(0.0, 1.0), 1.2, vec2(3.7, 5.3));
  float w2 = evalSingleWave(q, dNorm, timeSec, seed, vec2(0.0, 1.0), 2.4, vec2(7.4, 10.6));
  return clamp(max(w0, max(w1, w2)) * 0.85 + (w0 + w1 + w2) * 0.25, 0.0, 1.0);
}

// Strict 0° orthogonal aligned SDF dot lattice (zero rotation / zero diagonal slant)
float honeycombDotCov(vec2 pPx, float spacing, float dotRadius) {
  float invSp = 1.0 / spacing;
  vec2 cell = floor(pPx * invSp + 0.5) * spacing;
  float minDist = length(pPx - cell);
  float innerR = dotRadius * 0.42;
  return 1.0 - smoothstep(innerR, dotRadius + 0.9, minDist);
}

float evalWhiteVeilScanPos(float revP) {
  float p = clamp(revP, 0.0, 1.0);
  float ps = pow(p, 1.0 / 0.85);
  float curved = mix(ps, 1.0 - pow(1.0 - ps, 1.75), 0.45);
  return mix(0.88, -0.10, curved);
}

void main() {
  bool isPhase2 = u_boxMeta.x > 0.5;
  float prog = clamp(u_boxMeta.y, 0.0, 1.0);
  if (isPhase2 && prog >= 0.995) discard;
  if (!isPhase2 && prog <= 0.002) discard;

  vec2 fragPx = vec2(gl_FragCoord.x, u_resolution.y - gl_FragCoord.y);

  vec2 center = 0.5 * (u_boxRect.xy + u_boxRect.zw);
  vec2 halfSize = max(0.5 * (u_boxRect.zw - u_boxRect.xy), vec2(2.0));
  float minHalf = min(halfSize.x, halfSize.y);
  float cornerR = min(u_boxMeta.w, minHalf);
  float featherPx = clamp(minHalf * 0.12, 2.0, 6.0);

  vec2 p = fragPx - center;
  float dist = sdRoundedBox(p, halfSize, cornerR);
  if (dist > featherPx * 2.3) discard;

  float boxAlpha = 1.0 - smoothstep(-featherPx * 0.35, featherPx, dist);
  float dNorm = dist / max(minHalf, 2.0);
  vec2 q = p / halfSize;
  float seed = u_boxMeta.z;
  float t = u_time;

  float spacing = clamp(minHalf * 0.16, 7.5, 13.0);
  float dotRadius = spacing * 0.27;
  float grain = (hash12(fragPx * 0.65 + fract(t * 15.0) * 19.0) - 0.5) * 0.036;

  vec3 col;
  float effectiveAlpha;
  float veilOpacityForRim;

  if (!isPhase2) {
    // =========================================================================
    // PHASE 1: Top-to-bottom vertical waves + 0° aligned dots + vertical prism
    // (Also smoothly condenses from center on re-enable / manual draw)
    // =========================================================================
    float rCenter = length(q * vec2(0.95, 1.0));
    float condenseMask = smoothstep(rCenter * 0.55 - 0.15, rCenter * 0.55 + 0.28, prog * 1.15);
    float entryAlpha = smoothstep(0.0, 0.85, prog) * mix(condenseMask, 1.0, smoothstep(0.55, 1.0, prog));

    float veilShade = evalBoxVeilShade(q, dNorm, t, seed);

    // Keep dot centers strictly locked to the 0° horizontal grid (no slant distortion)
    vec2 pDot = fragPx;

    vec2 rgbShift = vec2(0.0, spacing * 0.22);
    float matte = smoothstep(0.10, 0.84, veilShade * 1.55);

    vec3 pWeights = vec3(
      honeycombDotCov(pDot - rgbShift, spacing, dotRadius),
      honeycombDotCov(pDot, spacing, dotRadius),
      honeycombDotCov(pDot + rgbShift, spacing, dotRadius)
    ) * matte;

    float pAvg = (pWeights.r + pWeights.g + pWeights.b) * 0.3333333;
    vec3 pChroma = (
      vec3(1.00, 0.36, 0.46) * (pWeights.r - pAvg) +
      vec3(0.32, 0.92, 0.62) * (pWeights.g - pAvg) +
      vec3(0.36, 0.60, 1.00) * (pWeights.b - pAvg)
    );

    if (u_isDark != 0) {
      vec3 baseDark = vec3(0.055, 0.064, 0.082);
      vec3 waveDark = vec3(0.285, 0.335, 0.435);
      vec3 insideCol = mix(baseDark, waveDark, clamp(veilShade * 0.96, 0.0, 1.0));
      vec3 dotCol = clamp(insideCol + vec3(0.76, 0.82, 0.94), 0.0, 1.0);
      col = mix(insideCol, dotCol, clamp(pWeights * 0.96, 0.0, 1.0)) + pChroma * 0.72;
      col += grain;
    } else {
      vec3 baseLight = vec3(0.955, 0.964, 0.978);
      vec3 waveTrough = vec3(0.695, 0.748, 0.835);
      vec3 insideCol = mix(baseLight, waveTrough, clamp(veilShade * 0.86, 0.0, 1.0));
      vec3 dotCol = vec3(1.000, 1.000, 1.000);
      col = mix(insideCol, dotCol, clamp(pWeights * 0.88, 0.0, 1.0)) + pChroma * 0.56;
      col += grain * 0.65;
    }

    // Soft luminous condensation flash while re-enabling (peaks around prog = 0.35)
    float entryFlash = sin(clamp(prog, 0.0, 1.0) * 3.1415926) * (1.0 - smoothstep(0.65, 1.0, prog)) * 0.18;
    col = clamp(col + vec3(entryFlash), 0.0, 1.0);

    effectiveAlpha = boxAlpha * entryAlpha;
    veilOpacityForRim = entryAlpha;
  } else {
    // =========================================================================
    // PHASE 2 APPARITION (FULL 4-EFFECT ORIGINAL ENGINE ON REAL SCREENSHOT):
    // 1) Center-outward dome (65%) + real blurred screenshot luma contour (35%)
    // 2) Real u_lumaWarp UV water-ripple refraction on emerging screenshot text
    // 3) Gamma-2.2 Linear Color Dodge flash-exposure bloom (u_dodgeBurn = 0.94)
    // 4) 3D-wave pure-white honeycomb particle pockets (widened spacing)
    // =========================================================================
    float revP = prog;
    vec2 basePhotoUv = screenPxToPhotoUv(fragPx);
    vec2 blurStep = vec2(6.5) / max(u_viewportRect.zw, vec2(1.0));

    float rCenter = length(q * vec2(0.96, 1.0));
    float centerDome = 1.0 - smoothstep(0.0, 1.22, rCenter);
    float rawPhotoLuma = sampleBlurredPhotoLuma(basePhotoUv, blurStep);
    float blPre = clamp(mix(rawPhotoLuma, centerDome, 0.65), 0.0, 1.0);

    float scanPos = evalWhiteVeilScanPos(revP);
    float ringWidth = 0.14 * (1.0 - 0.18 * smoothstep(0.42, 0.96, revP));
    float envelope = smoothstep(0.005, 0.11, revP) * (1.0 - smoothstep(0.76, 0.99, revP));

    float deltaPre = blPre - scanPos;
    float sidePre = (deltaPre >= 0.0) ? (ringWidth * 1.55) : (ringWidth * 0.95);
    float dispLuma = clamp(exp(-0.5 * pow(abs(deltaPre) / max(0.001, sidePre * 0.85), 2.0)) * envelope, 0.0, 1.0);

    float warpTaper = smoothstep(0.0, 0.16, revP) * (1.0 - smoothstep(0.50, 0.97, revP));
    vec2 radialDir = (length(q) > 0.001) ? normalize(q) : vec2(0.0, 1.0);
    float warpPx = 8.5 * (min(u_resolution.x, u_resolution.y) / 390.0) * 0.65;
    vec2 warpedPx = fragPx + radialDir * (dispLuma * warpTaper * warpPx);
    vec2 warpedPhotoUv = screenPxToPhotoUv(warpedPx);

    vec3 rawPhotoRgb = texture(u_photoTexture, warpedPhotoUv).rgb;
    float warpedPhotoLuma = sampleBlurredPhotoLuma(warpedPhotoUv, blurStep);
    float bl = clamp(mix(warpedPhotoLuma, centerDome, 0.65), 0.0, 1.0);

    float delta = bl - scanPos;
    float sideW = (delta >= 0.0) ? (ringWidth * 1.55) : (ringWidth * 0.95);
    float dNormRing = abs(delta) / max(0.001, sideW);
    float procLuma = clamp(exp(-0.5 * pow(dNormRing / 0.85, 2.0)) * envelope, 0.0, 1.0);

    float veilOpacity = 1.0 - smoothstep(0.28, 0.98, revP);
    // Strict monotonic smoothstep: 1.0 when bl <= scanPos - 0.15, 0.0 when bl >= scanPos + 0.12
    float spatialVeil = 1.0 - smoothstep(scanPos - 0.15, scanPos + 0.12, bl);
    float veil = clamp(spatialVeil * veilOpacity, 0.0, 1.0);
    veil = mix(1.0, veil, smoothstep(0.0, 0.08, revP)) * (1.0 - smoothstep(0.84, 0.995, revP));

    vec3 veilSurface = (u_isDark != 0) ? vec3(0.065, 0.075, 0.095) : vec3(0.975, 0.982, 0.995);
    vec3 veiledPhoto = mix(rawPhotoRgb, veilSurface, veil);

    vec3 bCol = clamp(veiledPhoto, 0.0, 1.0);
    vec3 layer01Rgb = bCol;
    if (procLuma > 0.0005) {
      float fScalar = clamp(procLuma * 0.94, 0.0, 1.0);
      float denom = max(0.001, 1.0 - pow(fScalar, 2.2) * 0.94);
      float crestLift = (u_isDark != 0) ? (0.085 * pow(procLuma, 1.80)) : (0.032 * pow(procLuma, 2.1));
      vec3 linB = pow(bCol, vec3(2.2)) + vec3(crestLift);
      layer01Rgb = pow(clamp(linB / denom, 0.0, 1.0), vec3(0.45454545));
    }

    float dotTailFade = 1.0 - smoothstep(0.76, 0.99, revP);
    float wavePocket = veilFbm(q * 2.5 + vec2(t * 0.65, -t * 0.45) + vec2(seed * 2.1));
    float pocketRadiusMod = mix(0.50, 1.48, smoothstep(0.20, 0.80, wavePocket));
    float p2Spacing = spacing * 1.45;
    float p2DotRadius = dotRadius * 1.18 * pocketRadiusMod;
    float dotMatte = pow(smoothstep(0.05, 0.65, procLuma), 0.92);
    float pDot = honeycombDotCov(fragPx, p2Spacing, p2DotRadius) * dotMatte * dotTailFade;

    col = clamp(mix(layer01Rgb, clamp(layer01Rgb + vec3(1.0), 0.0, 1.0), pDot), 0.0, 1.0);

    float activeEffect = max(veil, max(procLuma, pDot));
    float endFade = 1.0 - smoothstep(0.88, 0.995, revP);
    effectiveAlpha = boxAlpha * clamp(max(activeEffect * 1.75, warpTaper * 0.95) * endFade, 0.0, 1.0);
    veilOpacityForRim = veil;
  }

  if (effectiveAlpha <= 0.002) discard;

  float rim = smoothstep(-2.6, -0.4, dist) * (1.0 - smoothstep(-0.4, 0.8, dist)) * veilOpacityForRim;
  col = mix(col, (u_isDark != 0) ? vec3(0.62, 0.70, 0.84) : vec3(1.0), rim * ((u_isDark != 0) ? 0.26 : 0.68));

  float outShadow = (u_isDark == 0)
    ? (smoothstep(0.0, featherPx * 0.6, dist) * (1.0 - smoothstep(featherPx * 0.6, featherPx * 2.0, dist)) * 0.14 * veilOpacityForRim)
    : 0.0;

  vec4 outPremul = vec4(clamp(col, 0.0, 1.0) * effectiveAlpha, effectiveAlpha);
  if (outShadow > 0.001) {
    vec4 shPremul = vec4(vec3(0.06, 0.09, 0.16) * outShadow, outShadow);
    outPremul = outPremul + shPremul * (1.0 - outPremul.a);
  }

  FragColor = outPremul;
}
"""
    }
}
