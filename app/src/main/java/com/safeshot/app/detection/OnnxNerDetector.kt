package com.safeshot.app.detection

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import com.google.mlkit.vision.text.Text
import com.safeshot.app.model.RedactionItem
import com.safeshot.app.model.RedactionSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.LongBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.exp

/**
 * Layer 4b offline Chinese NER detector backed by ONNX Runtime and a quantized
 * CLUENER2020 RoBERTa token-classification model pushed to app-specific external files.
 *
 * Designed as an application-scoped singleton:
 * - Zero INTERNET permission and zero runtime downloads.
 * - Loads the model strictly by file path (never reads bytes into JVM heap).
 * - Gracefully falls back to empty results when the model or assets are absent.
 * - Deterministically closes every OnnxTensor and OrtSession.Result after each chunk.
 */
class OnnxNerDetector private constructor(
    private val appContext: Context
) {

    private class LoadedRuntime(
        val env: OrtEnvironment,
        val session: OrtSession,
        val vocab: Map<String, Long>,
        val labels: Array<String>,
        val clsId: Long,
        val sepId: Long,
        val unkId: Long,
        val separatorId: Long
    )

    private data class TokenizedChunk(
        val lines: List<Text.Line>,
        val inputIds: LongArray,
        val attentionMask: LongArray,
        val tokenTypeIds: LongArray,
        val tokenToLineIdx: IntArray,
        val tokenToCharIdx: IntArray
    )

    private data class RawSpan(
        val lineIdx: Int,
        val startToken: Int,
        val endToken: Int,
        val entityType: String,
        val avgConfidence: Float
    )

    private val initLock = Any()
    private val runLock = Any()
    private val warmUpStarted = AtomicBoolean(false)
    private val warmUpScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var runtime: LoadedRuntime? = null

    @Volatile
    private var missingModelLogged = false

    @Volatile
    private var missingAssetsLogged = false

    /**
     * Triggers a single background load attempt if the model file is already present on device.
     */
    fun warmUpAsync() {
        if (runtime != null) return
        if (!warmUpStarted.compareAndSet(false, true)) return
        warmUpScope.launch {
            getOrLoadRuntime()
        }
    }

    /**
     * Runs offline Chinese NER over ML Kit OCR lines and maps detected spans back onto
     * tight character/element bounding boxes.
     *
     * @param deadlineNanoTime Optional monotonic [System.nanoTime] soft deadline. If reached
     *   before or between chunks, remaining chunks are skipped without throwing.
     * @param allowBlockingModelLoad When false, skips synchronous cold model initialization
     *   (triggering [warmUpAsync] in the background instead) so live capture never stalls.
     */
    fun extractFromOcr(
        ocrText: Text,
        imageWidth: Int,
        imageHeight: Int,
        deadlineNanoTime: Long? = null,
        allowBlockingModelLoad: Boolean = true
    ): List<RedactionItem> {
        if (imageWidth <= 0 || imageHeight <= 0) return emptyList()
        if (isPastDeadline(deadlineNanoTime)) return emptyList()

        val loaded = if (allowBlockingModelLoad) {
            getOrLoadRuntime()
        } else {
            runtime ?: run {
                warmUpAsync()
                null
            }
        } ?: return emptyList()

        val statusBarCutoffY = imageHeight * STATUS_BAR_CUTOFF_RATIO

        val eligibleLines = mutableListOf<Text.Line>()
        for (block in ocrText.textBlocks) {
            for (line in block.lines) {
                val lineBox = line.boundingBox ?: continue
                if (lineBox.bottom <= statusBarCutoffY) continue
                val nonWhitespaceCount = line.text.count { !it.isWhitespace() }
                if (nonWhitespaceCount < MIN_LINE_NON_WS_CHARS) continue
                eligibleLines.add(line)
            }
        }
        if (eligibleLines.isEmpty()) return emptyList()

        val chunks = buildChunks(eligibleLines, loaded)
        if (chunks.isEmpty()) return emptyList()

        val results = mutableListOf<RedactionItem>()
        var seq = 1

        for (chunk in chunks) {
            if (isPastDeadline(deadlineNanoTime)) break
            val spans = runChunkInference(loaded, chunk, deadlineNanoTime)
            for (span in spans) {
                val displayLabel = PRIVACY_ENTITY_LABELS[span.entityType] ?: continue
                if (span.avgConfidence < MIN_CONFIDENCE) continue

                val line = chunk.lines.getOrNull(span.lineIdx) ?: continue
                val lineText = line.text
                var startCharIdx = chunk.tokenToCharIdx[span.startToken]
                var endCharIdx = chunk.tokenToCharIdx[span.endToken]
                if (startCharIdx < 0 || endCharIdx < startCharIdx || endCharIdx >= lineText.length) {
                    continue
                }

                // Trim leading/trailing whitespace or edge punctuation.
                while (startCharIdx <= endCharIdx && isTrimmableEdgeChar(lineText[startCharIdx])) {
                    startCharIdx++
                }
                while (endCharIdx >= startCharIdx && isTrimmableEdgeChar(lineText[endCharIdx])) {
                    endCharIdx--
                }
                if (startCharIdx > endCharIdx) continue

                val spanText = lineText.substring(startCharIdx, endCharIdx + 1)
                if (!isValidEntitySpan(spanText, span.entityType)) continue

                val rect = SensitiveTextRuleEngine.resolveSubRangeRect(
                    line = line,
                    startIdx = startCharIdx,
                    endIdx = endCharIdx,
                    imageWidth = imageWidth,
                    imageHeight = imageHeight
                ) ?: continue

                results.add(
                    RedactionItem(
                        id = "auto_ner_${seq++}",
                        bounds = rect,
                        label = displayLabel,
                        source = RedactionSource.AUTO_OCR,
                        isEnabled = true
                    )
                )
            }
        }

        return results
    }

    private fun getOrLoadRuntime(): LoadedRuntime? {
        runtime?.let { return it }

        synchronized(initLock) {
            runtime?.let { return it }

            val externalDir = appContext.getExternalFilesDir(null)
            val modelFile = if (externalDir != null) File(externalDir, MODEL_FILE_NAME) else null
            if (modelFile == null || !modelFile.exists() || !modelFile.isFile || modelFile.length() <= 0L) {
                if (!missingModelLogged) {
                    missingModelLogged = true
                    Log.i(
                        TAG,
                        "ONNX NER model not found at ${modelFile?.absolutePath ?: MODEL_FILE_NAME}; " +
                                "skipping Layer 4b NER until pushed."
                    )
                }
                return null
            }

            val vocab = loadVocab()
            val labels = loadLabels()
            if (vocab.isNullOrEmpty() || labels.isNullOrEmpty()) {
                if (!missingAssetsLogged) {
                    missingAssetsLogged = true
                    Log.i(
                        TAG,
                        "ONNX NER assets ($VOCAB_ASSET_NAME / $LABELS_ASSET_NAME) missing or invalid; " +
                                "skipping Layer 4b NER."
                    )
                }
                return null
            }

            val clsId = vocab["[CLS]"] ?: DEFAULT_CLS_ID
            val sepId = vocab["[SEP]"] ?: DEFAULT_SEP_ID
            val unkId = vocab["[UNK]"] ?: DEFAULT_UNK_ID
            val separatorId = vocab["，"] ?: vocab[","] ?: sepId

            return runCatching {
                val env = OrtEnvironment.getEnvironment()
                val session = OrtSession.SessionOptions().use { opts ->
                    opts.setIntraOpNumThreads(INTRA_OP_THREADS)
                    opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    // Load strictly by file path to avoid copying ~100 MB into JVM heap.
                    env.createSession(modelFile.absolutePath, opts)
                }
                Log.i(TAG, "Loaded ONNX NER model from ${modelFile.absolutePath} (${labels.size} labels)")
                LoadedRuntime(
                    env = env,
                    session = session,
                    vocab = vocab,
                    labels = labels,
                    clsId = clsId,
                    sepId = sepId,
                    unkId = unkId,
                    separatorId = separatorId
                ).also { loaded ->
                    runtime = loaded
                }
            }.onFailure { e ->
                Log.w(TAG, "Failed to initialize ONNX NER session from ${modelFile.absolutePath}", e)
            }.getOrNull()
        }
    }

    private fun loadVocab(): Map<String, Long>? {
        return runCatching {
            val map = HashMap<String, Long>(24_000)
            appContext.assets.open(VOCAB_ASSET_NAME).use { input ->
                BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { reader ->
                    var index = 0L
                    while (true) {
                        val token = reader.readLine() ?: break
                        if (token.isNotEmpty() && !map.containsKey(token)) {
                            map[token] = index
                        }
                        index++
                    }
                }
            }
            map
        }.getOrNull()
    }

    private fun loadLabels(): Array<String>? {
        return runCatching {
            val raw = appContext.assets.open(LABELS_ASSET_NAME).use { input ->
                input.bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
            val json = JSONObject(raw)
            val entries = mutableListOf<Pair<Int, String>>()
            val keys = json.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val idx = key.toIntOrNull() ?: continue
                entries.add(idx to json.getString(key))
            }
            if (entries.isEmpty()) return null
            val maxIdx = entries.maxOf { it.first }
            val result = Array(maxIdx + 1) { "O" }
            for ((idx, label) in entries) {
                result[idx] = label
            }
            result
        }.getOrNull()
    }

    private fun buildChunks(
        lines: List<Text.Line>,
        loaded: LoadedRuntime
    ): List<TokenizedChunk> {
        val chunks = mutableListOf<TokenizedChunk>()

        var chunkLines = mutableListOf<Text.Line>()
        var ids = ArrayList<Long>(MAX_CHUNK_TOKENS + 2)
        var lineIndices = ArrayList<Int>(MAX_CHUNK_TOKENS + 2)
        var charIndices = ArrayList<Int>(MAX_CHUNK_TOKENS + 2)

        fun startNewChunk() {
            chunkLines = mutableListOf()
            ids = ArrayList(MAX_CHUNK_TOKENS + 2)
            lineIndices = ArrayList(MAX_CHUNK_TOKENS + 2)
            charIndices = ArrayList(MAX_CHUNK_TOKENS + 2)
            ids.add(loaded.clsId)
            lineIndices.add(-1)
            charIndices.add(-1)
        }

        fun flushChunk() {
            if (ids.size <= 1) return
            ids.add(loaded.sepId)
            lineIndices.add(-1)
            charIndices.add(-1)

            val seqLen = ids.size
            val inputIds = LongArray(seqLen) { ids[it] }
            val attentionMask = LongArray(seqLen) { 1L }
            val tokenTypeIds = LongArray(seqLen) { 0L }
            val tokenToLineIdx = IntArray(seqLen) { lineIndices[it] }
            val tokenToCharIdx = IntArray(seqLen) { charIndices[it] }

            chunks.add(
                TokenizedChunk(
                    lines = chunkLines,
                    inputIds = inputIds,
                    attentionMask = attentionMask,
                    tokenTypeIds = tokenTypeIds,
                    tokenToLineIdx = tokenToLineIdx,
                    tokenToCharIdx = tokenToCharIdx
                )
            )
            startNewChunk()
        }

        startNewChunk()
        var previousLineEndedWithPunctuation = true

        for (line in lines) {
            val text = line.text
            // Collect non-whitespace characters mapped to their exact original character index.
            val tokenChars = ArrayList<Char>(text.length)
            val originalCharPositions = ArrayList<Int>(text.length)
            for (i in text.indices) {
                val ch = text[i]
                if (ch.isWhitespace()) continue
                tokenChars.add(ch)
                originalCharPositions.add(i)
            }
            if (tokenChars.isEmpty()) continue

            var offset = 0
            while (offset < tokenChars.size) {
                val currentPayloadLen = ids.size - 1
                val needSeparator = chunkLines.isNotEmpty() && !previousLineEndedWithPunctuation
                val remainingCapacity = MAX_CHUNK_TOKENS - currentPayloadLen - if (needSeparator) 1 else 0

                if (remainingCapacity <= 0 || (chunkLines.isNotEmpty() && offset == 0 && tokenChars.size > remainingCapacity && tokenChars.size <= MAX_CHUNK_TOKENS)) {
                    flushChunk()
                    previousLineEndedWithPunctuation = true
                    continue
                }

                if (chunkLines.isNotEmpty() && !previousLineEndedWithPunctuation) {
                    ids.add(loaded.separatorId)
                    lineIndices.add(-1)
                    charIndices.add(-1)
                }

                val takeCount = minOf(tokenChars.size - offset, MAX_CHUNK_TOKENS - (ids.size - 1))
                val localLineIdx = chunkLines.size
                chunkLines.add(line)

                for (k in 0 until takeCount) {
                    val ch = tokenChars[offset + k]
                    val origIdx = originalCharPositions[offset + k]
                    val lookupKey = if (ch in 'A'..'Z') ch.lowercaseChar().toString() else ch.toString()
                    ids.add(loaded.vocab[lookupKey] ?: loaded.unkId)
                    lineIndices.add(localLineIdx)
                    charIndices.add(origIdx)
                }

                val lastChar = tokenChars[offset + takeCount - 1]
                previousLineEndedWithPunctuation = lastChar in LINE_BREAK_PUNCTUATION
                offset += takeCount

                if (ids.size - 1 >= MAX_CHUNK_TOKENS) {
                    flushChunk()
                    previousLineEndedWithPunctuation = true
                }
            }
        }

        flushChunk()
        return chunks
    }

    private fun runChunkInference(
        loaded: LoadedRuntime,
        chunk: TokenizedChunk,
        deadlineNanoTime: Long?
    ): List<RawSpan> {
        if (isPastDeadline(deadlineNanoTime)) return emptyList()
        val seqLen = chunk.inputIds.size
        val numLabels = loaded.labels.size
        val shape = longArrayOf(1L, seqLen.toLong())

        return runCatching {
            synchronized(runLock) {
                if (isPastDeadline(deadlineNanoTime)) return emptyList()
                OnnxTensor.createTensor(loaded.env, LongBuffer.wrap(chunk.inputIds), shape).use { inputIdsTensor ->
                    OnnxTensor.createTensor(loaded.env, LongBuffer.wrap(chunk.attentionMask), shape)
                        .use { attentionMaskTensor ->
                            OnnxTensor.createTensor(loaded.env, LongBuffer.wrap(chunk.tokenTypeIds), shape)
                                .use { tokenTypeIdsTensor ->
                                    val inputs = mapOf(
                                        "input_ids" to inputIdsTensor,
                                        "attention_mask" to attentionMaskTensor,
                                        "token_type_ids" to tokenTypeIdsTensor
                                    )
                                    loaded.session.run(inputs).use { result ->
                                        val logitsTensor = result.get(0) as? OnnxTensor ?: return emptyList()
                                        val outShape = logitsTensor.info.shape
                                        if (outShape.size != 3 || outShape[1] < seqLen || outShape[2] != numLabels.toLong()) {
                                            Log.w(TAG, "Unexpected logits shape: ${outShape.contentToString()}")
                                            return emptyList()
                                        }
                                        val buffer = logitsTensor.floatBuffer
                                        decodeLogits(
                                            logitsBuffer = buffer,
                                            seqLen = seqLen,
                                            numLabels = numLabels,
                                            labels = loaded.labels,
                                            tokenToLineIdx = chunk.tokenToLineIdx
                                        )
                                    }
                                }
                        }
                }
            }
        }.onFailure { e ->
            Log.w(TAG, "ONNX NER inference failed for chunk of length $seqLen", e)
        }.getOrDefault(emptyList())
    }

    private fun decodeLogits(
        logitsBuffer: java.nio.FloatBuffer,
        seqLen: Int,
        numLabels: Int,
        labels: Array<String>,
        tokenToLineIdx: IntArray
    ): List<RawSpan> {
        val spans = mutableListOf<RawSpan>()

        var activeType: String? = null
        var activeLineIdx = -1
        var activeStart = -1
        var activeEnd = -1
        var probSum = 0f
        var tokenCount = 0

        fun closeActiveSpan() {
            val type = activeType
            if (type != null && activeLineIdx >= 0 && activeStart >= 0 && activeEnd >= activeStart && tokenCount > 0) {
                spans.add(
                    RawSpan(
                        lineIdx = activeLineIdx,
                        startToken = activeStart,
                        endToken = activeEnd,
                        entityType = type,
                        avgConfidence = probSum / tokenCount
                    )
                )
            }
            activeType = null
            activeLineIdx = -1
            activeStart = -1
            activeEnd = -1
            probSum = 0f
            tokenCount = 0
        }

        // Exclude [CLS] at index 0 and [SEP] at index seqLen - 1.
        for (t in 1 until seqLen - 1) {
            val lineIdx = tokenToLineIdx[t]
            if (lineIdx < 0) {
                closeActiveSpan()
                continue
            }
            if (activeType != null && lineIdx != activeLineIdx) {
                closeActiveSpan()
            }

            val rowOffset = t * numLabels
            var bestClass = 0
            var maxLogit = Float.NEGATIVE_INFINITY
            for (c in 0 until numLabels) {
                val logit = logitsBuffer.get(rowOffset + c)
                if (logit > maxLogit) {
                    maxLogit = logit
                    bestClass = c
                }
            }

            var sumExp = 0.0
            for (c in 0 until numLabels) {
                val logit = logitsBuffer.get(rowOffset + c)
                sumExp += exp((logit - maxLogit).toDouble())
            }
            val bestProb = if (sumExp > 0.0) (1.0 / sumExp).toFloat() else 0f

            val rawTag = labels.getOrElse(bestClass) { "O" }
            if (rawTag == "O" || rawTag == "PAD" || rawTag.length < 3 || rawTag[1] != '-') {
                closeActiveSpan()
                continue
            }

            val prefix = rawTag[0]
            val entityType = rawTag.substring(2).lowercase()

            when (prefix) {
                'S' -> {
                    closeActiveSpan()
                    spans.add(
                        RawSpan(
                            lineIdx = lineIdx,
                            startToken = t,
                            endToken = t,
                            entityType = entityType,
                            avgConfidence = bestProb
                        )
                    )
                }

                'B' -> {
                    closeActiveSpan()
                    activeType = entityType
                    activeLineIdx = lineIdx
                    activeStart = t
                    activeEnd = t
                    probSum = bestProb
                    tokenCount = 1
                }

                'I', 'M' -> {
                    if (activeType == entityType && activeLineIdx == lineIdx) {
                        activeEnd = t
                        probSum += bestProb
                        tokenCount++
                    } else {
                        closeActiveSpan()
                        activeType = entityType
                        activeLineIdx = lineIdx
                        activeStart = t
                        activeEnd = t
                        probSum = bestProb
                        tokenCount = 1
                    }
                }

                'E' -> {
                    if (activeType == entityType && activeLineIdx == lineIdx) {
                        activeEnd = t
                        probSum += bestProb
                        tokenCount++
                        closeActiveSpan()
                    } else {
                        closeActiveSpan()
                        spans.add(
                            RawSpan(
                                lineIdx = lineIdx,
                                startToken = t,
                                endToken = t,
                                entityType = entityType,
                                avgConfidence = bestProb
                            )
                        )
                    }
                }

                else -> {
                    closeActiveSpan()
                }
            }
        }

        closeActiveSpan()
        return spans
    }

    private fun isValidEntitySpan(text: String, entityType: String): Boolean {
        if (text.length < 2) return false
        if (text in UI_CHROME_STOPLIST) return false
        if (entityType == "name" && text.length > MAX_NAME_LENGTH) return false
        val hasLetterOrCjk = text.any { it.isLetter() || isCjkIdeograph(it) }
        return hasLetterOrCjk
    }

    private fun isTrimmableEdgeChar(ch: Char): Boolean {
        return ch.isWhitespace() || ch in EDGE_TRIM_CHARS
    }

    private fun isPastDeadline(deadlineNanoTime: Long?): Boolean {
        return deadlineNanoTime != null && (System.nanoTime() - deadlineNanoTime) >= 0L
    }

    private fun isCjkIdeograph(ch: Char): Boolean {
        val code = ch.code
        return code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF
    }

    companion object {
        private const val TAG = "OnnxNerDetector"
        private const val MODEL_FILE_NAME = "ner_cluener_int8.onnx"
        private const val VOCAB_ASSET_NAME = "vocab.txt"
        private const val LABELS_ASSET_NAME = "labels.json"

        private const val DEFAULT_CLS_ID = 101L
        private const val DEFAULT_SEP_ID = 102L
        private const val DEFAULT_UNK_ID = 100L

        private const val INTRA_OP_THREADS = 4
        private const val MAX_CHUNK_TOKENS = 450
        private const val MIN_LINE_NON_WS_CHARS = 2
        private const val MIN_CONFIDENCE = 0.72f
        private const val MAX_NAME_LENGTH = 16
        private const val STATUS_BAR_CUTOFF_RATIO = 0.036f

        private val LINE_BREAK_PUNCTUATION = setOf(':', '：', ',', '，', '.', '。', ';', '；', '|', '/')
        private val EDGE_TRIM_CHARS = setOf(
            ':', '：', ',', '，', '.', '。', ';', '；', '|', '/',
            '!', '！', '?', '？', '"', '\'', '“', '”', '‘', '’',
            '(', ')', '（', '）', '[', ']', '【', '】', '<', '>', '《', '》',
            '·', '•', '-', '—', '_'
        )

        private val PRIVACY_ENTITY_LABELS = mapOf(
            "name" to "Name",
            "address" to "Address",
            "company" to "Company",
            "organization" to "Organization",
            "government" to "Government"
        )

        private val UI_CHROME_STOPLIST = setOf(
            "微信", "支付宝", "QQ", "淘宝", "京东", "美团", "抖音", "设置",
            "中国移动", "中国联通", "中国电信", "电子转账回单", "顺丰", "快递",
            "返回", "确定", "取消", "发送", "搜索", "编辑", "删除", "分享", "保存",
            "消息", "通讯录", "发现", "朋友圈", "公众号", "小程序",
            "今天", "昨天", "刚刚", "上午", "下午"
        )

        @Volatile
        private var instance: OnnxNerDetector? = null

        fun getInstance(context: Context): OnnxNerDetector {
            instance?.let { return it }
            return synchronized(this) {
                instance ?: OnnxNerDetector(context.applicationContext).also { instance = it }
            }
        }
    }
}
