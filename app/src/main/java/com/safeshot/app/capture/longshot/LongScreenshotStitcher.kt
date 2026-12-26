package com.safeshot.app.capture.longshot

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.Log
import com.safeshot.app.model.CaptureTile
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

sealed class AppendFrameOutcome {
    data class Appended(
        val newTile: CaptureTile,
        val haloCropBitmap: Bitmap,
        val haloCropOriginY: Int,
        val totalBodyHeightPx: Int,
        val estimatedTotalHeightPx: Int,
        val screenCount: Int,
        val trimmedPrevBottomPx: Int,
        val hitLimit: Boolean,
        val diagnostics: StitchDiagnostics? = null
    ) : AppendFrameOutcome()

    data class ReachedBottom(
        val screenCount: Int,
        val totalHeightPx: Int,
        val diagnostics: StitchDiagnostics? = null
    ) : AppendFrameOutcome()

    data class Mismatch(
        val reason: String,
        val screenCount: Int,
        val totalHeightPx: Int,
        val diagnostics: StitchDiagnostics? = null
    ) : AppendFrameOutcome()
}

/**
 * Stateful O(1)-append vertical strip stitcher for long screenshots.
 *
 * Keeps stitched content as a list of full-resolution vertical `CaptureTile` strips (avoiding
 * O(N^2) full-bitmap reallocation on every scroll step and Android's 100MB RecordingCanvas cap).
 * Fixed bottom chrome is held out of body tiles until `finalizeTiles()` so middle seams never
 * duplicate input bars or navigation bars.
 */
class LongScreenshotStitcher private constructor(
    initialTiles: List<CaptureTile>,
    initialLastFullFrame: Bitmap,
    initialLastBodyEndPx: Int,
    initialLastContentBottomPx: Int,
    initialScreenCount: Int,
    initialHasSplitFooter: Boolean,
    private val maxScreens: Int,
    private val maxTotalHeightPx: Int
) {
    private val bodyTiles = mutableListOf<CaptureTile>().apply { addAll(initialTiles) }
    private var lastFullFrame: Bitmap = initialLastFullFrame
    private var lastGray: GrayFrame = extractGrayFrame(initialLastFullFrame)
    private var lastBodyEndInLastFrame: Int = initialLastBodyEndPx.coerceIn(1, initialLastFullFrame.height)
    private var lastContentBottomInLastFrame: Int = initialLastContentBottomPx.coerceIn(
        lastBodyEndInLastFrame,
        initialLastFullFrame.height
    )
    private var hasSplitFirstFrameFooter: Boolean = initialHasSplitFooter

    val imageWidth: Int = initialLastFullFrame.width
    var screenCount: Int = initialScreenCount.coerceAtLeast(1)
        private set

    var totalBodyHeightPx: Int = bodyTiles.maxOfOrNull { it.bottomPx } ?: initialLastFullFrame.height
        private set

    val estimatedTotalHeightPx: Int
        get() {
            val footerHeight = (lastFullFrame.height - lastContentBottomInLastFrame).coerceAtLeast(0)
            val remainingAllowed = (maxTotalHeightPx - totalBodyHeightPx).coerceAtLeast(0)
            return totalBodyHeightPx + min(footerHeight, remainingAllowed)
        }

    constructor(
        initialFrame: Bitmap,
        maxScreens: Int = DEFAULT_MAX_SCREENS,
        maxTotalHeightPx: Int = DEFAULT_MAX_TOTAL_HEIGHT_PX
    ) : this(
        initialTiles = listOf(CaptureTile(bitmap = initialFrame, topPx = 0)),
        initialLastFullFrame = initialFrame,
        initialLastBodyEndPx = initialFrame.height,
        initialLastContentBottomPx = initialFrame.height,
        initialScreenCount = 1,
        initialHasSplitFooter = false,
        maxScreens = maxScreens,
        maxTotalHeightPx = maxTotalHeightPx
    )

    /**
     * Restores an existing stitched multi-tile session so the user can resume scrolling further
     * after briefly reviewing the editor.
     */
    constructor(
        existingTiles: List<CaptureTile>,
        lastFullScreenFrame: Bitmap,
        lastBodyEndPx: Int,
        existingScreenCount: Int,
        maxScreens: Int = DEFAULT_MAX_SCREENS,
        maxTotalHeightPx: Int = DEFAULT_MAX_TOTAL_HEIGHT_PX,
        lastContentBottomPx: Int = lastFullScreenFrame.height
    ) : this(
        initialTiles = if (existingTiles.isNotEmpty()) {
            existingTiles
        } else {
            listOf(CaptureTile(bitmap = lastFullScreenFrame, topPx = 0))
        },
        initialLastFullFrame = lastFullScreenFrame,
        initialLastBodyEndPx = lastBodyEndPx,
        initialLastContentBottomPx = lastContentBottomPx,
        initialScreenCount = existingScreenCount,
        initialHasSplitFooter = existingTiles.size > 1 ||
            lastBodyEndPx.coerceIn(1, lastFullScreenFrame.height) < lastFullScreenFrame.height,
        maxScreens = maxScreens,
        maxTotalHeightPx = maxTotalHeightPx
    )

    fun matchesCurrentViewport(candidateFrame: Bitmap): Boolean {
        if (candidateFrame.isRecycled ||
            candidateFrame.width != imageWidth ||
            candidateFrame.height <= 0 ||
            candidateFrame.height != lastFullFrame.height
        ) {
            return false
        }
        val candidateGray = extractGrayFrame(candidateFrame)
        return LongStitchAlgorithm.isSameViewport(lastGray, candidateGray)
    }

    fun appendFrame(
        nextFrame: Bitmap,
        scrollableBoundsHint: Rect? = null
    ): AppendFrameOutcome {
        if (nextFrame.isRecycled ||
            nextFrame.width != imageWidth ||
            nextFrame.height <= 0 ||
            nextFrame.height != lastFullFrame.height
        ) {
            return AppendFrameOutcome.Mismatch("Frame size incompatible", screenCount, estimatedTotalHeightPx)
        }
        if (screenCount >= maxScreens || estimatedTotalHeightPx >= maxTotalHeightPx) {
            return AppendFrameOutcome.ReachedBottom(screenCount, estimatedTotalHeightPx)
        }

        val currGray = extractGrayFrame(nextFrame)
        val yScale = nextFrame.height.toFloat() / currGray.height.toFloat()
        val hintTopRow = scrollableBoundsHint?.top?.let { (it / yScale).roundToInt() }
        val hintBottomRow = scrollableBoundsHint?.bottom?.let { (it / yScale).roundToInt() }

        val decision = LongStitchAlgorithm.alignFrames(
            prev = lastGray,
            curr = currGray,
            hintTopRow = hintTopRow,
            hintBottomRow = hintBottomRow
        )

        when (decision) {
            is StitchDecision.ReachedBottom -> {
                logDebug("ReachedBottom screen=$screenCount diff=${decision.contentDiff} diag=${decision.diagnostics}")
                return AppendFrameOutcome.ReachedBottom(screenCount, estimatedTotalHeightPx, decision.diagnostics)
            }
            is StitchDecision.Mismatch -> {
                logDebug("Mismatch screen=$screenCount reason=${decision.reason} diag=${decision.diagnostics}")
                return AppendFrameOutcome.Mismatch(
                    decision.reason,
                    screenCount,
                    estimatedTotalHeightPx,
                    decision.diagnostics
                )
            }
            is StitchDecision.Aligned -> {
                val fixedBottomPx = (decision.fixedBottomRows * yScale).roundToInt()
                    .coerceIn(0, (nextFrame.height * 0.36f).roundToInt())
                val fixedTopPx = (decision.fixedTopRows * yScale).roundToInt()
                    .coerceIn(0, (nextFrame.height * 0.36f).roundToInt())
                val coarseShiftPx = (decision.shiftRows * yScale).roundToInt()
                    .coerceAtLeast(1)

                val contentBottomPx = (nextFrame.height - fixedBottomPx).coerceIn(fixedTopPx + 16, nextFrame.height)
                val coarseSeamPxInPrev = if (decision.seamRowInPrev > 0) {
                    (decision.seamRowInPrev * yScale).roundToInt()
                        .coerceIn((fixedTopPx + coarseShiftPx).coerceAtMost(contentBottomPx), contentBottomPx)
                } else {
                    contentBottomPx
                }

                val (shiftPx, fineDeltaPx) = refineShiftFullRes(
                    prev = lastFullFrame,
                    curr = nextFrame,
                    prevGray = lastGray,
                    currGray = currGray,
                    fixedTopPx = fixedTopPx,
                    seamPxInPrev = coarseSeamPxInPrev,
                    coarseShiftPx = coarseShiftPx,
                    coarseGrayShift = decision.shiftRows,
                    yScale = yScale
                )
                val seamPxInPrev = if (decision.seamRowInPrev > 0) {
                    (decision.seamRowInPrev * yScale).roundToInt()
                        .coerceIn((fixedTopPx + shiftPx).coerceAtMost(contentBottomPx), contentBottomPx)
                } else {
                    contentBottomPx
                }
                val diag = decision.diagnostics?.copy(fineDeltaPx = fineDeltaPx)

                // Compute tail trim plan WITHOUT mutating bodyTiles until strip commit is guaranteed.
                var plannedTrim = 0
                var nextHasSplitFooter = hasSplitFirstFrameFooter
                if (!hasSplitFirstFrameFooter) {
                    nextHasSplitFooter = true
                    val targetBodyEnd0 = min(lastFullFrame.height - fixedBottomPx, seamPxInPrev).coerceIn(
                        (lastFullFrame.height * 0.35f).roundToInt(),
                        lastFullFrame.height
                    )
                    if (targetBodyEnd0 < lastFullFrame.height && bodyTiles.size == 1) {
                        plannedTrim = (lastFullFrame.height - targetBodyEnd0).coerceAtLeast(0)
                    }
                } else if (seamPxInPrev < lastBodyEndInLastFrame && bodyTiles.isNotEmpty()) {
                    val candidateTrim = lastBodyEndInLastFrame - seamPxInPrev
                    if (candidateTrim > 0 && totalBodyHeightPx - candidateTrim >= 24) {
                        plannedTrim = candidateTrim
                    }
                }

                val effectivePrevBodyEnd = (lastBodyEndInLastFrame - plannedTrim).coerceAtLeast(1)
                val projectedBodyHeightAfterTrim = (totalBodyHeightPx - plannedTrim).coerceAtLeast(0)

                // Recover unpinned rows from lastFullFrame when effectivePrevBodyEnd - shiftPx
                // falls behind nextFrame's fixed top chrome (CAND-05).
                val rawCurrNewStartY = effectivePrevBodyEnd - shiftPx
                val bridgeStartInPrev = effectivePrevBodyEnd
                val bridgeEndInPrev = if (rawCurrNewStartY < fixedTopPx && !lastFullFrame.isRecycled) {
                    min(lastFullFrame.height, fixedTopPx + shiftPx).coerceAtLeast(bridgeStartInPrev)
                } else {
                    bridgeStartInPrev
                }
                val bridgeH = (bridgeEndInPrev - bridgeStartInPrev).coerceAtLeast(0)
                val currNewStartY = rawCurrNewStartY.coerceIn(fixedTopPx, contentBottomPx)
                val availableNewH = (contentBottomPx - currNewStartY).coerceAtLeast(0)

                val totalAvailableH = bridgeH + availableNewH
                if (totalAvailableH < 24 || (bridgeH == 0 && availableNewH < 24)) {
                    logDebug("ReachedBottom small availableH=$availableNewH bridgeH=$bridgeH")
                    return AppendFrameOutcome.ReachedBottom(screenCount, estimatedTotalHeightPx, diag)
                }

                // Respect maxTotalHeightPx budget cleanly (reserving space for final footer)
                val footerReserve = (nextFrame.height - contentBottomPx).coerceAtLeast(0)
                val remainingBudget = (maxTotalHeightPx - footerReserve - projectedBodyHeightAfterTrim).coerceAtLeast(0)
                val clampedBridgeH = min(bridgeH, remainingBudget)
                val clampedNewH = min(availableNewH, (remainingBudget - clampedBridgeH).coerceAtLeast(0))
                val totalAppendedH = clampedBridgeH + clampedNewH
                if (totalAppendedH < 24 || (clampedBridgeH == 0 && clampedNewH < 24)) {
                    logDebug("ReachedBottom budget exhausted remaining=$remainingBudget")
                    return AppendFrameOutcome.ReachedBottom(screenCount, estimatedTotalHeightPx, diag)
                }

                // Commit tail trim safely after verifying the new strip will append
                var trimmedPrevBottomPx = 0
                hasSplitFirstFrameFooter = nextHasSplitFooter
                if (plannedTrim > 0 && bodyTiles.isNotEmpty()) {
                    var remainingToTrim = plannedTrim
                    while (remainingToTrim > 0 && bodyTiles.isNotEmpty()) {
                        val lastTile = bodyTiles.last()
                        if (remainingToTrim >= lastTile.height && bodyTiles.size > 1) {
                            bodyTiles.removeAt(bodyTiles.lastIndex)
                            remainingToTrim -= lastTile.height
                            totalBodyHeightPx -= lastTile.height
                            lastBodyEndInLastFrame -= lastTile.height
                            trimmedPrevBottomPx += lastTile.height
                        } else {
                            val cut = min(remainingToTrim, (lastTile.height - 1).coerceAtLeast(0))
                            if (cut > 0) {
                                val croppedTail = Bitmap.createBitmap(
                                    lastTile.bitmap,
                                    0,
                                    0,
                                    lastTile.width,
                                    lastTile.height - cut
                                )
                                bodyTiles[bodyTiles.lastIndex] = CaptureTile(bitmap = croppedTail, topPx = lastTile.topPx)
                                totalBodyHeightPx -= cut
                                lastBodyEndInLastFrame -= cut
                                trimmedPrevBottomPx += cut
                            }
                            break
                        }
                    }
                }

                val newStripBitmap = if (clampedBridgeH > 0) {
                    val combinedPixels = IntArray(imageWidth * totalAppendedH)
                    lastFullFrame.getPixels(
                        combinedPixels,
                        0,
                        imageWidth,
                        0,
                        bridgeStartInPrev,
                        imageWidth,
                        clampedBridgeH
                    )
                    if (clampedNewH > 0) {
                        nextFrame.getPixels(
                            combinedPixels,
                            clampedBridgeH * imageWidth,
                            imageWidth,
                            0,
                            currNewStartY,
                            imageWidth,
                            clampedNewH
                        )
                    }
                    Bitmap.createBitmap(combinedPixels, imageWidth, totalAppendedH, Bitmap.Config.ARGB_8888)
                } else {
                    Bitmap.createBitmap(nextFrame, 0, currNewStartY, imageWidth, clampedNewH)
                }

                val newTileTop = totalBodyHeightPx
                val newTile = CaptureTile(bitmap = newStripBitmap, topPx = newTileTop)

                // Build incremental OCR/Vision crop with ~200px overlap halo above the seam so
                // text lines, faces, or QR codes straddling the stitch boundary are never cut in half.
                val haloHeightPx = min(SEAM_HALO_PX, totalBodyHeightPx)
                val haloOriginY = totalBodyHeightPx - haloHeightPx
                val haloCrop = buildRegionBitmap(
                    existingTiles = bodyTiles,
                    appendedTile = newTile,
                    startY = haloOriginY,
                    height = haloHeightPx + totalAppendedH
                )

                bodyTiles.add(newTile)
                totalBodyHeightPx += totalAppendedH
                if (clampedNewH > 0) {
                    lastFullFrame = nextFrame
                    lastGray = currGray
                    lastBodyEndInLastFrame = currNewStartY + clampedNewH
                    lastContentBottomInLastFrame = contentBottomPx
                } else {
                    lastBodyEndInLastFrame = bridgeStartInPrev + clampedBridgeH
                    lastContentBottomInLastFrame = max(lastContentBottomInLastFrame, lastBodyEndInLastFrame)
                }
                screenCount += 1

                val hitLimit = screenCount >= maxScreens || estimatedTotalHeightPx >= maxTotalHeightPx
                logDebug(
                    "Aligned screen=$screenCount shift=$shiftPx (fine=$fineDeltaPx) bridge=$clampedBridgeH " +
                        "newH=$clampedNewH trim=$trimmedPrevBottomPx bodyH=$totalBodyHeightPx estH=$estimatedTotalHeightPx"
                )
                return AppendFrameOutcome.Appended(
                    newTile = newTile,
                    haloCropBitmap = haloCrop,
                    haloCropOriginY = haloOriginY,
                    totalBodyHeightPx = totalBodyHeightPx,
                    estimatedTotalHeightPx = estimatedTotalHeightPx,
                    screenCount = screenCount,
                    trimmedPrevBottomPx = trimmedPrevBottomPx,
                    hitLimit = hitLimit,
                    diagnostics = diag
                )
            }
        }
    }

    /**
     * Returns an immutable list of full-resolution vertical tiles including the final footer bar
     * (if any) appended once at the very bottom while strictly respecting `maxTotalHeightPx`.
     */
    fun finalizeTiles(): Pair<List<CaptureTile>, CaptureTile?> {
        val out = ArrayList<CaptureTile>(bodyTiles.size + 1)
        out.addAll(bodyTiles)
        var footerTile: CaptureTile? = null
        val footerStart = lastContentBottomInLastFrame.coerceIn(lastBodyEndInLastFrame, lastFullFrame.height)
        val availableFooterH = (lastFullFrame.height - footerStart).coerceAtLeast(0)
        val remainingAllowed = (maxTotalHeightPx - totalBodyHeightPx).coerceAtLeast(0)
        val footerH = min(availableFooterH, remainingAllowed)
        if (footerH > 0 && !lastFullFrame.isRecycled) {
            val footerBmp = Bitmap.createBitmap(
                lastFullFrame,
                0,
                footerStart,
                imageWidth,
                footerH
            )
            footerTile = CaptureTile(bitmap = footerBmp, topPx = totalBodyHeightPx)
            out.add(footerTile)
        }
        return out to footerTile
    }

    /**
     * Produces a compact downsampled preview thumbnail of the bottom ~2.6 screens for the floating
     * live-capture strip (fast, < 300KB RAM).
     */
    fun buildMiniPreviewBitmap(targetWidthPx: Int = 160, maxHeightPx: Int = 420): Bitmap? {
        if (bodyTiles.isEmpty() || imageWidth <= 0 || totalBodyHeightPx <= 0) return null
        val scale = targetWidthPx.toFloat() / imageWidth.toFloat()
        val totalScaledH = (totalBodyHeightPx * scale).roundToInt().coerceAtLeast(1)
        val previewH = min(maxHeightPx, totalScaledH)
        val srcWindowH = (previewH / scale).roundToInt().coerceIn(1, totalBodyHeightPx)
        val srcStartY = (totalBodyHeightPx - srcWindowH).coerceAtLeast(0)

        val preview = Bitmap.createBitmap(targetWidthPx, previewH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(preview)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val srcRect = Rect()
        val dstRect = RectF()

        for (tile in bodyTiles) {
            if (tile.bitmap.isRecycled) continue
            val tileTop = tile.topPx
            val tileBottom = tile.bottomPx
            if (tileBottom <= srcStartY || tileTop >= totalBodyHeightPx) continue
            val cropTop = max(srcStartY, tileTop)
            val cropBottom = min(totalBodyHeightPx, tileBottom)
            if (cropBottom <= cropTop) continue
            srcRect.set(0, cropTop - tileTop, tile.width, cropBottom - tileTop)
            val dstTop = (cropTop - srcStartY) * scale
            val dstBottom = (cropBottom - srcStartY) * scale
            dstRect.set(0f, dstTop, targetWidthPx.toFloat(), dstBottom)
            canvas.drawBitmap(tile.bitmap, srcRect, dstRect, paint)
        }
        return preview
    }

    fun snapshotResumeState(): ResumeSnapshot {
        return ResumeSnapshot(
            bodyTiles = bodyTiles.toList(),
            lastFullFrame = lastFullFrame,
            lastBodyEndInLastFrame = lastBodyEndInLastFrame,
            screenCount = screenCount,
            lastContentBottomInLastFrame = lastContentBottomInLastFrame
        )
    }

    data class ResumeSnapshot(
        val bodyTiles: List<CaptureTile>,
        val lastFullFrame: Bitmap,
        val lastBodyEndInLastFrame: Int,
        val screenCount: Int,
        val lastContentBottomInLastFrame: Int = lastFullFrame.height
    )

    private fun refineShiftFullRes(
        prev: Bitmap,
        curr: Bitmap,
        prevGray: GrayFrame,
        currGray: GrayFrame,
        fixedTopPx: Int,
        seamPxInPrev: Int,
        coarseShiftPx: Int,
        coarseGrayShift: Int,
        yScale: Float
    ): Pair<Int, Int> {
        if (yScale <= 1.05f || prev.isRecycled || curr.isRecycled ||
            prev.height != curr.height || prev.width != curr.width ||
            prev.config == Bitmap.Config.HARDWARE || curr.config == Bitmap.Config.HARDWARE
        ) {
            return coarseShiftPx to 0
        }

        val w = curr.width
        val bandLeft = (w * 0.04f).roundToInt().coerceIn(0, (w - 1).coerceAtLeast(0))
        val bandRight = (w * 0.92f).roundToInt().coerceIn(bandLeft + 1, w)
        val bandW = (bandRight - bandLeft).coerceAtLeast(1)
        val radius = ceil(yScale.toDouble()).toInt().coerceIn(1, 4)

        val safeStart = fixedTopPx + radius + 4
        val safeEnd = min(seamPxInPrev - coarseShiftPx - radius - 4, curr.height - coarseShiftPx - radius - 1)
        val winH = 24
        if (safeEnd - safeStart < winH + 8) {
            return coarseShiftPx to 0
        }

        // Locate up to 2 high-gradient windows in currGray inside [safeStart..safeEnd)
        val grayRowStart = (safeStart / yScale).roundToInt().coerceIn(0, currGray.height - 1)
        val grayRowEnd = ((safeEnd - winH) / yScale).roundToInt().coerceIn(grayRowStart, currGray.height - 1)
        val grayWinRows = max(4, (winH / yScale).roundToInt())

        fun bestWindowStartY(gLo: Int, gHi: Int): Int? {
            if (gHi - gLo < 2) return null
            var bestG = -1
            var bestGrad = 0
            for (gy in gLo..gHi) {
                var gradSum = 0
                var diffSum = 0
                val endGy = min(currGray.height, gy + grayWinRows)
                val rowsInWin = (endGy - gy).coerceAtLeast(1)
                for (r in gy until endGy) {
                    val py = r + coarseGrayShift
                    if (py !in 0 until prevGray.height) {
                        diffSum += currGray.width * 64
                        continue
                    }
                    val cBase = r * currGray.width
                    val pBase = py * prevGray.width
                    var prevPix = currGray.luma[cBase].toInt() and 0xFF
                    diffSum += abs((prevGray.luma[pBase].toInt() and 0xFF) - prevPix)
                    for (x in 1 until currGray.width) {
                        val v = currGray.luma[cBase + x].toInt() and 0xFF
                        gradSum += abs(v - prevPix)
                        prevPix = v
                        diffSum += abs((prevGray.luma[pBase + x].toInt() and 0xFF) - v)
                    }
                }
                val meanWinDiff = diffSum.toFloat() / (rowsInWin * currGray.width).toFloat()
                if (meanWinDiff <= 16.0f && gradSum > bestGrad) {
                    bestGrad = gradSum
                    bestG = gy
                }
            }
            if (bestG < 0 || bestGrad < grayWinRows * 150) return null
            return (bestG * yScale).roundToInt().coerceIn(safeStart, safeEnd - winH)
        }

        val gMid = (grayRowStart + grayRowEnd) / 2
        val windows = ArrayList<Int>(2)
        bestWindowStartY(grayRowStart, max(grayRowStart, gMid - grayWinRows))?.let { windows.add(it) }
        bestWindowStartY(min(grayRowEnd, gMid + 2), grayRowEnd)?.let { windows.add(it) }
        if (windows.isEmpty()) {
            bestWindowStartY(grayRowStart, grayRowEnd)?.let { windows.add(it) }
        }
        if (windows.isEmpty()) {
            return coarseShiftPx to 0
        }

        val colStep = max(1, bandW / 48)
        val currBuf = IntArray(bandW * winH)
        val prevSpanH = winH + 2 * radius
        val prevBuf = IntArray(bandW * prevSpanH)
        val sadByDelta = LongArray(2 * radius + 1)
        var totalSamples = 0L

        for (winStart in windows) {
            val prevBaseY = winStart + coarseShiftPx - radius
            if (prevBaseY < 0 || prevBaseY + prevSpanH > prev.height || winStart + winH > curr.height) {
                continue
            }
            curr.getPixels(currBuf, 0, bandW, bandLeft, winStart, bandW, winH)
            prev.getPixels(prevBuf, 0, bandW, bandLeft, prevBaseY, bandW, prevSpanH)

            for (ry in 0 until winH) {
                val cRowBase = ry * bandW
                var x = 0
                while (x < bandW) {
                    val cp = currBuf[cRowBase + x]
                    val cl = ((77 * ((cp ushr 16) and 0xFF) + 150 * ((cp ushr 8) and 0xFF) + 29 * (cp and 0xFF)) ushr 8)
                    for (dIdx in 0..(2 * radius)) {
                        val pp = prevBuf[(ry + dIdx) * bandW + x]
                        val pl = ((77 * ((pp ushr 16) and 0xFF) + 150 * ((pp ushr 8) and 0xFF) + 29 * (pp and 0xFF)) ushr 8)
                        sadByDelta[dIdx] += abs(pl - cl).toLong()
                    }
                    totalSamples++
                    x += colStep
                }
            }
        }

        if (totalSamples <= 0L) return coarseShiftPx to 0

        val zeroSad = sadByDelta[radius]
        var bestIdx = radius
        var bestSad = zeroSad
        for (dIdx in sadByDelta.indices) {
            if (sadByDelta[dIdx] < bestSad) {
                bestSad = sadByDelta[dIdx]
                bestIdx = dIdx
            }
        }
        val bestDelta = bestIdx - radius
        val avgBest = bestSad.toFloat() / totalSamples.toFloat()
        if (bestDelta != 0 && bestSad < (zeroSad * 0.96f).toLong() && avgBest < 22f) {
            return (coarseShiftPx + bestDelta).coerceAtLeast(1) to bestDelta
        }
        return coarseShiftPx to 0
    }

    private fun buildRegionBitmap(
        existingTiles: List<CaptureTile>,
        appendedTile: CaptureTile,
        startY: Int,
        height: Int
    ): Bitmap {
        val safeH = height.coerceAtLeast(1)
        val outPixels = IntArray(imageWidth * safeH)
        val endY = startY + safeH
        val allTiles = existingTiles + appendedTile

        for (tile in allTiles) {
            if (tile.bitmap.isRecycled || tile.width != imageWidth) continue
            val overlapTop = max(startY, tile.topPx)
            val overlapBottom = min(endY, tile.bottomPx)
            if (overlapBottom <= overlapTop) continue
            val copyH = overlapBottom - overlapTop
            tile.bitmap.getPixels(
                outPixels,
                (overlapTop - startY) * imageWidth,
                imageWidth,
                0,
                overlapTop - tile.topPx,
                imageWidth,
                copyH
            )
        }
        return Bitmap.createBitmap(outPixels, imageWidth, safeH, Bitmap.Config.ARGB_8888)
    }

    companion object {
        const val DEFAULT_MAX_SCREENS = 12
        const val DEFAULT_MAX_TOTAL_HEIGHT_PX = 24_000
        const val SEAM_HALO_PX = 200
        private const val GRAY_WIDTH = 128
        private const val GRAY_MAX_HEIGHT = 1200
        private const val GRAY_EXTRACT_CHUNK_ROWS = 64
        private const val LOG_TAG = "SafeShotLongCap"

        private fun logDebug(msg: String) {
            runCatching { Log.d(LOG_TAG, msg) }
        }

        /**
         * Extracts a fast 128px-wide grayscale frame from the inner `[4% .. 92%]` horizontal band
         * (excluding edge scrollbars) via chunked box-averaging so high-DPI thin strokes never
         * drop out from nearest-neighbor aliasing and zero full-screen temp Bitmaps are allocated.
         */
        fun extractGrayFrame(bitmap: Bitmap): GrayFrame {
            val w = bitmap.width
            val h = bitmap.height
            require(w > 0 && h > 0) { "Invalid bitmap dimensions ${w}x${h}" }

            var tempSoft: Bitmap? = null
            val src = if (bitmap.config == Bitmap.Config.HARDWARE) {
                bitmap.copy(Bitmap.Config.ARGB_8888, false)?.also { tempSoft = it } ?: bitmap
            } else {
                bitmap
            }

            try {
                val bandLeft = (w * 0.04f).roundToInt().coerceIn(0, (w - 1).coerceAtLeast(0))
                val bandRight = (w * 0.92f).roundToInt().coerceIn(bandLeft + 1, w)
                val bandW = (bandRight - bandLeft).coerceAtLeast(1)
                val targetH = min(h, GRAY_MAX_HEIGHT).coerceAtLeast(1)

                val x0 = IntArray(GRAY_WIDTH)
                val x1 = IntArray(GRAY_WIDTH)
                for (tx in 0 until GRAY_WIDTH) {
                    val left = (tx * bandW) / GRAY_WIDTH
                    val right = max(left + 1, ((tx + 1) * bandW) / GRAY_WIDTH).coerceAtMost(bandW)
                    x0[tx] = left
                    x1[tx] = right
                }

                val maxRowsPerOutput = ((h + targetH - 1) / targetH).coerceAtLeast(1)
                val chunkMaxRows = min(h, max(GRAY_EXTRACT_CHUNK_ROWS, maxRowsPerOutput))
                val chunkBuf = IntArray(bandW * chunkMaxRows)
                val luma = ByteArray(GRAY_WIDTH * targetH)

                var chunkStartY = 0
                var chunkEndY = 0

                for (ty in 0 until targetH) {
                    val y0 = ((ty.toLong() * h) / targetH).toInt().coerceIn(0, h - 1)
                    val y1 = max(y0 + 1, (((ty + 1).toLong() * h) / targetH).toInt()).coerceAtMost(h)
                    if (y1 > chunkEndY || y0 < chunkStartY) {
                        chunkStartY = y0
                        val readH = min(h - chunkStartY, max(GRAY_EXTRACT_CHUNK_ROWS, y1 - chunkStartY))
                        src.getPixels(chunkBuf, 0, bandW, bandLeft, chunkStartY, bandW, readH)
                        chunkEndY = chunkStartY + readH
                    }

                    val rowSpan = (y1 - y0).coerceAtLeast(1)
                    val outRowBase = ty * GRAY_WIDTH
                    for (tx in 0 until GRAY_WIDTH) {
                        val sxStart = x0[tx]
                        val sxEnd = x1[tx]
                        val colSpan = sxEnd - sxStart
                        var lumaSum = 0L
                        for (sy in y0 until y1) {
                            val srcRowOffset = (sy - chunkStartY) * bandW
                            for (sx in sxStart until sxEnd) {
                                val p = chunkBuf[srcRowOffset + sx]
                                val r = (p ushr 16) and 0xFF
                                val g = (p ushr 8) and 0xFF
                                val b = p and 0xFF
                                // Integer BT.601 luma approximation: (77*R + 150*G + 29*B) >> 8
                                lumaSum += ((77 * r + 150 * g + 29 * b) ushr 8)
                            }
                        }
                        val count = rowSpan * colSpan
                        luma[outRowBase + tx] = (lumaSum / count).toInt().coerceIn(0, 255).toByte()
                    }
                }
                return GrayFrame(width = GRAY_WIDTH, height = targetH, luma = luma)
            } finally {
                tempSoft?.let { if (!it.isRecycled) it.recycle() }
            }
        }
    }
}
