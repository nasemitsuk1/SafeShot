package com.safeshot.app.export

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.safeshot.app.animation.RedactionExportStyle
import com.safeshot.app.editor.RedactionPreviewRenderer
import com.safeshot.app.model.CaptureTile
import com.safeshot.app.model.EditorDocument
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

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
    ): Result<ExportResult> {
        return exportTiles(
            tiles = listOf(CaptureTile(bitmap = original, topPx = 0)),
            document = document,
            statusBarHeightPx = statusBarHeightPx,
            saveOriginal = saveOriginal,
            exportStyle = exportStyle,
            isDarkTheme = isDarkTheme
        )
    }

    override suspend fun exportTiles(
        tiles: List<CaptureTile>,
        document: EditorDocument,
        statusBarHeightPx: Int,
        saveOriginal: Boolean,
        exportStyle: RedactionExportStyle,
        isDarkTheme: Boolean
    ): Result<ExportResult> = withContext(Dispatchers.IO) {
        if (tiles.isEmpty() || tiles.any { it.bitmap.isRecycled }) {
            return@withContext Result.failure(IllegalArgumentException("Capture tiles are empty or recycled"))
        }

        val totalH = tiles.maxOf { it.bottomPx }
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val originalName = "SafeShot_orig_$timestamp.png"
        val redactedName = "SafeShot_$timestamp.png"
        val hasActiveRedactions = document.items.any { it.isEnabled }
        val hasStatusBarCrop = document.cropStatusBar &&
            statusBarHeightPx in 1 until (totalH / 3)
        val singleBitmap = if (tiles.size == 1 && tiles[0].topPx == 0) tiles[0].bitmap else null

        var tempOriginal: Bitmap? = null
        var redactedBitmap: Bitmap? = null
        try {
            // Dual-save mode with neither redactions nor status-bar crop: avoid writing two identical copies.
            if (saveOriginal && !hasActiveRedactions && !hasStatusBarCrop) {
                val cleanBitmap = singleBitmap ?: RedactionPreviewRenderer.assembleUnredactedBitmap(tiles)
                if (cleanBitmap !== singleBitmap) tempOriginal = cleanBitmap
                val singleUri = savePngToGallery(
                    bitmap = cleanBitmap,
                    displayName = originalName,
                    relativePath = "${Environment.DIRECTORY_DCIM}/Screenshots"
                )
                return@withContext Result.success(
                    ExportResult(originalUri = singleUri, redactedUri = singleUri)
                )
            }

            // Save unredacted original first and recycle any assembled temp bitmap BEFORE rendering
            // the flattened redacted copy so peak heap never holds two full-length long bitmaps.
            val originalUri = if (saveOriginal) {
                val origToSave = singleBitmap ?: RedactionPreviewRenderer.assembleUnredactedBitmap(tiles)
                if (origToSave !== singleBitmap) tempOriginal = origToSave
                val uri = savePngToGallery(
                    bitmap = origToSave,
                    displayName = originalName,
                    relativePath = "${Environment.DIRECTORY_DCIM}/Screenshots"
                )
                if (tempOriginal != null && !tempOriginal.isRecycled) {
                    tempOriginal.recycle()
                    tempOriginal = null
                }
                uri
            } else {
                null
            }

            redactedBitmap = RedactionPreviewRenderer.renderFlattenedBitmap(
                tiles = tiles,
                document = document,
                statusBarHeightPx = statusBarHeightPx,
                exportStyle = exportStyle,
                isDarkTheme = isDarkTheme
            )

            val redactedUri = savePngToGallery(
                bitmap = redactedBitmap,
                displayName = redactedName,
                relativePath = "${Environment.DIRECTORY_PICTURES}/SafeShot"
            )

            Result.success(ExportResult(originalUri = originalUri, redactedUri = redactedUri))
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            if (tempOriginal != null && !tempOriginal.isRecycled) {
                tempOriginal.recycle()
            }
            if (redactedBitmap != null && redactedBitmap !== singleBitmap && !redactedBitmap.isRecycled) {
                redactedBitmap.recycle()
            }
        }
    }

    override suspend fun exportToCacheForShare(
        original: Bitmap,
        document: EditorDocument,
        statusBarHeightPx: Int,
        exportStyle: RedactionExportStyle,
        isDarkTheme: Boolean
    ): Result<ShareCacheExportResult> {
        return exportTilesToCacheForShare(
            tiles = listOf(CaptureTile(bitmap = original, topPx = 0)),
            document = document,
            statusBarHeightPx = statusBarHeightPx,
            exportStyle = exportStyle,
            isDarkTheme = isDarkTheme
        )
    }

    override suspend fun exportTilesToCacheForShare(
        tiles: List<CaptureTile>,
        document: EditorDocument,
        statusBarHeightPx: Int,
        exportStyle: RedactionExportStyle,
        isDarkTheme: Boolean
    ): Result<ShareCacheExportResult> = withContext(Dispatchers.IO) {
        if (tiles.isEmpty() || tiles.any { it.bitmap.isRecycled }) {
            return@withContext Result.failure(IllegalArgumentException("Capture tiles are empty or recycled"))
        }

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val seq = shareFileCounter.incrementAndGet()
        val shareDir = File(context.cacheDir, SHARE_CACHE_DIR)
        val outFile = File(shareDir, "SafeShot_share_${timestamp}_${seq}.png")

        var redactedBitmap: Bitmap? = null
        try {
            if (!shareDir.exists() && !shareDir.mkdirs()) {
                throw IOException("Failed to create share cache directory: ${shareDir.absolutePath}")
            }

            redactedBitmap = RedactionPreviewRenderer.renderFlattenedBitmap(
                tiles = tiles,
                document = document,
                statusBarHeightPx = statusBarHeightPx,
                exportStyle = exportStyle,
                isDarkTheme = isDarkTheme
            )

            FileOutputStream(outFile).use { out ->
                val ok = redactedBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                if (!ok) {
                    throw IOException("Failed to encode PNG for ${outFile.name}")
                }
                out.flush()
            }

            val authority = "${context.packageName}.fileprovider"
            val uri = FileProvider.getUriForFile(context, authority, outFile)
            Result.success(ShareCacheExportResult(uri = uri, file = outFile))
        } catch (ce: CancellationException) {
            if (outFile.exists()) {
                outFile.delete()
            }
            throw ce
        } catch (t: Throwable) {
            if (outFile.exists()) {
                outFile.delete()
            }
            Result.failure(t)
        } finally {
            if (redactedBitmap != null && !redactedBitmap.isRecycled) {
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
        private const val SHARE_CACHE_DIR = "shared_exports"
        private const val DEFAULT_SHARE_CACHE_MAX_AGE_MS = 10 * 60 * 1000L
        private val shareFileCounter = AtomicLong(0L)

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

        fun deleteShareCacheFile(file: File): Boolean {
            return try {
                file.exists() && file.delete()
            } catch (_: SecurityException) {
                false
            }
        }

        fun deleteShareCacheFileByPath(path: String?): Boolean {
            if (path.isNullOrBlank()) return false
            return deleteShareCacheFile(File(path))
        }

        fun cleanupExpiredShareCache(
            context: Context,
            maxAgeMs: Long = DEFAULT_SHARE_CACHE_MAX_AGE_MS
        ): Int {
            val shareDir = File(context.cacheDir, SHARE_CACHE_DIR)
            if (!shareDir.isDirectory) return 0
            val files = shareDir.listFiles() ?: return 0
            val now = System.currentTimeMillis()
            var deletedCount = 0
            for (file in files) {
                if (file.isFile && (now - file.lastModified()) > maxAgeMs) {
                    if (deleteShareCacheFile(file)) {
                        deletedCount++
                    }
                }
            }
            return deletedCount
        }
    }
}
