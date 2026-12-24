package com.safeshot.app.notification

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import com.safeshot.app.capture.CaptureSessionStore
import com.safeshot.app.ui.EditorActivity

class CapsuleActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return

        val action = intent.getStringExtra(EXTRA_ACTION) ?: intent.action ?: return
        val sessionToken = intent.getLongExtra(EXTRA_SESSION_TOKEN, -1L).takeIf { it > 0L }

        when (action) {
            ACTION_SHARE -> {
                LiveCaptureCapsuleManager.dismiss(
                    context = context,
                    deleteFile = false,
                    expectedToken = sessionToken
                )
                val uri = extractUri(intent) ?: return
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "image/png"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri("SafeShot", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val chooserIntent = Intent.createChooser(sendIntent, null).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
                runCatching { context.startActivity(chooserIntent) }
            }

            ACTION_EDIT -> {
                LiveCaptureCapsuleManager.dismiss(
                    context = context,
                    deleteFile = true,
                    expectedToken = sessionToken
                )
                val editIntent = Intent(context, EditorActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION
                    )
                }
                runCatching { context.startActivity(editIntent) }
            }

            ACTION_DISCARD -> {
                LiveCaptureCapsuleManager.dismiss(
                    context = context,
                    deleteFile = true,
                    expectedToken = sessionToken
                )
                CaptureSessionStore.clear()
            }
        }
    }

    private fun extractUri(intent: Intent): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_URI, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_URI)
        }
    }

    companion object {
        const val ACTION_SHARE = "com.safeshot.app.action.CAPSULE_SHARE"
        const val ACTION_EDIT = "com.safeshot.app.action.CAPSULE_EDIT"
        const val ACTION_DISCARD = "com.safeshot.app.action.CAPSULE_DISCARD"

        const val EXTRA_ACTION = "extra_capsule_action"
        const val EXTRA_FILE_PATH = "extra_capsule_file_path"
        const val EXTRA_URI = "extra_capsule_uri"
        const val EXTRA_SESSION_TOKEN = "extra_capsule_session_token"
    }
}
