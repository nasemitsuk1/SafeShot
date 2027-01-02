package com.safeshot.app.minifloat

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import com.safeshot.app.core.shizuku.ShizukuBridge

class MiniFloatShortcutActivity : Activity() {

    private var hasFinished = false

    override fun onCreate(savedInstanceState: Bundle?) {
        disableTransitions()
        super.onCreate(savedInstanceState)

        window.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        )
        window.setDimAmount(0f)

        ShizukuBridge.ensureHiddenApiBypassInitialized()

        if (!MiniFloatPrefs.isEnabled(this)) {
            Toast.makeText(this, "MiniFloat is turned off in SafeShot", Toast.LENGTH_SHORT).show()
            finishSilently()
            return
        }

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Overlay permission required for MiniFloat", Toast.LENGTH_SHORT).show()
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                )
            }
            finishSilently()
            return
        }

        if (!ShizukuBridge.isReady()) {
            Toast.makeText(this, "Start and authorize Shizuku first", Toast.LENGTH_SHORT).show()
            finishSilently()
            return
        }

        val serviceIntent = Intent(this, MiniFloatService::class.java).apply {
            action = intent?.action ?: MiniFloatService.ACTION_FLOAT_CURRENT
        }
        runCatching {
            startForegroundService(serviceIntent)
        }.onFailure {
            Toast.makeText(this, "Could not start MiniFloat service", Toast.LENGTH_SHORT).show()
        }

        finishSilently()
    }

    private fun finishSilently() {
        if (hasFinished || isFinishing || isDestroyed) return
        hasFinished = true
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
}
