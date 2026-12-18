package com.safeshot.app.detection

import android.graphics.Bitmap
import com.safeshot.app.model.RedactionItem

/**
 * Layer 4 reserved contract for bundled ML Kit OCR / face / QR detection and regex rules.
 */
interface PrivacyDetector {
    suspend fun detect(bitmap: Bitmap): List<RedactionItem>
}
