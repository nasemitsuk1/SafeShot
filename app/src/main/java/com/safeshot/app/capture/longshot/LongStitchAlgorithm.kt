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

data class StitchDiagnostics(
    val fixedTopRows: Int = 0,
    val fixedBottomRows: Int = 0,
    val shiftRows: Int = 0,
    val fineDeltaPx: Int = 0,
    val mae: Float = 0f,
    val matchRatio: Float = 0f,
    val texturedInlierRatio: Float = 0f,
    val totalTexturedRows: Int = 0,
    val contiguousCleanFraction: Float = 0f,
    val zeroShiftMae: Float = Float.NaN,
    val searchMs: Long = 0L,
    val usedZnccFallback: Boolean = false
)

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
        val seamRowInPrev: Int = -1,
        val diagnostics: StitchDiagnostics? = null
    ) : StitchDecision()

    data class ReachedBottom(
        val fixedTopRows: Int,
        val fixedBottomRows: Int,
        val contentDiff: Float,
        val diagnostics: StitchDiagnostics? = null
    ) : StitchDecision()

    data class Mismatch(
        val bestMae: Float,
        val bestMatchRatio: Float,
        val reason: String,
        val diagnostics: StitchDiagnostics? = null
    ) : StitchDecision()
}

object LongStitchAlgorithm {
    private const val MAX_FIXED_CHROME_RATIO = 0.36f
    private const val FIXED_PIXEL_TOLERANCE = 7
    private const val FIXED_ROW_MATCH_FRACTION = 0.90f
    private const val FIXED_ROW_GAP_TOLERANCE = 3
    private const val TOP_BADGE_BRIDGE_MAX_GAP = 14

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
        if (meanDiff <= 2.5f && changedFrac <= 0.015f) {
            return true
        }
        if (meanDiff > 6.0f || changedFrac > 0.08f) {
            return false
        }
        val prevMean = computeRowMean(prev)
        val currMean = computeRowMean(curr)
        val prevDx = computeRowDxEnergy(prev)
        val currDx = computeRowDxEnergy(curr)
        val prevBg = estimateMiddleBgLuma(prev, prevMean, prevDx)
        val currBg = estimateMiddleBgLuma(curr, currMean, currDx)
        val prevDy = computeRowDyEnergy(prev, prevMean, prevDx, prevBg)
        val currDy = computeRowDyEnergy(curr, currMean, currDx, currBg)
        var texturedRows = 0
        var matchedTextured = 0
        val w = prev.width
        for (y in top until bottom) {
            val energy = max(
                max(prevDx[y], prevDy[y] * 0.9f),
                max(currDx[y], currDy[y] * 0.9f)
            )
            if (energy <= 2.2f) continue
            texturedRows++
            val base = y * w
            var diffSum = 0
            for (x in 0 until w) {
                diffSum += abs((prev.luma[base + x].toInt() and 0xFF) - (curr.luma[base + x].toInt() and 0xFF))
            }
            if (diffSum.toFloat() / w.toFloat() <= 12.0f) {
                matchedTextured++
            }
        }
        return texturedRows < 4 || (matchedTextured.toFloat() / texturedRows.toFloat()) >= 0.75f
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
        val startNs = System.nanoTime()
        fun elapsedMs(): Long = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)

        if (prev.width != curr.width || prev.height != curr.height) {
            return StitchDecision.Mismatch(255f, 0f, "Frame dimensions changed")
        }
        val w = prev.width
        val h = prev.height
        if (h < 32 || w < 16) {
            return StitchDecision.Mismatch(255f, 0f, "Frame too small for alignment")
        }

        val prevRowMean = computeRowMean(prev)
        val currRowMean = computeRowMean(curr)
        val prevDx = computeRowDxEnergy(prev)
        val currDx = computeRowDxEnergy(curr)
        val prevMiddleBg = estimateMiddleBgLuma(prev, prevRowMean, prevDx)
        val currMiddleBg = estimateMiddleBgLuma(curr, currRowMean, currDx)
        val prevDy = computeRowDyEnergy(prev, prevRowMean, prevDx, prevMiddleBg)
        val currDy = computeRowDyEnergy(curr, currRowMean, currDx, currMiddleBg)
        val prevRowEnergy = combineRowEnergy(prevDx, prevDy)
        val currRowEnergy = combineRowEnergy(currDx, currDy)

        val prevSmooth = smoothVertical3Tap(prev)
        val currSmooth = smoothVertical3Tap(curr)
        val prevSmoothMean = computeRowMean(prevSmooth)
        val currSmoothMean = computeRowMean(currSmooth)
        val prevSmoothDx = computeRowDxEnergy(prevSmooth)
        val currSmoothDx = computeRowDxEnergy(currSmooth)
        val prevSmoothDy = computeRowDyEnergy(prevSmooth, prevSmoothMean, prevSmoothDx, prevMiddleBg)
        val currSmoothDy = computeRowDyEnergy(currSmooth, currSmoothMean, currSmoothDx, currMiddleBg)
        val prevSmoothEnergy = combineRowEnergy(prevSmoothDx, prevSmoothDy)
        val currSmoothEnergy = combineRowEnergy(currSmoothDx, currSmoothDy)

        val maxChrome = (h * MAX_FIXED_CHROME_RATIO).roundToInt()

        var fixedTop = detectFixedTopRows(
            prev = prev,
            curr = curr,
            maxRows = maxChrome,
            prevMean = prevRowMean,
            prevDx = prevDx,
            currDx = currDx,
            prevDy = prevDy,
            currDy = currDy,
            prevEnergy = prevRowEnergy,
            currEnergy = currRowEnergy,
            middleBgLuma = prevMiddleBg
        )
        var fixedBottom = detectFixedBottomRows(
            prev = prev,
            curr = curr,
            maxRows = maxChrome,
            prevMean = prevRowMean,
            prevDx = prevDx,
            currDx = currDx,
            prevDy = prevDy,
            currDy = currDy,
            prevEnergy = prevRowEnergy,
            currEnergy = currRowEnergy,
            middleBgLuma = prevMiddleBg
        )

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
            return StitchDecision.ReachedBottom(
                fixedTopRows = fixedTop,
                fixedBottomRows = fixedBottom,
                contentDiff = 0f,
                diagnostics = StitchDiagnostics(
                    fixedTopRows = fixedTop,
                    fixedBottomRows = fixedBottom,
                    searchMs = elapsedMs()
                )
            )
        }

        val (contentMeanDiff, changedFrac) = measureRegionDifference(prev, curr, contentTop, contentBottom)
        val zeroEval = evaluateShift(
            rawPrev = prev,
            rawCurr = curr,
            smoothPrev = prevSmooth,
            smoothCurr = currSmooth,
            prevEnergy = prevRowEnergy,
            currEnergy = currRowEnergy,
            contentTop = contentTop,
            contentBottom = contentBottom,
            contentH = contentH,
            shift = 0,
            rowStride = 1,
            xStride = 1
        )

        if (contentMeanDiff <= BOTTOM_MEAN_DIFF_THRESHOLD &&
            changedFrac <= BOTTOM_CHANGED_PIXEL_RATIO &&
            (zeroEval.totalTexturedRows < 4 || zeroEval.texturedInlierRatio >= 0.80f)
        ) {
            return StitchDecision.ReachedBottom(
                fixedTopRows = fixedTop,
                fixedBottomRows = fixedBottom,
                contentDiff = contentMeanDiff,
                diagnostics = buildDiagnostics(
                    fixedTop = fixedTop,
                    fixedBottom = fixedBottom,
                    shift = 0,
                    eval = zeroEval,
                    zeroShiftMae = zeroEval.mae,
                    searchMs = elapsedMs()
                )
            )
        }

        val searchResult = searchBestCandidate(
            rawPrev = prev,
            rawCurr = curr,
            smoothPrev = prevSmooth,
            smoothCurr = currSmooth,
            prevEnergy = prevRowEnergy,
            currEnergy = currRowEnergy,
            prevSmoothEnergy = prevSmoothEnergy,
            currSmoothEnergy = currSmoothEnergy,
            prevSmoothMean = prevSmoothMean,
            currSmoothMean = currSmoothMean,
            prevSmoothDy = prevSmoothDy,
            currSmoothDy = currSmoothDy,
            contentTop = contentTop,
            contentBottom = contentBottom
        )

        val winner = searchResult.best
        if (winner == null) {
            if (isStationaryZeroMatch(zeroEval)) {
                return StitchDecision.ReachedBottom(
                    fixedTopRows = fixedTop,
                    fixedBottomRows = fixedBottom,
                    contentDiff = contentMeanDiff,
                    diagnostics = buildDiagnostics(
                        fixedTop = fixedTop,
                        fixedBottom = fixedBottom,
                        shift = 0,
                        eval = zeroEval,
                        zeroShiftMae = zeroEval.mae,
                        searchMs = elapsedMs()
                    )
                )
            }
            return StitchDecision.Mismatch(
                bestMae = 255f,
                bestMatchRatio = 0f,
                reason = "No valid overlap candidate",
                diagnostics = StitchDiagnostics(
                    fixedTopRows = fixedTop,
                    fixedBottomRows = fixedBottom,
                    zeroShiftMae = zeroEval.mae,
                    searchMs = elapsedMs()
                )
            )
        }
        val winnerEval = winner.eval

        // Guard against tiny jitter shifts when the screen barely moved at the bottom,
        // without swallowing genuine small scrolls on sparse-text screens.
        val smallShiftThreshold = max(10, (contentH * 0.045f).roundToInt())
        if (winner.shift <= smallShiftThreshold &&
            (contentMeanDiff < 3.5f ||
                (isStationaryZeroMatch(zeroEval) && zeroEval.score <= winnerEval.score + 1.5f))
        ) {
            return StitchDecision.ReachedBottom(
                fixedTopRows = fixedTop,
                fixedBottomRows = fixedBottom,
                contentDiff = contentMeanDiff,
                diagnostics = buildDiagnostics(
                    fixedTop = fixedTop,
                    fixedBottom = fixedBottom,
                    shift = winner.shift,
                    eval = winnerEval,
                    zeroShiftMae = zeroEval.mae,
                    searchMs = elapsedMs()
                )
            )
        }

        if (isAcceptedEval(winnerEval)) {
            if (isStationaryZeroMatch(zeroEval) && zeroEval.score + 2.0f < winnerEval.score) {
                return StitchDecision.ReachedBottom(
                    fixedTopRows = fixedTop,
                    fixedBottomRows = fixedBottom,
                    contentDiff = contentMeanDiff,
                    diagnostics = buildDiagnostics(
                        fixedTop = fixedTop,
                        fixedBottom = fixedBottom,
                        shift = 0,
                        eval = zeroEval,
                        zeroShiftMae = zeroEval.mae,
                        searchMs = elapsedMs()
                    )
                )
            }
            val seamRow = findOptimalSeamRowInPrev(
                prev = prevSmooth,
                curr = currSmooth,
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
                seamRowInPrev = seamRow,
                diagnostics = buildDiagnostics(
                    fixedTop = fixedTop,
                    fixedBottom = fixedBottom,
                    shift = winner.shift,
                    eval = winnerEval,
                    zeroShiftMae = zeroEval.mae,
                    searchMs = elapsedMs()
                )
            )
        }

        // Fallback 1: stationary screen with animated banner / overscroll edge glow
        if (isStationaryZeroMatch(zeroEval)) {
            return StitchDecision.ReachedBottom(
                fixedTopRows = fixedTop,
                fixedBottomRows = fixedBottom,
                contentDiff = contentMeanDiff,
                diagnostics = buildDiagnostics(
                    fixedTop = fixedTop,
                    fixedBottom = fixedBottom,
                    shift = 0,
                    eval = zeroEval,
                    zeroShiftMae = zeroEval.mae,
                    searchMs = elapsedMs()
                )
            )
        }

        // Fallback 2: global brightness / gamma shift via mean-centered + ZNCC alignment
        val znccWinner = tryZnccBrightnessFallback(
            prev = prev,
            curr = curr,
            prevEnergy = prevRowEnergy,
            currEnergy = currRowEnergy,
            prevMean = prevRowMean,
            currMean = currRowMean,
            prevDy = prevDy,
            currDy = currDy,
            contentTop = contentTop,
            contentBottom = contentBottom,
            contentH = contentH,
            candidateShifts = searchResult.candidateShifts
        )
        if (znccWinner != null) {
            val seamRow = findOptimalSeamRowInPrev(
                prev = prev,
                curr = curr,
                contentTop = contentTop,
                contentBottom = contentBottom,
                shift = znccWinner.shift
            )
            return StitchDecision.Aligned(
                fixedTopRows = fixedTop,
                fixedBottomRows = fixedBottom,
                shiftRows = znccWinner.shift,
                mae = znccWinner.eval.mae,
                matchRatio = znccWinner.eval.matchRatio,
                seamRowInPrev = seamRow,
                diagnostics = buildDiagnostics(
                    fixedTop = fixedTop,
                    fixedBottom = fixedBottom,
                    shift = znccWinner.shift,
                    eval = znccWinner.eval,
                    zeroShiftMae = zeroEval.mae,
                    searchMs = elapsedMs(),
                    usedZnccFallback = true
                )
            )
        }

        // Fallback 3: collapsing toolbar shrinking top chrome on Frame 1 -> Frame 2
        val collapsedSkipTop = (h * 0.26f).roundToInt()
        if (fixedTop < collapsedSkipTop && contentBottom - collapsedSkipTop >= max(32, (h * 0.26f).roundToInt())) {
            val collapsedSearch = searchBestCandidate(
                rawPrev = prev,
                rawCurr = curr,
                smoothPrev = prevSmooth,
                smoothCurr = currSmooth,
                prevEnergy = prevRowEnergy,
                currEnergy = currRowEnergy,
                prevSmoothEnergy = prevSmoothEnergy,
                currSmoothEnergy = currSmoothEnergy,
                prevSmoothMean = prevSmoothMean,
                currSmoothMean = currSmoothMean,
                prevSmoothDy = prevSmoothDy,
                currSmoothDy = currSmoothDy,
                contentTop = collapsedSkipTop,
                contentBottom = contentBottom
            )
            val collapsedBest = collapsedSearch.best
            if (collapsedBest != null &&
                collapsedBest.eval.mae <= 10.5f &&
                collapsedBest.eval.matchRatio >= 0.88f &&
                collapsedBest.eval.totalTexturedRows >= 8 &&
                collapsedBest.eval.texturedInlierRatio >= 0.72f &&
                collapsedBest.eval.contiguousCleanFraction >= MIN_CONTIGUOUS_CLEAN_FRACTION
            ) {
                val seamRow = findOptimalSeamRowInPrev(
                    prev = prevSmooth,
                    curr = currSmooth,
                    contentTop = collapsedSkipTop,
                    contentBottom = contentBottom,
                    shift = collapsedBest.shift
                )
                return StitchDecision.Aligned(
                    fixedTopRows = collapsedSkipTop,
                    fixedBottomRows = fixedBottom,
                    shiftRows = collapsedBest.shift,
                    mae = collapsedBest.eval.mae,
                    matchRatio = collapsedBest.eval.matchRatio,
                    seamRowInPrev = seamRow,
                    diagnostics = buildDiagnostics(
                        fixedTop = collapsedSkipTop,
                        fixedBottom = fixedBottom,
                        shift = collapsedBest.shift,
                        eval = collapsedBest.eval,
                        zeroShiftMae = zeroEval.mae,
                        searchMs = elapsedMs()
                    )
                )
            }
        }

        return StitchDecision.Mismatch(
            bestMae = winnerEval.mae,
            bestMatchRatio = winnerEval.matchRatio,
            reason = "Overlap error too high (mae=${"%.1f".format(winnerEval.mae)}, match=${"%.2f".format(winnerEval.matchRatio)}, tex=${"%.2f".format(winnerEval.texturedInlierRatio)}, clean=${"%.2f".format(winnerEval.contiguousCleanFraction)})",
            diagnostics = buildDiagnostics(
                fixedTop = fixedTop,
                fixedBottom = fixedBottom,
                shift = winner.shift,
                eval = winnerEval,
                zeroShiftMae = zeroEval.mae,
                searchMs = elapsedMs()
            )
        )
    }

    private data class Candidate(
        val shift: Int,
        val eval: ShiftEval
    )

    private data class SearchResult(
        val best: Candidate?,
        val candidateShifts: List<Int>
    )

    private fun searchBestCandidate(
        rawPrev: GrayFrame,
        rawCurr: GrayFrame,
        smoothPrev: GrayFrame,
        smoothCurr: GrayFrame,
        prevEnergy: FloatArray,
        currEnergy: FloatArray,
        prevSmoothEnergy: FloatArray,
        currSmoothEnergy: FloatArray,
        prevSmoothMean: FloatArray,
        currSmoothMean: FloatArray,
        prevSmoothDy: FloatArray,
        currSmoothDy: FloatArray,
        contentTop: Int,
        contentBottom: Int
    ): SearchResult {
        val contentH = contentBottom - contentTop
        val minShift = max(4, (contentH * 0.02f).roundToInt())
        val minOverlap = max(24, (contentH * 0.07f).roundToInt())
        val maxShift = min((contentH * 0.92f).roundToInt(), contentH - minOverlap).coerceAtLeast(minShift + 1)
        val coarseStep = if (contentH >= 400) 4 else 2

        val topCandidates = ArrayList<Candidate>(10)
        fun recordCandidate(c: Candidate) {
            if (topCandidates.size < 8) {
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
                rawPrev = rawPrev,
                rawCurr = rawCurr,
                smoothPrev = smoothPrev,
                smoothCurr = smoothCurr,
                prevEnergy = prevEnergy,
                currEnergy = currEnergy,
                contentTop = contentTop,
                contentBottom = contentBottom,
                contentH = contentH,
                shift = s,
                rowStride = 3,
                xStride = 2
            )
            recordCandidate(Candidate(s, eval))
            s += coarseStep
        }

        val top1DShifts = findTop1DCandidates(
            prevMean = prevSmoothMean,
            currMean = currSmoothMean,
            prevEnergy = prevSmoothEnergy,
            currEnergy = currSmoothEnergy,
            prevDy = prevSmoothDy,
            currDy = currSmoothDy,
            rawPrevEnergy = prevEnergy,
            rawCurrEnergy = currEnergy,
            contentTop = contentTop,
            contentBottom = contentBottom,
            contentH = contentH,
            minShift = minShift,
            maxShift = maxShift,
            limit = 10
        )

        var best: Candidate? = null
        val visited = HashSet<Int>()
        for (coarse in topCandidates) {
            val lo = max(minShift, coarse.shift - coarseStep - 2)
            val hi = min(maxShift, coarse.shift + coarseStep + 2)
            for (candShift in lo..hi) {
                if (!visited.add(candShift)) continue
                val eval = evaluateShift(
                    rawPrev = rawPrev,
                    rawCurr = rawCurr,
                    smoothPrev = smoothPrev,
                    smoothCurr = smoothCurr,
                    prevEnergy = prevEnergy,
                    currEnergy = currEnergy,
                    contentTop = contentTop,
                    contentBottom = contentBottom,
                    contentH = contentH,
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
            val lo = max(minShift, shift1D - 2)
            val hi = min(maxShift, shift1D + 2)
            for (candShift in lo..hi) {
                if (!visited.add(candShift)) continue
                val eval = evaluateShift(
                    rawPrev = rawPrev,
                    rawCurr = rawCurr,
                    smoothPrev = smoothPrev,
                    smoothCurr = smoothCurr,
                    prevEnergy = prevEnergy,
                    currEnergy = currEnergy,
                    contentTop = contentTop,
                    contentBottom = contentBottom,
                    contentH = contentH,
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

        val uniqueShifts = ArrayList<Int>(topCandidates.size + top1DShifts.size)
        val seen = HashSet<Int>()
        best?.shift?.let { if (seen.add(it)) uniqueShifts.add(it) }
        for (c in topCandidates) if (seen.add(c.shift)) uniqueShifts.add(c.shift)
        for (sh in top1DShifts) if (seen.add(sh)) uniqueShifts.add(sh)

        return SearchResult(best = best, candidateShifts = uniqueShifts)
    }

    private fun isAcceptedEval(eval: ShiftEval): Boolean {
        if (eval.totalTexturedRows == 0) return false
        if (eval.totalTexturedRows < 8) {
            return eval.mae <= 6.5f &&
                eval.matchRatio >= 0.92f &&
                eval.texturedInlierRatio >= 0.99f &&
                eval.contiguousCleanFraction >= MIN_CONTIGUOUS_CLEAN_FRACTION
        }
        return eval.mae <= MAX_ALLOWED_MAE &&
            eval.matchRatio >= MIN_ALLOWED_MATCH_RATIO &&
            eval.texturedInlierRatio >= MIN_TEXTURED_INLIER_RATIO &&
            eval.contiguousCleanFraction >= MIN_CONTIGUOUS_CLEAN_FRACTION
    }

    private fun isStationaryZeroMatch(zeroEval: ShiftEval): Boolean {
        val texOk = zeroEval.totalTexturedRows < 6 || zeroEval.texturedInlierRatio >= 0.82f
        return zeroEval.mae <= 4.5f &&
            zeroEval.matchRatio >= 0.90f &&
            zeroEval.contiguousCleanFraction >= 0.45f &&
            texOk
    }

    private fun buildDiagnostics(
        fixedTop: Int,
        fixedBottom: Int,
        shift: Int,
        eval: ShiftEval,
        zeroShiftMae: Float,
        searchMs: Long,
        usedZnccFallback: Boolean = false
    ): StitchDiagnostics = StitchDiagnostics(
        fixedTopRows = fixedTop,
        fixedBottomRows = fixedBottom,
        shiftRows = shift,
        mae = eval.mae,
        matchRatio = eval.matchRatio,
        texturedInlierRatio = eval.texturedInlierRatio,
        totalTexturedRows = eval.totalTexturedRows,
        contiguousCleanFraction = eval.contiguousCleanFraction,
        zeroShiftMae = zeroShiftMae,
        searchMs = searchMs,
        usedZnccFallback = usedZnccFallback
    )

    private fun estimateMiddleBgLuma(
        frame: GrayFrame,
        rowMean: FloatArray,
        rowDx: FloatArray
    ): Float {
        val h = frame.height
        val lo = (h / 3).coerceIn(0, h - 1)
        val hi = ((2 * h) / 3).coerceIn(lo + 1, h)
        val flatMeans = ArrayList<Float>(hi - lo)
        for (y in lo until hi) {
            if (rowDx[y] <= 1.2f) {
                flatMeans.add(rowMean[y])
            }
        }
        val samples = if (flatMeans.isNotEmpty()) {
            flatMeans
        } else {
            (lo until hi).map { rowMean[it] }
        }
        if (samples.isEmpty()) return 255f
        val sorted = samples.toFloatArray()
        sorted.sort()
        return sorted[sorted.size / 2]
    }

    private fun detectFixedTopRows(
        prev: GrayFrame,
        curr: GrayFrame,
        maxRows: Int,
        prevMean: FloatArray,
        prevDx: FloatArray,
        currDx: FloatArray,
        prevDy: FloatArray,
        currDy: FloatArray,
        prevEnergy: FloatArray,
        currEnergy: FloatArray,
        middleBgLuma: Float
    ): Int {
        var lastFixed = 0
        var lastTexturedChromeRow = -1
        var lastSolidChromeLuma = -1f
        var mismatchStreak = 0
        val h = prev.height
        val limit = min(maxRows, h - 1)
        val badgeBridgeLimit = (h * 0.16f).roundToInt()
        val flatMarginCap = max(8, (h * 0.04f).roundToInt())
        var y = 0
        while (y < limit) {
            if (isRowStatic(prev, curr, y)) {
                val isFlat = prevDx[y] <= 1.2f && currDx[y] <= 1.2f &&
                    prevDy[y] <= 1.2f && currDy[y] <= 1.2f
                if (!isFlat) {
                    if (mismatchStreak == 0 || max(prevEnergy[y], currEnergy[y]) > 1.5f) {
                        lastTexturedChromeRow = y
                        lastSolidChromeLuma = -1f
                        lastFixed = y + 1
                        mismatchStreak = 0
                        y++
                        continue
                    }
                } else {
                    if (lastSolidChromeLuma < 0f) {
                        lastSolidChromeLuma = prevMean[y]
                    } else if (abs(prevMean[y] - lastSolidChromeLuma) >= 5.0f &&
                        abs(prevMean[y] - middleBgLuma) <= 2.0f
                    ) {
                        // Crossed chrome background color boundary into scrollable blank margin
                        break
                    }
                    if (abs(prevMean[y] - middleBgLuma) <= 2.0f &&
                        (y - max(0, lastTexturedChromeRow)) > flatMarginCap
                    ) {
                        break
                    }
                    if (mismatchStreak == 0) {
                        lastFixed = y + 1
                        y++
                        continue
                    }
                }
            }
            mismatchStreak++
            if (mismatchStreak > FIXED_ROW_GAP_TOLERANCE) {
                if (y < badgeBridgeLimit && lastFixed > 0) {
                    val resumedAt = findStaticResumeAfterBadge(
                        prev = prev,
                        curr = curr,
                        startY = y + 1,
                        limit = min(limit, y + TOP_BADGE_BRIDGE_MAX_GAP),
                        prevDx = prevDx,
                        currDx = currDx
                    )
                    if (resumedAt >= 0) {
                        lastTexturedChromeRow = resumedAt
                        lastSolidChromeLuma = -1f
                        lastFixed = resumedAt + 1
                        mismatchStreak = 0
                        y = resumedAt + 1
                        continue
                    }
                }
                break
            }
            y++
        }
        // Trim trailing flat page-background margin after the last textured chrome row
        if (lastTexturedChromeRow >= 0 && lastFixed > lastTexturedChromeRow + 1) {
            var allMatchesPageBg = true
            for (k in (lastTexturedChromeRow + 1) until lastFixed) {
                val flat = prevDx[k] <= 1.2f && currDx[k] <= 1.2f && prevDy[k] <= 1.2f && currDy[k] <= 1.2f
                if (!flat || abs(prevMean[k] - middleBgLuma) > 2.0f) {
                    allMatchesPageBg = false
                    break
                }
            }
            if (allMatchesPageBg) {
                lastFixed = lastTexturedChromeRow + 1
            }
        }
        return lastFixed
    }

    private fun findStaticResumeAfterBadge(
        prev: GrayFrame,
        curr: GrayFrame,
        startY: Int,
        limit: Int,
        prevDx: FloatArray,
        currDx: FloatArray
    ): Int {
        var staticRun = 0
        var texturedStatic = 0
        for (k in startY until limit) {
            if (isRowStatic(prev, curr, k)) {
                staticRun++
                if (max(prevDx[k], currDx[k]) > 2.0f) {
                    texturedStatic++
                }
                if (staticRun >= 6 && texturedStatic >= 4) {
                    return k
                }
            } else {
                staticRun = 0
                texturedStatic = 0
            }
        }
        return -1
    }

    private fun detectFixedBottomRows(
        prev: GrayFrame,
        curr: GrayFrame,
        maxRows: Int,
        prevMean: FloatArray,
        prevDx: FloatArray,
        currDx: FloatArray,
        prevDy: FloatArray,
        currDy: FloatArray,
        prevEnergy: FloatArray,
        currEnergy: FloatArray,
        middleBgLuma: Float
    ): Int {
        var lastFixedCount = 0
        var lastTexturedOffset = -1
        var lastSolidChromeLuma = -1f
        var mismatchStreak = 0
        val h = prev.height
        val limit = min(maxRows, h - 1)
        val flatMarginCap = max(8, (h * 0.04f).roundToInt())
        for (offset in 0 until limit) {
            val y = h - 1 - offset
            if (isRowStatic(prev, curr, y)) {
                val isFlat = prevDx[y] <= 1.2f && currDx[y] <= 1.2f &&
                    prevDy[y] <= 1.2f && currDy[y] <= 1.2f
                if (!isFlat) {
                    if (mismatchStreak == 0 || max(prevEnergy[y], currEnergy[y]) > 1.5f) {
                        lastTexturedOffset = offset
                        lastSolidChromeLuma = -1f
                        lastFixedCount = offset + 1
                        mismatchStreak = 0
                        continue
                    }
                } else {
                    if (lastSolidChromeLuma < 0f) {
                        lastSolidChromeLuma = prevMean[y]
                    } else if (abs(prevMean[y] - lastSolidChromeLuma) >= 5.0f &&
                        abs(prevMean[y] - middleBgLuma) <= 2.0f
                    ) {
                        break
                    }
                    if (abs(prevMean[y] - middleBgLuma) <= 2.0f &&
                        (offset - max(0, lastTexturedOffset)) > flatMarginCap
                    ) {
                        break
                    }
                    if (mismatchStreak == 0) {
                        lastFixedCount = offset + 1
                        continue
                    }
                }
            }
            mismatchStreak++
            if (mismatchStreak > FIXED_ROW_GAP_TOLERANCE) break
        }
        if (lastTexturedOffset >= 0 && lastFixedCount > lastTexturedOffset + 1) {
            var allMatchesPageBg = true
            for (off in (lastTexturedOffset + 1) until lastFixedCount) {
                val y = h - 1 - off
                val flat = prevDx[y] <= 1.2f && currDx[y] <= 1.2f && prevDy[y] <= 1.2f && currDy[y] <= 1.2f
                if (!flat || abs(prevMean[y] - middleBgLuma) > 2.0f) {
                    allMatchesPageBg = false
                    break
                }
            }
            if (allMatchesPageBg) {
                lastFixedCount = lastTexturedOffset + 1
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
        var y = safeStart
        while (y < safeEnd) {
            val base = y * w
            for (x in 0 until w) {
                val d = abs((prev.luma[base + x].toInt() and 0xFF) - (curr.luma[base + x].toInt() and 0xFF))
                diffSum += d
                if (d > CHANGED_PIXEL_DELTA) changed++
                total++
            }
            y++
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
     * Step-1 trimmed 1D row-profile search (`rowMean` + `rowEnergy` + `rowDyEnergy`) so exact
     * 1-row alignments on razor-sharp thin text lines and horizontal dividers are never skipped.
     */
    private fun smoothVertical3Tap(frame: GrayFrame): GrayFrame {
        val w = frame.width
        val h = frame.height
        if (h < 3) return frame
        val out = ByteArray(w * h)
        System.arraycopy(frame.luma, 0, out, 0, w)
        System.arraycopy(frame.luma, (h - 1) * w, out, (h - 1) * w, w)
        for (y in 1 until (h - 1)) {
            val up = (y - 1) * w
            val mid = y * w
            val dn = (y + 1) * w
            for (x in 0 until w) {
                val s = ((frame.luma[up + x].toInt() and 0xFF) +
                    ((frame.luma[mid + x].toInt() and 0xFF) shl 1) +
                    (frame.luma[dn + x].toInt() and 0xFF) + 2) ushr 2
                out[mid + x] = s.toByte()
            }
        }
        return GrayFrame(width = w, height = h, luma = out)
    }

    private fun findTop1DCandidates(
        prevMean: FloatArray,
        currMean: FloatArray,
        prevEnergy: FloatArray,
        currEnergy: FloatArray,
        prevDy: FloatArray,
        currDy: FloatArray,
        rawPrevEnergy: FloatArray,
        rawCurrEnergy: FloatArray,
        contentTop: Int,
        contentBottom: Int,
        contentH: Int,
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
            var dirty1D = 0
            for (r in 0 until overlapH) {
                val py = prevOverlapTop + r
                val cy = contentTop + r
                if (max(rawPrevEnergy[py], rawCurrEnergy[cy]) > 2.2f) textured++
                val diff1D = abs(prevMean[py] - currMean[cy]) +
                    0.5f * abs(prevEnergy[py] - currEnergy[cy]) +
                    0.4f * abs(prevDy[py] - currDy[cy])
                rowDiffs[r] = diff1D
                if (diff1D > 4.0f) dirty1D++
            }
            val maxTrim = if (overlapH >= 16) (overlapH * MAX_OUTLIER_TRIM_FRACTION).toInt().coerceAtMost(overlapH / 4) else 0
            val trim = min(maxTrim, dirty1D)
            if (trim > 0) rowDiffs.sort(0, overlapH)
            val keep = (overlapH - trim).coerceAtLeast(1)
            var sum = 0f
            for (i in 0 until keep) sum += rowDiffs[i]
            val texPenalty = if (textured.toFloat() / overlapH.toFloat() < 0.06f) 6.5f else 0f
            val overlapPrior = (shift.toFloat() / contentH.coerceAtLeast(1).toFloat()) * 2.2f
            val score = (sum / keep.toFloat()) + texPenalty + overlapPrior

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

    private fun computeRowDxEnergy(frame: GrayFrame): FloatArray {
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

    private fun computeRowDyEnergy(
        frame: GrayFrame,
        rowMean: FloatArray,
        rowDx: FloatArray,
        middleBgLuma: Float
    ): FloatArray {
        val w = frame.width
        val h = frame.height
        val energy = FloatArray(h)
        if (h < 2 || w < 1) return energy
        for (y in 0 until h) {
            // Only attribute vertical transitions to non-background / textured rows so pure blank
            // rows adjacent to dark bars or text lines never inflate matched textured counts.
            val isFlatPageBg = rowDx[y] <= 1.0f && abs(rowMean[y] - middleBgLuma) <= 3.0f
            if (isFlatPageBg) continue
            val base = y * w
            var maxEdge = 0f
            if (y > 0) {
                val upBase = (y - 1) * w
                var sum = 0
                for (x in 0 until w) {
                    sum += abs((frame.luma[base + x].toInt() and 0xFF) - (frame.luma[upBase + x].toInt() and 0xFF))
                }
                maxEdge = sum.toFloat() / w.toFloat()
            }
            if (y + 1 < h) {
                val dnBase = (y + 1) * w
                var sum = 0
                for (x in 0 until w) {
                    sum += abs((frame.luma[base + x].toInt() and 0xFF) - (frame.luma[dnBase + x].toInt() and 0xFF))
                }
                maxEdge = max(maxEdge, sum.toFloat() / w.toFloat())
            }
            energy[y] = maxEdge
        }
        return energy
    }

    private fun combineRowEnergy(dx: FloatArray, dy: FloatArray): FloatArray {
        val out = FloatArray(dx.size)
        for (i in dx.indices) {
            out[i] = max(dx[i], dy[i] * 0.90f)
        }
        return out
    }

    private data class ShiftEval(
        val score: Float,
        val mae: Float,
        val matchRatio: Float,
        val totalTexturedRows: Int,
        val texturedInlierRatio: Float,
        val contiguousCleanFraction: Float
    )

    private fun btPixelDiff(p: Int, c: Int, pUp: Int, pDn: Int, cUp: Int, cDn: Int): Int {
        val rawD = abs(p - c)
        if (rawD <= 4) return rawD

        val cMinus = (c + cUp) ushr 1
        val cPlus = (c + cDn) ushr 1
        val cLo = min(c, min(cMinus, cPlus))
        val cHi = max(c, max(cMinus, cPlus))
        val dP = if (p < cLo) cLo - p else if (p > cHi) p - cHi else 0

        val pMinus = (p + pUp) ushr 1
        val pPlus = (p + pDn) ushr 1
        val pLo = min(p, min(pMinus, pPlus))
        val pHi = max(p, max(pMinus, pPlus))
        val dC = if (c < pLo) pLo - c else if (c > pHi) c - pHi else 0

        return min(dP, dC)
    }

    private fun evaluateShift(
        rawPrev: GrayFrame,
        rawCurr: GrayFrame,
        smoothPrev: GrayFrame,
        smoothCurr: GrayFrame,
        prevEnergy: FloatArray,
        currEnergy: FloatArray,
        contentTop: Int,
        contentBottom: Int,
        contentH: Int,
        shift: Int,
        rowStride: Int,
        xStride: Int
    ): ShiftEval {
        val w = smoothPrev.width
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
            val pUpBase = max(0, py - 1) * w
            val pDnBase = min(smoothPrev.height - 1, py + 1) * w
            val cUpBase = max(0, cy - 1) * w
            val cDnBase = min(smoothCurr.height - 1, cy + 1) * w
            var rowBtSum = 0
            var rowRawSum = 0
            var rowMatchedPixels = 0
            var x = 0
            while (x < w) {
                val p = smoothPrev.luma[pBase + x].toInt() and 0xFF
                val c = smoothCurr.luma[cBase + x].toInt() and 0xFF
                val d = btPixelDiff(
                    p = p,
                    c = c,
                    pUp = smoothPrev.luma[pUpBase + x].toInt() and 0xFF,
                    pDn = smoothPrev.luma[pDnBase + x].toInt() and 0xFF,
                    cUp = smoothCurr.luma[cUpBase + x].toInt() and 0xFF,
                    cDn = smoothCurr.luma[cDnBase + x].toInt() and 0xFF
                )
                val rawD = abs(
                    (rawPrev.luma[pBase + x].toInt() and 0xFF) -
                        (rawCurr.luma[cBase + x].toInt() and 0xFF)
                )
                rowBtSum += d
                rowRawSum += rawD
                if (d <= MATCH_PIXEL_TOLERANCE) rowMatchedPixels++
                x += xStride
            }

            val rowMean = rowBtSum.toFloat() / colSamples.toFloat()
            val rowRawMean = rowRawSum.toFloat() / colSamples.toFloat()
            val rowMatchFrac = rowMatchedPixels.toFloat() / colSamples.toFloat()
            var isInlierTex = false
            if (isTextured) {
                totalTexturedRows++
                if (rowMean <= 18.0f && rowMatchFrac >= 0.78f) {
                    isInlierTex = true
                }
            }

            // Blend a small raw-luma tiebreaker into rowMeanDiffs so exact 1:1 row matches
            // strictly outrank ±1-row phase matches on sharp pixel edges.
            rowMeanDiffs[sampledRows] = rowMean + 0.08f * rowRawMean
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
        // up to 25% non-clean outlier rows (never trim cleanly matched textured rows).
        val order = IntArray(sampledRows) { it }
        val maxTrimCount = if (sampledRows >= 16) {
            (sampledRows * MAX_OUTLIER_TRIM_FRACTION).toInt().coerceAtMost(sampledRows / 4)
        } else {
            0
        }
        var dirtyRows = 0
        for (i in 0 until sampledRows) {
            if (!rowIsClean[i]) dirtyRows++
        }
        val trimCount = min(maxTrimCount, dirtyRows)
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
        val minKeptTextured = min(totalTexturedRows, max(6, (totalTexturedRows * 0.50f).roundToInt()))
        val rawTexturedRatio = if (totalTexturedRows > 0) {
            keptMatchedTexturedRows.toFloat() / totalTexturedRows.toFloat()
        } else {
            0f
        }
        val postTrimTexturedRatio = if (keptTotalTexturedRows > 0) {
            keptMatchedTexturedRows.toFloat() / keptTotalTexturedRows.toFloat()
        } else {
            0f
        }
        val texturedInlierRatio = when {
            totalTexturedRows == 0 -> 0f
            totalTexturedRows < 8 -> if (keptMatchedTexturedRows == totalTexturedRows) 1f else rawTexturedRatio
            keptTotalTexturedRows < minKeptTextured -> 0f
            rawTexturedRatio < 0.50f -> rawTexturedRatio
            else -> postTrimTexturedRatio
        }

        val combinedMae = max(trimmedWeightedMae, trimmedRawMae)
        val texturePenalty = if (inlierTexturedFraction < 0.06f) 6.5f else 0f
        val texturedMismatchPenalty = if (totalTexturedRows >= 8 && texturedInlierRatio < MIN_TEXTURED_INLIER_RATIO) {
            (MIN_TEXTURED_INLIER_RATIO - texturedInlierRatio) * 45f
        } else {
            0f
        }
        val overlapPriorPenalty = if (shift > 0 && contentH > 0) {
            (shift.toFloat() / contentH.toFloat()).coerceIn(0f, 1f) * 2.2f
        } else {
            0f
        }
        val score = combinedMae + texturePenalty + texturedMismatchPenalty +
            (1f - trimmedMatchRatio) * 18f + overlapPriorPenalty
        return ShiftEval(
            score = score,
            mae = combinedMae,
            matchRatio = trimmedMatchRatio,
            totalTexturedRows = totalTexturedRows,
            texturedInlierRatio = texturedInlierRatio,
            contiguousCleanFraction = contiguousCleanFraction
        )
    }

    /**
     * Mean-removed + ZNCC fallback for global brightness, adaptive dimming, or gamma shifts
     * where structural edges align cleanly even though raw pixel luma drifted > 14.5.
     */
    private fun tryZnccBrightnessFallback(
        prev: GrayFrame,
        curr: GrayFrame,
        prevEnergy: FloatArray,
        currEnergy: FloatArray,
        prevMean: FloatArray,
        currMean: FloatArray,
        prevDy: FloatArray,
        currDy: FloatArray,
        contentTop: Int,
        contentBottom: Int,
        contentH: Int,
        candidateShifts: List<Int>
    ): Candidate? {
        val minShift = max(4, (contentH * 0.02f).roundToInt())
        val minOverlap = max(24, (contentH * 0.07f).roundToInt())
        val maxShift = min((contentH * 0.92f).roundToInt(), contentH - minOverlap).coerceAtLeast(minShift + 1)

        val grad1DShifts = findGrad1DCandidates(
            prevEnergy = prevEnergy,
            currEnergy = currEnergy,
            prevDy = prevDy,
            currDy = currDy,
            contentTop = contentTop,
            contentBottom = contentBottom,
            contentH = contentH,
            minShift = minShift,
            maxShift = maxShift,
            limit = 6
        )

        val checkShifts = LinkedHashSet<Int>(candidateShifts.size + grad1DShifts.size * 3)
        for (sh in candidateShifts) {
            if (sh in minShift..maxShift) checkShifts.add(sh)
        }
        for (sh in grad1DShifts) {
            for (d in -1..1) {
                val cand = sh + d
                if (cand in minShift..maxShift) checkShifts.add(cand)
            }
        }

        var best: Candidate? = null
        for (shift in checkShifts) {
            val eval = evaluateShiftMeanCenteredZncc(
                prev = prev,
                curr = curr,
                prevEnergy = prevEnergy,
                currEnergy = currEnergy,
                prevMean = prevMean,
                currMean = currMean,
                contentTop = contentTop,
                contentBottom = contentBottom,
                contentH = contentH,
                shift = shift
            ) ?: continue
            if (best == null || eval.score < best.eval.score) {
                best = Candidate(shift, eval)
            }
        }
        return best
    }

    private fun findGrad1DCandidates(
        prevEnergy: FloatArray,
        currEnergy: FloatArray,
        prevDy: FloatArray,
        currDy: FloatArray,
        contentTop: Int,
        contentBottom: Int,
        contentH: Int,
        minShift: Int,
        maxShift: Int,
        limit: Int
    ): List<Int> {
        data class Cand1D(val shift: Int, val score: Float)
        val best = ArrayList<Cand1D>(limit + 1)
        val rowDiffs = FloatArray((contentBottom - contentTop).coerceAtLeast(1))
        for (shift in minShift..maxShift) {
            val prevOverlapTop = contentTop + shift
            val overlapH = contentBottom - prevOverlapTop
            if (overlapH < 16) continue
            var textured = 0
            var dirtyGrad = 0
            for (r in 0 until overlapH) {
                val py = prevOverlapTop + r
                val cy = contentTop + r
                if (max(prevEnergy[py], currEnergy[cy]) > 2.2f) textured++
                val gDiff = abs(prevEnergy[py] - currEnergy[cy]) + abs(prevDy[py] - currDy[cy])
                rowDiffs[r] = gDiff
                if (gDiff > 4.0f) dirtyGrad++
            }
            val maxTrim = if (overlapH >= 16) (overlapH * MAX_OUTLIER_TRIM_FRACTION).toInt().coerceAtMost(overlapH / 4) else 0
            val trim = min(maxTrim, dirtyGrad)
            if (trim > 0) rowDiffs.sort(0, overlapH)
            val keep = (overlapH - trim).coerceAtLeast(1)
            var sum = 0f
            for (i in 0 until keep) sum += rowDiffs[i]
            val texPenalty = if (textured.toFloat() / overlapH.toFloat() < 0.06f) 8.0f else 0f
            val overlapPrior = (shift.toFloat() / contentH.coerceAtLeast(1).toFloat()) * 1.5f
            val score = (sum / keep.toFloat()) + texPenalty + overlapPrior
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

    private fun evaluateShiftMeanCenteredZncc(
        prev: GrayFrame,
        curr: GrayFrame,
        prevEnergy: FloatArray,
        currEnergy: FloatArray,
        prevMean: FloatArray,
        currMean: FloatArray,
        contentTop: Int,
        contentBottom: Int,
        contentH: Int,
        shift: Int
    ): ShiftEval? {
        val w = prev.width
        val prevOverlapTop = contentTop + shift
        val overlapH = contentBottom - prevOverlapTop
        if (overlapH < 24) return null

        // Estimate global brightness offset via median/trimmed row-mean difference
        val rowMeanOffsets = FloatArray(overlapH)
        for (r in 0 until overlapH) {
            rowMeanOffsets[r] = prevMean[prevOverlapTop + r] - currMean[contentTop + r]
        }
        rowMeanOffsets.sort()
        val globalOffset = rowMeanOffsets[overlapH / 2]

        val rowMeanDiffs = FloatArray(overlapH)
        val rowMatchFracs = FloatArray(overlapH)
        val rowWeights = FloatArray(overlapH)
        val rowIsTextured = BooleanArray(overlapH)
        val rowInlierTextured = BooleanArray(overlapH)
        val rowIsClean = BooleanArray(overlapH)
        var totalTexturedRows = 0

        for (r in 0 until overlapH) {
            val py = prevOverlapTop + r
            val cy = contentTop + r
            val rowEnergy = max(prevEnergy[py], currEnergy[cy])
            val isTextured = rowEnergy > 2.2f
            val weight = if (isTextured) 1.0f + min(3.5f, rowEnergy * 0.35f) else 0.35f

            val pBase = py * w
            val cBase = cy * w
            var absSum = 0f
            var matched = 0
            for (x in 0 until w) {
                val p = (prev.luma[pBase + x].toInt() and 0xFF) - globalOffset
                val c = (curr.luma[cBase + x].toInt() and 0xFF).toFloat()
                val d = abs(p - c)
                absSum += d
                if (d <= MATCH_PIXEL_TOLERANCE) matched++
            }
            val rowMeanDiff = absSum / w.toFloat()
            val rowMatchFrac = matched.toFloat() / w.toFloat()
            val isInlierTex = isTextured && rowMeanDiff <= 15.0f && rowMatchFrac >= 0.80f
            if (isTextured) totalTexturedRows++

            rowMeanDiffs[r] = rowMeanDiff
            rowMatchFracs[r] = rowMatchFrac
            rowWeights[r] = weight
            rowIsTextured[r] = isTextured
            rowInlierTextured[r] = isInlierTex
            rowIsClean[r] = rowMeanDiff <= 12.0f && rowMatchFrac >= 0.85f
        }

        if (totalTexturedRows < 8) return null

        var longestCleanRun = 0
        var currentRun = 0
        var pendingGap = 0
        for (i in 0 until overlapH) {
            if (rowIsClean[i]) {
                currentRun = if (currentRun > 0) currentRun + pendingGap + 1 else 1
                pendingGap = 0
                if (currentRun > longestCleanRun) longestCleanRun = currentRun
            } else if (currentRun > 0) {
                pendingGap++
                if (pendingGap > 2) {
                    currentRun = 0
                    pendingGap = 0
                }
            }
        }
        val contiguousCleanFraction = longestCleanRun.toFloat() / overlapH.toFloat()
        if (contiguousCleanFraction < 0.45f) return null

        val order = IntArray(overlapH) { it }
        val maxTrimCount = (overlapH * MAX_OUTLIER_TRIM_FRACTION).toInt().coerceAtMost(overlapH / 4)
        var dirtyRows = 0
        for (i in 0 until overlapH) {
            if (!rowIsClean[i]) dirtyRows++
        }
        val trimCount = min(maxTrimCount, dirtyRows)
        val keepCount = (overlapH - trimCount).coerceAtLeast(1)
        if (trimCount > 0) sortIndicesByKey(order, 0, overlapH - 1, rowMeanDiffs)

        var sumP = 0.0
        var sumC = 0.0
        var nPix = 0L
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

            val pBase = (prevOverlapTop + idx) * w
            val cBase = (contentTop + idx) * w
            var x = 0
            while (x < w) {
                sumP += (prev.luma[pBase + x].toInt() and 0xFF)
                sumC += (curr.luma[cBase + x].toInt() and 0xFF)
                nPix++
                x += 2
            }
        }

        if (nPix <= 0L || trimmedWeightSum <= 0.0) return null
        val meanP = sumP / nPix.toDouble()
        val meanC = sumC / nPix.toDouble()
        var num = 0.0
        var denP = 0.0
        var denC = 0.0
        for (k in 0 until keepCount) {
            val idx = order[k]
            val pBase = (prevOverlapTop + idx) * w
            val cBase = (contentTop + idx) * w
            var x = 0
            while (x < w) {
                val dp = (prev.luma[pBase + x].toInt() and 0xFF) - meanP
                val dc = (curr.luma[cBase + x].toInt() and 0xFF) - meanC
                num += dp * dc
                denP += dp * dp
                denC += dc * dc
                x += 2
            }
        }
        val denom = kotlin.math.sqrt(denP * denC)
        val zncc = if (denom > 1e-6) (num / denom).toFloat() else 0f
        if (zncc < 0.88f) return null

        val minKeptTextured = min(totalTexturedRows, max(6, (totalTexturedRows * 0.50f).roundToInt()))
        if (keptTotalTexturedRows < minKeptTextured) return null
        val rawTexRatio = keptMatchedTexturedRows.toFloat() / totalTexturedRows.toFloat()
        if (rawTexRatio < 0.50f) return null
        val texturedInlierRatio = keptMatchedTexturedRows.toFloat() / keptTotalTexturedRows.toFloat()
        if (texturedInlierRatio < 0.70f) return null

        val combinedMae = max(
            (trimmedWeightedDiffSum / trimmedWeightSum).toFloat(),
            (trimmedRawDiffSum / keepCount.toDouble()).toFloat()
        )
        val matchRatio = (trimmedMatchSum / keepCount.toDouble()).toFloat()
        if (combinedMae > 11.5f || matchRatio < MIN_ALLOWED_MATCH_RATIO) return null

        val overlapPrior = (shift.toFloat() / contentH.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f) * 2.2f
        val score = combinedMae + (1f - zncc) * 20f + (1f - matchRatio) * 18f + overlapPrior
        return ShiftEval(
            score = score,
            mae = combinedMae,
            matchRatio = matchRatio,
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
        val isSevereBad = BooleanArray(overlapH)

        for (r in 0 until overlapH) {
            val py = prevOverlapTop + r
            val cy = contentTop + r
            val pBase = py * w
            val cBase = cy * w
            val pUpBase = max(0, py - 1) * w
            val pDnBase = min(prev.height - 1, py + 1) * w
            val cUpBase = max(0, cy - 1) * w
            val cDnBase = min(curr.height - 1, cy + 1) * w
            var rowAbsSum = 0
            var matched = 0
            for (x in 0 until w) {
                val d = btPixelDiff(
                    p = prev.luma[pBase + x].toInt() and 0xFF,
                    c = curr.luma[cBase + x].toInt() and 0xFF,
                    pUp = prev.luma[pUpBase + x].toInt() and 0xFF,
                    pDn = prev.luma[pDnBase + x].toInt() and 0xFF,
                    cUp = curr.luma[cUpBase + x].toInt() and 0xFF,
                    cDn = curr.luma[cDnBase + x].toInt() and 0xFF
                )
                rowAbsSum += d
                if (d <= MATCH_PIXEL_TOLERANCE) matched++
            }
            val meanDiff = rowAbsSum.toFloat() / w.toFloat()
            val matchFrac = matched.toFloat() / w.toFloat()
            rowMeanDiffs[r] = meanDiff
            isClean[r] = meanDiff <= 10.0f && matchFrac >= 0.88f
            isSevereBad[r] = meanDiff > 22.0f || matchFrac < 0.72f
        }

        val halfOverlapTop = prevOverlapTop + (overlapH * 0.50f).roundToInt()
        val zoneSpan = max((prev.height * 0.30f).roundToInt(), (overlapH * 0.40f).roundToInt())
        val zoneTop = max(halfOverlapTop, contentBottom - zoneSpan)
        val zoneStartIdx = (zoneTop - prevOverlapTop).coerceIn(0, overlapH)

        var highestBottomBadIdx = -1
        for (idx in zoneStartIdx until overlapH) {
            if (isClean[idx]) continue

            var consecBad = 0
            var consecSevere = 0
            var badDiffSum = 0f
            var j = idx
            while (j < overlapH && !isClean[j] && consecBad < 4) {
                if (isSevereBad[j]) consecSevere++
                badDiffSum += rowMeanDiffs[j]
                consecBad++
                j++
            }
            if (consecSevere >= 3 || (consecBad >= 4 && (badDiffSum / consecBad.toFloat()) > 14.0f)) {
                highestBottomBadIdx = idx
                break
            }

            val winEnd = min(overlapH, idx + 12)
            val winLen = winEnd - idx
            if (winLen >= 4) {
                var badInWin = 0
                var severeInWin = 0
                var winBadDiffSum = 0f
                for (k in idx until winEnd) {
                    if (!isClean[k]) {
                        badInWin++
                        winBadDiffSum += rowMeanDiffs[k]
                        if (isSevereBad[k]) severeInWin++
                    }
                }
                if (badInWin * 4 > winLen && (severeInWin >= 2 || (winBadDiffSum / badInWin.toFloat()) > 15.0f)) {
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

        // Only move the seam above the bad zone if the fallback position is meaningfully cleaner
        // than the bad zone (avoid collapsing up to prevOverlapTop on uniform text aliasing).
        var badZoneSum = 0f
        val badZoneLen = (overlapH - highestBottomBadIdx).coerceAtLeast(1)
        for (k in highestBottomBadIdx until overlapH) {
            badZoneSum += rowMeanDiffs[k]
        }
        val badZoneAvg = badZoneSum / badZoneLen.toFloat()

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
            if (bestAvg + 4.0f < badZoneAvg) {
                return (prevOverlapTop + bestIdx).coerceIn(prevOverlapTop + 1, contentBottom)
            }
            return contentBottom
        }

        return highestBottomBadRow.coerceIn(prevOverlapTop + 1, contentBottom)
    }
}
