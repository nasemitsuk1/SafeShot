package com.safeshot.app.animation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import com.safeshot.app.model.EditorDocument

/**
 * Renders an exact pixel-matched snapshot of EditorCanvas's initial resting state
 * so LumaVeil's Phase 2 Apparition reveal converges 1:1 onto the live interactive canvas.
 */
object EditorTransitionBitmapBuilder {

    fun buildTargetBitmap(
        original: Bitmap,
        document: EditorDocument,
        statusBarHeightPx: Int,
        density: Float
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
        val dashActive = DashPathEffect(floatArrayOf(16f, 10f), 0f)
        val dashCancelled = DashPathEffect(floatArrayOf(12f, 9f), 0f)

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val outerStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        val innerStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        val handleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

        val handleOffsetPx = 4f * density
        val handleRadiusPx = 5.5f * density

        for (item in document.items) {
            val r = RectF(item.bounds)
            if (!item.isEnabled) {
                fillPaint.color = 0x246B7280
                canvas.drawRoundRect(r, 6f, 6f, fillPaint)

                outerStrokePaint.color = 0xB8111827.toInt()
                outerStrokePaint.strokeWidth = 3.0f * density
                outerStrokePaint.pathEffect = dashCancelled
                canvas.drawRoundRect(r, 6f, 6f, outerStrokePaint)

                innerStrokePaint.color = 0xE6E5E7EB.toInt()
                innerStrokePaint.strokeWidth = 1.7f * density
                innerStrokePaint.pathEffect = dashCancelled
                canvas.drawRoundRect(r, 6f, 6f, innerStrokePaint)
                continue
            }

            val isSelected = item.id == selectedId
            fillPaint.color = if (isSelected) 0x29FF3B30 else 0x1FFF3B30
            canvas.drawRoundRect(r, 6f, 6f, fillPaint)

            outerStrokePaint.color = 0xFFFFFFFF.toInt()
            outerStrokePaint.strokeWidth = (if (isSelected) 3.2f else 2.6f) * density
            outerStrokePaint.pathEffect = dashActive
            canvas.drawRoundRect(r, 6f, 6f, outerStrokePaint)

            innerStrokePaint.color = 0xFFFF3B30.toInt()
            innerStrokePaint.strokeWidth = (if (isSelected) 2.0f else 1.5f) * density
            innerStrokePaint.pathEffect = dashActive
            canvas.drawRoundRect(r, 6f, 6f, innerStrokePaint)

            if (isSelected) {
                val corners = arrayOf(
                    r.left - handleOffsetPx to r.top - handleOffsetPx,
                    r.right + handleOffsetPx to r.top - handleOffsetPx,
                    r.left - handleOffsetPx to r.bottom + handleOffsetPx,
                    r.right + handleOffsetPx to r.bottom + handleOffsetPx
                )
                for ((cx, cy) in corners) {
                    handleFillPaint.color = 0xFFFFFFFF.toInt()
                    canvas.drawCircle(cx, cy, handleRadiusPx + 1.8f * density, handleFillPaint)
                    handleFillPaint.color = 0xFFFF3B30.toInt()
                    canvas.drawCircle(cx, cy, handleRadiusPx, handleFillPaint)
                }
            }
        }

        return out
    }
}
