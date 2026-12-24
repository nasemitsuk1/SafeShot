package com.safeshot.app.capture.longshot

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure JVM-testable grayscale frame & 2D strip-matching stitch alignment engine.
 *
 * `luma` stores `width * height` unsigned brightness samples (`0..255` stored in `Byte`)
 * extracted from the inner horizontal content band (excluding right-edge scrollbar margins).
 */
class GrayFrame(
    val width: Int,
    val height: Int,
    val luma: ByteArray
) {
    init {
        require(width > 0 && height > 0) { "Invalid GrayFrame dimensions ${width}x${height}" }
        require(luma.size == width * height) { "Expected ${width * height} bytes, got ${luma.size}" }
    }

    fun sample(x: Int, y: Int): Int = luma[y * width + x].toInt() and 0xFF
}

sealed class StitchDecision {
    /**
     * Valid overlap found between `prev` and `curr`:
     * - `fixedTopRows`: identical top chrome rows (in GrayFrame row units).
     * - `fixedBottomRows`: identical bottom chrome rows (in GrayFrame row units).
     * - `shiftRows`: upward content displacement in GrayFrame rows (`prevY - currY`).
     * - `mae`: weighted mean absolute error (0..255) of the best overlap alignment.
     * - `matchRatio`: fraction of overlap pixels matching within tolerance.
     */
    data class Aligned(
        val fixedTopRows: Int,
        val fixedBottomRows: Int,
        val shiftRows: Int,
        val mae: Float,
        val matchRatio: Float
    ) : StitchDecision()

    data class ReachedBottom(
        val fixedTopRows: Int,
        val fixedBottomRows: Int,
        val contentDiff: Float
    ) : StitchDecision()

    data class Mismatch(
        val bestMae: Float,
        val bestMatchRatio: Float,
        val reason: String
    ) : StitchDecision()
}

object LongStitchAlgorithm {
    private const val MAX_FIXED_CHROME_RATIO = 0.36f
    private const val FIXED_PIXEL_TOLERANCE = 7
    private const val FIXED_ROW_MATCH_FRACTION = 0.90f
    private const val FIXED_ROW_GAP_TOLERANCE = 3

    private const val BOTTOM_MEAN_DIFF_THRESHOLD = 3.0f
    private const val BOTTOM_CHANGED_PIXEL_RATIO = 0.018f
    private const val CHANGED_PIXEL_DELTA = 10

    private const val MAX_ALLOWED_MAE = 14.5f
    private const val MIN_ALLOWED_MATCH_RATIO = 0.84f
    private const val MATCH_PIXEL_TOLERANCE = 18

    /**
     * Aligns two consecutive frames (`prev` before scrolling down, `curr` after scrolling down).
     *
     * Optional `hintTopRow` / `hintBottomRow` (from Accessibility scrollable node bounds) act as
     * soft guidance so fixed headers/footers with dynamic badges are still stripped accurately
     * without eating moving content.
     */
    fun alignFrames(
        prev: GrayFrame,
        curr: GrayFrame,
        hintTopRow: Int? = null,
        hintBottomRow: Int? = null
    ): StitchDecision {
        if (prev.width != curr.width || prev.height != curr.height) {
            return StitchDecision.Mismatch(255f, 0f, "Frame dimensions changed")
        }
        val w = prev.width
        val h = prev.height
        if (h < 32 || w < 16) {
            return StitchDecision.Mismatch(255f, 0f, "Frame too small for alignment")
        }

        val maxChrome = (h * MAX_FIXED_CHROME_RATIO).roundToInt()

        var fixedTop = detectFixedTopRows(prev, curr, maxChrome)
        var fixedBottom = detectFixedBottomRows(prev, curr, maxChrome)

        // If an Accessibility scrollable container bound exists and rows outside it are mostly
        // static (>= 75% matching), extend fixed chrome cleanly up to the container boundary.
        if (hintTopRow != null && hintTopRow in (fixedTop + 1)..maxChrome) {
            if (isRegionMostlyStatic(prev, curr, fixedTop, hintTopRow)) {
                fixedTop = hintTopRow
            }
        }
        if (hintBottomRow != null) {
            val hintBottomChrome = (h - hintBottomRow).coerceIn(0, maxChrome)
            if (hintBottomChrome > fixedBottom &&
                isRegionMostlyStatic(prev, curr, h - hintBottomChrome, h - fixedBottom)
            ) {
                fixedBottom = hintBottomChrome
            }
        }

        val contentTop = fixedTop.coerceIn(0, h - 1)
        val contentBottom = (h - fixedBottom).coerceIn(contentTop + 1, h)
        val contentH = contentBottom - contentTop

        if (contentH < max(24, (h * 0.22f).roundToInt())) {
            // Almost the entire screen is identical -> reached bottom or non-scrollable page.
            return StitchDecision.ReachedBottom(
                fixedTopRows = fixedTop,
                fixedBottomRows = fixedBottom,
                contentDiff = 0f
            )
        }

        // Check whether scrollable content barely changed (reached bottom of list/page).
        val (contentMeanDiff, changedFrac) = measureRegionDifference(prev, curr, contentTop, contentBottom)
        if (contentMeanDiff <= BOTTOM_MEAN_DIFF_THRESHOLD && changedFrac <= BOTTOM_CHANGED_PIXEL_RATIO) {
            return StitchDecision.ReachedBottom(
                fixedTopRows = fixedTop,
                fixedBottomRows = fixedBottom,
                contentDiff = contentMeanDiff
            )
        }

        // Precompute per-row horizontal texture energy to prevent uniform solid-white background
        // bands from creating spurious low-MAE matches in sparse chat UIs.
        val prevRowEnergy = computeRowEnergy(prev)
        val currRowEnergy = computeRowEnergy(curr)

        val minShift = max(8, (contentH * 0.04f).roundToInt())
        val maxShift = (contentH * 0.86f).roundToInt().coerceAtLeast(minShift + 1)
        val coarseStep = if (contentH >= 400) 4 else 2

        data class Candidate(val shift: Int, val score: Float, val mae: Float, val matchRatio: Float)

        val topCandidates = ArrayList<Candidate>(6)

        fun recordCandidate(c: Candidate) {
            if (topCandidates.size < 4) {
                topCandidates.add(c)
                topCandidates.sortBy { it.score }
            } else if (c.score < topCandidates.last().score) {
                topCandidates[topCandidates.lastIndex] = c
                topCandidates.sortBy { it.score }
            }
        }

        var s = minShift
        while (s <= maxShift) {
            val eval = evaluateShift(
                prev = prev,
                curr = curr,
                prevEnergy = prevRowEnergy,
                currEnergy = currRowEnergy,
                contentTop = contentTop,
                contentBottom = contentBottom,
                shift = s,
                rowStride = 2
            )
            recordCandidate(Candidate(s, eval.score, eval.mae, eval.matchRatio))
            s += coarseStep
        }

        // Fine 1-row refinement around the top coarse candidates
        var best: Candidate? = null
        val visited = HashSet<Int>()
        for (coarse in topCandidates) {
            val lo = max(minShift, coarse.shift - coarseStep - 2)
            val hi = min(maxShift, coarse.shift + coarseStep + 2)
            for (candShift in lo..hi) {
                if (!visited.add(candShift)) continue
                val eval = evaluateShift(
                    prev = prev,
                    curr = curr,
                    prevEnergy = prevRowEnergy,
                    currEnergy = currRowEnergy,
                    contentTop = contentTop,
                    contentBottom = contentBottom,
                    shift = candShift,
                    rowStride = 1
                )
                val c = Candidate(candShift, eval.score, eval.mae, eval.matchRatio)
                if (best == null || c.score < best.score) {
                    best = c
                }
            }
        }

        val winner = best ?: return StitchDecision.Mismatch(255f, 0f, "No valid overlap candidate")

        // Guard against tiny jitter shifts when the screen barely moved at the bottom
        if (winner.shift <= max(10, (contentH * 0.045f).roundToInt()) && contentMeanDiff < 6.0f) {
            return StitchDecision.ReachedBottom(
                fixedTopRows = fixedTop,
                fixedBottomRows = fixedBottom,
                contentDiff = contentMeanDiff
            )
        }

        if (winner.mae > MAX_ALLOWED_MAE || winner.matchRatio < MIN_ALLOWED_MATCH_RATIO) {
            return StitchDecision.Mismatch(
                bestMae = winner.mae,
                bestMatchRatio = winner.matchRatio,
                reason = "Overlap error too high (mae=${"%.1f".format(winner.mae)}, match=${"%.2f".format(winner.matchRatio)})"
            )
        }

        return StitchDecision.Aligned(
            fixedTopRows = fixedTop,
            fixedBottomRows = fixedBottom,
            shiftRows = winner.shift,
            mae = winner.mae,
            matchRatio = winner.matchRatio
        )
    }

    private fun detectFixedTopRows(prev: GrayFrame, curr: GrayFrame, maxRows: Int): Int {
        var lastFixed = 0
        var mismatchStreak = 0
        val limit = min(maxRows, prev.height - 1)
        for (y in 0 until limit) {
            if (isRowStatic(prev, curr, y)) {
                lastFixed = y + 1
                mismatchStreak = 0
            } else {
                mismatchStreak++
                if (mismatchStreak > FIXED_ROW_GAP_TOLERANCE) break
            }
        }
        return lastFixed
    }

    private fun detectFixedBottomRows(prev: GrayFrame, curr: GrayFrame, maxRows: Int): Int {
        var lastFixedCount = 0
        var mismatchStreak = 0
        val h = prev.height
        val limit = min(maxRows, h - 1)
        for (offset in 0 until limit) {
            val y = h - 1 - offset
            if (isRowStatic(prev, curr, y)) {
                lastFixedCount = offset + 1
                mismatchStreak = 0
            } else {
                mismatchStreak++
                if (mismatchStreak > FIXED_ROW_GAP_TOLERANCE) break
            }
        }
        return lastFixedCount
    }

    private fun isRowStatic(prev: GrayFrame, curr: GrayFrame, y: Int): Boolean {
        val w = prev.width
        val base = y * w
        var matched = 0
        for (x in 0 until w) {
            val p = prev.luma[base + x].toInt() and 0xFF
            val c = curr.luma[base + x].toInt() and 0xFF
            if (abs(p - c) <= FIXED_PIXEL_TOLERANCE) {
                matched++
            }
        }
        return matched.toFloat() / w.toFloat() >= FIXED_ROW_MATCH_FRACTION
    }

    private fun isRegionMostlyStatic(prev: GrayFrame, curr: GrayFrame, startY: Int, endY: Int): Boolean {
        if (endY <= startY) return true
        val (meanDiff, changedFrac) = measureRegionDifference(prev, curr, startY, endY)
        return meanDiff <= 8.0f && changedFrac <= 0.12f
    }

    private fun measureRegionDifference(
        prev: GrayFrame,
        curr: GrayFrame,
        startY: Int,
        endY: Int
    ): Pair<Float, Float> {
        val w = prev.width
        val safeStart = startY.coerceIn(0, prev.height)
        val safeEnd = endY.coerceIn(safeStart, prev.height)
        if (safeEnd <= safeStart) return 0f to 0f

        var diffSum = 0L
        var changed = 0L
        var total = 0L
        val rowStep = if (safeEnd - safeStart > 300) 2 else 1
        var y = safeStart
        while (y < safeEnd) {
            val base = y * w
            for (x in 0 until w) {
                val d = abs((prev.luma[base + x].toInt() and 0xFF) - (curr.luma[base + x].toInt() and 0xFF))
                diffSum += d
                if (d > CHANGED_PIXEL_DELTA) changed++
                total++
            }
            y += rowStep
        }
        if (total == 0L) return 0f to 0f
        return (diffSum.toFloat() / total.toFloat()) to (changed.toFloat() / total.toFloat())
    }

    private fun computeRowEnergy(frame: GrayFrame): FloatArray {
        val w = frame.width
        val h = frame.height
        val energy = FloatArray(h)
        if (w < 2) return energy
        for (y in 0 until h) {
            val base = y * w
            var gradSum = 0
            var prevVal = frame.luma[base].toInt() and 0xFF
            for (x in 1 until w) {
                val v = frame.luma[base + x].toInt() and 0xFF
                gradSum += abs(v - prevVal)
                prevVal = v
            }
            energy[y] = gradSum.toFloat() / (w - 1).toFloat()
        }
        return energy
    }

    private data class ShiftEval(
        val score: Float,
        val mae: Float,
        val matchRatio: Float
    )

    private fun evaluateShift(
        prev: GrayFrame,
        curr: GrayFrame,
        prevEnergy: FloatArray,
        currEnergy: FloatArray,
        contentTop: Int,
        contentBottom: Int,
        shift: Int,
        rowStride: Int
    ): ShiftEval {
        val w = prev.width
        val overlapH = (contentBottom - contentTop) - shift
        if (overlapH < 16) return ShiftEval(999f, 255f, 0f)

        // Evaluate across the entire overlap (capped at 48% of content height anchored at the seam
        // so both rich textures and whitespace rows contribute faithfully without excessive cost).
        val windowH = min(overlapH, max(64, ((contentBottom - contentTop) * 0.48f).roundToInt()))
        val prevStartY = contentBottom - windowH
        val currStartY = prevStartY - shift
        if (currStartY < contentTop) return ShiftEval(999f, 255f, 0f)

        var weightedDiffSum = 0.0
        var weightSum = 0.0
        var rawDiffSum = 0L
        var matchedPixels = 0L
        var totalPixels = 0L
        var texturedRows = 0
        var sampledRows = 0

        var r = 0
        while (r < windowH) {
            val py = prevStartY + r
            val cy = currStartY + r
            val rowEnergy = max(prevEnergy[py], currEnergy[cy])
            // Give textured rows (text, bubbles, dividers, avatars) 3.5x weight over flat background
            val weight = if (rowEnergy > 2.2f) {
                texturedRows++
                1.0 + min(3.5, rowEnergy * 0.35)
            } else {
                0.35
            }

            val pBase = py * w
            val cBase = cy * w
            var rowAbsSum = 0
            for (x in 0 until w) {
                val d = abs((prev.luma[pBase + x].toInt() and 0xFF) - (curr.luma[cBase + x].toInt() and 0xFF))
                rowAbsSum += d
                if (d <= MATCH_PIXEL_TOLERANCE) matchedPixels++
            }
            val rowMean = rowAbsSum.toDouble() / w.toDouble()
            weightedDiffSum += rowMean * weight
            weightSum += weight
            rawDiffSum += rowAbsSum
            totalPixels += w
            sampledRows++
            r += rowStride
        }

        if (totalPixels == 0L || weightSum <= 0.0) return ShiftEval(999f, 255f, 0f)
        val weightedMae = (weightedDiffSum / weightSum).toFloat()
        val rawMae = (rawDiffSum.toFloat() / totalPixels.toFloat())
        val matchRatio = matchedPixels.toFloat() / totalPixels.toFloat()

        // Slight penalty if the candidate overlap contains almost zero textured rows (pure solid band)
        val textureFraction = texturedRows.toFloat() / max(1, sampledRows).toFloat()
        val flatPenalty = if (textureFraction < 0.06f) 6.5f else 0f
        val combinedMae = max(weightedMae, rawMae)
        val score = weightedMae + flatPenalty + (1f - matchRatio) * 18f
        return ShiftEval(score = score, mae = combinedMae, matchRatio = matchRatio)
    }
}
