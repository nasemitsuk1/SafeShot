package com.safeshot.app.notification

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import com.safeshot.app.ui.EditorActivity

class CapsuleActionActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        disableTransitions()
        super.onCreate(savedInstanceState)

        val action = intent?.getStringExtra(CapsuleActionReceiver.EXTRA_ACTION) ?: intent?.action
        val sessionToken = intent?.getLongExtra(CapsuleActionReceiver.EXTRA_SESSION_TOKEN, -1L)
            ?.takeIf { it > 0L }
        val fallbackFilePath = intent?.getStringExtra(CapsuleActionReceiver.EXTRA_FILE_PATH)

        when (action) {
            CapsuleActionReceiver.ACTION_SHARE -> {
                LiveCaptureCapsuleManager.dismiss(
                    context = this,
                    deleteFile = false,
                    expectedToken = sessionToken,
                    fallbackFilePath = fallbackFilePath
                )
                val uri = extractUri(intent)
                if (uri != null) {
                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "image/png"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        clipData = ClipData.newRawUri("SafeShot", uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    val chooserIntent = Intent.createChooser(sendIntent, null).apply {
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    runCatching { startActivity(chooserIntent) }
                }
            }

            CapsuleActionReceiver.ACTION_EDIT -> {
                LiveCaptureCapsuleManager.dismiss(
                    context = this,
                    deleteFile = true,
                    expectedToken = sessionToken,
                    fallbackFilePath = fallbackFilePath
                )
                val editIntent = Intent(this, EditorActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                }
                runCatching { startActivity(editIntent) }
            }
        }

        finish()
        disableTransitions()
    }

    private fun extractUri(intent: Intent?): Uri? {
        if (intent == null) return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(CapsuleActionReceiver.EXTRA_URI, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(CapsuleActionReceiver.EXTRA_URI)
        }
    }

    @Suppress("DEPRECATION")
    private fun disableTransitions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            overridePendingTransition(0, 0)
        }
    }
}
