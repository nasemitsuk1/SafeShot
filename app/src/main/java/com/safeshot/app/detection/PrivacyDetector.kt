package com.safeshot.app.detection

import android.content.Context
import android.graphics.Bitmap
import com.safeshot.app.model.RedactionItem

/**
 * Layer 4 contract: offline on-device privacy detection (ML Kit Bundled OCR / Face / Barcode + regex rules).
 */
interface PrivacyDetector {
    suspend fun detect(bitmap: Bitmap): List<RedactionItem>
}

/**
 * Process-wide registry so Layer 4 on-device OCR/vision detection executes concurrently
 * underneath Phase 1 of the LumaVeil transition.
 */
object PrivacyDetectorRegistry {
    @Volatile
    var activeDetector: PrivacyDetector? = MlKitPrivacyDetector()

    /**
     * Installs an [MlKitPrivacyDetector] wired to dynamically read active keywords from
     * [AlwaysHideKeywordStore] on every [PrivacyDetector.detect] call.
     */
    fun configure(context: Context) {
        val appContext = context.applicationContext
        activeDetector = MlKitPrivacyDetector {
            AlwaysHideKeywordStore.getActiveTerms(appContext)
        }
    }
}
