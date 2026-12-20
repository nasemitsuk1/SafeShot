package com.safeshot.app.export

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.safeshot.app.animation.RedactionExportStyle
import com.safeshot.app.editor.RedactionPreviewRenderer
import com.safeshot.app.model.EditorDocument
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Offline Android 10+ (API 30+) Scoped Storage exporter.
 * - Dual-save mode (saveOriginal = true):
 *   - If any redaction block is active -> saves original to DCIM/Screenshots AND redacted to Pictures/SafeShot.
 *   - If no redaction block is active -> saves only 1 clean copy to DCIM/Screenshots (avoids duplicate files).
 * - Redacted-only mode (saveOriginal = false):
 *   - Saves 1 flattened copy to Pictures/SafeShot.
 */
class MediaStoreSafeExporter(
    private val context: Context
) : SafeExporter {

    override suspend fun export(
        original: Bitmap,
        document: EditorDocument,
        statusBarHeightPx: Int,
        saveOriginal: Boolean,
        exportStyle: RedactionExportStyle,
        isDarkTheme: Boolean
    ): Result<ExportResult> = withContext(Dispatchers.IO) {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val originalName = "SafeShot_orig_$timestamp.png"
        val redactedName = "SafeShot_$timestamp.png"
        val hasActiveRedactions = document.items.any { it.isEnabled }
        val hasStatusBarCrop = document.cropStatusBar &&
            statusBarHeightPx in 1 until (original.height / 3)

        var redactedBitmap: Bitmap? = null
        try {
            redactedBitmap = RedactionPreviewRenderer.renderFlattenedBitmap(
                original = original,
                document = document,
                statusBarHeightPx = statusBarHeightPx,
                exportStyle = exportStyle,
                isDarkTheme = isDarkTheme
            )

            // Dual-save mode with neither redactions nor status-bar crop: avoid writing two identical copies.
            if (saveOriginal && !hasActiveRedactions && !hasStatusBarCrop) {
                val singleUri = savePngToGallery(
                    bitmap = redactedBitmap,
                    displayName = originalName,
                    relativePath = "${Environment.DIRECTORY_DCIM}/Screenshots"
                )
                return@withContext Result.success(
                    ExportResult(originalUri = singleUri, redactedUri = singleUri)
                )
            }

            val originalUri = if (saveOriginal) {
                savePngToGallery(
                    bitmap = original,
                    displayName = originalName,
                    relativePath = "${Environment.DIRECTORY_DCIM}/Screenshots"
                )
            } else {
                null
            }

            val redactedUri = savePngToGallery(
                bitmap = redactedBitmap,
                displayName = redactedName,
                relativePath = "${Environment.DIRECTORY_PICTURES}/SafeShot"
            )

            Result.success(ExportResult(originalUri = originalUri, redactedUri = redactedUri))
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            if (redactedBitmap != null && redactedBitmap !== original && !redactedBitmap.isRecycled) {
                redactedBitmap.recycle()
            }
        }
    }

    private fun savePngToGallery(
        bitmap: Bitmap,
        displayName: String,
        relativePath: String
    ): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Failed to create MediaStore entry for $displayName")

        try {
            val stream = resolver.openOutputStream(uri)
                ?: throw IOException("Failed to open output stream for $displayName")
            stream.use { out ->
                val ok = bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                if (!ok) {
                    throw IOException("Failed to encode PNG for $displayName")
                }
            }

            val publishValues = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            resolver.update(uri, publishValues, null, null)
            return uri
        } catch (t: Throwable) {
            resolver.delete(uri, null, null)
            throw t
        }
    }

    companion object {
        /**
         * Builds a Samsung One UI-friendly Sharesheet Intent.
         * Attaches ClipData so the preview thumbnail renders reliably in the share sheet.
         */
        fun buildShareIntent(redactedUri: Uri): Intent {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, redactedUri)
                clipData = ClipData.newRawUri("SafeShot", redactedUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            return Intent.createChooser(sendIntent, null).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }
}
