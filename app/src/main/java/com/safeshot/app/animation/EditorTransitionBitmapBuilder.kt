package com.safeshot.app.animation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import com.safeshot.app.editor.RedactionPreviewRenderer
import com.safeshot.app.model.EditorDocument
import kotlin.math.min

/**
 * Renders an exact pixel-matched snapshot of EditorCanvas's initial resting state
 * (synced Light/Dark frosted mist blocks + delicate dual-layer frosted-glass rim)
 * so LumaVeil's Phase 2 Apparition reveal converges 1:1 onto the live interactive canvas.
 */
object EditorTransitionBitmapBuilder {

    fun buildTargetBitmap(
        original: Bitmap,
        document: EditorDocument,
        statusBarHeightPx: Int,
        density: Float,
        isDarkTheme: Boolean = false,
        viewportScale: Float = 1f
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
        val safeViewportScale = viewportScale.coerceIn(0.15f, 4f)
        val effectiveDensity = (density / safeViewportScale).coerceIn(1f, 12f)

        if (hasStatusOverlay) {
            val cropPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xA6000000.toInt()
                style = Paint.Style.FILL
            }
            canvas.drawRect(0f, 0f, imgW.toFloat(), effectiveStatusPx.toFloat(), cropPaint)

            val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFF60A5FA.toInt()
                style = Paint.Style.STROKE
                strokeWidth = 2f * effectiveDensity
                pathEffect = DashPathEffect(
                    floatArrayOf(14f / safeViewportScale, 10f / safeViewportScale),
                    0f
                )
            }
            val y = effectiveStatusPx.toFloat()
            canvas.drawLine(0f, y, imgW.toFloat(), y, linePaint)
        }

        val selectedId = document.items.firstOrNull { it.isEnabled }?.id
        val dashCancelled = DashPathEffect(
            floatArrayOf(10f * effectiveDensity, 7f * effectiveDensity),
            0f
        )

        for (item in document.items) {
            val r = RectF(item.bounds)
            if (!item.isEnabled) {
                val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 1.4f * effectiveDensity
                    pathEffect = dashCancelled
                    color = if (isDarkTheme) 0x8CE5E7EB.toInt() else 0x9464748B.toInt()
                }
                val cr = 6f * effectiveDensity
                canvas.drawRoundRect(r, cr, cr, strokePaint)
                continue
            }

            // 1. Static LumaVeil mist fill (matches RedactionMistOverlay Phase 1 resting look)
            RedactionPreviewRenderer.drawStaticMistBox(
                canvas = canvas,
                rect = r,
                isDarkTheme = isDarkTheme,
                density = effectiveDensity,
                seed = item.id.hashCode()
            )

            // 2. Delicate dual-layer frosted-glass rim (1:1 match with EditorCanvas)
            drawDelicateGlassBorder(
                canvas = canvas,
                rect = r,
                isSelected = item.id == selectedId,
                isDarkTheme = isDarkTheme,
                density = effectiveDensity
            )
        }

        return out
    }

    private fun drawDelicateGlassBorder(
        canvas: Canvas,
        rect: RectF,
        isSelected: Boolean,
        isDarkTheme: Boolean,
        density: Float
    ) {
        val w = rect.width()
        val h = rect.height()
        if (w <= 1f || h <= 1f) return

        val cornerR = (min(w, h) * 0.24f).coerceIn(4f * density, 14f * density)

        // 1. Inner 1dp specular highlight stroke
        val innerStrokeW = 1.0f * density
        val innerInset = innerStrokeW * 0.5f
        val innerRect = RectF(
            rect.left + innerInset,
            rect.top + innerInset,
            rect.right - innerInset,
            rect.bottom - innerInset
        )
        val innerCornerR = (cornerR - innerInset).coerceAtLeast(0f)
        val innerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = innerStrokeW
            color = when {
                isDarkTheme && isSelected -> 0x66FFFFFF
                isDarkTheme -> 0x3DFFFFFF
                isSelected -> 0xD1FFFFFF.toInt()
                else -> 0xB3FFFFFF.toInt()
            }
        }
        canvas.drawRoundRect(innerRect, innerCornerR, innerCornerR, innerPaint)

        // 2. Hair-thin outer contrast rim
        val outerStrokeW = (if (isSelected) 1.0f else 0.6f) * density
        val outerOutset = outerStrokeW * 0.5f
        val outerRect = RectF(
            rect.left - outerOutset,
            rect.top - outerOutset,
            rect.right + outerOutset,
            rect.bottom + outerOutset
        )
        val outerCornerR = cornerR + outerOutset
        val outerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = outerStrokeW
            color = when {
                isSelected && isDarkTheme -> 0x573979FF
                isSelected -> 0x59357AFF
                isDarkTheme -> 0x52000000
                else -> 0x210F172A
            }
        }
        canvas.drawRoundRect(outerRect, outerCornerR, outerCornerR, outerPaint)
    }
}
