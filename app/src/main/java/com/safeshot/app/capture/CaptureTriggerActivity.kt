package com.safeshot.app.capture

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import com.safeshot.app.model.CaptureSource
import com.safeshot.app.ui.MainActivity

class CaptureTriggerActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        disableTransitions()
        super.onCreate(savedInstanceState)

        val sourceName = intent?.getStringExtra(EXTRA_SOURCE)
        val source = CaptureSource.entries.firstOrNull { it.name == sourceName }
            ?: CaptureSource.OHO_SHORTCUT

        val service = SafeShotAccessibilityService.instance
        if (service == null) {
            Toast.makeText(this, "Enable SafeShot Accessibility Service first", Toast.LENGTH_SHORT).show()
            val setupIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            startActivity(setupIntent)
        } else {
            val delayMs = when (source) {
                CaptureSource.QUICK_SETTINGS_TILE -> CaptureSettingsStore.getTileDelayMs(this)
                CaptureSource.OHO_SHORTCUT -> CaptureSettingsStore.getOhoDelayMs(this)
                else -> 120L
            }
            service.requestCapture(source = source, delayMs = delayMs)
        }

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
    }
}
