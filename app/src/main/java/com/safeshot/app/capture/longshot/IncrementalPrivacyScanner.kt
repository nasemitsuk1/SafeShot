package com.safeshot.app.capture.longshot

import android.graphics.Bitmap
import android.graphics.RectF
import com.safeshot.app.detection.PrivacyDetector
import com.safeshot.app.detection.SensitiveTextRuleEngine
import com.safeshot.app.model.RedactionItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.max
import kotlin.math.min

/**
 * Runs offline OCR + NER + Vision privacy detection incrementally on each newly stitched slice
 * (plus a ~200px overlap halo above the seam) and merges results into full-image coordinates
 * without duplicating boxes or overriding prior user edits.
 */
object IncrementalPrivacyScanner {
    const val INCREMENTAL_TIMEOUT_MS = 3000L

    data class ScanSliceResult(
        val mergedItems: List<RedactionItem>,
        val newlyAddedCount: Int
    )

    suspend fun scanAndMergeSlice(
        detector: PrivacyDetector?,
        sliceBitmap: Bitmap,
        sliceOriginY: Int,
        sliceIndex: Int,
        existingItems: List<RedactionItem>,
        timeoutMs: Long = INCREMENTAL_TIMEOUT_MS
    ): ScanSliceResult {
        if (detector == null || sliceBitmap.isRecycled || sliceBitmap.width < 16 || sliceBitmap.height < 16) {
            return ScanSliceResult(existingItems, 0)
        }

        val rawDetected = withContext(Dispatchers.Default) {
            runCatching {
                withTimeoutOrNull(timeoutMs) {
                    detector.detect(sliceBitmap)
                }
            }.getOrNull().orEmpty()
        }

        if (rawDetected.isEmpty()) {
            return ScanSliceResult(existingItems, 0)
        }

        val translated = rawDetected.mapIndexed { idx, item ->
            val shifted = RectF(
                item.bounds.left,
                item.bounds.top + sliceOriginY.toFloat(),
                item.bounds.right,
                item.bounds.bottom + sliceOriginY.toFloat()
            )
            item.copy(
                id = "auto_s${sliceIndex}_${idx + 1}_${item.id}",
                bounds = shifted
            )
        }

        return mergeIncrementalItems(existingItems, translated)
    }

    /**
     * Pure JVM-testable merger: keeps all `existing` items intact (preserving manual boxes and
     * user-disabled auto boxes) and appends only non-duplicate `incoming` items.
     */
    fun mergeIncrementalItems(
        existing: List<RedactionItem>,
        incoming: List<RedactionItem>
    ): ScanSliceResult {
        if (incoming.isEmpty()) {
            return ScanSliceResult(existing, 0)
        }
        val merged = existing.map { it.copy(bounds = RectF(it.bounds)) }.toMutableList()
        var addedCount = 0

        for (candidate in incoming) {
            val duplicateIdx = merged.indexOfFirst { prior ->
                isSameOrCoveredRegion(prior.bounds, candidate.bounds)
            }
            if (duplicateIdx < 0) {
                merged.add(candidate.copy(bounds = RectF(candidate.bounds)))
                addedCount++
            } else {
                // Keep existing item untouched (never resurrect a user-disabled box or overwrite manual edit),
                // unless an existing auto item is strictly inside a higher-priority custom keyword hit.
                val prior = merged[duplicateIdx]
                if (prior.isEnabled &&
                    candidate.label == SensitiveTextRuleEngine.CUSTOM_KEYWORD_LABEL &&
                    prior.label != SensitiveTextRuleEngine.CUSTOM_KEYWORD_LABEL
                ) {
                    merged[duplicateIdx] = prior.copy(
                        label = candidate.label,
                        bounds = RectF(
                            min(prior.bounds.left, candidate.bounds.left),
                            min(prior.bounds.top, candidate.bounds.top),
                            max(prior.bounds.right, candidate.bounds.right),
                            max(prior.bounds.bottom, candidate.bounds.bottom)
                        )
                    )
                }
            }
        }
        return ScanSliceResult(mergedItems = merged, newlyAddedCount = addedCount)
    }

    /**
     * Filters out items that resided strictly inside a trimmed first-frame bottom chrome strip
     * (so bottom nav bar false hits aren't orphaned in the middle of the stitched screenshot).
     */
    fun trimItemsBelowY(items: List<RedactionItem>, maxBodyY: Int): List<RedactionItem> {
        val limit = maxBodyY.toFloat()
        return items.filter { it.bounds.top < limit - 4f }.map { item ->
            if (item.bounds.bottom > limit) {
                item.copy(bounds = RectF(item.bounds.left, item.bounds.top, item.bounds.right, limit))
            } else {
                item
            }
        }
    }

    private fun isSameOrCoveredRegion(a: RectF, b: RectF): Boolean {
        val interL = max(a.left, b.left)
        val interT = max(a.top, b.top)
        val interR = min(a.right, b.right)
        val interB = min(a.bottom, b.bottom)
        val interW = (interR - interL).coerceAtLeast(0f)
        val interH = (interB - interT).coerceAtLeast(0f)
        val interArea = interW * interH
        if (interArea <= 0f) return false

        val areaA = a.width() * a.height()
        val areaB = b.width() * b.height()
        val unionArea = areaA + areaB - interArea
        val iou = if (unionArea > 0f) interArea / unionArea else 0f
        if (iou >= 0.55f) return true

        val minArea = min(areaA, areaB)
        return minArea > 0f && (interArea / minArea) >= 0.80f
    }
}
