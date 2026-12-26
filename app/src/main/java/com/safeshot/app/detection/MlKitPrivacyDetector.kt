package com.safeshot.app.detection

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.safeshot.app.model.RedactionItem
import com.safeshot.app.model.RedactionSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min

/**
 * 100% offline Layer 4 privacy detector powered by bundled ML Kit models:
 * - Chinese + Latin Text Recognition + SensitiveTextRuleEngine
 * - Fast Face Detection (catches portraits and chat avatars)
 * - QR & Barcode Scanning (payment codes, profile codes, shipping barcodes)
 *
 * All three engines execute concurrently so detection completes inside Phase 1 of LumaVeil.
 */
class MlKitPrivacyDetector @JvmOverloads constructor(
    private val customKeywordsProvider: () -> List<String> = { emptyList() }
) : PrivacyDetector {

    @Volatile
    private var onnxNerDetector: OnnxNerDetector? = null

    fun attachContext(context: Context) {
        val detector = OnnxNerDetector.getInstance(context.applicationContext)
        onnxNerDetector = detector
        detector.warmUpAsync()
    }

    private val textRecognizer: TextRecognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    private val faceDetector: FaceDetector by lazy {
        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
            .setMinFaceSize(0.04f)
            .build()
        FaceDetection.getClient(options)
    }

    private val barcodeScanner: BarcodeScanner by lazy {
        val options = BarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_ALL_FORMATS)
            .build()
        BarcodeScanning.getClient(options)
    }

    override suspend fun detect(bitmap: Bitmap): List<RedactionItem> = coroutineScope {
        if (bitmap.isRecycled || bitmap.width < 16 || bitmap.height < 16) {
            return@coroutineScope emptyList()
        }

        val inputImage = InputImage.fromBitmap(bitmap, 0)
        val imgW = bitmap.width
        val imgH = bitmap.height

        val ocrDeferred = async {
            try {
                val customKeywords = customKeywordsProvider()
                val ocrText = textRecognizer.process(inputImage).awaitResult()
                val regexItems = SensitiveTextRuleEngine.extractFromOcr(ocrText, imgW, imgH, customKeywords)
                val nerItems = try {
                    onnxNerDetector?.extractFromOcr(ocrText, imgW, imgH).orEmpty()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Throwable) {
                    Log.w(TAG, "ONNX NER extraction failed", e)
                    emptyList()
                }
                val dedupedOcr = deduplicateOverlapping(regexItems + nerItems)
                expandAndSeparateOcrItems(dedupedOcr, imgW, imgH)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                Log.w(TAG, "ML Kit Chinese OCR failed", e)
                emptyList()
            }
        }

        val faceDeferred = async {
            try {
                val faces = faceDetector.process(inputImage).awaitResult()
                faces.mapIndexedNotNull { idx, face ->
                    val b = face.boundingBox
                    val padX = b.width() * 0.08f
                    val padY = b.height() * 0.10f
                    val rect = RectF(
                        (b.left - padX).coerceIn(0f, imgW.toFloat()),
                        (b.top - padY).coerceIn(0f, imgH.toFloat()),
                        (b.right + padX).coerceIn(0f, imgW.toFloat()),
                        (b.bottom + padY).coerceIn(0f, imgH.toFloat())
                    )
                    if (rect.width() < 16f || rect.height() < 16f) return@mapIndexedNotNull null
                    RedactionItem(
                        id = "auto_face_${idx + 1}",
                        bounds = rect,
                        label = "Face",
                        source = RedactionSource.AUTO_VISION,
                        isEnabled = true
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                Log.w(TAG, "ML Kit Face Detection failed", e)
                emptyList()
            }
        }

        val barcodeDeferred = async {
            try {
                val barcodes = barcodeScanner.process(inputImage).awaitResult()
                barcodes.mapIndexedNotNull { idx, barcode ->
                    val b = barcode.boundingBox ?: return@mapIndexedNotNull null
                    val pad = max(4f, min(b.width(), b.height()) * 0.04f)
                    val rect = RectF(
                        (b.left - pad).coerceIn(0f, imgW.toFloat()),
                        (b.top - pad).coerceIn(0f, imgH.toFloat()),
                        (b.right + pad).coerceIn(0f, imgW.toFloat()),
                        (b.bottom + pad).coerceIn(0f, imgH.toFloat())
                    )
                    if (rect.width() < 16f || rect.height() < 16f) return@mapIndexedNotNull null
                    val label = if (barcode.format == Barcode.FORMAT_QR_CODE) "QR Code" else "Barcode"
                    RedactionItem(
                        id = "auto_code_${idx + 1}",
                        bounds = rect,
                        label = label,
                        source = RedactionSource.AUTO_VISION,
                        isEnabled = true
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                Log.w(TAG, "ML Kit Barcode Scanning failed", e)
                emptyList()
            }
        }

        val combined = ocrDeferred.await() + faceDeferred.await() + barcodeDeferred.await()
        deduplicateOverlapping(combined)
    }

    /**
     * Applies uniform dp-scaled padding (3.5dp horizontal, 2.0dp vertical) to OCR text boxes
     * while preserving at least a 2.0dp vertical breathing gap between stacked lines without
     * ever shrinking inside a box's raw glyph bounds.
     */
    private fun expandAndSeparateOcrItems(
        rawItems: List<RedactionItem>,
        imgW: Int,
        imgH: Int
    ): List<RedactionItem> {
        if (rawItems.isEmpty()) return rawItems

        val density = (imgW / 360f).coerceIn(1.5f, 4.5f)
        val padX = 3.5f * density
        val padY = 2.0f * density
        val minGapY = 2.0f * density
        val maxW = imgW.toFloat()
        val maxH = imgH.toFloat()

        val expanded = rawItems.map { item ->
            val r = item.bounds
            RectF(
                (r.left - padX).coerceIn(0f, maxW),
                (r.top - padY).coerceIn(0f, maxH),
                (r.right + padX).coerceIn(0f, maxW),
                (r.bottom + padY).coerceIn(0f, maxH)
            )
        }

        val order = rawItems.indices.sortedBy { rawItems[it].bounds.top }
        for (idxPos in order.indices) {
            val i = order[idxPos]
            val rawA = rawItems[i].bounds
            val expA = expanded[i]
            for (nextPos in (idxPos + 1) until order.size) {
                val j = order[nextPos]
                val rawB = rawItems[j].bounds
                if (rawB.top - padY >= expA.bottom + minGapY) break
                if (rawB.top < rawA.centerY()) continue

                val expB = expanded[j]
                if (expA.right <= expB.left || expB.right <= expA.left) continue

                if (expB.top - expA.bottom < minGapY) {
                    val mid = (rawA.bottom + rawB.top) * 0.5f
                    val halfGap = minGapY * 0.5f
                    expA.bottom = min(expA.bottom, max(rawA.bottom, mid - halfGap))
                    expB.top = max(expB.top, min(rawB.top, mid + halfGap))
                }
            }
        }

        return rawItems.mapIndexed { idx, item ->
            item.copy(bounds = expanded[idx])
        }
    }

    /**
     * Merges near-duplicate boxes (e.g. a bank card matched by both standalone Luhn rule
     * and labeled account rule) so the user never gets stacked boxes on the same region.
     */
    private fun deduplicateOverlapping(items: List<RedactionItem>): List<RedactionItem> {
        if (items.size <= 1) return items
        val kept = mutableListOf<RedactionItem>()
        for (candidate in items) {
            val existingIdx = kept.indexOfFirst { existing ->
                computeIoU(existing.bounds, candidate.bounds) >= 0.65f ||
                    isMostlyContained(candidate.bounds, existing.bounds) ||
                    isMostlyContained(existing.bounds, candidate.bounds)
            }
            if (existingIdx < 0) {
                kept.add(candidate)
            } else {
                val existing = kept[existingIdx]
                // Keep the higher-priority box: Custom Keyword > specific regex/vision > generic Account ID
                val customLabel = SensitiveTextRuleEngine.CUSTOM_KEYWORD_LABEL
                val preferCandidate = when {
                    existing.label == customLabel -> false
                    candidate.label == customLabel -> true
                    else -> existing.label == "Account ID" && candidate.label != "Account ID"
                }
                val winner = if (preferCandidate) candidate else existing
                val loser = if (preferCandidate) existing else candidate
                val resolved = if (
                    computeIoU(winner.bounds, loser.bounds) < 0.65f &&
                    isMostlyContained(winner.bounds, loser.bounds)
                ) {
                    // Preserve full coverage when a smaller winner (e.g. Custom Keyword) is inside a larger sensitive box
                    winner.copy(
                        bounds = RectF(
                            min(winner.bounds.left, loser.bounds.left),
                            min(winner.bounds.top, loser.bounds.top),
                            max(winner.bounds.right, loser.bounds.right),
                            max(winner.bounds.bottom, loser.bounds.bottom)
                        )
                    )
                } else {
                    winner
                }
                kept[existingIdx] = resolved
            }
        }
        return kept
    }

    private fun computeIoU(a: RectF, b: RectF): Float {
        val interLeft = max(a.left, b.left)
        val interTop = max(a.top, b.top)
        val interRight = min(a.right, b.right)
        val interBottom = min(a.bottom, b.bottom)
        val interW = (interRight - interLeft).coerceAtLeast(0f)
        val interH = (interBottom - interTop).coerceAtLeast(0f)
        val interArea = interW * interH
        if (interArea <= 0f) return 0f
        val unionArea = (a.width() * a.height()) + (b.width() * b.height()) - interArea
        return if (unionArea > 0f) interArea / unionArea else 0f
    }

    companion object {
        private const val TAG = "MlKitPrivacyDetector"

        private fun isMostlyContained(inner: RectF, outer: RectF): Boolean {
            val innerArea = inner.width() * inner.height()
            if (innerArea <= 0f) return false
            val interW = (min(inner.right, outer.right) - max(inner.left, outer.left)).coerceAtLeast(0f)
            val interH = (min(inner.bottom, outer.bottom) - max(inner.top, outer.top)).coerceAtLeast(0f)
            return (interW * interH) / innerArea >= 0.85f
        }

        private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
            addOnSuccessListener { result ->
                if (cont.isActive) cont.resume(result)
            }
            addOnFailureListener { exception ->
                if (cont.isActive) cont.resumeWithException(exception)
            }
            addOnCanceledListener {
                if (cont.isActive) cont.cancel()
            }
        }
    }
}
