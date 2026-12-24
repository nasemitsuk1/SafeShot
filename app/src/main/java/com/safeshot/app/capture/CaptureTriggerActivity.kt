package com.safeshot.app.capture

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import com.safeshot.app.model.CaptureSource
import com.safeshot.app.ui.MainActivity

class CaptureTriggerActivity : Activity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var hasFinished = false

    private val safetyFinishRunnable = Runnable {
        finishSilently()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        disableTransitions()
        super.onCreate(savedInstanceState)

        // Keep this transparent trigger window completely invisible, non-focusable,
        // and non-touchable so One UI 7 does not trigger a foreground-app close/morph animation.
        window.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        )
        window.setDimAmount(0f)

        val sourceName = intent?.getStringExtra(EXTRA_SOURCE)
        val source = CaptureSource.entries.firstOrNull { it.name == sourceName }
            ?: CaptureSource.OHO_SHORTCUT

        val service = SafeShotAccessibilityService.instance
        val isAlive = service != null && SafeShotAccessibilityService.isRunning.value
        if (!isAlive) {
            if (SafeShotAccessibilityService.isEnabledInSystemSettings(this)) {
                Toast.makeText(
                    this,
                    "SafeShot service needs a restart — toggle it Off and On in Accessibility settings",
                    Toast.LENGTH_LONG
                ).show()
                startActivity(
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
            } else {
                Toast.makeText(this, "Enable SafeShot Accessibility Service first", Toast.LENGTH_SHORT).show()
                val setupIntent = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                startActivity(setupIntent)
            }
            finishSilently()
            return
        }

        val delayMs = when (source) {
            CaptureSource.QUICK_SETTINGS_TILE -> CaptureSettingsStore.getTileDelayMs(this)
            CaptureSource.OHO_SHORTCUT -> CaptureSettingsStore.getOhoDelayMs(this)
            else -> 120L
        }

        // Safety fallback so the trigger activity never lingers if capture fails unexpectedly.
        mainHandler.postDelayed(safetyFinishRunnable, delayMs + SAFETY_TIMEOUT_MS)

        // Defer finish() until AFTER takeScreenshot() completes and EditorActivity launches,
        // preventing One UI 7 from playing a return-to-home animation during the capture delay.
        service.requestCapture(source = source, delayMs = delayMs) {
            mainHandler.post { finishSilently() }
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(safetyFinishRunnable)
        super.onDestroy()
    }

    private fun finishSilently() {
        if (hasFinished || isFinishing || isDestroyed) return
        hasFinished = true
        mainHandler.removeCallbacks(safetyFinishRunnable)
        finish()
        disableTransitions()
    }

    private fun disableTransitions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        const val EXTRA_SOURCE = "extra_capture_source"
        private const val SAFETY_TIMEOUT_MS = 2500L
    }
}