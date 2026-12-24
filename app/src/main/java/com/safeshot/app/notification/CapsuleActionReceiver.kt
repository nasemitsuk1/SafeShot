package com.safeshot.app.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.safeshot.app.capture.CaptureSessionStore

class CapsuleActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return

        val action = intent.getStringExtra(EXTRA_ACTION) ?: intent.action ?: return
        if (action != ACTION_DISCARD) return

        val sessionToken = intent.getLongExtra(EXTRA_SESSION_TOKEN, -1L).takeIf { it > 0L }
        val fallbackFilePath = intent.getStringExtra(EXTRA_FILE_PATH)

        LiveCaptureCapsuleManager.dismiss(
            context = context,
            deleteFile = true,
            expectedToken = sessionToken,
            fallbackFilePath = fallbackFilePath
        )
        CaptureSessionStore.clear(context)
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
