package com.safeshot.app.export

import android.graphics.Bitmap
import android.net.Uri
import com.safeshot.app.model.EditorDocument

data class ExportResult(
    val originalUri: Uri?,
    val redactedUri: Uri
)

/**
 * Layer 3 contract: irreversible pure-black pixel flattening, metadata stripping,
 * and optional dual-version MediaStore export (DCIM/Screenshots + Pictures/SafeShot).
 */
interface SafeExporter {
    suspend fun export(
        original: Bitmap,
        document: EditorDocument,
        statusBarHeightPx: Int,
        saveOriginal: Boolean = true
    ): Result<ExportResult>
}
