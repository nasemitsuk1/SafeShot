package com.safeshot.app.capture

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowInsets
import android.view.WindowManager
import com.safeshot.app.model.CaptureError
import com.safeshot.app.model.CaptureResult
import com.safeshot.app.model.CaptureSource
import com.safeshot.app.ui.CaptureDebugActivity
import com.safeshot.app.ui.EditorActivity

class ShareReceiverActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val start = SystemClock.elapsedRealtime()
        val uri = extractSharedImageUri(intent)
        val statusBarPx = queryStatusBarHeightPx()

        if (uri == null) {
            CaptureSessionStore.update(
                CaptureResult(
                    bitmap = null,
                    source = CaptureSource.SYSTEM_SHARE,
                    capturedAtMillis = System.currentTimeMillis(),
                    elapsedMs = SystemClock.elapsedRealtime() - start,
                    appliedDelayMs = 0L,
                    statusBarHeightPx = statusBarPx,
                    error = CaptureError(
                        code = "SHARE_URI_MISSING",
                        title = "No Image Received",
                        detail = "The incoming share Intent did not contain a valid image URI."
                    )
                ),
                context = applicationContext
            )
        } else {
            try {
                val source = ImageDecoder.createSource(contentResolver, uri)
                val bitmap = ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.isMutableRequired = false
                }
                CaptureSessionStore.update(
                    CaptureResult(
                        bitmap = bitmap,
                        source = CaptureSource.SYSTEM_SHARE,
                        capturedAtMillis = System.currentTimeMillis(),
                        elapsedMs = SystemClock.elapsedRealtime() - start,
                        appliedDelayMs = 0L,
                        statusBarHeightPx = statusBarPx
                    ),
                    context = applicationContext
                )
            } catch (e: Throwable) {
                CaptureSessionStore.update(
                    CaptureResult(
                        bitmap = null,
                        source = CaptureSource.SYSTEM_SHARE,
                        capturedAtMillis = System.currentTimeMillis(),
                        elapsedMs = SystemClock.elapsedRealtime() - start,
                        appliedDelayMs = 0L,
                        statusBarHeightPx = statusBarPx,
                        error = CaptureError(
                            code = "SHARE_DECODE_FAILED",
                            title = "Image Decode Failed",
                            detail = e.localizedMessage ?: "Unable to decode the shared image."
                        )
                    ),
                    context = applicationContext
                )
            }
        }

        startActivity(
            Intent(this, if (CaptureSessionStore.latestResult.value?.bitmap != null) EditorActivity::class.java else CaptureDebugActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        )
        finish()
    }

    private fun extractSharedImageUri(intent: Intent?): Uri? {
        if (intent?.action != Intent.ACTION_SEND) return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
    }

    private fun queryStatusBarHeightPx(): Int {
        return try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top
        } catch (_: Throwable) {
            0
        }
    }
}
