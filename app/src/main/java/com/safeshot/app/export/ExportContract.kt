package com.safeshot.app.export

import android.graphics.Bitmap
import android.net.Uri
import com.safeshot.app.animation.RedactionExportStyle
import com.safeshot.app.model.CaptureTile
import com.safeshot.app.model.EditorDocument
import java.io.File

data class ExportResult(
    val originalUri: Uri?,
    val redactedUri: Uri
)

data class ShareCacheExportResult(
    val uri: Uri,
    val file: File
)

/**
 * Layer 3 contract: irreversible pixel flattening (LumaVeil frosted mist or Classic Black),
 * metadata stripping, and optional dual-version MediaStore export or cache-only share export.
 */
interface SafeExporter {
    suspend fun export(
        original: Bitmap,
        document: EditorDocument,
        statusBarHeightPx: Int,
        saveOriginal: Boolean = true,
        exportStyle: RedactionExportStyle = RedactionExportStyle.MATCH_LUMAVEIL,
        isDarkTheme: Boolean = false
    ): Result<ExportResult>

    suspend fun exportTiles(
        tiles: List<CaptureTile>,
        document: EditorDocument,
        statusBarHeightPx: Int,
        saveOriginal: Boolean = true,
        exportStyle: RedactionExportStyle = RedactionExportStyle.MATCH_LUMAVEIL,
        isDarkTheme: Boolean = false
    ): Result<ExportResult>

    suspend fun exportToCacheForShare(
        original: Bitmap,
        document: EditorDocument,
        statusBarHeightPx: Int,
        exportStyle: RedactionExportStyle = RedactionExportStyle.MATCH_LUMAVEIL,
        isDarkTheme: Boolean = false
    ): Result<ShareCacheExportResult>

    suspend fun exportTilesToCacheForShare(
        tiles: List<CaptureTile>,
        document: EditorDocument,
        statusBarHeightPx: Int,
        exportStyle: RedactionExportStyle = RedactionExportStyle.MATCH_LUMAVEIL,
        isDarkTheme: Boolean = false
    ): Result<ShareCacheExportResult>
}
