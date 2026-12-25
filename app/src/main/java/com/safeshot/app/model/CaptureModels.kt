package com.safeshot.app.model

import android.graphics.Bitmap
import android.graphics.RectF

enum class CaptureSource(val displayName: String) {
    OHO_SHORTCUT("OHO+ / Shortcut"),
    QUICK_SETTINGS_TILE("Quick Settings Tile"),
    SYSTEM_SHARE("System Share (No A11y)"),
    MANUAL_SELF_TEST("In-App Self-Test"),
    ANIMATION_SANDBOX("LumaVeil Sandbox"),
    LONG_SANDBOX("Long Capture Sandbox")
}

/**
 * A single vertical strip belonging to a normal or stitched long screenshot.
 * `topPx` is measured in full original image coordinates starting at 0.
 */
data class CaptureTile(
    val bitmap: Bitmap,
    val topPx: Int
) {
    val width: Int
        get() = bitmap.width

    val height: Int
        get() = bitmap.height

    val bottomPx: Int
        get() = topPx + bitmap.height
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
    val initialDocument: EditorDocument? = null,
    val tiles: List<CaptureTile> = emptyList(),
    val isLongCapture: Boolean = false,
    val screenCount: Int = 1,
    val reachedScrollEnd: Boolean = false,
    val skipTransitionAnimation: Boolean = false,
    val preservedDarkTheme: Boolean? = null
) {
    val effectiveTiles: List<CaptureTile>
        get() = when {
            tiles.isNotEmpty() -> tiles
            bitmap != null -> listOf(CaptureTile(bitmap = bitmap, topPx = 0))
            else -> emptyList()
        }

    val imageWidth: Int
        get() = effectiveTiles.firstOrNull()?.bitmap?.width ?: 0

    val imageHeight: Int
        get() = effectiveTiles.maxOfOrNull { it.bottomPx } ?: 0

    val hasValidImage: Boolean
        get() {
            val list = effectiveTiles
            return list.isNotEmpty() && list.all { !it.bitmap.isRecycled && it.bitmap.width > 0 && it.bitmap.height > 0 }
        }
}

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
