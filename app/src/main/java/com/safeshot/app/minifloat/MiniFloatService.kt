package com.safeshot.app.minifloat

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.safeshot.app.R
import com.safeshot.app.core.shizuku.ShizukuBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

class MiniFloatService : Service() {

    companion object {
        const val ACTION_FLOAT_CURRENT = "com.safeshot.app.minifloat.ACTION_FLOAT_CURRENT"
        const val ACTION_SWAP = "com.safeshot.app.minifloat.ACTION_SWAP"
        const val ACTION_CLOSE = "com.safeshot.app.minifloat.ACTION_CLOSE"

        private const val CHANNEL_ID = "safeshot_minifloat_v1"
        private const val NOTIFICATION_ID = 4200

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()
    }

    private lateinit var windowManager: WindowManager
    private lateinit var displayManager: DisplayManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rootView: FrameLayout? = null
    private var dockOverlay: View? = null
    private var windowLayoutParams: WindowManager.LayoutParams? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var floatingTaskId: Int = -1

    private var screenW = 1080
    private var screenH = 2340
    private var screenDpi = 420

    // Logical virtual display size: matches primary width/DPI with 1:1.65 card ratio.
    private var vdW = 1080
    private var vdH = 1782

    private var isDocked = false
    private var lastUndockedX = 0
    private var isClosing = false

    override fun onCreate() {
        super.onCreate()
        ShizukuBridge.ensureHiddenApiBypassInitialized()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        readScreenMetrics()
        startForegroundNotification()
    }

    private fun readScreenMetrics() {
        val bounds = windowManager.currentWindowMetrics.bounds
        screenW = bounds.width().coerceAtLeast(1)
        screenH = bounds.height().coerceAtLeast(1)
        screenDpi = resources.displayMetrics.densityDpi

        vdW = screenW
        vdH = minOf(screenH, (screenW * 1.65f).toInt())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_FLOAT_CURRENT -> handleFloatCurrent()
            ACTION_SWAP -> handleSwap()
            ACTION_CLOSE -> restoreAndClose()
            else -> if (rootView == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun handleFloatCurrent() {
        if (!Settings.canDrawOverlays(this) || !ShizukuBridge.isReady()) {
            stopSelf()
            return
        }
        readScreenMetrics()
        val topTaskId = MiniFloatTaskHelper.getTopMainTaskId(packageName)
        if (topTaskId <= 0) {
            if (rootView == null) stopSelf()
            return
        }

        if (floatingTaskId > 0 && floatingTaskId != topTaskId) {
            MiniFloatTaskHelper.moveTaskToDisplay(floatingTaskId, 0)
        }

        if (rootView == null) {
            isClosing = false
            createFloatingWindow(topTaskId)
        } else {
            if (isDocked) toggleDock()
            val vdId = virtualDisplay?.display?.displayId ?: return
            floatingTaskId = topTaskId
            MiniFloatTaskHelper.moveTaskToDisplay(topTaskId, vdId)
        }
    }

    private fun handleSwap() {
        if (isClosing) return
        val vdId = virtualDisplay?.display?.displayId ?: run {
            if (rootView == null) stopSelf()
            return
        }
        if (floatingTaskId <= 0) return

        val mainTaskId = MiniFloatTaskHelper.getTopMainTaskId(packageName)
        if (mainTaskId <= 0 || mainTaskId == floatingTaskId) {
            restoreAndClose()
            return
        }

        val oldFloating = floatingTaskId
        MiniFloatTaskHelper.moveTaskToDisplay(mainTaskId, vdId)
        MiniFloatTaskHelper.moveTaskToDisplay(oldFloating, 0)
        floatingTaskId = mainTaskId
    }

    private fun animateWindowX(targetX: Int, onEnd: (() -> Unit)? = null) {
        val lp = windowLayoutParams ?: return
        val container = rootView ?: return
        ValueAnimator.ofInt(lp.x, targetX).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                lp.x = anim.animatedValue as Int
                runCatching { windowManager.updateViewLayout(container, lp) }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    onEnd?.invoke()
                }
            })
            start()
        }
    }

    private fun animateBackToStart(targetY: Int) {
        val lp = windowLayoutParams ?: return
        val container = rootView ?: return
        val startY = lp.y
        val startAlpha = container.alpha
        val startScale = container.scaleX

        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 180
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                lp.y = (startY + (targetY - startY) * f).toInt()
                container.alpha = startAlpha + (1f - startAlpha) * f
                val s = startScale + (1f - startScale) * f
                container.scaleX = s
                container.scaleY = s
                runCatching { windowManager.updateViewLayout(container, lp) }
            }
            start()
        }
    }

    private fun toggleDock() {
        if (isClosing) return
        val lp = windowLayoutParams ?: return
        val density = resources.displayMetrics.density
        val peekWidth = (36 * density).toInt()

        if (!isDocked) {
            lastUndockedX = lp.x
            val centerX = lp.x + lp.width / 2
            val targetX = if (centerX < screenW / 2) {
                -(lp.width - peekWidth)
            } else {
                screenW - peekWidth
            }
            isDocked = true
            dockOverlay?.visibility = View.VISIBLE
            animateWindowX(targetX)
        } else {
            isDocked = false
            dockOverlay?.visibility = View.GONE
            val safeX = lastUndockedX.coerceIn(0, (screenW - lp.width).coerceAtLeast(0))
            animateWindowX(safeX)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createFloatingWindow(initialTaskId: Int) {
        val density = resources.displayMetrics.density
        val initialScaleRatio = MiniFloatPrefs.getInitialScaleRatio(this)
        val floatW = (vdW * initialScaleRatio).toInt()
        val floatH = (vdH * initialScaleRatio).toInt()
        val cornerRadius = 20 * density

        val container = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#FF18181A"))
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerRadius)
                }
            }
            elevation = 24f
        }

        // 1. Virtual display surface locked to native vdW x vdH buffer so GPU scales the full page.
        val textureView = object : TextureView(this) {
            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                super.onSizeChanged(w, h, oldw, oldh)
                surfaceTexture?.setDefaultBufferSize(vdW, vdH)
            }
        }.apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    st.setDefaultBufferSize(vdW, vdH)
                    val surface = Surface(st)
                    val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                    virtualDisplay = displayManager.createVirtualDisplay(
                        "MiniFloatDisplay",
                        vdW,
                        vdH,
                        screenDpi,
                        surface,
                        flags
                    )
                    val vdId = virtualDisplay?.display?.displayId ?: return
                    floatingTaskId = initialTaskId
                    MiniFloatTaskHelper.moveTaskToDisplay(initialTaskId, vdId)
                }

                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                    st.setDefaultBufferSize(vdW, vdH)
                }

                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }

            setOnTouchListener { v, event ->
                if (isDocked || isClosing || v.width <= 0 || v.height <= 0) {
                    return@setOnTouchListener false
                }
                val vdId = virtualDisplay?.display?.displayId ?: return@setOnTouchListener false
                val mappedX = event.x / v.width * vdW
                val mappedY = event.y / v.height * vdH
                val cloned = MotionEvent.obtain(
                    event.downTime,
                    event.eventTime,
                    event.action,
                    mappedX,
                    mappedY,
                    event.metaState
                )
                MiniFloatTaskHelper.injectInputEvent(cloned, vdId)
                cloned.recycle()
                true
            }
        }

        // 2. Invisible top drag zone (24dp).
        val topDragZone = View(this).apply {
            val h = (24 * density).toInt()
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                h,
                Gravity.TOP
            )

            var lastX = 0f
            var lastY = 0f
            setOnTouchListener { _, event ->
                if (isClosing) return@setOnTouchListener false
                val lp = windowLayoutParams ?: return@setOnTouchListener false
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        lastX = event.rawX
                        lastY = event.rawY
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - lastX).toInt()
                        val dy = (event.rawY - lastY).toInt()
                        lp.x += dx
                        lp.y += dy
                        lastX = event.rawX
                        lastY = event.rawY
                        runCatching { windowManager.updateViewLayout(container, lp) }
                        true
                    }
                    else -> false
                }
            }
        }

        // 3. Bottom HyperOS-style pill: tap=dock, long press=swap, pull down=fullscreen, swipe up=dismiss.
        val bottomBarZone = FrameLayout(this).apply {
            val w = (96 * density).toInt()
            val h = (26 * density).toInt()
            layoutParams = FrameLayout.LayoutParams(w, h, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)

            val pill = View(this@MiniFloatService).apply {
                val pw = (46 * density).toInt()
                val ph = (4 * density).toInt()
                layoutParams = FrameLayout.LayoutParams(pw, ph, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                    bottomMargin = (6 * density).toInt()
                }
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#CCFFFFFF"))
                    setStroke((0.5f * density).toInt().coerceAtLeast(1), Color.parseColor("#55000000"))
                    this.cornerRadius = ph / 2f
                }
            }
            addView(pill)

            var downX = 0f
            var downY = 0f
            var startWinY = 0
            var isLongPressed = false
            var hasMoved = false
            var triggeredThresholdHaptic = false
            val touchSlop = 10 * density
            val restoreThreshold = 82 * density
            val dismissThreshold = 68 * density

            val longPressRunnable = Runnable {
                isLongPressed = true
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                handleSwap()
            }

            setOnTouchListener { _, event ->
                if (isClosing) return@setOnTouchListener false
                val lp = windowLayoutParams ?: return@setOnTouchListener false
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX
                        downY = event.rawY
                        startWinY = lp.y
                        isLongPressed = false
                        hasMoved = false
                        triggeredThresholdHaptic = false
                        container.pivotX = container.width / 2f
                        container.pivotY = container.height / 2f
                        mainHandler.postDelayed(longPressRunnable, 400L)
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downX
                        val dy = event.rawY - downY
                        if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                            hasMoved = true
                            mainHandler.removeCallbacks(longPressRunnable)
                        }
                        if (!isLongPressed && hasMoved) {
                            lp.y = startWinY + (dy * 0.45f).toInt()
                            if (dy < 0f) {
                                val p = ((-dy) / dismissThreshold).coerceIn(0f, 1f)
                                val s = 1f - 0.08f * p
                                container.scaleX = s
                                container.scaleY = s
                                container.alpha = 1f - 0.35f * p
                                if (-dy > dismissThreshold) {
                                    if (!triggeredThresholdHaptic) {
                                        triggeredThresholdHaptic = true
                                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    }
                                } else {
                                    triggeredThresholdHaptic = false
                                }
                            } else {
                                container.scaleX = 1f
                                container.scaleY = 1f
                                container.alpha = 1f
                                if (dy > restoreThreshold) {
                                    if (!triggeredThresholdHaptic) {
                                        triggeredThresholdHaptic = true
                                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    }
                                } else {
                                    triggeredThresholdHaptic = false
                                }
                            }
                            runCatching { windowManager.updateViewLayout(container, lp) }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        mainHandler.removeCallbacks(longPressRunnable)
                        val dy = event.rawY - downY
                        if (!isLongPressed) {
                            when {
                                !hasMoved -> toggleDock()
                                dy > restoreThreshold -> restoreAndClose()
                                -dy > dismissThreshold -> dismissToBackground()
                                else -> animateBackToStart(startWinY)
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        mainHandler.removeCallbacks(longPressRunnable)
                        if (hasMoved) animateBackToStart(startWinY)
                        true
                    }
                    else -> false
                }
            }
        }

        // 4. Bottom-start aspect-locked resize handle (36dp, anchored at top-right).
        val resizeHandle = View(this).apply {
            val size = (36 * density).toInt()
            layoutParams = FrameLayout.LayoutParams(size, size, Gravity.BOTTOM or Gravity.START)

            var downRawX = 0f
            var downRawY = 0f
            var startW = 0
            var rightEdge = 0
            val minW = (screenW * 0.30f).toInt()
            val maxW = (screenW * 0.85f).toInt()

            setOnTouchListener { _, event ->
                if (isClosing) return@setOnTouchListener false
                val lp = windowLayoutParams ?: return@setOnTouchListener false
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = event.rawX
                        downRawY = event.rawY
                        startW = lp.width
                        rightEdge = lp.x + lp.width
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val deltaWFromX = downRawX - event.rawX
                        val deltaWFromY = (event.rawY - downRawY) * (vdW.toFloat() / vdH.toFloat())
                        val deltaW = ((deltaWFromX + deltaWFromY) * 0.5f).toInt()
                        val newW = (startW + deltaW).coerceIn(minW, maxW)
                        val newH = (newW.toFloat() * vdH / vdW).toInt()
                        lp.x = rightEdge - newW
                        lp.width = newW
                        lp.height = newH
                        runCatching { windowManager.updateViewLayout(container, lp) }
                        true
                    }
                    else -> false
                }
            }
        }

        // 5. Transparent click shield while docked to restore without touching the inner app.
        val overlay = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            visibility = View.GONE
            setOnClickListener { toggleDock() }
        }
        dockOverlay = overlay

        container.addView(textureView)
        container.addView(topDragZone)
        container.addView(bottomBarZone)
        container.addView(resizeHandle)
        container.addView(overlay)

        val params = WindowManager.LayoutParams(
            floatW,
            floatH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenW - floatW) / 2
            y = screenH / 5
        }

        val added = runCatching { windowManager.addView(container, params) }.isSuccess
        if (!added) {
            stopSelf()
            return
        }
        rootView = container
        windowLayoutParams = params
        _isRunning.value = true
    }

    private fun dismissToBackground() {
        if (isClosing) return
        isClosing = true
        mainHandler.removeCallbacksAndMessages(null)

        val mainTaskId = MiniFloatTaskHelper.getTopMainTaskId(packageName)
        val oldFloating = floatingTaskId
        floatingTaskId = -1

        val container = rootView
        val lp = windowLayoutParams
        val finishDismiss = {
            rootView?.let { runCatching { windowManager.removeView(it) } }
            rootView = null
            dockOverlay = null
            isDocked = false
            _isRunning.value = false

            if (oldFloating > 0) {
                MiniFloatTaskHelper.moveTaskToDisplay(oldFloating, 0)
                if (mainTaskId > 0 && mainTaskId != oldFloating) {
                    MiniFloatTaskHelper.bringTaskToFront(mainTaskId)
                } else {
                    goHome()
                }
            }

            virtualDisplay?.release()
            virtualDisplay = null
            stopSelf()
        }

        if (container != null && lp != null) {
            val density = resources.displayMetrics.density
            val startY = lp.y
            val targetY = startY - (48 * density).toInt()
            val startAlpha = container.alpha
            val startScale = container.scaleX

            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 160
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    val f = anim.animatedValue as Float
                    lp.y = (startY + (targetY - startY) * f).toInt()
                    container.alpha = startAlpha * (1f - f)
                    val s = startScale + (0.84f - startScale) * f
                    container.scaleX = s
                    container.scaleY = s
                    runCatching { windowManager.updateViewLayout(container, lp) }
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        finishDismiss()
                    }
                })
                start()
            }
        } else {
            finishDismiss()
        }
    }

    private fun goHome() {
        runCatching {
            val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(homeIntent)
        }
    }

    private fun restoreAndClose() {
        if (isClosing) return
        isClosing = true
        mainHandler.removeCallbacksAndMessages(null)
        if (floatingTaskId > 0) {
            MiniFloatTaskHelper.moveTaskToDisplay(floatingTaskId, 0)
            floatingTaskId = -1
        }
        rootView?.let { runCatching { windowManager.removeView(it) } }
        rootView = null
        dockOverlay = null
        isDocked = false
        virtualDisplay?.release()
        virtualDisplay = null
        _isRunning.value = false
        stopSelf()
    }

    private fun startForegroundNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL_ID, "MiniFloat", NotificationManager.IMPORTANCE_MIN)
        manager?.createNotificationChannel(channel)
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("MiniFloat running")
            .setSmallIcon(R.drawable.ic_stat_safeshot)
            .setOngoing(true)
            .setSilent(true)
            .build()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
    }

    override fun onDestroy() {
        if (!isClosing) {
            restoreAndClose()
        }
        _isRunning.value = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
