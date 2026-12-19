package com.safeshot.app.export

import android.graphics.Bitmap
import android.net.Uri
import com.safeshot.app.animation.RedactionExportStyle
import com.safeshot.app.model.EditorDocument

data class ExportResult(
    val originalUri: Uri?,
    val redactedUri: Uri
)

/**
 * Layer 3 contract: irreversible pixel flattening (LumaVeil frosted mist or Classic Black),
 * metadata stripping, and optional dual-version MediaStore export.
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
}
