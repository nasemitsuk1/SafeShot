package com.safeshot.app.animation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.WindowInsets
import android.view.WindowManager
import com.safeshot.app.model.CaptureResult
import com.safeshot.app.model.CaptureSource
import com.safeshot.app.model.EditorDocument
import com.safeshot.app.model.RedactionItem
import com.safeshot.app.model.RedactionSource
import kotlin.math.max

/**
 * Generates a realistic high-contrast mobile chat & payment card screenshot with pre-detected
 * privacy redaction items so LumaVeil's 1.0s transition & bottom bar can be previewed on-demand
 * without triggering Accessibility screenshot cooldowns.
 */
object AnimationSandboxGenerator {

    fun buildSampleCapture(context: Context, preferDarkSample: Boolean): CaptureResult {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val bounds = wm.currentWindowMetrics.bounds
        val w = max(720, bounds.width())
        val h = max(1440, bounds.height())
        val statusPx = try {
            wm.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top
        } catch (_: Throwable) {
            (w * 0.08f).toInt()
        }.coerceAtLeast((w * 0.07f).toInt())

        val d = w / 412f
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        // Background gradient with natural luminance depth so Apparition contour ring shines
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = if (preferDarkSample) {
                LinearGradient(
                    0f, 0f, w.toFloat(), h.toFloat(),
                    intArrayOf(0xFF0F172A.toInt(), 0xFF111827.toInt(), 0xFF1E1B4B.toInt()),
                    floatArrayOf(0f, 0.55f, 1f),
                    Shader.TileMode.CLAMP
                )
            } else {
                LinearGradient(
                    0f, 0f, w.toFloat(), h.toFloat(),
                    intArrayOf(0xFFEFF6FF.toInt(), 0xFFF8FAFC.toInt(), 0xFFEEF2FF.toInt()),
                    floatArrayOf(0f, 0.55f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bgPaint)

        val cardColor = if (preferDarkSample) 0xFF1E293B.toInt() else 0xFFFFFFFF.toInt()
        val accentCardColor = if (preferDarkSample) 0xFF2563EB.toInt() else 0xFF2563EB.toInt()
        val primaryText = if (preferDarkSample) 0xFFF8FAFC.toInt() else 0xFF0F172A.toInt()
        val secondaryText = if (preferDarkSample) 0xFF94A3B8.toInt() else 0xFF64748B.toInt()

        val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cardColor }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = primaryText
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = 18f * d
        }
        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = primaryText
            typeface = Typeface.DEFAULT
            textSize = 15f * d
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = secondaryText
            textSize = 13f * d
        }

        // Status bar mock text
        subPaint.textSize = 12.5f * d
        canvas.drawText("21:18  5G", 24f * d, statusPx * 0.68f, subPaint)
        canvas.drawText("98%", w - 58f * d, statusPx * 0.68f, subPaint)

        // Top App Bar (Contact nickname -> Redaction Target #1)
        val topBarTop = statusPx + 8f * d
        val topBarRect = RectF(16f * d, topBarTop, w - 16f * d, topBarTop + 60f * d)
        canvas.drawRoundRect(topBarRect, 20f * d, 20f * d, cardPaint)

        val avatarCx = 48f * d
        val avatarCy = topBarRect.centerY()
        val avatarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3B82F6.toInt() }
        canvas.drawCircle(avatarCx, avatarCy, 19f * d, avatarPaint)

        val nameX = 78f * d
        val nameY = topBarRect.top + 28f * d
        val contactName = "林晚晴 (房东直租)"
        canvas.drawText(contactName, nameX, nameY, textPaint)
        subPaint.textSize = 12f * d
        canvas.drawText("微信转账 · 实名已认证", nameX, topBarRect.top + 47f * d, subPaint)

        val item1Bounds = RectF(
            26f * d,
            topBarRect.top + 9f * d,
            nameX + textPaint.measureText(contactName) + 10f * d,
            topBarRect.bottom - 9f * d
        )

        // Chat Bubble 1 (Incoming message with phone & address -> Redaction Targets #2 & #3)
        val b1Top = topBarRect.bottom + 22f * d
        val b1Rect = RectF(20f * d, b1Top, w * 0.86f, b1Top + 132f * d)
        canvas.drawRoundRect(b1Rect, 22f * d, 22f * d, cardPaint)

        val line1Y = b1Top + 34f * d
        val line2Y = b1Top + 68f * d
        val line3Y = b1Top + 102f * d
        canvas.drawText("合同我发你啦，快递寄到下面地址：", 36f * d, line1Y, bodyPaint)

        val phonePrefix = "联系电话："
        val phoneVal = "138-2940-5920"
        canvas.drawText(phonePrefix + phoneVal, 36f * d, line2Y, bodyPaint)
        val phoneLeft = 36f * d + bodyPaint.measureText(phonePrefix)
        val item2Bounds = RectF(
            phoneLeft - 4f * d,
            line2Y - 18f * d,
            phoneLeft + bodyPaint.measureText(phoneVal) + 6f * d,
            line2Y + 7f * d
        )

        val addrPrefix = "收件地址："
        val addrVal = "金水区未来路88号院7号楼1902室"
        canvas.drawText(addrPrefix + addrVal, 36f * d, line3Y, bodyPaint)
        val addrLeft = 36f * d + bodyPaint.measureText(addrPrefix)
        val item3Bounds = RectF(
            addrLeft - 4f * d,
            line3Y - 18f * d,
            addrLeft + bodyPaint.measureText(addrVal) + 6f * d,
            line3Y + 7f * d
        )

        // Outgoing bright blue reply bubble (high luminance contour target)
        val b2Top = b1Rect.bottom + 18f * d
        val b2Rect = RectF(w * 0.28f, b2Top, w - 20f * d, b2Top + 62f * d)
        val bluePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accentCardColor }
        canvas.drawRoundRect(b2Rect, 22f * d, 22f * d, bluePaint)
        val whiteBody = Paint(bodyPaint).apply { color = 0xFFFFFFFF.toInt() }
        canvas.drawText("好的！押一付三我刚转过去啦，请查收~", b2Rect.left + 18f * d, b2Top + 37f * d, whiteBody)

        // Payment Receipt Card (ID / Bank Card -> Redaction Target #4)
        val payTop = b2Rect.bottom + 24f * d
        val payRect = RectF(20f * d, payTop, w - 20f * d, payTop + 218f * d)
        canvas.drawRoundRect(payRect, 26f * d, 26f * d, cardPaint)

        val tagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x2210B981
        }
        canvas.drawRoundRect(
            RectF(38f * d, payTop + 20f * d, 148f * d, payTop + 48f * d),
            99f * d,
            99f * d,
            tagPaint
        )
        val greenText = Paint(subPaint).apply {
            color = 0xFF10B981.toInt()
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = 12.5f * d
        }
        canvas.drawText("电子转账回单", 52f * d, payTop + 39f * d, greenText)

        val amountPaint = Paint(textPaint).apply {
            textSize = 32f * d
        }
        canvas.drawText("¥ 6,400.00", 38f * d, payTop + 96f * d, amountPaint)

        val acctLabel = "收款卡号："
        val acctValue = "6228 4800 3918 7742 019"
        val acctY = payTop + 142f * d
        canvas.drawText(acctLabel + acctValue, 38f * d, acctY, bodyPaint)
        val acctLeft = 38f * d + bodyPaint.measureText(acctLabel)
        val item4Bounds = RectF(
            acctLeft - 4f * d,
            acctY - 18f * d,
            acctLeft + bodyPaint.measureText(acctValue) + 6f * d,
            acctY + 7f * d
        )

        val idLabel = "证件尾号："
        val idValue = "41010519980615482X"
        val idY = payTop + 180f * d
        canvas.drawText(idLabel + idValue, 38f * d, idY, bodyPaint)
        val idLeft = 38f * d + bodyPaint.measureText(idLabel)
        val item5Bounds = RectF(
            idLeft - 4f * d,
            idY - 18f * d,
            idLeft + bodyPaint.measureText(idValue) + 6f * d,
            idY + 7f * d
        )

        val items = listOf(
            RedactionItem("auto_1", item1Bounds, "Avatar & Nickname", RedactionSource.AUTO_VISION, true),
            RedactionItem("auto_2", item2Bounds, "Phone Number", RedactionSource.AUTO_REGEX, true),
            RedactionItem("auto_3", item3Bounds, "Street Address", RedactionSource.AUTO_VISION, true),
            RedactionItem("auto_4", item4Bounds, "Bank Card", RedactionSource.AUTO_REGEX, true),
            RedactionItem("auto_5", item5Bounds, "ID Card", RedactionSource.AUTO_REGEX, true)
        )

        return CaptureResult(
            bitmap = bmp,
            source = CaptureSource.ANIMATION_SANDBOX,
            capturedAtMillis = System.currentTimeMillis(),
            elapsedMs = 12L,
            appliedDelayMs = 0L,
            statusBarHeightPx = statusPx,
            initialDocument = EditorDocument(
                cropStatusBar = CaptureSettingsStoreHelper.getAutoCrop(context),
                items = items
            )
        )
    }

    private object CaptureSettingsStoreHelper {
        fun getAutoCrop(context: Context): Boolean {
            return com.safeshot.app.capture.CaptureSettingsStore.getAutoCropStatusBar(context)
        }
    }
}
