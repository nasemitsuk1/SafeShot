package com.safeshot.app.animation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import com.safeshot.app.editor.RedactionPreviewRenderer
import com.safeshot.app.model.EditorDocument
import kotlin.math.min

/**
 * Renders an exact pixel-matched snapshot of EditorCanvas's initial resting state
 * (synced Light/Dark frosted mist blocks + minimalist L-shaped viewfinder corner brackets)
 * so LumaVeil's Phase 2 Apparition reveal converges 1:1 onto the live interactive canvas.
 */
object EditorTransitionBitmapBuilder {

    fun buildTargetBitmap(
        original: Bitmap,
        document: EditorDocument,
        statusBarHeightPx: Int,
        density: Float,
        isDarkTheme: Boolean = false
    ): Bitmap {
        val imgW = original.width
        val imgH = original.height
        val effectiveStatusPx = if (statusBarHeightPx in 1 until (imgH / 3)) statusBarHeightPx else 0
        val hasStatusOverlay = document.cropStatusBar && effectiveStatusPx > 0
        val hasActiveItems = document.items.isNotEmpty()

        if (!hasStatusOverlay && !hasActiveItems) {
            return original
        }

        val out = original.copy(Bitmap.Config.ARGB_8888, true) ?: return original
        val canvas = Canvas(out)

        if (hasStatusOverlay) {
            val cropPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xA6000000.toInt()
                style = Paint.Style.FILL
            }
            canvas.drawRect(0f, 0f, imgW.toFloat(), effectiveStatusPx.toFloat(), cropPaint)

            val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFF60A5FA.toInt()
                style = Paint.Style.STROKE
                strokeWidth = 2f * density
                pathEffect = DashPathEffect(floatArrayOf(14f, 10f), 0f)
            }
            val y = effectiveStatusPx.toFloat()
            canvas.drawLine(0f, y, imgW.toFloat(), y, linePaint)
        }

        val selectedId = document.items.firstOrNull { it.isEnabled }?.id
        val dashCancelled = DashPathEffect(floatArrayOf(12f, 9f), 0f)
        val scale = (imgW / 360f).coerceIn(1.5f, 4.5f)

        for (item in document.items) {
            val r = RectF(item.bounds)
            if (!item.isEnabled) {
                val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 1.6f * scale
                    pathEffect = dashCancelled
                    color = if (isDarkTheme) 0x80E5E7EB.toInt() else 0x8064748B.toInt()
                }
                val cr = 6f * scale
                canvas.drawRoundRect(r, cr, cr, strokePaint)
                continue
            }

            // 1. Static LumaVeil mist fill (matches RedactionMistOverlay Phase 1 resting look)
            RedactionPreviewRenderer.drawStaticMistBox(
                canvas = canvas,
                rect = r,
                isDarkTheme = isDarkTheme,
                density = scale,
                seed = item.id.hashCode()
            )

            // 2. Minimalist rounded L-shaped viewfinder corner brackets
            drawCornerBrackets(
                canvas = canvas,
                rect = r,
                isSelected = item.id == selectedId,
                isDarkTheme = isDarkTheme,
                density = scale
            )
        }

        return out
    }

    private fun drawCornerBrackets(
        canvas: Canvas,
        rect: RectF,
        isSelected: Boolean,
        isDarkTheme: Boolean,
        density: Float
    ) {
        val outset = (if (isSelected) 4.0f else 3.0f) * density
        val left = rect.left - outset
        val top = rect.top - outset
        val right = rect.right + outset
        val bottom = rect.bottom + outset

        val armLen = (min(rect.width(), rect.height()) * 0.26f)
            .coerceIn(9f * density, 16f * density)
        val cornerR = (4.0f * density).coerceAtMost(armLen * 0.45f)
        val strokeW = (if (isSelected) 2.7f else 2.2f) * density

        val bracketPath = Path().apply {
            // Top-Left
            moveTo(left, top + armLen)
            lineTo(left, top + cornerR)
            quadTo(left, top, left + cornerR, top)
            lineTo(left + armLen, top)

            // Top-Right
            moveTo(right - armLen, top)
            lineTo(right - cornerR, top)
            quadTo(right, top, right, top + cornerR)
            lineTo(right, top + armLen)

            // Bottom-Left
            moveTo(left, bottom - armLen)
            lineTo(left, bottom - cornerR)
            quadTo(left, bottom, left + cornerR, bottom)
            lineTo(left + armLen, bottom)

            // Bottom-Right
            moveTo(right - armLen, bottom)
            lineTo(right - cornerR, bottom)
            quadTo(right, bottom, right, bottom - cornerR)
            lineTo(right, bottom - armLen)
        }

        // Soft contrast drop shadow so white brackets pop cleanly even on pure white cards
        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokeW + 2.0f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = if (isDarkTheme) 0x8C000000.toInt() else 0x420F172A
        }
        canvas.save()
        canvas.translate(0f, 0.9f * density)
        canvas.drawPath(bracketPath, shadowPaint)
        canvas.restore()

        val mainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokeW
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = when {
                isSelected -> 0xFFFFFFFF.toInt()
                isDarkTheme -> 0xE8F1F5F9.toInt()
                else -> 0xF7FFFFFF.toInt()
            }
        }
        canvas.drawPath(bracketPath, mainPaint)
    }
}
