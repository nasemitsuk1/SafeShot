package com.safeshot.app.capture.longshot

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Samsung One UI-styled TYPE_ACCESSIBILITY_OVERLAY post-capture floating preview bar:
 * - Left compact rounded Frame 1 thumbnail (tapping opens EditorActivity)
 * - Live privacy scan status + wall-clock Choreographer auto-dismiss countdown
 * - Quick actions: [长截图], [编辑打码], [分享], [保存], [关闭]
 */
open class PostCaptureFloatingBarController(
    private val context: Context,
    private val isDarkTheme: Boolean,
    private val onScrollCaptureClicked: () -> Unit,
    private val onEditClicked: () -> Unit,
    private val onShareClicked: () -> Unit,
    private val onSaveClicked: () -> Unit,
    private val onDismissClicked: () -> Unit,
    private val onAutoDismissed: () -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var rootWrapper: FrameLayout? = null
    private var thumbnailView: FloatingBarThumbnailView? = null
    private var statusBadgeDot: ScanIndicatorDotView? = null
    private var statusTextView: TextView? = null
    private var progressTrackView: AutoDismissBarView? = null
    private var scrollBtn: FloatingBarActionButtonView? = null
    private var editBtn: FloatingBarActionButtonView? = null
    private var shareBtn: FloatingBarActionButtonView? = null
    private var saveBtn: FloatingBarActionButtonView? = null
    private var closeBtn: FloatingBarActionButtonView? = null

    @Volatile
    private var attached = false

    @Volatile
    private var isActionBusy = false

    private var lastScanIsActive = true
    private var lastMaskedCount = 0
    private var lastScanFailed = false

    private var timerStartMs = 0L
    private var timerDurationMs = 0L
    private var timerToken = 0L
    private var timerFrameCallback: Choreographer.FrameCallback? = null
    private var timerFallbackRunnable: Runnable? = null

    open val isShowing: Boolean
        get() = attached

    open fun show(previewBitmap: Bitmap?, autoDismissMs: Long = DEFAULT_AUTO_DISMISS_MS): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return showOnMain(previewBitmap, autoDismissMs)
        }
        mainHandler.post {
            showOnMain(previewBitmap, autoDismissMs)
        }
        return true
    }

    private fun showOnMain(previewBitmap: Bitmap?, autoDismissMs: Long): Boolean {
        if (attached) return true

        val d = context.resources.displayMetrics.density
        fun dp(v: Float): Int = (v * d).roundToInt()

        val wrapper = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
        }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
        }

        val thumb = FloatingBarThumbnailView(context, isDarkTheme).apply {
            layoutParams = LinearLayout.LayoutParams(dp(48f), dp(84f)).apply {
                marginEnd = dp(8f)
            }
            elevation = dp(8f).toFloat()
            contentDescription = "编辑截图"
            setOnClickListener {
                if (!isActionBusy && attached) {
                    cancelAutoDismissTimer()
                    onEditClicked()
                }
            }
        }
        thumb.setPreviewBitmap(previewBitmap)
        container.addView(thumb)

        val surfaceBg = if (isDarkTheme) 0xEB23252A.toInt() else 0xF2F7F8FA.toInt()
        val borderColor = if (isDarkTheme) 0x26FFFFFF else 0x220F172A
        val textPrimary = if (isDarkTheme) Color.WHITE else 0xFF181A1F.toInt()

        val pillBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(24f).toFloat()
            setColor(surfaceBg)
            setStroke(maxOf(1, dp(1f)), borderColor)
        }

        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg
            elevation = dp(10f).toFloat()
            setPadding(dp(12f), dp(7f), dp(10f), dp(7f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val statusRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(5f)
            }
        }

        val dot = ScanIndicatorDotView(context, isDarkTheme).apply {
            layoutParams = LinearLayout.LayoutParams(dp(12f), dp(12f)).apply {
                marginEnd = dp(6f)
            }
        }
        statusRow.addView(dot)

        val statusTxt = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(textPrimary)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            text = "隐私识别中…"
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
        }
        statusRow.addView(statusTxt)
        pill.addView(statusRow)

        val progressBar = AutoDismissBarView(context, isDarkTheme).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(2f)
            ).apply {
                bottomMargin = dp(6f)
            }
        }
        pill.addView(progressBar)

        val actionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        fun makeBtn(
            kind: FloatingActionIconKind,
            desc: String,
            accent: Boolean = false,
            marginEndDp: Float = 6f,
            onClick: () -> Unit
        ): FloatingBarActionButtonView {
            return FloatingBarActionButtonView(context, isDarkTheme, kind, accent).apply {
                layoutParams = LinearLayout.LayoutParams(dp(38f), dp(38f)).apply {
                    if (marginEndDp > 0f) marginEnd = dp(marginEndDp)
                }
                contentDescription = desc
                setOnClickListener {
                    if (!attached) return@setOnClickListener
                    if (kind != FloatingActionIconKind.CLOSE && isActionBusy) return@setOnClickListener
                    cancelAutoDismissTimer()
                    onClick()
                }
            }
        }

        val btnScroll = makeBtn(FloatingActionIconKind.SCROLL, "长截图", accent = true) {
            onScrollCaptureClicked()
        }
        val btnEdit = makeBtn(FloatingActionIconKind.EDIT, "编辑打码") {
            onEditClicked()
        }
        val btnShare = makeBtn(FloatingActionIconKind.SHARE, "分享") {
            onShareClicked()
        }
        val btnSave = makeBtn(FloatingActionIconKind.SAVE, "保存") {
            onSaveClicked()
        }
        val btnClose = makeBtn(FloatingActionIconKind.CLOSE, "关闭", marginEndDp = 0f) {
            dismiss()
            onDismissClicked()
        }

        actionsRow.addView(btnScroll)
        actionsRow.addView(btnEdit)
        actionsRow.addView(btnShare)
        actionsRow.addView(btnSave)
        actionsRow.addView(btnClose)
        pill.addView(actionsRow)

        container.addView(pill)
        wrapper.addView(
            container,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        )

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

        return try {
            windowManager.addView(wrapper, params)
            rootWrapper = wrapper
            thumbnailView = thumb
            statusBadgeDot = dot
            statusTextView = statusTxt
            progressTrackView = progressBar
            scrollBtn = btnScroll
            editBtn = btnEdit
            shareBtn = btnShare
            saveBtn = btnSave
            closeBtn = btnClose
            attached = true
            isActionBusy = false
            lastScanIsActive = true
            lastMaskedCount = 0
            lastScanFailed = false
            dot.setState(isScanning = true, maskedCount = 0, scanFailed = false)
            thumb.setScanActive(true)
            startAutoDismissTimer(autoDismissMs)
            true
        } catch (t: Throwable) {
            runCatching { Log.w(LOG_TAG, "Failed to attach post-capture floating bar", t) }
            thumb.dispose()
            dot.dispose()
            wrapper.removeAllViews()
            attached = false
            false
        }
    }

    open fun updateScanState(isScanning: Boolean, maskedCount: Int, scanFailed: Boolean = false) {
        runOnMain {
            if (!attached) return@runOnMain
            lastScanIsActive = isScanning
            lastMaskedCount = maskedCount
            lastScanFailed = scanFailed
            thumbnailView?.setScanActive(isScanning)
            statusBadgeDot?.setState(isScanning = isScanning, maskedCount = maskedCount, scanFailed = scanFailed)
            if (!isActionBusy) {
                statusTextView?.text = formatScanStatus(isScanning, maskedCount, scanFailed)
            }
        }
    }

    open fun setActionBusy(statusHint: String) {
        runOnMain {
            if (!attached) return@runOnMain
            isActionBusy = true
            cancelAutoDismissTimer()
            progressTrackView?.setFraction(1f, visible = false)
            statusBadgeDot?.setState(isScanning = true, maskedCount = lastMaskedCount, scanFailed = false)
            statusTextView?.text = statusHint
            setActionButtonsEnabled(false)
        }
    }

    open fun clearActionBusy(
        statusHint: String? = null,
        restartAutoDismissMs: Long = DEFAULT_AUTO_DISMISS_MS
    ) {
        runOnMain {
            if (!attached) return@runOnMain
            isActionBusy = false
            setActionButtonsEnabled(true)
            statusBadgeDot?.setState(
                isScanning = lastScanIsActive,
                maskedCount = lastMaskedCount,
                scanFailed = lastScanFailed
            )
            statusTextView?.text = statusHint ?: formatScanStatus(
                lastScanIsActive,
                lastMaskedCount,
                lastScanFailed
            )
            if (restartAutoDismissMs > 0L) {
                startAutoDismissTimer(restartAutoDismissMs)
            }
        }
    }

    open fun dismiss() {
        runOnMain {
            cancelAutoDismissTimer()
            thumbnailView?.dispose()
            statusBadgeDot?.dispose()
            val wrapper = rootWrapper
            rootWrapper = null
            thumbnailView = null
            statusBadgeDot = null
            statusTextView = null
            progressTrackView = null
            scrollBtn = null
            editBtn = null
            shareBtn = null
            saveBtn = null
            closeBtn = null
            if (attached && wrapper != null) {
                runCatching { windowManager.removeViewImmediate(wrapper) }
            }
            attached = false
            isActionBusy = false
        }
    }

    private fun setActionButtonsEnabled(enabled: Boolean) {
        thumbnailView?.isEnabled = enabled
        scrollBtn?.setButtonEnabled(enabled)
        editBtn?.setButtonEnabled(enabled)
        shareBtn?.setButtonEnabled(enabled)
        saveBtn?.setButtonEnabled(enabled)
    }

    private fun formatScanStatus(isScanning: Boolean, maskedCount: Int, scanFailed: Boolean): String {
        return when {
            isScanning -> "隐私识别中…"
            scanFailed -> "识别失败"
            maskedCount > 0 -> "已识别 $maskedCount 处"
            else -> "无敏感信息"
        }
    }

    private fun startAutoDismissTimer(durationMs: Long) {
        cancelAutoDismissTimer()
        if (!attached || isActionBusy || durationMs <= 0L) {
            progressTrackView?.setFraction(0f, visible = false)
            return
        }
        timerDurationMs = durationMs
        timerStartMs = SystemClock.elapsedRealtime()
        val myToken = ++timerToken
        progressTrackView?.setFraction(1f, visible = true)
        scheduleAutoDismissTick(myToken)
    }

    private fun scheduleAutoDismissTick(token: Long) {
        val choreographer = runCatching { Choreographer.getInstance() }.getOrNull()
        if (choreographer != null) {
            val cb = Choreographer.FrameCallback {
                onAutoDismissTick(token)
            }
            timerFrameCallback = cb
            choreographer.postFrameCallback(cb)
        } else {
            val runnable = Runnable { onAutoDismissTick(token) }
            timerFallbackRunnable = runnable
            mainHandler.postDelayed(runnable, 16L)
        }
    }

    private fun onAutoDismissTick(token: Long) {
        timerFrameCallback = null
        timerFallbackRunnable = null
        if (!attached || isActionBusy || token != timerToken) return

        val elapsed = (SystemClock.elapsedRealtime() - timerStartMs).coerceAtLeast(0L)
        val fraction = (1f - elapsed.toFloat() / timerDurationMs.toFloat()).coerceIn(0f, 1f)
        progressTrackView?.setFraction(fraction, visible = true)

        if (elapsed >= timerDurationMs) {
            timerToken++
            dismiss()
            onAutoDismissed()
        } else {
            scheduleAutoDismissTick(token)
        }
    }

    private fun cancelAutoDismissTimer() {
        timerToken++
        timerFrameCallback?.let { cb ->
            runCatching { Choreographer.getInstance().removeFrameCallback(cb) }
        }
        timerFrameCallback = null
        timerFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        timerFallbackRunnable = null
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
        private const val LOG_TAG = "SafeShotLongCap"
        const val DEFAULT_AUTO_DISMISS_MS = 5500L
    }
}

private enum class FloatingActionIconKind {
    SCROLL,
    EDIT,
    SHARE,
    SAVE,
    CLOSE
}

private class FloatingBarThumbnailView(
    context: Context,
    private val isDarkTheme: Boolean
) : View(context) {
    private var previewBitmap: Bitmap? = null
    private var scanActive = true
    private var sweepPos = 0f
    private var sweepAnimator: ValueAnimator? = null

    private val density = context.resources.displayMetrics.density
    private val cornerR = 11f * density
    private val clipPath = Path()
    private val boundsRect = RectF()
    private val dstRect = RectF()
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (isDarkTheme) 0xFF1A1D24.toInt() else 0xFFE8EDF5.toInt()
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
        color = if (isDarkTheme) 0x55FFFFFF else 0x330F172A
    }
    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sweepMatrix = Matrix()
    private var cachedShader: LinearGradient? = null
    private var cachedShaderBandH = 0f

    init {
        isClickable = true
    }

    fun setPreviewBitmap(bitmap: Bitmap?) {
        // Never recycle old bitmap synchronously; RenderThread may still reference DisplayList
        previewBitmap = bitmap
        invalidate()
    }

    fun setScanActive(active: Boolean) {
        if (scanActive == active) return
        scanActive = active
        if (active) {
            startSweep()
        } else {
            stopSweep()
        }
        invalidate()
    }

    private fun startSweep() {
        if (sweepAnimator != null) return
        sweepAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1100L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                sweepPos = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopSweep() {
        sweepAnimator?.cancel()
        sweepAnimator = null
    }

    fun dispose() {
        stopSweep()
        previewBitmap = null
        cachedShader = null
        cachedShaderBandH = 0f
        sweepPaint.shader = null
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
            val scale = maxOf(w / bmp.width.toFloat(), h / bmp.height.toFloat())
            val drawW = bmp.width * scale
            val drawH = bmp.height * scale
            val left = (w - drawW) * 0.5f
            val top = (h - drawH).coerceAtLeast(0f) * 0.5f
            dstRect.set(left, top, left + drawW, top + drawH)
            canvas.drawBitmap(bmp, null, dstRect, bitmapPaint)
        }

        if (scanActive) {
            val halfH = (h * 0.22f).coerceAtLeast(1f)
            var shader = cachedShader
            if (shader == null || kotlin.math.abs(cachedShaderBandH - halfH) > 0.5f) {
                val tint = if (isDarkTheme) Color.argb(145, 96, 165, 250) else Color.argb(160, 255, 255, 255)
                shader = LinearGradient(
                    0f, -halfH, 0f, halfH,
                    intArrayOf(Color.TRANSPARENT, tint, Color.TRANSPARENT),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP
                )
                cachedShader = shader
                cachedShaderBandH = halfH
                sweepPaint.shader = shader
            }
            sweepMatrix.setTranslate(0f, h * sweepPos)
            shader.setLocalMatrix(sweepMatrix)
            canvas.drawRect(boundsRect, sweepPaint)
        }

        canvas.restoreToCount(save)

        val inset = borderPaint.strokeWidth * 0.5f
        boundsRect.set(inset, inset, w - inset, h - inset)
        canvas.drawRoundRect(boundsRect, cornerR, cornerR, borderPaint)
    }
}

private class ScanIndicatorDotView(
    context: Context,
    private val isDarkTheme: Boolean
) : View(context) {
    private val density = context.resources.displayMetrics.density
    private var scanning = true
    private var maskedCount = 0
    private var failed = false
    private var spinDeg = 0f
    private var spinner: ValueAnimator? = null

    private val rect = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
        strokeCap = Paint.Cap.ROUND
    }

    fun setState(isScanning: Boolean, maskedCount: Int, scanFailed: Boolean) {
        scanning = isScanning
        this.maskedCount = maskedCount
        failed = scanFailed
        if (isScanning) {
            if (spinner == null) {
                spinner = ValueAnimator.ofFloat(0f, 360f).apply {
                    duration = 850L
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    addUpdateListener {
                        spinDeg = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            }
        } else {
            spinner?.cancel()
            spinner = null
        }
        invalidate()
    }

    fun dispose() {
        spinner?.cancel()
        spinner = null
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 2f || h <= 2f) return
        val cx = w * 0.5f
        val cy = h * 0.5f
        if (scanning) {
            val r = min(w, h) * 0.5f - 1.4f * density
            rect.set(cx - r, cy - r, cx + r, cy + r)
            arcPaint.color = if (isDarkTheme) 0xFF60A5FA.toInt() else 0xFF2563EB.toInt()
            canvas.drawArc(rect, spinDeg - 90f, 220f, false, arcPaint)
        } else {
            paint.color = when {
                failed -> 0xFFEF4444.toInt()
                maskedCount > 0 -> 0xFF22C55E.toInt()
                isDarkTheme -> 0xFF60A5FA.toInt()
                else -> 0xFF2563EB.toInt()
            }
            canvas.drawCircle(cx, cy, min(w, h) * 0.34f, paint)
        }
    }
}

private class AutoDismissBarView(
    context: Context,
    private val isDarkTheme: Boolean
) : View(context) {
    private var fraction = 1f
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (isDarkTheme) 0x22FFFFFF else 0x180F172A
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (isDarkTheme) 0xFF60A5FA.toInt() else 0xFF2563EB.toInt()
    }
    private val rect = RectF()

    fun setFraction(value: Float, visible: Boolean) {
        fraction = value.coerceIn(0f, 1f)
        visibility = if (visible) VISIBLE else INVISIBLE
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 1f || h <= 0.5f) return
        val r = h * 0.5f
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, r, r, trackPaint)
        if (fraction > 0.001f) {
            rect.set(0f, 0f, w * fraction, h)
            canvas.drawRoundRect(rect, r, r, fillPaint)
        }
    }
}

private class FloatingBarActionButtonView(
    context: Context,
    private val isDarkTheme: Boolean,
    private val kind: FloatingActionIconKind,
    private val isAccent: Boolean
) : View(context) {
    private val density = context.resources.displayMetrics.density
    private var enabledState = true

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.85f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    init {
        isClickable = true
        isEnabled = true
    }

    fun setButtonEnabled(enabled: Boolean) {
        enabledState = enabled
        isEnabled = enabled
        isClickable = enabled
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 2f || h <= 2f) return
        val cx = w * 0.5f
        val cy = h * 0.5f
        val r = min(w, h) * 0.5f - 1.2f * density

        bgPaint.color = when {
            isAccent && !enabledState && isDarkTheme -> 0x26FFFFFF
            isAccent && !enabledState -> 0x1A0F172A
            isAccent && isDarkTheme -> 0xFF357AFF.toInt()
            isAccent -> 0xFF2563EB.toInt()
            isDarkTheme -> 0x1FFFFFFF
            else -> 0x120F172A
        }
        canvas.drawCircle(cx, cy, r, bgPaint)

        val baseFg = when {
            isAccent -> Color.WHITE
            isDarkTheme -> Color.WHITE
            else -> 0xFF181A1F.toInt()
        }
        strokePaint.color = if (enabledState) baseFg else {
            Color.argb(85, Color.red(baseFg), Color.green(baseFg), Color.blue(baseFg))
        }

        val iconScale = 16.5f * density
        val ox = cx - iconScale * 0.5f
        val oy = cy - iconScale * 0.5f

        path.reset()
        when (kind) {
            FloatingActionIconKind.SCROLL -> {
                path.moveTo(ox + iconScale * 0.20f, oy + iconScale * 0.56f)
                path.lineTo(ox + iconScale * 0.20f, oy + iconScale * 0.22f)
                path.lineTo(ox + iconScale * 0.80f, oy + iconScale * 0.22f)
                path.lineTo(ox + iconScale * 0.80f, oy + iconScale * 0.56f)

                path.moveTo(ox + iconScale * 0.34f, oy + iconScale * 0.40f)
                path.lineTo(ox + iconScale * 0.50f, oy + iconScale * 0.56f)
                path.lineTo(ox + iconScale * 0.66f, oy + iconScale * 0.40f)

                path.moveTo(ox + iconScale * 0.34f, oy + iconScale * 0.66f)
                path.lineTo(ox + iconScale * 0.50f, oy + iconScale * 0.82f)
                path.lineTo(ox + iconScale * 0.66f, oy + iconScale * 0.66f)
                canvas.drawPath(path, strokePaint)
            }
            FloatingActionIconKind.EDIT -> {
                path.moveTo(ox + iconScale * 0.20f, oy + iconScale * 0.80f)
                path.lineTo(ox + iconScale * 0.24f, oy + iconScale * 0.60f)
                path.lineTo(ox + iconScale * 0.68f, oy + iconScale * 0.16f)
                path.lineTo(ox + iconScale * 0.84f, oy + iconScale * 0.32f)
                path.lineTo(ox + iconScale * 0.40f, oy + iconScale * 0.76f)
                path.close()
                canvas.drawPath(path, strokePaint)
            }
            FloatingActionIconKind.SHARE -> {
                val nr = iconScale * 0.11f
                val lx = ox + iconScale * 0.24f
                val ly = oy + iconScale * 0.50f
                val rx = ox + iconScale * 0.74f
                val ty = oy + iconScale * 0.24f
                val by = oy + iconScale * 0.76f
                canvas.drawLine(lx + nr, ly - nr * 0.5f, rx - nr, ty + nr * 0.5f, strokePaint)
                canvas.drawLine(lx + nr, ly + nr * 0.5f, rx - nr, by - nr * 0.5f, strokePaint)
                canvas.drawCircle(lx, ly, nr, strokePaint)
                canvas.drawCircle(rx, ty, nr, strokePaint)
                canvas.drawCircle(rx, by, nr, strokePaint)
            }
            FloatingActionIconKind.SAVE -> {
                path.moveTo(ox + iconScale * 0.50f, oy + iconScale * 0.16f)
                path.lineTo(ox + iconScale * 0.50f, oy + iconScale * 0.64f)
                path.moveTo(ox + iconScale * 0.30f, oy + iconScale * 0.46f)
                path.lineTo(ox + iconScale * 0.50f, oy + iconScale * 0.66f)
                path.lineTo(ox + iconScale * 0.70f, oy + iconScale * 0.46f)
                path.moveTo(ox + iconScale * 0.18f, oy + iconScale * 0.68f)
                path.lineTo(ox + iconScale * 0.18f, oy + iconScale * 0.84f)
                path.lineTo(ox + iconScale * 0.82f, oy + iconScale * 0.84f)
                path.lineTo(ox + iconScale * 0.82f, oy + iconScale * 0.68f)
                canvas.drawPath(path, strokePaint)
            }
            FloatingActionIconKind.CLOSE -> {
                val p = iconScale * 0.25f
                canvas.drawLine(ox + p, oy + p, ox + iconScale - p, oy + iconScale - p, strokePaint)
                canvas.drawLine(ox + iconScale - p, oy + p, ox + p, oy + iconScale - p, strokePaint)
            }
        }
    }
}
