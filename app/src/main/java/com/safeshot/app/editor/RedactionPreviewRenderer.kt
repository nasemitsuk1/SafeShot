package com.safeshot.app.editor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.util.Log
import com.safeshot.app.animation.RedactionExportStyle
import com.safeshot.app.animation.RedactionMistSnapshotState
import com.safeshot.app.model.CaptureTile
import com.safeshot.app.model.EditorDocument
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * Renders an irreversible flattened redaction Bitmap using exact original pixel coordinates.
 * - MATCH_LUMAVEIL (default): destroys original pixels with a 100% opaque base layer first,
 *   then renders the EXACT live LumaVeil Phase 1 GLES30 shader offscreen at
 *   `RedactionMistSnapshotState.lastTimeSec` so saved & shared PNGs freeze the exact vertical
 *   wave, 0° aligned dot lattice, and pastel RGB prism shift visible at the moment of export.
 *   Falls back gracefully to `drawStaticMistBox` if offscreen GLES30 is unavailable.
 * - CLASSIC_BLACK: sharp-corner pure #000000 irreversible FBI-style bar.
 */
object RedactionPreviewRenderer {
    private const val TAG = "RedactionPreview"
    private const val MAX_TILE_DIM = 1024

    private data class ExportBox(
        val origRect: RectF,
        val renderRect: RectF,
        val seed: Float,
        val cornerRadiusPx: Float,
        val padPx: Int,
        val seedHash: Int
    )

    fun renderFlattenedBitmap(
        original: Bitmap,
        document: EditorDocument,
        statusBarHeightPx: Int,
        exportStyle: RedactionExportStyle = RedactionExportStyle.MATCH_LUMAVEIL,
        isDarkTheme: Boolean = false,
        snapshotTimeSec: Float = RedactionMistSnapshotState.lastTimeSec
    ): Bitmap {
        return renderFlattenedBitmap(
            tiles = listOf(CaptureTile(bitmap = original, topPx = 0)),
            document = document,
            statusBarHeightPx = statusBarHeightPx,
            exportStyle = exportStyle,
            isDarkTheme = isDarkTheme,
            snapshotTimeSec = snapshotTimeSec
        )
    }

    fun assembleUnredactedBitmap(
        tiles: List<CaptureTile>,
        cropTop: Int = 0
    ): Bitmap {
        require(tiles.isNotEmpty()) { "Cannot assemble empty tile list" }
        val outW = tiles.first().width.coerceAtLeast(1)
        val totalH = tiles.maxOf { it.bottomPx }.coerceAtLeast(1)
        val safeCropTop = cropTop.coerceIn(0, (totalH - 1).coerceAtLeast(0))
        val outH = (totalH - safeCropTop).coerceAtLeast(1)

        val output = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        for (tile in tiles) {
            if (tile.bitmap.isRecycled) continue
            val tileTop = tile.topPx
            val tileBottom = tile.bottomPx
            if (tileBottom <= safeCropTop || tileTop >= totalH) continue
            val srcTop = (safeCropTop - tileTop).coerceAtLeast(0)
            val srcBottom = (totalH - tileTop).coerceAtMost(tile.height)
            if (srcBottom <= srcTop) continue
            val dstTop = (tileTop + srcTop - safeCropTop).coerceAtLeast(0)
            val dstBottom = dstTop + (srcBottom - srcTop)
            val srcRect = Rect(0, srcTop, min(tile.width, outW), srcBottom)
            val dstRect = Rect(0, dstTop, min(tile.width, outW), dstBottom)
            canvas.drawBitmap(tile.bitmap, srcRect, dstRect, null)
        }
        return output
    }

    fun renderFlattenedBitmap(
        tiles: List<CaptureTile>,
        document: EditorDocument,
        statusBarHeightPx: Int,
        exportStyle: RedactionExportStyle = RedactionExportStyle.MATCH_LUMAVEIL,
        isDarkTheme: Boolean = false,
        snapshotTimeSec: Float = RedactionMistSnapshotState.lastTimeSec
    ): Bitmap {
        require(tiles.isNotEmpty()) { "Cannot render empty tile list" }
        val totalW = tiles.first().width.coerceAtLeast(1)
        val totalH = tiles.maxOf { it.bottomPx }.coerceAtLeast(1)
        val cropTop = if (document.cropStatusBar && statusBarHeightPx in 1 until (totalH / 3)) {
            statusBarHeightPx
        } else {
            0
        }
        val outW = totalW
        val outH = (totalH - cropTop).coerceAtLeast(1)

        val output = assembleUnredactedBitmap(tiles = tiles, cropTop = cropTop)
        val canvas = Canvas(output)

        val blackPaint = Paint().apply {
            color = Color.BLACK
            style = Paint.Style.FILL
            isAntiAlias = false
        }

        val approxDensity = (outW / 360f).coerceIn(1.5f, 4.5f)
        val snapScale = RedactionMistSnapshotState.lastScreenScale
        val shaderScale = if (
            RedactionMistSnapshotState.lastBitmapWidth == totalW &&
            RedactionMistSnapshotState.lastBitmapHeight == totalH &&
            snapScale > 0.05f
        ) {
            (1f / snapScale).coerceIn(0.5f, 4.0f)
        } else {
            (min(outW, outH) / 1080f).coerceIn(0.65f, 3.5f)
        }

        if (exportStyle == RedactionExportStyle.CLASSIC_BLACK) {
            document.items.forEach { item ->
                if (!item.isEnabled) return@forEach
                val left = item.bounds.left.coerceIn(0f, outW.toFloat())
                val top = (item.bounds.top - cropTop).coerceIn(0f, outH.toFloat())
                val right = item.bounds.right.coerceIn(0f, outW.toFloat())
                val bottom = (item.bounds.bottom - cropTop).coerceIn(0f, outH.toFloat())
                if (right > left && bottom > top) {
                    canvas.drawRect(left, top, right, bottom, blackPaint)
                }
            }
            return output
        }

        val boxes = document.items.mapNotNull { item ->
            if (!item.isEnabled) return@mapNotNull null
            val left = item.bounds.left.coerceIn(0f, outW.toFloat())
            val top = (item.bounds.top - cropTop).coerceIn(0f, outH.toFloat())
            val right = item.bounds.right.coerceIn(0f, outW.toFloat())
            val bottom = (item.bounds.bottom - cropTop).coerceIn(0f, outH.toFloat())
            if (right <= left || bottom <= top) return@mapNotNull null

            val origRect = RectF(left, top, right, bottom)
            val minSide = min(right - left, bottom - top)
            val cornerR = (minSide * 0.24f)
                .coerceIn(4f * approxDensity, 14f * approxDensity)
                .coerceAtMost(minSide * 0.45f)
            // Outset rounded bounds so all 4 corners of origRect sit strictly inside the
            // opaque rounded boundary (1 - 1/sqrt(2) ~= 0.293 < 0.34 -> zero corner pixel leakage).
            val coverOutset = ceil(cornerR * 0.34f)
            val renderRect = RectF(
                left - coverOutset,
                top - coverOutset,
                right + coverOutset,
                bottom + coverOutset
            )
            val minHalf = min(renderRect.width() * 0.5f, renderRect.height() * 0.5f)
            val padPx = (minHalf * 0.35f)
                .coerceIn(8f * shaderScale, 22f * shaderScale)
                .let { ceil(it).toInt() }
            ExportBox(
                origRect = origRect,
                renderRect = renderRect,
                seed = (abs(item.id.hashCode() % 1000) / 100f),
                cornerRadiusPx = cornerR,
                padPx = padPx,
                seedHash = item.id.hashCode()
            )
        }

        if (boxes.isEmpty()) return output

        // 1. Always paint a 100% OPAQUE base covering all of origRect + rounded outset first
        //    to irreversibly destroy original pixels (zero leakage even at corners).
        val opaqueBasePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (isDarkTheme) 0xFF0E1015.toInt() else 0xFFF4F6FA.toInt()
        }
        boxes.forEach { b ->
            canvas.drawRoundRect(b.renderRect, b.cornerRadiusPx, b.cornerRadiusPx, opaqueBasePaint)
        }

        // 2. Render exact live LumaVeil Phase 1 shader offscreen via tiled EGL14 pbuffer
        val completedGlBoxes = renderMistBoxesOffscreenGl(
            canvas = canvas,
            outW = outW,
            outH = outH,
            cropTopPx = cropTop.toFloat(),
            pxScale = shaderScale,
            boxes = boxes,
            isDarkTheme = isDarkTheme,
            timeSec = snapshotTimeSec
        )

        if (completedGlBoxes < boxes.size) {
            for (i in completedGlBoxes until boxes.size) {
                val b = boxes[i]
                drawStaticMistBox(
                    canvas = canvas,
                    rect = b.renderRect,
                    isDarkTheme = isDarkTheme,
                    density = approxDensity,
                    seed = b.seedHash
                )
            }
        }

        return output
    }

    /**
     * Offscreen OpenGL ES 3.0 pbuffer snapshot renderer using the EXACT same Phase 1 shader
     * formulas as `RedactionMistOverlay.kt`. Tiles oversized boxes cleanly up to MAX_TILE_DIM,
     * reuses a single direct ByteBuffer, and returns how many boxes completed without GL errors.
     */
    private fun renderMistBoxesOffscreenGl(
        canvas: Canvas,
        outW: Int,
        outH: Int,
        cropTopPx: Float,
        pxScale: Float,
        boxes: List<ExportBox>,
        isDarkTheme: Boolean,
        timeSec: Float
    ): Int {
        var maxPatchW = 1
        var maxPatchH = 1
        for (box in boxes) {
            val x0 = floor(box.renderRect.left - box.padPx).toInt().coerceIn(0, outW)
            val y0 = floor(box.renderRect.top - box.padPx).toInt().coerceIn(0, outH)
            val x1 = ceil(box.renderRect.right + box.padPx).toInt().coerceIn(0, outW)
            val y1 = ceil(box.renderRect.bottom + box.padPx).toInt().coerceIn(0, outH)
            maxPatchW = max(maxPatchW, x1 - x0)
            maxPatchH = max(maxPatchH, y1 - y0)
        }
        val maxPbufW = maxPatchW.coerceIn(1, MAX_TILE_DIM)
        val maxPbufH = maxPatchH.coerceIn(1, MAX_TILE_DIM)

        var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var program = 0
        var vaoId = 0
        var vboId = 0
        var completedBoxes = 0

        try {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) return 0

            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) return 0

            val configAttribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, 0x0040, // EGL_OPENGL_ES3_BIT_KHR
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) ||
                numConfigs[0] <= 0
            ) {
                return 0
            }
            val eglConfig = configs[0] ?: return 0

            val ctxAttribs = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
                EGL14.EGL_NONE
            )
            eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (eglContext == EGL14.EGL_NO_CONTEXT) return 0

            val pbufAttribs = intArrayOf(
                EGL14.EGL_WIDTH, maxPbufW,
                EGL14.EGL_HEIGHT, maxPbufH,
                EGL14.EGL_NONE
            )
            eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufAttribs, 0)
            if (eglSurface == EGL14.EGL_NO_SURFACE) return 0

            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return 0

            program = buildProgram(OFFSCREEN_QUAD_VERT, OFFSCREEN_PHASE1_FRAG)
            if (program == 0) return 0

            val vaoArr = IntArray(1)
            val vboArr = IntArray(1)
            GLES30.glGenVertexArrays(1, vaoArr, 0)
            GLES30.glGenBuffers(1, vboArr, 0)
            vaoId = vaoArr[0]
            vboId = vboArr[0]

            val quadData = floatArrayOf(
                -1f, -1f,
                 1f, -1f,
                -1f,  1f,
                 1f,  1f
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

            val uTime = GLES30.glGetUniformLocation(program, "u_time")
            val uIsDark = GLES30.glGetUniformLocation(program, "u_isDark")
            val uOriginPx = GLES30.glGetUniformLocation(program, "u_originPx")
            val uBoxRect = GLES30.glGetUniformLocation(program, "u_boxRect")
            val uBoxMeta = GLES30.glGetUniformLocation(program, "u_boxMeta")
            val uPxScale = GLES30.glGetUniformLocation(program, "u_pxScale")
            val uCropTopPx = GLES30.glGetUniformLocation(program, "u_cropTopPx")

            GLES30.glUseProgram(program)
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            GLES30.glDisable(GLES30.GL_BLEND)
            GLES30.glUniform1f(uTime, timeSec)
            GLES30.glUniform1i(uIsDark, if (isDarkTheme) 1 else 0)
            GLES30.glUniform1f(uPxScale, pxScale)
            GLES30.glUniform1f(uCropTopPx, cropTopPx)
            GLES30.glBindVertexArray(vaoId)

            // Drain any pre-existing GL error flags before rendering
            while (GLES30.glGetError() != GLES30.GL_NO_ERROR) {
                // no-op
            }

            // Single reusable native ByteBuffer across all boxes & tiles (bounded at <= 4MB)
            val sharedBuf = ByteBuffer.allocateDirect(maxPbufW * maxPbufH * 4)
                .order(ByteOrder.nativeOrder())
            val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

            for (box in boxes) {
                val px0 = floor(box.renderRect.left - box.padPx).toInt().coerceIn(0, outW)
                val py0 = floor(box.renderRect.top - box.padPx).toInt().coerceIn(0, outH)
                val px1 = ceil(box.renderRect.right + box.padPx).toInt().coerceIn(0, outW)
                val py1 = ceil(box.renderRect.bottom + box.padPx).toInt().coerceIn(0, outH)
                if (px1 <= px0 || py1 <= py0) {
                    completedBoxes++
                    continue
                }

                GLES30.glUniform4f(
                    uBoxRect,
                    box.renderRect.left,
                    box.renderRect.top,
                    box.renderRect.right,
                    box.renderRect.bottom
                )
                GLES30.glUniform2f(uBoxMeta, box.seed, box.cornerRadiusPx)

                var ty = py0
                while (ty < py1) {
                    val th = min(maxPbufH, py1 - ty)
                    var tx = px0
                    while (tx < px1) {
                        val tw = min(maxPbufW, px1 - tx)

                        GLES30.glViewport(0, 0, tw, th)
                        GLES30.glScissor(0, 0, tw, th)
                        GLES30.glEnable(GLES30.GL_SCISSOR_TEST)
                        GLES30.glClearColor(0f, 0f, 0f, 0f)
                        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
                        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)

                        GLES30.glUniform2f(uOriginPx, tx.toFloat(), ty.toFloat())
                        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

                        sharedBuf.clear()
                        sharedBuf.limit(tw * th * 4)
                        GLES30.glReadPixels(0, 0, tw, th, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, sharedBuf)
                        val glErr = GLES30.glGetError()
                        if (glErr != GLES30.GL_NO_ERROR) {
                            Log.w(TAG, "Offscreen GL error 0x${Integer.toHexString(glErr)} on box $completedBoxes")
                            GLES30.glBindVertexArray(0)
                            return completedBoxes
                        }
                        sharedBuf.rewind()

                        val patch = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
                        patch.copyPixelsFromBuffer(sharedBuf)
                        canvas.drawBitmap(patch, tx.toFloat(), ty.toFloat(), bitmapPaint)
                        patch.recycle()

                        tx += tw
                    }
                    ty += th
                }
                completedBoxes++
            }

            GLES30.glBindVertexArray(0)
            return completedBoxes
        } catch (t: Throwable) {
            Log.w(TAG, "Offscreen LumaVeil export fallback to static canvas", t)
            return completedBoxes
        } finally {
            if (program != 0) GLES30.glDeleteProgram(program)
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
                // Never terminate shared EGL_DEFAULT_DISPLAY while EditorCanvas is live.
                EGL14.eglReleaseThread()
            }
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
            Log.w(TAG, "Offscreen program link failed: ${GLES30.glGetProgramInfoLog(prog)}")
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
            Log.w(TAG, "Offscreen shader compile failed (type=$type): ${GLES30.glGetShaderInfoLog(shader)}")
            GLES30.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    /**
     * Paints a 100% opaque, irreversible LumaVeil frosted mist block (zero pixel leakage)
     * onto an Android Canvas. Used as fallback if offscreen GLES30 pbuffer is unavailable.
     */
    fun drawStaticMistBox(
        canvas: Canvas,
        rect: RectF,
        isDarkTheme: Boolean,
        density: Float,
        seed: Int = 0
    ) {
        val w = rect.width()
        val h = rect.height()
        if (w <= 1f || h <= 1f) return

        val cornerRadius = (min(w, h) * 0.24f).coerceIn(4f * density, 14f * density)

        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (isDarkTheme) 0x52000000 else 0x1F0F172A
        }
        val shadowRect = RectF(
            rect.left,
            rect.top + 1.2f * density,
            rect.right,
            rect.bottom + 2.0f * density
        )
        canvas.drawRoundRect(shadowRect, cornerRadius, cornerRadius, shadowPaint)

        val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (isDarkTheme) 0xFF13161C.toInt() else 0xFFE6EBF2.toInt()
        }
        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, basePaint)

        val saveCount = canvas.save()
        val clipPath = android.graphics.Path().apply {
            addRoundRect(rect, cornerRadius, cornerRadius, android.graphics.Path.Direction.CW)
        }
        canvas.clipPath(clipPath)

        val waveGrad = if (isDarkTheme) {
            LinearGradient(
                rect.left, rect.top, rect.left, rect.bottom,
                intArrayOf(
                    0xFF181C24.toInt(),
                    0xFF28303E.toInt(),
                    0xFF1A202B.toInt(),
                    0xFF2D3646.toInt(),
                    0xFF141820.toInt()
                ),
                floatArrayOf(0f, 0.28f, 0.54f, 0.78f, 1f),
                Shader.TileMode.CLAMP
            )
        } else {
            LinearGradient(
                rect.left, rect.top, rect.left, rect.bottom,
                intArrayOf(
                    0xFFEDF1F7.toInt(),
                    0xFFD5DDE8.toInt(),
                    0xFFF8FAFD.toInt(),
                    0xFFD9E1EC.toInt(),
                    0xFFEEF2F8.toInt()
                ),
                floatArrayOf(0f, 0.26f, 0.52f, 0.78f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        val gradPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = waveGrad
        }
        canvas.drawRect(rect, gradPaint)

        val rng = Random(seed xor (rect.left.toInt() * 31 + rect.top.toInt()))
        val puff1X = rect.left + w * (0.28f + rng.nextFloat() * 0.18f)
        val puff1Y = rect.top + h * (0.35f + rng.nextFloat() * 0.30f)
        val puff1R = (min(w, h) * 0.95f).coerceAtLeast(18f * density)
        val puff1Color = if (isDarkTheme) 0x555E6E8A else 0xAAFFFFFF.toInt()
        val puff1Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                puff1X, puff1Y, puff1R,
                intArrayOf(puff1Color, 0x00000000),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(rect, puff1Paint)

        val puff2X = rect.left + w * (0.62f + rng.nextFloat() * 0.22f)
        val puff2Y = rect.top + h * (0.40f + rng.nextFloat() * 0.30f)
        val puff2R = (min(w, h) * 0.85f).coerceAtLeast(16f * density)
        val puff2Color = if (isDarkTheme) 0x443B475C else 0x77C6D0DF
        val puff2Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                puff2X, puff2Y, puff2R,
                intArrayOf(puff2Color, 0x00000000),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(rect, puff2Paint)

        // Fast CPU 0° strictly horizontal-aligned dot lattice matching RedactionMistOverlay
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val step = (5.4f * density).coerceIn(5.5f, 20f)
        val dotR = (step * 0.23f).coerceAtLeast(1.1f)
        val startX = floor(rect.left / step) * step
        val startY = floor(rect.top / step) * step

        var py = startY
        while (py <= rect.bottom + dotR) {
            if (py >= rect.top - dotR) {
                val wave = 0.5f + 0.5f * kotlin.math.sin(((py - rect.top) * 0.055f + seed).toDouble()).toFloat()
                val alpha = if (isDarkTheme) {
                    (28 + (wave * 78f).toInt()).coerceIn(22, 118)
                } else {
                    (36 + (wave * 90f).toInt()).coerceIn(30, 138)
                }
                dotPaint.color = if (isDarkTheme) {
                    Color.argb(alpha, 214, 226, 248)
                } else {
                    Color.argb(alpha, 255, 255, 255)
                }
                val r = dotR * (0.78f + 0.30f * wave)
                var px = startX
                while (px <= rect.right + dotR) {
                    if (px >= rect.left - dotR) {
                        canvas.drawCircle(px, py, r, dotPaint)
                    }
                    px += step
                }
            }
            py += step
        }

        canvas.restoreToCount(saveCount)

        val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.0f * density
            color = if (isDarkTheme) 0x2EFFFFFF else 0xCCFFFFFF.toInt()
        }
        canvas.drawRoundRect(
            RectF(
                rect.left + 0.5f * density,
                rect.top + 0.5f * density,
                rect.right - 0.5f * density,
                rect.bottom - 0.5f * density
            ),
            cornerRadius,
            cornerRadius,
            rimPaint
        )
    }

    private const val OFFSCREEN_QUAD_VERT = """#version 300 es
precision highp float;

layout(location = 0) in vec2 a_pos;

void main() {
  gl_Position = vec4(a_pos, 0.0, 1.0);
}
"""

    /**
     * Exact parity Phase 1 LumaVeil shader matching `RedactionMistOverlay.kt`.
     * Because `glReadPixels` reads row 0 = bottom (gl_FragCoord.y = 0.5), `fragPx` maps
     * directly to top-down bitmap coordinates with zero flip needed.
     */
    private const val OFFSCREEN_PHASE1_FRAG = """#version 300 es
precision highp float;

out vec4 FragColor;

uniform float u_time;
uniform int u_isDark;
uniform vec2 u_originPx;
uniform vec4 u_boxRect;
uniform vec2 u_boxMeta;
uniform float u_pxScale;
uniform float u_cropTopPx;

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
float honeycombDotCov(vec2 pPx, float spacing, float dotRadius, float aaPx) {
  float invSp = 1.0 / spacing;
  vec2 cell = floor(pPx * invSp + 0.5) * spacing;
  float minDist = length(pPx - cell);
  float innerR = dotRadius * 0.42;
  return 1.0 - smoothstep(innerR, dotRadius + aaPx, minDist);
}

void main() {
  // glReadPixels row 0 corresponds to gl_FragCoord.y = 0.5 -> top row of Bitmap (zero flip)
  vec2 fragPx = u_originPx + gl_FragCoord.xy;
  float pxScale = max(u_pxScale, 0.25);

  vec2 center = 0.5 * (u_boxRect.xy + u_boxRect.zw);
  vec2 halfSize = max(0.5 * (u_boxRect.zw - u_boxRect.xy), vec2(2.0));
  float minHalf = min(halfSize.x, halfSize.y);
  float cornerR = min(u_boxMeta.y, minHalf);
  float featherPx = clamp(minHalf * 0.12, 2.0 * pxScale, 6.0 * pxScale);

  vec2 p = fragPx - center;
  float dist = sdRoundedBox(p, halfSize, cornerR);
  if (dist > featherPx * 2.3) discard;

  float boxAlpha = 1.0 - smoothstep(-featherPx * 0.35, featherPx, dist);
  float dNorm = dist / max(minHalf, 2.0);
  vec2 q = p / halfSize;
  float seed = u_boxMeta.x;
  float t = u_time;

  float spacing = clamp(minHalf * 0.16, 7.5 * pxScale, 13.0 * pxScale);
  float dotRadius = spacing * 0.27;
  float aaPx = 0.9 * pxScale;
  vec2 worldPx = fragPx + vec2(0.0, u_cropTopPx);
  float grain = (hash12((worldPx / pxScale) * 0.65 + fract(t * 15.0) * 19.0) - 0.5) * 0.036;

  float veilShade = evalBoxVeilShade(q, dNorm, t, seed);

  // Keep dot centers strictly locked to the 0° horizontal grid (no slant distortion)
  vec2 pDot = worldPx;

  vec2 rgbShift = vec2(0.0, spacing * 0.22);
  float matte = smoothstep(0.10, 0.84, veilShade * 1.55);

  vec3 pWeights = vec3(
    honeycombDotCov(pDot - rgbShift, spacing, dotRadius, aaPx),
    honeycombDotCov(pDot, spacing, dotRadius, aaPx),
    honeycombDotCov(pDot + rgbShift, spacing, dotRadius, aaPx)
  ) * matte;

  float pAvg = (pWeights.r + pWeights.g + pWeights.b) * 0.3333333;
  vec3 pChroma = (
    vec3(1.00, 0.36, 0.46) * (pWeights.r - pAvg) +
    vec3(0.32, 0.92, 0.62) * (pWeights.g - pAvg) +
    vec3(0.36, 0.60, 1.00) * (pWeights.b - pAvg)
  );

  vec3 col;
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

  float rim = smoothstep(-2.6 * pxScale, -0.4 * pxScale, dist) * (1.0 - smoothstep(-0.4 * pxScale, 0.8 * pxScale, dist));
  col = mix(col, (u_isDark != 0) ? vec3(0.62, 0.70, 0.84) : vec3(1.0), rim * ((u_isDark != 0) ? 0.26 : 0.68));

  float outShadow = (u_isDark == 0)
    ? (smoothstep(0.0, featherPx * 0.6, dist) * (1.0 - smoothstep(featherPx * 0.6, featherPx * 2.0, dist)) * 0.14)
    : 0.0;

  vec4 outPremul = vec4(clamp(col, 0.0, 1.0) * boxAlpha, boxAlpha);
  if (outShadow > 0.001) {
    vec4 shPremul = vec4(vec3(0.06, 0.09, 0.16) * outShadow, outShadow);
    outPremul = outPremul + shPremul * (1.0 - outPremul.a);
  }

  FragColor = outPremul;
}
"""
}
