package com.safeshot.app.export

import android.graphics.Bitmap
import android.net.Uri
import com.safeshot.app.model.EditorDocument

/**
 * Layer 3 reserved contract for irreversible flattened redaction export, EXIF stripping, and gallery storage.
 */
interface SafeExporter {
    suspend fun export(original: Bitmap, document: EditorDocument): Result<Uri>
}
