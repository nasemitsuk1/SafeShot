package com.safeshot.app.detection

import android.content.Context
import android.graphics.Bitmap
import com.safeshot.app.model.RedactionItem

/**
 * Layer 4 contract: offline on-device privacy detection (ML Kit Bundled OCR / Face / Barcode + regex rules + ONNX NER).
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

    @Volatile
    private var configuredAppContext: Context? = null

    private val configLock = Any()

    /**
     * Idempotently installs an [MlKitPrivacyDetector] wired to dynamically read active keywords
     * from [AlwaysHideKeywordStore] on every [PrivacyDetector.detect] call and attaches context
     * for offline ONNX NER initialization.
     */
    fun configure(context: Context) {
        val appContext = context.applicationContext
        if (configuredAppContext == null) {
            synchronized(configLock) {
                if (configuredAppContext == null) {
                    configuredAppContext = appContext
                    activeDetector = MlKitPrivacyDetector {
                        val ctx = configuredAppContext ?: appContext
                        AlwaysHideKeywordStore.getActiveTerms(ctx)
                    }
                }
            }
        }
        ensureInitialized(appContext)
    }

    fun ensureInitialized(context: Context) {
        val appContext = context.applicationContext
        (activeDetector as? MlKitPrivacyDetector)?.attachContext(appContext)
    }
}
