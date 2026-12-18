package com.safeshot.app.editor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import com.safeshot.app.model.EditorDocument

/**
 * Renders a flattened sharp-corner FBI pure-black (#000000) preview Bitmap
 * using exact original pixel coordinates (also serves as the pixel-synthesis core for Layer 3).
 */
object RedactionPreviewRenderer {

    fun renderFlattenedBitmap(
        original: Bitmap,
        document: EditorDocument,
        statusBarHeightPx: Int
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
        document.items.forEach { item ->
            if (!item.isEnabled) return@forEach
            val left = (item.bounds.left - edgePadPx).coerceIn(0f, outW.toFloat())
            val top = (item.bounds.top - cropTop - edgePadPx).coerceIn(0f, outH.toFloat())
            val right = (item.bounds.right + edgePadPx).coerceIn(0f, outW.toFloat())
            val bottom = (item.bounds.bottom - cropTop + edgePadPx).coerceIn(0f, outH.toFloat())
            if (right > left && bottom > top) {
                canvas.drawRect(left, top, right, bottom, blackPaint)
            }
        }

        return output
    }
}
