package com.safeshot.app.capture.longshot

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import com.safeshot.app.model.CaptureTile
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
        val hitLimit: Boolean
    ) : AppendFrameOutcome()

    data class ReachedBottom(
        val screenCount: Int,
        val totalHeightPx: Int
    ) : AppendFrameOutcome()

    data class Mismatch(
        val reason: String,
        val screenCount: Int,
        val totalHeightPx: Int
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
class LongScreenshotStitcher(
    initialFrame: Bitmap,
    private val maxScreens: Int = DEFAULT_MAX_SCREENS,
    private val maxTotalHeightPx: Int = DEFAULT_MAX_TOTAL_HEIGHT_PX
) {
    private val bodyTiles = mutableListOf<CaptureTile>()
    private var lastFullFrame: Bitmap = initialFrame
    private var lastGray: GrayFrame = extractGrayFrame(initialFrame)
    private var lastBodyEndInLastFrame: Int = initialFrame.height
    private var hasSplitFirstFrameFooter: Boolean = false

    val imageWidth: Int = initialFrame.width
    var screenCount: Int = 1
        private set

    var totalBodyHeightPx: Int = initialFrame.height
        private set

    val estimatedTotalHeightPx: Int
        get() = totalBodyHeightPx + (lastFullFrame.height - lastBodyEndInLastFrame).coerceAtLeast(0)

    init {
        bodyTiles.add(CaptureTile(bitmap = initialFrame, topPx = 0))
    }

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
        maxTotalHeightPx: Int = DEFAULT_MAX_TOTAL_HEIGHT_PX
    ) : this(
        initialFrame = lastFullScreenFrame,
        maxScreens = maxScreens,
        maxTotalHeightPx = maxTotalHeightPx
    ) {
        bodyTiles.clear()
        bodyTiles.addAll(existingTiles)
        lastFullFrame = lastFullScreenFrame
        lastGray = extractGrayFrame(lastFullScreenFrame)
        lastBodyEndInLastFrame = lastBodyEndPx.coerceIn(1, lastFullScreenFrame.height)
        hasSplitFirstFrameFooter = existingTiles.size > 1 || lastBodyEndInLastFrame < lastFullScreenFrame.height
        screenCount = existingScreenCount.coerceAtLeast(1)
        totalBodyHeightPx = bodyTiles.maxOfOrNull { it.bottomPx } ?: lastFullScreenFrame.height
    }

    fun matchesCurrentViewport(candidateFrame: Bitmap): Boolean {
        if (candidateFrame.isRecycled || candidateFrame.width != imageWidth || candidateFrame.height <= 0) {
            return false
        }
        val candidateGray = extractGrayFrame(candidateFrame)
        return LongStitchAlgorithm.isSameViewport(lastGray, candidateGray)
    }

    fun appendFrame(
        nextFrame: Bitmap,
        scrollableBoundsHint: Rect? = null
    ): AppendFrameOutcome {
        if (nextFrame.isRecycled || nextFrame.width != imageWidth || nextFrame.height <= 0) {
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
                return AppendFrameOutcome.ReachedBottom(screenCount, estimatedTotalHeightPx)
            }
            is StitchDecision.Mismatch -> {
                return AppendFrameOutcome.Mismatch(decision.reason, screenCount, estimatedTotalHeightPx)
            }
            is StitchDecision.Aligned -> {
                val fixedBottomPx = (decision.fixedBottomRows * yScale).roundToInt()
                    .coerceIn(0, (nextFrame.height * 0.36f).roundToInt())
                val fixedTopPx = (decision.fixedTopRows * yScale).roundToInt()
                    .coerceIn(0, (nextFrame.height * 0.36f).roundToInt())
                val shiftPx = (decision.shiftRows * yScale).roundToInt()
                    .coerceAtLeast(1)

                val contentBottomPx = (nextFrame.height - fixedBottomPx).coerceIn(fixedTopPx + 16, nextFrame.height)
                val seamPxInPrev = if (decision.seamRowInPrev > 0) {
                    (decision.seamRowInPrev * yScale).roundToInt()
                        .coerceIn(fixedTopPx + shiftPx, contentBottomPx)
                } else {
                    contentBottomPx
                }

                var trimmedPrevBottomPx = 0
                if (!hasSplitFirstFrameFooter) {
                    hasSplitFirstFrameFooter = true
                    val targetBodyEnd0 = min(lastFullFrame.height - fixedBottomPx, seamPxInPrev).coerceIn(
                        (lastFullFrame.height * 0.35f).roundToInt(),
                        lastFullFrame.height
                    )
                    if (targetBodyEnd0 < lastFullFrame.height && bodyTiles.size == 1) {
                        val orig0 = bodyTiles[0].bitmap
                        val cropped0 = Bitmap.createBitmap(orig0, 0, 0, orig0.width, targetBodyEnd0)
                        bodyTiles[0] = CaptureTile(bitmap = cropped0, topPx = 0)
                        totalBodyHeightPx = targetBodyEnd0
                        lastBodyEndInLastFrame = targetBodyEnd0
                        trimmedPrevBottomPx = lastFullFrame.height - targetBodyEnd0
                    }
                } else if (seamPxInPrev < lastBodyEndInLastFrame && bodyTiles.isNotEmpty()) {
                    val trimTail = lastBodyEndInLastFrame - seamPxInPrev
                    val lastTile = bodyTiles.last()
                    if (trimTail > 0 && lastTile.height - trimTail >= 24) {
                        val croppedTail = Bitmap.createBitmap(
                            lastTile.bitmap,
                            0,
                            0,
                            lastTile.width,
                            lastTile.height - trimTail
                        )
                        bodyTiles[bodyTiles.lastIndex] = CaptureTile(bitmap = croppedTail, topPx = lastTile.topPx)
                        totalBodyHeightPx -= trimTail
                        lastBodyEndInLastFrame -= trimTail
                        trimmedPrevBottomPx = trimTail
                    }
                }

                // Exact pixel-accurate seam formula:
                // Row `lastBodyEndInLastFrame` in prev corresponds to `currNewStartY` in curr.
                val currNewStartY = (lastBodyEndInLastFrame - shiftPx).coerceIn(fixedTopPx, contentBottomPx)
                val availableNewH = contentBottomPx - currNewStartY
                if (availableNewH < 24) {
                    return AppendFrameOutcome.ReachedBottom(screenCount, estimatedTotalHeightPx)
                }

                // Respect maxTotalHeightPx budget cleanly (reserving space for final footer)
                val footerReserve = (nextFrame.height - contentBottomPx).coerceAtLeast(0)
                val remainingBudget = (maxTotalHeightPx - footerReserve - totalBodyHeightPx).coerceAtLeast(0)
                val clampedNewH = min(availableNewH, remainingBudget)
                if (clampedNewH < 24) {
                    return AppendFrameOutcome.ReachedBottom(screenCount, estimatedTotalHeightPx)
                }

                val newStripBitmap = Bitmap.createBitmap(nextFrame, 0, currNewStartY, imageWidth, clampedNewH)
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
                    height = haloHeightPx + clampedNewH
                )

                bodyTiles.add(newTile)
                totalBodyHeightPx += clampedNewH
                lastFullFrame = nextFrame
                lastGray = currGray
                lastBodyEndInLastFrame = currNewStartY + clampedNewH
                screenCount += 1

                val hitLimit = screenCount >= maxScreens || estimatedTotalHeightPx >= maxTotalHeightPx
                return AppendFrameOutcome.Appended(
                    newTile = newTile,
                    haloCropBitmap = haloCrop,
                    haloCropOriginY = haloOriginY,
                    totalBodyHeightPx = totalBodyHeightPx,
                    estimatedTotalHeightPx = estimatedTotalHeightPx,
                    screenCount = screenCount,
                    trimmedPrevBottomPx = trimmedPrevBottomPx,
                    hitLimit = hitLimit
                )
            }
        }
    }

    /**
     * Returns an immutable list of full-resolution vertical tiles including the final footer bar
     * (if any) appended once at the very bottom.
     */
    fun finalizeTiles(): Pair<List<CaptureTile>, CaptureTile?> {
        val out = ArrayList<CaptureTile>(bodyTiles.size + 1)
        out.addAll(bodyTiles)
        var footerTile: CaptureTile? = null
        val footerH = (lastFullFrame.height - lastBodyEndInLastFrame).coerceAtLeast(0)
        if (footerH > 0 && !lastFullFrame.isRecycled) {
            val footerBmp = Bitmap.createBitmap(
                lastFullFrame,
                0,
                lastBodyEndInLastFrame,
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
            screenCount = screenCount
        )
    }

    data class ResumeSnapshot(
        val bodyTiles: List<CaptureTile>,
        val lastFullFrame: Bitmap,
        val lastBodyEndInLastFrame: Int,
        val screenCount: Int
    )

    private fun buildRegionBitmap(
        existingTiles: List<CaptureTile>,
        appendedTile: CaptureTile,
        startY: Int,
        height: Int
    ): Bitmap {
        val safeH = height.coerceAtLeast(1)
        val out = Bitmap.createBitmap(imageWidth, safeH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val endY = startY + safeH
        val allTiles = existingTiles + appendedTile
        val srcRect = Rect()
        val dstRect = Rect()

        for (tile in allTiles) {
            if (tile.bitmap.isRecycled) continue
            val overlapTop = max(startY, tile.topPx)
            val overlapBottom = min(endY, tile.bottomPx)
            if (overlapBottom <= overlapTop) continue
            srcRect.set(0, overlapTop - tile.topPx, tile.width, overlapBottom - tile.topPx)
            dstRect.set(0, overlapTop - startY, tile.width, overlapBottom - startY)
            canvas.drawBitmap(tile.bitmap, srcRect, dstRect, null)
        }
        return out
    }

    companion object {
        const val DEFAULT_MAX_SCREENS = 12
        const val DEFAULT_MAX_TOTAL_HEIGHT_PX = 24_000
        const val SEAM_HALO_PX = 200
        private const val GRAY_WIDTH = 128
        private const val GRAY_MAX_HEIGHT = 1200

        /**
         * Extracts a fast 128px-wide grayscale frame from the inner `[4% .. 92%]` horizontal band
         * (excluding edge scrollbars that otherwise confuse static-row and SAD matching).
         */
        fun extractGrayFrame(bitmap: Bitmap): GrayFrame {
            val w = bitmap.width
            val h = bitmap.height
            val bandLeft = (w * 0.04f).roundToInt().coerceIn(0, (w - 1).coerceAtLeast(0))
            val bandRight = (w * 0.92f).roundToInt().coerceIn(bandLeft + 1, w)
            val bandW = (bandRight - bandLeft).coerceAtLeast(1)

            val targetH = min(h, GRAY_MAX_HEIGHT).coerceAtLeast(1)
            val croppedBand = Bitmap.createBitmap(bitmap, bandLeft, 0, bandW, h)
            val scaled = Bitmap.createScaledBitmap(croppedBand, GRAY_WIDTH, targetH, false)
            if (croppedBand !== bitmap && !croppedBand.isRecycled) {
                croppedBand.recycle()
            }

            val pixels = IntArray(GRAY_WIDTH * targetH)
            scaled.getPixels(pixels, 0, GRAY_WIDTH, 0, 0, GRAY_WIDTH, targetH)
            if (!scaled.isRecycled) {
                scaled.recycle()
            }

            val luma = ByteArray(GRAY_WIDTH * targetH)
            for (i in pixels.indices) {
                val p = pixels[i]
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                // Integer BT.601 luma approximation: (77*R + 150*G + 29*B) >> 8
                luma[i] = ((77 * r + 150 * g + 29 * b) ushr 8).toByte()
            }
            return GrayFrame(width = GRAY_WIDTH, height = targetH, luma = luma)
        }
    }
}
