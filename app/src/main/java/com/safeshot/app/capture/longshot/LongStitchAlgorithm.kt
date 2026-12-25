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
        val matchRatio: Float,
        val seamRowInPrev: Int = -1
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
    private const val MIN_ALLOWED_MATCH_RATIO = 0.85f
    private const val MATCH_PIXEL_TOLERANCE = 18
    private const val MIN_TEXTURED_INLIER_RATIO = 0.65f
    private const val MIN_CONTIGUOUS_CLEAN_FRACTION = 0.42f
    private const val MAX_OUTLIER_TRIM_FRACTION = 0.25f

    /**
     * Quick check whether `curr` still shows essentially the same viewport as `prev`
     * (ignoring status bar clock jitter and bottom navigation/toast edges).
     */
    fun isSameViewport(prev: GrayFrame, curr: GrayFrame): Boolean {
        if (prev.width != curr.width || prev.height != curr.height || prev.height < 32) {
            return false
        }
        val top = (prev.height * 0.12f).roundToInt()
        val bottom = (prev.height * 0.88f).roundToInt().coerceAtLeast(top + 1)
        val (meanDiff, changedFrac) = measureRegionDifference(prev, curr, top, bottom)
        return meanDiff <= 6.0f && changedFrac <= 0.08f
    }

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

        // Precompute per-row horizontal texture energy and row mean luminance to locate exact
        // 1-row shift candidates and prevent uniform solid-background bands from false-matching.
        val prevRowEnergy = computeRowEnergy(prev)
        val currRowEnergy = computeRowEnergy(curr)
        val prevRowMean = computeRowMean(prev)
        val currRowMean = computeRowMean(curr)

        val minShift = max(8, (contentH * 0.04f).roundToInt())
        val maxShift = (contentH * 0.86f).roundToInt().coerceAtLeast(minShift + 1)
        val coarseStep = if (contentH >= 400) 4 else 2

        data class Candidate(
            val shift: Int,
            val eval: ShiftEval
        )

        val topCandidates = ArrayList<Candidate>(6)

        fun recordCandidate(c: Candidate) {
            if (topCandidates.size < 4) {
                topCandidates.add(c)
                topCandidates.sortBy { it.eval.score }
            } else if (c.eval.score < topCandidates.last().eval.score) {
                topCandidates[topCandidates.lastIndex] = c
                topCandidates.sortBy { it.eval.score }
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
                rowStride = 3,
                xStride = 2
            )
            recordCandidate(Candidate(s, eval))
            s += coarseStep
        }

        val top1DShifts = findTop1DCandidates(
            prevMean = prevRowMean,
            currMean = currRowMean,
            prevEnergy = prevRowEnergy,
            currEnergy = currRowEnergy,
            contentTop = contentTop,
            contentBottom = contentBottom,
            minShift = minShift,
            maxShift = maxShift,
            limit = 8
        )

        // Fine 1-row refinement around both 2D coarse candidates and 1D step-1 signature candidates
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
                    rowStride = 1,
                    xStride = 1
                )
                val c = Candidate(candShift, eval)
                if (best == null || c.eval.score < best.eval.score) {
                    best = c
                }
            }
        }
        for (shift1D in top1DShifts) {
            val lo = max(minShift, shift1D - 1)
            val hi = min(maxShift, shift1D + 1)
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
                    rowStride = 1,
                    xStride = 1
                )
                val c = Candidate(candShift, eval)
                if (best == null || c.eval.score < best.eval.score) {
                    best = c
                }
            }
        }

        val winner = best ?: return StitchDecision.Mismatch(255f, 0f, "No valid overlap candidate")
        val winnerEval = winner.eval

        // Guard against tiny jitter shifts when the screen barely moved at the bottom
        if (winner.shift <= max(10, (contentH * 0.045f).roundToInt()) && contentMeanDiff < 6.0f) {
            return StitchDecision.ReachedBottom(
                fixedTopRows = fixedTop,
                fixedBottomRows = fixedBottom,
                contentDiff = contentMeanDiff
            )
        }

        if (winnerEval.mae > MAX_ALLOWED_MAE ||
            winnerEval.matchRatio < MIN_ALLOWED_MATCH_RATIO ||
            (winnerEval.totalTexturedRows >= 8 && winnerEval.texturedInlierRatio < MIN_TEXTURED_INLIER_RATIO) ||
            winnerEval.contiguousCleanFraction < MIN_CONTIGUOUS_CLEAN_FRACTION
        ) {
            return StitchDecision.Mismatch(
                bestMae = winnerEval.mae,
                bestMatchRatio = winnerEval.matchRatio,
                reason = "Overlap error too high (mae=${"%.1f".format(winnerEval.mae)}, match=${"%.2f".format(winnerEval.matchRatio)}, tex=${"%.2f".format(winnerEval.texturedInlierRatio)}, clean=${"%.2f".format(winnerEval.contiguousCleanFraction)})"
            )
        }

        val seamRow = findOptimalSeamRowInPrev(
            prev = prev,
            curr = curr,
            contentTop = contentTop,
            contentBottom = contentBottom,
            shift = winner.shift
        )

        return StitchDecision.Aligned(
            fixedTopRows = fixedTop,
            fixedBottomRows = fixedBottom,
            shiftRows = winner.shift,
            mae = winnerEval.mae,
            matchRatio = winnerEval.matchRatio,
            seamRowInPrev = seamRow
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

    private fun computeRowMean(frame: GrayFrame): FloatArray {
        val w = frame.width
        val h = frame.height
        val mean = FloatArray(h)
        if (w <= 0) return mean
        for (y in 0 until h) {
            val base = y * w
            var sum = 0
            for (x in 0 until w) {
                sum += frame.luma[base + x].toInt() and 0xFF
            }
            mean[y] = sum.toFloat() / w.toFloat()
        }
        return mean
    }

    /**
     * Step-1 trimmed 1D row-profile search (`rowMean` + `rowEnergy`) so exact 1-row alignments
     * on razor-sharp thin text lines are never skipped by `coarseStep`.
     */
    private fun findTop1DCandidates(
        prevMean: FloatArray,
        currMean: FloatArray,
        prevEnergy: FloatArray,
        currEnergy: FloatArray,
        contentTop: Int,
        contentBottom: Int,
        minShift: Int,
        maxShift: Int,
        limit: Int
    ): List<Int> {
        data class Cand1D(val shift: Int, val score: Float)
        val best = ArrayList<Cand1D>(limit + 1)
        val maxRows = (contentBottom - contentTop).coerceAtLeast(1)
        val rowDiffs = FloatArray(maxRows)

        for (shift in minShift..maxShift) {
            val prevOverlapTop = contentTop + shift
            val overlapH = contentBottom - prevOverlapTop
            if (overlapH < 16) continue

            var textured = 0
            for (r in 0 until overlapH) {
                val py = prevOverlapTop + r
                val cy = contentTop + r
                val ePrev = prevEnergy[py]
                val eCurr = currEnergy[cy]
                if (max(ePrev, eCurr) > 2.2f) textured++
                rowDiffs[r] = abs(prevMean[py] - currMean[cy]) + 0.5f * abs(ePrev - eCurr)
            }
            rowDiffs.sort(0, overlapH)
            val trim = if (overlapH >= 16) (overlapH * MAX_OUTLIER_TRIM_FRACTION).toInt().coerceAtMost(overlapH / 4) else 0
            val keep = (overlapH - trim).coerceAtLeast(1)
            var sum = 0f
            for (i in 0 until keep) sum += rowDiffs[i]
            val texPenalty = if (textured.toFloat() / overlapH.toFloat() < 0.06f) 6.5f else 0f
            val score = (sum / keep.toFloat()) + texPenalty

            if (best.size < limit) {
                best.add(Cand1D(shift, score))
                best.sortBy { it.score }
            } else if (score < best.last().score) {
                best[best.lastIndex] = Cand1D(shift, score)
                best.sortBy { it.score }
            }
        }
        return best.map { it.shift }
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
        val matchRatio: Float,
        val totalTexturedRows: Int,
        val texturedInlierRatio: Float,
        val contiguousCleanFraction: Float
    )

    private fun evaluateShift(
        prev: GrayFrame,
        curr: GrayFrame,
        prevEnergy: FloatArray,
        currEnergy: FloatArray,
        contentTop: Int,
        contentBottom: Int,
        shift: Int,
        rowStride: Int,
        xStride: Int
    ): ShiftEval {
        val w = prev.width
        val prevOverlapTop = contentTop + shift
        val overlapH = contentBottom - prevOverlapTop
        if (overlapH < 16) return ShiftEval(999f, 255f, 0f, 0, 0f, 0f)

        val maxSampled = (overlapH + rowStride - 1) / rowStride
        val rowMeanDiffs = FloatArray(maxSampled)
        val rowMatchFracs = FloatArray(maxSampled)
        val rowWeights = FloatArray(maxSampled)
        val rowIsTextured = BooleanArray(maxSampled)
        val rowInlierTextured = BooleanArray(maxSampled)
        val rowIsClean = BooleanArray(maxSampled)

        val colSamples = ((w + xStride - 1) / xStride).coerceAtLeast(1)
        var sampledRows = 0
        var totalTexturedRows = 0

        var r = 0
        while (r < overlapH) {
            val py = prevOverlapTop + r
            val cy = contentTop + r
            val rowEnergy = max(prevEnergy[py], currEnergy[cy])
            val isTextured = rowEnergy > 2.2f
            val weight = if (isTextured) {
                1.0f + min(3.5f, rowEnergy * 0.35f)
            } else {
                0.35f
            }

            val pBase = py * w
            val cBase = cy * w
            var rowAbsSum = 0
            var rowMatchedPixels = 0
            var x = 0
            while (x < w) {
                val d = abs((prev.luma[pBase + x].toInt() and 0xFF) - (curr.luma[cBase + x].toInt() and 0xFF))
                rowAbsSum += d
                if (d <= MATCH_PIXEL_TOLERANCE) rowMatchedPixels++
                x += xStride
            }

            val rowMean = rowAbsSum.toFloat() / colSamples.toFloat()
            val rowMatchFrac = rowMatchedPixels.toFloat() / colSamples.toFloat()
            var isInlierTex = false
            if (isTextured) {
                totalTexturedRows++
                if (rowMean <= 18.0f && rowMatchFrac >= 0.78f) {
                    isInlierTex = true
                }
            }

            rowMeanDiffs[sampledRows] = rowMean
            rowMatchFracs[sampledRows] = rowMatchFrac
            rowWeights[sampledRows] = weight
            rowIsTextured[sampledRows] = isTextured
            rowInlierTextured[sampledRows] = isInlierTex
            rowIsClean[sampledRows] = rowMean <= 12.0f && rowMatchFrac >= 0.85f
            sampledRows++
            r += rowStride
        }

        if (sampledRows == 0) return ShiftEval(999f, 255f, 0f, 0, 0f, 0f)

        // Longest contiguous clean run (bridging minor 1-row coarse / 2-row fine aliasing glitches)
        val maxGap = if (rowStride > 1) 1 else 2
        var longestCleanRun = 0
        var currentRun = 0
        var pendingGap = 0
        for (i in 0 until sampledRows) {
            if (rowIsClean[i]) {
                currentRun = if (currentRun > 0) currentRun + pendingGap + 1 else 1
                pendingGap = 0
                if (currentRun > longestCleanRun) longestCleanRun = currentRun
            } else if (currentRun > 0) {
                pendingGap++
                if (pendingGap > maxGap) {
                    currentRun = 0
                    pendingGap = 0
                }
            }
        }
        val contiguousCleanFraction = longestCleanRun.toFloat() / sampledRows.toFloat()

        // Trimmed-row evaluation: sort sampled row indices by rowMeanDiff ascending and drop
        // up to 25% worst outlier rows (e.g., disappearing bottom Follow bar or floating back icon).
        val order = IntArray(sampledRows) { it }
        val trimCount = if (sampledRows >= 16) {
            (sampledRows * MAX_OUTLIER_TRIM_FRACTION).toInt().coerceAtMost(sampledRows / 4)
        } else {
            0
        }
        val keepCount = (sampledRows - trimCount).coerceAtLeast(1)
        if (trimCount > 0) {
            sortIndicesByKey(order, 0, sampledRows - 1, rowMeanDiffs)
        }

        var trimmedWeightedDiffSum = 0.0
        var trimmedWeightSum = 0.0
        var trimmedRawDiffSum = 0.0
        var trimmedMatchSum = 0.0
        var keptTotalTexturedRows = 0
        var keptMatchedTexturedRows = 0

        for (k in 0 until keepCount) {
            val idx = order[k]
            val meanDiff = rowMeanDiffs[idx].toDouble()
            val weight = rowWeights[idx].toDouble()
            trimmedWeightedDiffSum += meanDiff * weight
            trimmedWeightSum += weight
            trimmedRawDiffSum += meanDiff
            trimmedMatchSum += rowMatchFracs[idx].toDouble()
            if (rowIsTextured[idx]) keptTotalTexturedRows++
            if (rowInlierTextured[idx]) keptMatchedTexturedRows++
        }

        if (trimmedWeightSum <= 0.0) return ShiftEval(999f, 255f, 0f, 0, 0f, 0f)
        val trimmedWeightedMae = (trimmedWeightedDiffSum / trimmedWeightSum).toFloat()
        val trimmedRawMae = (trimmedRawDiffSum / keepCount.toDouble()).toFloat()
        val trimmedMatchRatio = (trimmedMatchSum / keepCount.toDouble()).toFloat()

        val inlierTexturedFraction = keptMatchedTexturedRows.toFloat() / keepCount.toFloat()
        val minKeptTextured = min(6, totalTexturedRows / 2)
        val texturedInlierRatio = when {
            totalTexturedRows < 8 -> 1f
            keptTotalTexturedRows < minKeptTextured -> 0f
            else -> keptMatchedTexturedRows.toFloat() / keptTotalTexturedRows.toFloat()
        }

        val combinedMae = max(trimmedWeightedMae, trimmedRawMae)
        val texturePenalty = if (inlierTexturedFraction < 0.06f) 6.5f else 0f
        val texturedMismatchPenalty = if (totalTexturedRows >= 8 && texturedInlierRatio < MIN_TEXTURED_INLIER_RATIO) {
            (MIN_TEXTURED_INLIER_RATIO - texturedInlierRatio) * 45f
        } else {
            0f
        }
        val score = trimmedWeightedMae + texturePenalty + texturedMismatchPenalty + (1f - trimmedMatchRatio) * 18f
        return ShiftEval(
            score = score,
            mae = combinedMae,
            matchRatio = trimmedMatchRatio,
            totalTexturedRows = totalTexturedRows,
            texturedInlierRatio = texturedInlierRatio,
            contiguousCleanFraction = contiguousCleanFraction
        )
    }

    private fun sortIndicesByKey(indices: IntArray, lo: Int, hi: Int, keys: FloatArray) {
        if (lo >= hi) return
        val pivot = keys[indices[(lo + hi) ushr 1]]
        var i = lo
        var j = hi
        while (i <= j) {
            while (keys[indices[i]] < pivot) i++
            while (keys[indices[j]] > pivot) j--
            if (i <= j) {
                val tmp = indices[i]
                indices[i] = indices[j]
                indices[j] = tmp
                i++
                j--
            }
        }
        if (lo < j) sortIndicesByKey(indices, lo, j, keys)
        if (i < hi) sortIndicesByKey(indices, i, hi, keys)
    }

    /**
     * Selects the optimal seam row in `prev` within `[contentTop + shift, contentBottom]`.
     * If `prev`'s bottom 30% contains a disappearing overlay / floating card cluster, places the
     * seam cleanly above that occlusion using the lowest clean run so the next frame's unoccluded
     * content overwrites it.
     */
    private fun findOptimalSeamRowInPrev(
        prev: GrayFrame,
        curr: GrayFrame,
        contentTop: Int,
        contentBottom: Int,
        shift: Int
    ): Int {
        val prevOverlapTop = contentTop + shift
        val overlapH = contentBottom - prevOverlapTop
        if (overlapH < 16) return contentBottom

        val w = prev.width
        val rowMeanDiffs = FloatArray(overlapH)
        val isClean = BooleanArray(overlapH)

        for (r in 0 until overlapH) {
            val py = prevOverlapTop + r
            val cy = contentTop + r
            val pBase = py * w
            val cBase = cy * w
            var rowAbsSum = 0
            var matched = 0
            for (x in 0 until w) {
                val d = abs((prev.luma[pBase + x].toInt() and 0xFF) - (curr.luma[cBase + x].toInt() and 0xFF))
                rowAbsSum += d
                if (d <= MATCH_PIXEL_TOLERANCE) matched++
            }
            val meanDiff = rowAbsSum.toFloat() / w.toFloat()
            val matchFrac = matched.toFloat() / w.toFloat()
            rowMeanDiffs[r] = meanDiff
            isClean[r] = meanDiff <= 10.0f && matchFrac >= 0.88f
        }

        val zoneTop = max(prevOverlapTop, contentBottom - (prev.height * 0.30f).roundToInt())
        val zoneStartIdx = (zoneTop - prevOverlapTop).coerceIn(0, overlapH)

        var highestBottomBadIdx = -1
        for (idx in zoneStartIdx until overlapH) {
            if (isClean[idx]) continue

            var consecBad = 0
            var j = idx
            while (j < overlapH && !isClean[j] && consecBad < 4) {
                consecBad++
                j++
            }
            if (consecBad >= 4) {
                highestBottomBadIdx = idx
                break
            }

            val winEnd = min(overlapH, idx + 12)
            val winLen = winEnd - idx
            if (winLen >= 4) {
                var badInWin = 0
                for (k in idx until winEnd) {
                    if (!isClean[k]) badInWin++
                }
                if (badInWin * 4 > winLen) {
                    highestBottomBadIdx = idx
                    break
                }
            }
        }

        if (highestBottomBadIdx < 0) {
            return contentBottom
        }

        val highestBottomBadRow = prevOverlapTop + highestBottomBadIdx
        val requiredRun = min(6, max(2, overlapH / 6))
        val scanStartIdx = min(overlapH - 1, highestBottomBadIdx - 1)
        var consecClean = 0
        var runEndIdx = -1

        for (idx in scanStartIdx downTo 0) {
            if (isClean[idx]) {
                if (consecClean == 0) runEndIdx = idx
                consecClean++
                if (consecClean >= requiredRun) {
                    val runEndRow = prevOverlapTop + runEndIdx + 1
                    return (runEndRow - 2).coerceIn(prevOverlapTop + 1, contentBottom)
                }
            } else {
                consecClean = 0
                runEndIdx = -1
            }
        }

        val fallbackMaxIdx = min(overlapH - 1, highestBottomBadIdx)
        if (fallbackMaxIdx >= 2) {
            var bestIdx = fallbackMaxIdx
            var bestAvg = Float.MAX_VALUE
            for (idx in 2..fallbackMaxIdx) {
                val lo = max(0, idx - 4)
                var sum = 0f
                for (k in lo..idx) {
                    sum += rowMeanDiffs[k]
                }
                val avg = sum / (idx - lo + 1).toFloat()
                if (avg < bestAvg) {
                    bestAvg = avg
                    bestIdx = idx
                }
            }
            return (prevOverlapTop + bestIdx).coerceIn(prevOverlapTop + 1, contentBottom)
        }

        return highestBottomBadRow.coerceIn(prevOverlapTop + 1, contentBottom)
    }
}
