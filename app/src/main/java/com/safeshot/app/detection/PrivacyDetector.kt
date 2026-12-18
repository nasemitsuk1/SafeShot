package com.safeshot.app.detection

import android.graphics.Bitmap
import com.safeshot.app.model.RedactionItem

/**
 * Layer 4 预留契约：后续接入 ML Kit Bundled 中文 OCR / 人脸 / 二维码 + 正则规则引擎。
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
    var activeDetector: PrivacyDetector? = null
}
