package com.safeshot.app.model

import android.graphics.Bitmap
import android.graphics.RectF

enum class CaptureSource(val displayName: String) {
    OHO_SHORTCUT("OHO+ / Shortcut"),
    QUICK_SETTINGS_TILE("Quick Settings Tile"),
    SYSTEM_SHARE("System Share (No A11y)"),
    MANUAL_SELF_TEST("In-App Self-Test"),
    ANIMATION_SANDBOX("LumaVeil Sandbox")
}

data class CaptureResult(
    val bitmap: Bitmap?,
    val source: CaptureSource,
    val capturedAtMillis: Long,
    val elapsedMs: Long,
    val appliedDelayMs: Long,
    val statusBarHeightPx: Int,
    val error: CaptureError? = null,
    val warningMessage: String? = null,
    val initialDocument: EditorDocument? = null
)

data class CaptureError(
    val code: String,
    val title: String,
    val detail: String
)

data class RedactionItem(
    val id: String,
    val bounds: RectF,
    val label: String,
    val source: RedactionSource,
    val isEnabled: Boolean = true
)

enum class RedactionSource {
    AUTO_REGEX,
    AUTO_OCR,
    AUTO_VISION,
    MANUAL
}

data class EditorDocument(
    val cropStatusBar: Boolean = true,
    val items: List<RedactionItem> = emptyList()
)
