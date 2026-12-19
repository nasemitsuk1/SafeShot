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
import com.safeshot.app.animation.RedactionExportStyle
import com.safeshot.app.model.EditorDocument
import kotlin.math.abs
import kotlin.math.min
import kotlin.random.Random

/**
 * Renders an irreversible flattened redaction Bitmap using exact original pixel coordinates.
 * - MATCH_LUMAVEIL (default): destroys original pixels with a 100% opaque base layer first,
 *   then paints a static frosted luminous mist + fine micro-grain matching the session Light/Dark theme.
 * - CLASSIC_BLACK: sharp-corner pure #000000 irreversible FBI-style bar.
 */
object RedactionPreviewRenderer {

    fun renderFlattenedBitmap(
        original: Bitmap,
        document: EditorDocument,
        statusBarHeightPx: Int,
        exportStyle: RedactionExportStyle = RedactionExportStyle.MATCH_LUMAVEIL,
        isDarkTheme: Boolean = false
    ): Bitmap {
        val cropTop = if (document.cropStatusBar && statusBarHeightPx in 1 until (original.height / 3)) {
            statusBarHeightPx
        } else {
            0
        }
        val outW = original.width
        val outH = (original.height - cropTop).coerceAtLeast(1)

        val output = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)

        val srcRect = Rect(0, cropTop, outW, original.height)
        val dstRect = Rect(0, 0, outW, outH)
        canvas.drawBitmap(original, srcRect, dstRect, null)

        val blackPaint = Paint().apply {
            color = Color.BLACK
            style = Paint.Style.FILL
            isAntiAlias = false
        }

        val edgePadPx = (outW * 0.004f).coerceAtLeast(4f)
        val approxDensity = (outW / 360f).coerceIn(1.5f, 4.5f)

        document.items.forEach { item ->
            if (!item.isEnabled) return@forEach
            val left = (item.bounds.left - edgePadPx).coerceIn(0f, outW.toFloat())
            val top = (item.bounds.top - cropTop - edgePadPx).coerceIn(0f, outH.toFloat())
            val right = (item.bounds.right + edgePadPx).coerceIn(0f, outW.toFloat())
            val bottom = (item.bounds.bottom - cropTop + edgePadPx).coerceIn(0f, outH.toFloat())
            if (right <= left || bottom <= top) return@forEach

            when (exportStyle) {
                RedactionExportStyle.CLASSIC_BLACK -> {
                    canvas.drawRect(left, top, right, bottom, blackPaint)
                }
                RedactionExportStyle.MATCH_LUMAVEIL -> {
                    drawStaticMistBox(
                        canvas = canvas,
                        rect = RectF(left, top, right, bottom),
                        isDarkTheme = isDarkTheme,
                        density = approxDensity,
                        seed = item.id.hashCode()
                    )
                }
            }
        }

        return output
    }

    /**
     * Paints a 100% opaque, irreversible LumaVeil frosted mist block (zero pixel leakage)
     * onto an Android Canvas. Shared by static PNG export and LumaVeil transition convergence.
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

        // 0. Subtle soft drop shadow for clean separation on matching white/black screenshots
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

        // 1. 100% OPAQUE solid base — irreversibly destroys all original text pixels underneath
        val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (isDarkTheme) 0xFF13161C.toInt() else 0xFFE6EBF2.toInt()
        }
        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, basePaint)

        // Clip mist waves & micro-particles strictly inside the rounded mist block
        val saveCount = canvas.save()
        val clipPath = android.graphics.Path().apply {
            addRoundRect(rect, cornerRadius, cornerRadius, android.graphics.Path.Direction.CW)
        }
        canvas.clipPath(clipPath)

        // 2. Flowing diagonal mist gradient layer
        val waveGrad = if (isDarkTheme) {
            LinearGradient(
                rect.left, rect.top, rect.right, rect.bottom,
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
                rect.left, rect.top, rect.right, rect.bottom,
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

        // 3. Two soft radial luminous cloud puffs (gives organic LumaVeil depth)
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

        // 4. Fine deterministic luminous micro-particles (LumaVeil signature grain)
        val areaDp = (w / density) * (h / density)
        val dotCount = (areaDp / 42f).toInt().coerceIn(18, 160)
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        for (i in 0 until dotCount) {
            val px = rect.left + rng.nextFloat() * w
            val py = rect.top + rng.nextFloat() * h
            val r = (0.55f + rng.nextFloat() * 1.15f) * density
            val alpha = if (isDarkTheme) {
                (28 + rng.nextInt(72))
            } else {
                (45 + rng.nextInt(110))
            }
            dotPaint.color = if (isDarkTheme) {
                Color.argb(alpha, 224, 234, 250)
            } else {
                if (i % 3 == 0) Color.argb(alpha, 148, 163, 184) else Color.argb(alpha, 255, 255, 255)
            }
            canvas.drawCircle(px, py, r, dotPaint)
        }

        canvas.restoreToCount(saveCount)

        // 5. Crisp 1dp inner frosted bevel rim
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
}
