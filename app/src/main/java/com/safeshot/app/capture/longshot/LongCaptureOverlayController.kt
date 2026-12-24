package com.safeshot.app.capture.longshot

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Samsung One UI-styled TYPE_ACCESSIBILITY_OVERLAY floating bar for step-by-step long capture:
 * - Compact live growing mini-preview strip with a subtle bottom-slice shimmer sweep
 * - Status readout (screens captured + masked privacy count)
 * - Step-scroll button that strictly grays out & locks during scroll/capture/stitch/OCR/cooldown,
 *   then lights up with a smooth 3-second circular ring countdown
 * - Finish (✓) button to immediately finalize and enter EditorActivity
 */
class LongCaptureOverlayController(
    private val context: Context,
    private val isDarkTheme: Boolean,
    private val onScrollNextClicked: () -> Unit,
    private val onFinishClicked: () -> Unit,
    private val onCountdownExpired: () -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var rootContainer: LinearLayout? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var previewView: MiniPreviewStripView? = null
    private var titleText: TextView? = null
    private var subtitleText: TextView? = null
    private var scrollButton: ScrollStepButtonView? = null
    private var finishButton: FinishCheckButtonView? = null

    private var isAttached = false
    private var isBusyLocked = true

    fun show(initialPreview: Bitmap?, screenCount: Int, maxScreens: Int, maskedCount: Int) {
        runOnMain {
            if (isAttached) return@runOnMain

            val d = context.resources.displayMetrics.density
            fun dp(v: Float): Int = (v * d).roundToInt()

            val container = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                clipChildren = false
                clipToPadding = false
                setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
            }

            // 1. Compact live growing mini-preview strip card
            val preview = MiniPreviewStripView(context, isDarkTheme).apply {
                layoutParams = LinearLayout.LayoutParams(dp(54f), dp(96f)).apply {
                    marginEnd = dp(10f)
                }
                elevation = dp(8f).toFloat()
            }
            initialPreview?.let { preview.updatePreviewBitmap(it, animateSweep = false) }
            container.addView(preview)

            // 2. Frosted One UI floating control pill
            val surfaceBg = if (isDarkTheme) 0xEB23252A.toInt() else 0xF2F7F8FA.toInt()
            val borderColor = if (isDarkTheme) 0x26FFFFFF else 0x220F172A
            val textPrimary = if (isDarkTheme) Color.WHITE else 0xFF181A1F.toInt()
            val textSecondary = if (isDarkTheme) 0xFFB5BDCB.toInt() else 0xFF5D6675.toInt()

            val pillBg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(999f).toFloat()
                setColor(surfaceBg)
                setStroke(maxOf(1, dp(1f)), borderColor)
            }

            val pill = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = pillBg
                elevation = dp(10f).toFloat()
                setPadding(dp(16f), dp(8f), dp(10f), dp(8f))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            val labelColumn = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = dp(12f)
                }
            }

            val title = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTextColor(textPrimary)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                text = "第 $screenCount/$maxScreens 屏"
            }
            val sub = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTextColor(textSecondary)
                text = "滚动截屏中…"
            }
            labelColumn.addView(title)
            labelColumn.addView(sub)
            pill.addView(labelColumn)

            // Step scroll button with busy gray-out lock + 3s countdown ring
            val stepBtn = ScrollStepButtonView(
                context = context,
                isDarkTheme = isDarkTheme,
                onCountdownFinished = {
                    if (!isBusyLocked) {
                        onCountdownExpired()
                    }
                }
            ).apply {
                layoutParams = LinearLayout.LayoutParams(dp(46f), dp(46f)).apply {
                    marginEnd = dp(8f)
                }
                contentDescription = "长截图下一屏"
                setOnClickListener {
                    if (!isBusyLocked) {
                        setBusyLocked(statusHint = "滚动拼接中…")
                        onScrollNextClicked()
                    }
                }
            }
            pill.addView(stepBtn)

            // Finish checkmark button
            val doneBtn = FinishCheckButtonView(context, isDarkTheme).apply {
                layoutParams = LinearLayout.LayoutParams(dp(42f), dp(42f))
                contentDescription = "立即完成长截图"
                setOnClickListener {
                    stepBtn.cancelCountdown()
                    onFinishClicked()
                }
            }
            pill.addView(doneBtn)

            container.addView(pill)

            val navBottomPx = queryNavigationBarBottomPx()
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = navBottomPx + dp(14f)
            }

            try {
                windowManager.addView(container, params)
                rootContainer = container
                windowParams = params
                previewView = preview
                titleText = title
                subtitleText = sub
                scrollButton = stepBtn
                finishButton = doneBtn
                isAttached = true
                setBusyLocked("滚动截屏中…")
            } catch (_: Throwable) {
                isAttached = false
            }
        }
    }

    /**
     * Immediately grays out and disables the scroll-capture button while scrolling,
     * capturing, stitching, running incremental OCR, or waiting for Android's screenshot cooldown.
     */
    fun setBusyLocked(statusHint: String) {
        runOnMain {
            isBusyLocked = true
            scrollButton?.setLocked(true)
            subtitleText?.text = statusHint
        }
    }

    /**
     * Updates the live mini-preview strip, masked counter, unlocks the scroll button,
     * and starts the smooth 3-second circular countdown ring.
     */
    fun setReadyWithCountdown(
        previewBitmap: Bitmap?,
        screenCount: Int,
        maxScreens: Int,
        maskedCount: Int,
        newlyMaskedDelta: Int,
        countdownMs: Long = DEFAULT_COUNTDOWN_MS
    ) {
        runOnMain {
            if (!isAttached) return@runOnMain
            isBusyLocked = false
            titleText?.text = "第 $screenCount/$maxScreens 屏"
            subtitleText?.text = when {
                newlyMaskedDelta > 0 -> "已打码 $maskedCount 处 (+$newlyMaskedDelta)"
                maskedCount > 0 -> "已打码 $maskedCount 处"
                else -> "轻点继续 · 3秒自动完成"
            }
            previewBitmap?.let { previewView?.updatePreviewBitmap(it, animateSweep = true) }
            scrollButton?.setLocked(false)
            scrollButton?.startCountdown(countdownMs)
        }
    }

    /**
     * Makes the overlay non-touchable during dispatchGesture so it never intercepts swipes,
     * while keeping the grayed-out button clearly visible to the user.
     */
    fun setPassThroughTouches(passThrough: Boolean) {
        runOnMain {
            val container = rootContainer ?: return@runOnMain
            val params = windowParams ?: return@runOnMain
            if (!isAttached) return@runOnMain
            val nextFlags = if (passThrough) {
                params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            } else {
                params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            }
            if (nextFlags != params.flags) {
                params.flags = nextFlags
                runCatching { windowManager.updateViewLayout(container, params) }
            }
        }
    }

    /**
     * Hides the overlay briefly during the `takeScreenshot()` shutter window so the floating bar
     * is never captured into the stitched screenshot.
     */
    fun setOverlayVisibleForCapture(visible: Boolean) {
        runOnMain {
            rootContainer?.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        }
    }

    fun dismiss() {
        runOnMain {
            scrollButton?.dispose()
            previewView?.dispose()
            val container = rootContainer
            rootContainer = null
            windowParams = null
            previewView = null
            titleText = null
            subtitleText = null
            scrollButton = null
            finishButton = null
            if (isAttached && container != null) {
                runCatching { windowManager.removeViewImmediate(container) }
            }
            isAttached = false
        }
    }

    private fun queryNavigationBarBottomPx(): Int {
        return try {
            windowManager.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
                .bottom
        } catch (_: Throwable) {
            (context.resources.displayMetrics.density * 24f).roundToInt()
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        const val DEFAULT_COUNTDOWN_MS = 3000L
    }
}

/**
 * Compact rounded vertical thumbnail card showing the bottom portion of the growing stitched
 * screenshot with a brief soft LumaVeil-inspired shimmer sweep on the newly appended slice.
 */
private class MiniPreviewStripView(
    context: Context,
    private val isDarkTheme: Boolean
) : View(context) {

    private var previewBitmap: Bitmap? = null
    private var sweepProgress = 1f
    private var sweepAnimator: ValueAnimator? = null

    private val density = context.resources.displayMetrics.density
    private val cornerR = 11f * density
    private val clipPath = Path()
    private val boundsRect = RectF()
    private val imgDstRect = RectF()
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (isDarkTheme) 0xFF1A1D24.toInt() else 0xFFE8EDF5.toInt()
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
        color = if (isDarkTheme) 0x55FFFFFF else 0x330F172A
    }
    private val shimmerPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun updatePreviewBitmap(newBitmap: Bitmap, animateSweep: Boolean) {
        val old = previewBitmap
        previewBitmap = newBitmap
        if (old != null && old !== newBitmap && !old.isRecycled) {
            old.recycle()
        }
        if (animateSweep) {
            sweepAnimator?.cancel()
            sweepProgress = 0f
            sweepAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 380L
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    sweepProgress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            sweepProgress = 1f
            invalidate()
        }
    }

    fun dispose() {
        sweepAnimator?.cancel()
        sweepAnimator = null
        val bmp = previewBitmap
        previewBitmap = null
        if (bmp != null && !bmp.isRecycled) {
            bmp.recycle()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 1f || h <= 1f) return

        boundsRect.set(0f, 0f, w, h)
        clipPath.reset()
        clipPath.addRoundRect(boundsRect, cornerR, cornerR, Path.Direction.CW)

        val save = canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawRect(boundsRect, bgPaint)

        val bmp = previewBitmap
        if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
            // Fit width, anchor to bottom so the latest stitched slice always fills the lower half
            val scale = w / bmp.width.toFloat()
            val drawH = bmp.height * scale
            val top = (h - drawH).coerceAtMost(0f)
            imgDstRect.set(0f, top, w, top + drawH)
            canvas.drawBitmap(bmp, null, imgDstRect, bitmapPaint)
        }

        // Subtle localized top-to-bottom shimmer sweep across the lower newly appended strip
        if (sweepProgress < 0.99f) {
            val bandTop = h * 0.45f
            val bandH = h - bandTop
            val centerY = bandTop + bandH * sweepProgress
            val halfW = bandH * 0.34f
            val alpha = ((1f - sweepProgress) * 165f).roundToInt().coerceIn(0, 180)
            val tint = if (isDarkTheme) {
                Color.argb(alpha, 130, 185, 255)
            } else {
                Color.argb(alpha, 255, 255, 255)
            }
            shimmerPaint.shader = LinearGradient(
                0f, centerY - halfW, 0f, centerY + halfW,
                intArrayOf(Color.TRANSPARENT, tint, Color.TRANSPARENT),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, bandTop, w, h, shimmerPaint)
        }

        canvas.restoreToCount(save)

        val inset = borderPaint.strokeWidth * 0.5f
        boundsRect.set(inset, inset, w - inset, h - inset)
        canvas.drawRoundRect(boundsRect, cornerR, cornerR, borderPaint)
    }
}

/**
 * Circular One UI step-scroll button with:
 * - Locked/Busy state: visibly grayed out + disabled + subtle rotating indeterminate spinner arc
 * - Ready state: vibrant active icon + smooth 3-second circular countdown progress ring
 */
private class ScrollStepButtonView(
    context: Context,
    private val isDarkTheme: Boolean,
    private val onCountdownFinished: () -> Unit
) : View(context) {

    private val density = context.resources.displayMetrics.density
    private var locked = true
    private var countdownFraction = 1f // 1f -> 0f over 3s
    private var spinAngleDeg = 0f

    private var countdownAnimator: ValueAnimator? = null
    private var spinnerAnimator: ValueAnimator? = null

    private val ringRect = RectF()
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.6f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.8f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.0f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val chevronPath = Path()

    init {
        isClickable = true
        isEnabled = false
    }

    fun setLocked(isLocked: Boolean) {
        locked = isLocked
        isEnabled = !isLocked
        isClickable = !isLocked
        if (isLocked) {
            cancelCountdown()
            startSpinner()
        } else {
            stopSpinner()
        }
        invalidate()
    }

    fun startCountdown(durationMs: Long) {
        cancelCountdown()
        stopSpinner()
        if (locked) return
        countdownFraction = 1f
        var fired = false
        countdownAnimator = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = durationMs.coerceAtLeast(300L)
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                countdownFraction = anim.animatedValue as Float
                invalidate()
                if (!fired && countdownFraction <= 0.001f) {
                    fired = true
                    anim.cancel()
                    onCountdownFinished()
                }
            }
            start()
        }
    }

    fun cancelCountdown() {
        countdownAnimator?.cancel()
        countdownAnimator = null
    }

    private fun startSpinner() {
        if (spinnerAnimator != null) return
        spinnerAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 900L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                spinAngleDeg = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopSpinner() {
        spinnerAnimator?.cancel()
        spinnerAnimator = null
    }

    fun dispose() {
        cancelCountdown()
        stopSpinner()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 2f || h <= 2f) return
        val cx = w * 0.5f
        val cy = h * 0.5f
        val outerR = min(w, h) * 0.5f - 2.2f * density

        bgPaint.color = when {
            locked && isDarkTheme -> 0x26FFFFFF
            locked -> 0x1A0F172A
            isDarkTheme -> 0xFF357AFF.toInt()
            else -> 0xFF2563EB.toInt()
        }
        canvas.drawCircle(cx, cy, outerR - 2.2f * density, bgPaint)

        ringRect.set(cx - outerR, cy - outerR, cx + outerR, cy + outerR)
        if (locked) {
            trackPaint.color = if (isDarkTheme) 0x22FFFFFF else 0x1A0F172A
            canvas.drawCircle(cx, cy, outerR, trackPaint)
            arcPaint.color = if (isDarkTheme) 0x8894A3B8.toInt() else 0x8864748B.toInt()
            canvas.drawArc(ringRect, spinAngleDeg - 90f, 110f, false, arcPaint)
        } else {
            trackPaint.color = if (isDarkTheme) 0x33FFFFFF else 0x222563EB
            canvas.drawCircle(cx, cy, outerR, trackPaint)
            arcPaint.color = if (isDarkTheme) 0xFF60A5FA.toInt() else 0xFF2563EB.toInt()
            canvas.drawArc(ringRect, -90f, 360f * countdownFraction, false, arcPaint)
        }

        // Double down-chevron scroll capture icon (grayed out when locked)
        iconPaint.color = when {
            locked && isDarkTheme -> 0x66FFFFFF
            locked -> 0x55181A1F
            else -> Color.WHITE
        }
        val halfSpan = 5.4f * density
        val dy = 3.2f * density
        chevronPath.reset()
        chevronPath.moveTo(cx - halfSpan, cy - dy - 1.5f * density)
        chevronPath.lineTo(cx, cy + 1.5f * density - 1.5f * density)
        chevronPath.lineTo(cx + halfSpan, cy - dy - 1.5f * density)

        chevronPath.moveTo(cx - halfSpan, cy + 1.8f * density)
        chevronPath.lineTo(cx, cy + dy + 2.8f * density)
        chevronPath.lineTo(cx + halfSpan, cy + 1.8f * density)
        canvas.drawPath(chevronPath, iconPaint)
    }
}

private class FinishCheckButtonView(
    context: Context,
    private val isDarkTheme: Boolean
) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = if (isDarkTheme) 0x26FFFFFF else 0x160F172A
    }
    private val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.1f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = if (isDarkTheme) Color.WHITE else 0xFF181A1F.toInt()
    }
    private val checkPath = Path()

    init {
        isClickable = true
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 2f || h <= 2f) return
        val cx = w * 0.5f
        val cy = h * 0.5f
        val r = min(w, h) * 0.5f - 1.5f * density
        canvas.drawCircle(cx, cy, r, bgPaint)

        checkPath.reset()
        checkPath.moveTo(cx - 5.5f * density, cy + 0.4f * density)
        checkPath.lineTo(cx - 1.4f * density, cy + 4.4f * density)
        checkPath.lineTo(cx + 6.0f * density, cy - 4.0f * density)
        canvas.drawPath(checkPath, checkPaint)
    }
}
