package com.safeshot.app.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import com.safeshot.app.model.CaptureResult
import com.safeshot.app.model.CaptureSource
import com.safeshot.app.model.CaptureTile
import com.safeshot.app.model.EditorDocument
import com.safeshot.app.model.RedactionItem
import com.safeshot.app.model.RedactionSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

sealed class Frame1ScanOutcome {
    data class Completed(val document: EditorDocument) : Frame1ScanOutcome()
    data class Failed(val reason: String) : Frame1ScanOutcome()
}

data class PersistedLongResumeState(
    val capturedAtMillis: Long,
    val bodyTileCount: Int,
    val lastBodyEndInLastFrame: Int,
    val screenCount: Int,
    val lastFullFrame: Bitmap,
    val lastContentBottomInLastFrame: Int = lastBodyEndInLastFrame
)

/**
 * In-memory + Disk L2 screenshot session store.
 * Avoids TransactionTooLargeException on Intent handoffs and survives Android process death.
 */
object CaptureSessionStore {
    private const val SESSION_CACHE_DIR = "session_cache"
    private const val CAPTURE_FILE_NAME = "latest_capture.png"
    private const val TILE_FILE_PREFIX = "latest_tile_"
    private const val RESUME_FRAME_FILE_NAME = "latest_resume_frame.png"
    private const val META_FILE_NAME = "latest_meta.json"
    private const val MAX_META_FILE_BYTES = 2L * 1024L * 1024L
    private const val MAX_DECODE_PIXELS = 60_000_000L

    private val _latestResult = MutableStateFlow<CaptureResult?>(null)
    val latestResult: StateFlow<CaptureResult?> = _latestResult.asStateFlow()

    @Volatile
    private var latestResumeState: PersistedLongResumeState? = null

    private val pendingScanLock = Any()
    private var pendingScanCapturedAtMillis: Long = -1L
    private var pendingScanDeferred: Deferred<Frame1ScanOutcome>? = null

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeGeneration = AtomicLong(0L)
    private val diskLock = Any()
    private var pendingWriteJob: Job? = null

    @JvmOverloads
    fun update(
        result: CaptureResult,
        context: Context? = null,
        persistToDisk: Boolean = true,
        resumeState: PersistedLongResumeState? = null
    ) {
        _latestResult.value = result
        synchronized(pendingScanLock) {
            if (pendingScanCapturedAtMillis != result.capturedAtMillis) {
                pendingScanCapturedAtMillis = -1L
                pendingScanDeferred = null
            }
        }
        val validResume = resumeState?.takeIf {
            !it.lastFullFrame.isRecycled &&
                it.capturedAtMillis == result.capturedAtMillis &&
                it.bodyTileCount >= 1 &&
                it.lastBodyEndInLastFrame >= 1 &&
                it.screenCount >= 1
        }
        latestResumeState = validResume
        if (!persistToDisk) return

        val generation = writeGeneration.incrementAndGet()
        val appContext = context?.applicationContext

        synchronized(diskLock) {
            pendingWriteJob?.cancel()
            pendingWriteJob = null

            if (appContext == null) {
                return
            }

            if (result.error != null || !result.hasValidImage) {
                deleteSessionCacheFilesLocked(appContext)
                return
            }

            val tilesSnapshot = result.effectiveTiles
            pendingWriteJob = ioScope.launch {
                persistCaptureToDisk(
                    context = appContext,
                    result = result,
                    tiles = tilesSnapshot,
                    resumeState = validResume,
                    generation = generation
                )
            }
        }
    }

    fun loadResumeState(context: Context, expectedCapturedAtMillis: Long): PersistedLongResumeState? {
        latestResumeState?.takeIf {
            it.capturedAtMillis == expectedCapturedAtMillis && !it.lastFullFrame.isRecycled
        }?.let { return it }

        val appContext = context.applicationContext
        return synchronized(diskLock) {
            latestResumeState?.takeIf {
                it.capturedAtMillis == expectedCapturedAtMillis && !it.lastFullFrame.isRecycled
            }?.let { return@synchronized it }

            val dir = sessionCacheDir(appContext)
            val metaFile = File(dir, META_FILE_NAME)
            val resumeFile = File(dir, RESUME_FRAME_FILE_NAME)
            if (!metaFile.isFile || !resumeFile.isFile) {
                return@synchronized null
            }

            try {
                val metaLength = metaFile.length()
                if (metaLength <= 0L || metaLength > MAX_META_FILE_BYTES) {
                    return@synchronized null
                }
                val parsed = parseMetadata(metaFile.readText(Charsets.UTF_8)) ?: return@synchronized null
                if (parsed.result.capturedAtMillis != expectedCapturedAtMillis) {
                    return@synchronized null
                }
                val resumeMeta = parsed.resumeMeta ?: return@synchronized null
                if (resumeMeta.bodyTileCount < 1 ||
                    resumeMeta.lastBodyEndInLastFrame < 1 ||
                    resumeMeta.screenCount < 1
                ) {
                    return@synchronized null
                }

                val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(resumeFile.absolutePath, boundsOpts)
                val outW = boundsOpts.outWidth
                val outH = boundsOpts.outHeight
                if (outW <= 0 || outH <= 0 || outW.toLong() * outH.toLong() > MAX_DECODE_PIXELS) {
                    return@synchronized null
                }

                val decoded = BitmapFactory.decodeFile(resumeFile.absolutePath) ?: return@synchronized null
                if (decoded.isRecycled || resumeMeta.lastBodyEndInLastFrame > decoded.height) {
                    if (!decoded.isRecycled) decoded.recycle()
                    return@synchronized null
                }

                val resumeContentBottom = resumeMeta.lastContentBottomInLastFrame
                    .coerceIn(resumeMeta.lastBodyEndInLastFrame, decoded.height)
                PersistedLongResumeState(
                    capturedAtMillis = expectedCapturedAtMillis,
                    bodyTileCount = resumeMeta.bodyTileCount,
                    lastBodyEndInLastFrame = resumeMeta.lastBodyEndInLastFrame,
                    screenCount = resumeMeta.screenCount,
                    lastFullFrame = decoded,
                    lastContentBottomInLastFrame = resumeContentBottom
                ).also { latestResumeState = it }
            } catch (_: OutOfMemoryError) {
                null
            } catch (_: Throwable) {
                null
            }
        }
    }

    @JvmOverloads
    fun clearResumeState(context: Context? = null) {
        latestResumeState = null
        val appContext = context?.applicationContext ?: return
        synchronized(diskLock) {
            File(sessionCacheDir(appContext), RESUME_FRAME_FILE_NAME).delete()
        }
    }

    fun restoreIfEmpty(context: Context): CaptureResult? {
        val current = _latestResult.value
        if (current?.hasValidImage == true) {
            return current
        }

        val appContext = context.applicationContext
        return synchronized(diskLock) {
            val latest = _latestResult.value
            if (latest?.hasValidImage == true) {
                return@synchronized latest
            }

            val dir = sessionCacheDir(appContext)
            val metaFile = File(dir, META_FILE_NAME)
            if (!metaFile.isFile) {
                return@synchronized null
            }

            try {
                val metaLength = metaFile.length()
                if (metaLength <= 0L || metaLength > MAX_META_FILE_BYTES) {
                    return@synchronized null
                }

                val metaJson = metaFile.readText(Charsets.UTF_8)
                val parsed = parseMetadata(metaJson) ?: return@synchronized null

                if (parsed.tileTops.size > 1) {
                    var totalPixels = 0L
                    val tileFiles = parsed.tileTops.indices.map { idx ->
                        File(dir, "${TILE_FILE_PREFIX}${idx}.png")
                    }
                    if (tileFiles.any { !it.isFile }) {
                        return@synchronized null
                    }
                    for (tileFile in tileFiles) {
                        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(tileFile.absolutePath, boundsOpts)
                        val outW = boundsOpts.outWidth
                        val outH = boundsOpts.outHeight
                        if (outW <= 0 || outH <= 0) return@synchronized null
                        totalPixels += outW.toLong() * outH.toLong()
                        if (totalPixels > MAX_DECODE_PIXELS) return@synchronized null
                    }

                    val decodedTiles = mutableListOf<CaptureTile>()
                    try {
                        for (idx in tileFiles.indices) {
                            val bmp = BitmapFactory.decodeFile(tileFiles[idx].absolutePath)
                                ?: return@synchronized null
                            if (bmp.isRecycled) return@synchronized null
                            decodedTiles.add(CaptureTile(bitmap = bmp, topPx = parsed.tileTops[idx]))
                        }
                    } catch (t: Throwable) {
                        decodedTiles.forEach { if (!it.bitmap.isRecycled) it.bitmap.recycle() }
                        throw t
                    }

                    if (decodedTiles.isEmpty()) return@synchronized null
                    val restoredW = decodedTiles.first().width
                    val restoredH = decodedTiles.maxOf { it.bottomPx }
                    if (parsed.imageWidth > 0 && parsed.imageHeight > 0 &&
                        (parsed.imageWidth != restoredW || parsed.imageHeight != restoredH)
                    ) {
                        decodedTiles.forEach { if (!it.bitmap.isRecycled) it.bitmap.recycle() }
                        return@synchronized null
                    }

                    val restored = parsed.result.copy(
                        bitmap = decodedTiles.first().bitmap,
                        tiles = decodedTiles
                    )
                    _latestResult.value = restored
                    return@synchronized restored
                }

                val captureFile = File(dir, CAPTURE_FILE_NAME)
                if (!captureFile.isFile) {
                    return@synchronized null
                }

                val boundsOpts = BitmapFactory.Options().apply {
                    inJustDecodeBounds = true
                }
                BitmapFactory.decodeFile(captureFile.absolutePath, boundsOpts)
                val outW = boundsOpts.outWidth
                val outH = boundsOpts.outHeight
                if (outW <= 0 || outH <= 0 || outW.toLong() * outH.toLong() > MAX_DECODE_PIXELS) {
                    return@synchronized null
                }
                if (parsed.imageWidth > 0 && parsed.imageHeight > 0 &&
                    (parsed.imageWidth != outW || parsed.imageHeight != outH)
                ) {
                    return@synchronized null
                }

                val decodedBitmap = BitmapFactory.decodeFile(captureFile.absolutePath)
                    ?: return@synchronized null
                if (decodedBitmap.isRecycled) {
                    return@synchronized null
                }

                val restored = parsed.result.copy(bitmap = decodedBitmap, tiles = emptyList())
                _latestResult.value = restored
                restored
            } catch (_: OutOfMemoryError) {
                null
            } catch (_: Throwable) {
                null
            }
        }
    }

    suspend fun restoreIfEmptySuspend(context: Context): CaptureResult? {
        val current = _latestResult.value
        if (current?.hasValidImage == true) {
            return current
        }
        val appContext = context.applicationContext
        return withContext(Dispatchers.IO) {
            restoreIfEmpty(appContext)
        }
    }

    fun registerPendingInitialScan(capturedAtMillis: Long, deferred: Deferred<Frame1ScanOutcome>) {
        synchronized(pendingScanLock) {
            pendingScanCapturedAtMillis = capturedAtMillis
            pendingScanDeferred = deferred
        }
    }

    fun getPendingInitialScan(capturedAtMillis: Long): Deferred<Frame1ScanOutcome>? {
        synchronized(pendingScanLock) {
            return pendingScanDeferred?.takeIf { pendingScanCapturedAtMillis == capturedAtMillis }
        }
    }

    fun clearPendingInitialScan(capturedAtMillis: Long? = null) {
        synchronized(pendingScanLock) {
            if (capturedAtMillis == null || pendingScanCapturedAtMillis == capturedAtMillis) {
                pendingScanCapturedAtMillis = -1L
                pendingScanDeferred = null
            }
        }
    }

    @JvmOverloads
    fun updateInitialDocumentIfMatching(
        capturedAtMillis: Long,
        document: EditorDocument,
        context: Context? = null
    ): Boolean {
        val updated: CaptureResult
        val preservedResume: PersistedLongResumeState?
        synchronized(pendingScanLock) {
            val current = _latestResult.value
            if (current == null ||
                current.capturedAtMillis != capturedAtMillis ||
                current.initialDocument != null
            ) {
                if (pendingScanCapturedAtMillis == capturedAtMillis) {
                    pendingScanCapturedAtMillis = -1L
                    pendingScanDeferred = null
                }
                return false
            }
            updated = current.copy(initialDocument = document)
            preservedResume = latestResumeState?.takeIf {
                it.capturedAtMillis == capturedAtMillis && !it.lastFullFrame.isRecycled
            }
            if (pendingScanCapturedAtMillis == capturedAtMillis) {
                pendingScanCapturedAtMillis = -1L
                pendingScanDeferred = null
            }
        }
        update(
            result = updated,
            context = context,
            persistToDisk = context != null,
            resumeState = preservedResume
        )
        return true
    }

    @JvmOverloads
    fun clear(context: Context? = null) {
        _latestResult.value = null
        latestResumeState = null
        clearPendingInitialScan(null)
        val appContext = context?.applicationContext
        synchronized(diskLock) {
            writeGeneration.incrementAndGet()
            pendingWriteJob?.cancel()
            pendingWriteJob = null
            if (appContext != null) {
                deleteSessionCacheFilesLocked(appContext)
            }
        }
    }

    private fun deleteSessionCacheFilesLocked(context: Context) {
        val dir = sessionCacheDir(context)
        File(dir, CAPTURE_FILE_NAME).delete()
        File(dir, RESUME_FRAME_FILE_NAME).delete()
        File(dir, META_FILE_NAME).delete()
        dir.listFiles()?.forEach { file ->
            if (file.name.startsWith(TILE_FILE_PREFIX) ||
                file.name.endsWith(".tmp") ||
                file.name.contains(".tmp.")
            ) {
                file.delete()
            }
        }
    }

    private suspend fun persistCaptureToDisk(
        context: Context,
        result: CaptureResult,
        tiles: List<CaptureTile>,
        resumeState: PersistedLongResumeState?,
        generation: Long
    ) {
        val dir = sessionCacheDir(context)
        val metaTmp = File(dir, "$META_FILE_NAME.tmp.$generation")
        val tempImageFiles = mutableListOf<Pair<File, File>>()
        try {
            if (!dir.exists() && !dir.mkdirs()) {
                return
            }
            if (tiles.isEmpty() || tiles.any { it.bitmap.isRecycled }) return

            val width = tiles.first().width
            val height = tiles.maxOf { it.bottomPx }
            val isMultiTile = tiles.size > 1
            val validResume = resumeState?.takeIf {
                !it.lastFullFrame.isRecycled && it.capturedAtMillis == result.capturedAtMillis
            }
            val metaBytes = serializeMetadata(
                result = result,
                imageWidth = width,
                imageHeight = height,
                tileTops = if (isMultiTile) tiles.map { it.topPx } else emptyList(),
                resumeState = validResume
            ).toByteArray(Charsets.UTF_8)

            if (!isMultiTile) {
                val bitmap = tiles.first().bitmap
                val captureTmp = File(dir, "$CAPTURE_FILE_NAME.tmp.$generation")
                val captureTarget = File(dir, CAPTURE_FILE_NAME)
                tempImageFiles.add(captureTmp to captureTarget)
                FileOutputStream(captureTmp).use { fos ->
                    if (bitmap.isRecycled) return
                    val ok = bitmap.compress(Bitmap.CompressFormat.PNG, 100, fos)
                    if (!ok) throw IOException("Failed to compress capture bitmap to PNG")
                    fos.flush()
                    fos.fd.sync()
                }
            } else {
                for (idx in tiles.indices) {
                    coroutineContext.ensureActive()
                    if (writeGeneration.get() != generation) return
                    val bmp = tiles[idx].bitmap
                    if (bmp.isRecycled) return
                    val targetName = "${TILE_FILE_PREFIX}${idx}.png"
                    val tileTmp = File(dir, "$targetName.tmp.$generation")
                    val tileTarget = File(dir, targetName)
                    tempImageFiles.add(tileTmp to tileTarget)
                    FileOutputStream(tileTmp).use { fos ->
                        if (bmp.isRecycled) return
                        val ok = bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
                        if (!ok) throw IOException("Failed to compress capture tile $idx to PNG")
                        fos.flush()
                        fos.fd.sync()
                    }
                }
            }

            if (validResume != null) {
                coroutineContext.ensureActive()
                if (writeGeneration.get() != generation) return
                val resumeBmp = validResume.lastFullFrame
                if (!resumeBmp.isRecycled) {
                    val resumeTmp = File(dir, "$RESUME_FRAME_FILE_NAME.tmp.$generation")
                    val resumeTarget = File(dir, RESUME_FRAME_FILE_NAME)
                    tempImageFiles.add(resumeTmp to resumeTarget)
                    FileOutputStream(resumeTmp).use { fos ->
                        if (resumeBmp.isRecycled) return
                        val ok = resumeBmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
                        if (!ok) throw IOException("Failed to compress resume frame to PNG")
                        fos.flush()
                        fos.fd.sync()
                    }
                }
            }

            coroutineContext.ensureActive()
            if (writeGeneration.get() != generation) return

            FileOutputStream(metaTmp).use { fos ->
                fos.write(metaBytes)
                fos.flush()
                fos.fd.sync()
            }

            coroutineContext.ensureActive()
            synchronized(diskLock) {
                if (writeGeneration.get() != generation) {
                    return
                }
                val metaTarget = File(dir, META_FILE_NAME)
                // Delete old metadata first so an interrupted write fails closed instead of
                // pairing a new screenshot with stale redaction coordinates.
                if (metaTarget.exists()) {
                    metaTarget.delete()
                }
                // Remove stale single/multi image files before moving new generation in place.
                val newTargetNames = tempImageFiles.mapTo(HashSet()) { it.second.name }
                dir.listFiles()?.forEach { existing ->
                    val isManagedImage = existing.name == CAPTURE_FILE_NAME ||
                        existing.name == RESUME_FRAME_FILE_NAME ||
                        (existing.name.startsWith(TILE_FILE_PREFIX) && existing.name.endsWith(".png"))
                    if (isManagedImage && existing.name !in newTargetNames) {
                        existing.delete()
                    }
                }

                for ((tmpFile, targetFile) in tempImageFiles) {
                    atomicReplace(tmpFile, targetFile)
                }
                try {
                    atomicReplace(metaTmp, metaTarget)
                } catch (t: Throwable) {
                    tempImageFiles.forEach { (_, target) -> target.delete() }
                    throw t
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Best-effort L2 disk cache; never crash capture pipeline on storage failure.
        } finally {
            tempImageFiles.forEach { (tmpFile, _) ->
                if (tmpFile.exists()) tmpFile.delete()
            }
            if (metaTmp.exists()) metaTmp.delete()
        }
    }

    private fun atomicReplace(tempFile: File, targetFile: File) {
        if (tempFile.renameTo(targetFile)) {
            return
        }
        if (targetFile.exists()) {
            targetFile.delete()
        }
        if (!tempFile.renameTo(targetFile)) {
            throw IOException("Failed to rename ${tempFile.name} to ${targetFile.name}")
        }
    }

    private fun sessionCacheDir(context: Context): File {
        return File(context.cacheDir, SESSION_CACHE_DIR)
    }

    private fun serializeMetadata(
        result: CaptureResult,
        imageWidth: Int,
        imageHeight: Int,
        tileTops: List<Int>,
        resumeState: PersistedLongResumeState? = null
    ): String {
        val root = JSONObject().apply {
            put("source", result.source.name)
            put("capturedAtMillis", result.capturedAtMillis)
            put("elapsedMs", result.elapsedMs)
            put("appliedDelayMs", result.appliedDelayMs)
            put("statusBarHeightPx", result.statusBarHeightPx)
            put("imageWidth", imageWidth)
            put("imageHeight", imageHeight)
            put("isLongCapture", result.isLongCapture)
            put("screenCount", result.screenCount)
            put("reachedScrollEnd", result.reachedScrollEnd)
            result.preservedDarkTheme?.let { put("preservedDarkTheme", it) }
            if (tileTops.size > 1) {
                val arr = JSONArray()
                tileTops.forEach { arr.put(it) }
                put("tileTops", arr)
            }
            if (result.warningMessage != null) {
                put("warningMessage", result.warningMessage)
            }
            result.initialDocument?.let { doc ->
                put("initialDocument", serializeDocument(doc))
            }
            if (resumeState != null) {
                put(
                    "resumeMeta",
                    JSONObject().apply {
                        put("bodyTileCount", resumeState.bodyTileCount)
                        put("lastBodyEndInLastFrame", resumeState.lastBodyEndInLastFrame)
                        put("lastContentBottomInLastFrame", resumeState.lastContentBottomInLastFrame)
                        put("screenCount", resumeState.screenCount)
                    }
                )
            }
        }
        return root.toString()
    }

    private fun serializeDocument(document: EditorDocument): JSONObject {
        val itemsArray = JSONArray()
        document.items.forEach { item ->
            val boundsObj = JSONObject().apply {
                put("left", item.bounds.left.toDouble())
                put("top", item.bounds.top.toDouble())
                put("right", item.bounds.right.toDouble())
                put("bottom", item.bounds.bottom.toDouble())
            }
            val itemObj = JSONObject().apply {
                put("id", item.id)
                put("bounds", boundsObj)
                put("label", item.label)
                put("source", item.source.name)
                put("isEnabled", item.isEnabled)
            }
            itemsArray.put(itemObj)
        }
        return JSONObject().apply {
            put("cropStatusBar", document.cropStatusBar)
            put("items", itemsArray)
        }
    }

    private data class ResumeMeta(
        val bodyTileCount: Int,
        val lastBodyEndInLastFrame: Int,
        val lastContentBottomInLastFrame: Int,
        val screenCount: Int
    )

    private data class ParsedMetadata(
        val result: CaptureResult,
        val imageWidth: Int,
        val imageHeight: Int,
        val tileTops: List<Int>,
        val resumeMeta: ResumeMeta?
    )

    private fun parseMetadata(rawJson: String): ParsedMetadata? {
        val root = JSONObject(rawJson)
        val sourceName = root.getString("source")
        val source = CaptureSource.valueOf(sourceName)
        val capturedAtMillis = root.getLong("capturedAtMillis")
        val elapsedMs = root.getLong("elapsedMs")
        val appliedDelayMs = root.getLong("appliedDelayMs")
        val statusBarHeightPx = root.getInt("statusBarHeightPx")
        val imageWidth = root.optInt("imageWidth", -1)
        val imageHeight = root.optInt("imageHeight", -1)
        val isLongCapture = root.optBoolean("isLongCapture", false)
        val screenCount = root.optInt("screenCount", 1).coerceAtLeast(1)
        val reachedScrollEnd = root.optBoolean("reachedScrollEnd", false)
        val preservedDarkTheme = if (root.has("preservedDarkTheme") && !root.isNull("preservedDarkTheme")) {
            root.getBoolean("preservedDarkTheme")
        } else {
            null
        }
        val tileTops = root.optJSONArray("tileTops")?.let { arr ->
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    add(arr.getInt(i))
                }
            }
        } ?: emptyList()
        val warningMessage = if (root.has("warningMessage") && !root.isNull("warningMessage")) {
            root.getString("warningMessage")
        } else {
            null
        }
        val initialDocument = if (root.has("initialDocument") && !root.isNull("initialDocument")) {
            parseDocument(root.getJSONObject("initialDocument"))
        } else {
            null
        }
        val resumeMeta = if (root.has("resumeMeta") && !root.isNull("resumeMeta")) {
            val rm = root.getJSONObject("resumeMeta")
            val bodyEnd = rm.optInt("lastBodyEndInLastFrame", 0)
            ResumeMeta(
                bodyTileCount = rm.optInt("bodyTileCount", 0),
                lastBodyEndInLastFrame = bodyEnd,
                lastContentBottomInLastFrame = rm.optInt("lastContentBottomInLastFrame", bodyEnd),
                screenCount = rm.optInt("screenCount", screenCount)
            )
        } else {
            null
        }
        return ParsedMetadata(
            result = CaptureResult(
                bitmap = null,
                source = source,
                capturedAtMillis = capturedAtMillis,
                elapsedMs = elapsedMs,
                appliedDelayMs = appliedDelayMs,
                statusBarHeightPx = statusBarHeightPx,
                error = null,
                warningMessage = warningMessage,
                initialDocument = initialDocument,
                isLongCapture = isLongCapture,
                screenCount = screenCount,
                reachedScrollEnd = reachedScrollEnd,
                preservedDarkTheme = preservedDarkTheme
            ),
            imageWidth = imageWidth,
            imageHeight = imageHeight,
            tileTops = tileTops,
            resumeMeta = resumeMeta
        )
    }

    private fun parseDocument(docObj: JSONObject): EditorDocument {
        val cropStatusBar = docObj.optBoolean("cropStatusBar", true)
        val itemsArray = docObj.optJSONArray("items")
        val items = if (itemsArray != null) {
            buildList(itemsArray.length()) {
                for (i in 0 until itemsArray.length()) {
                    val itemObj = itemsArray.getJSONObject(i)
                    val boundsObj = itemObj.getJSONObject("bounds")
                    val bounds = RectF(
                        boundsObj.getDouble("left").toFloat(),
                        boundsObj.getDouble("top").toFloat(),
                        boundsObj.getDouble("right").toFloat(),
                        boundsObj.getDouble("bottom").toFloat()
                    )
                    add(
                        RedactionItem(
                            id = itemObj.getString("id"),
                            bounds = bounds,
                            label = itemObj.getString("label"),
                            source = RedactionSource.valueOf(itemObj.getString("source")),
                            isEnabled = itemObj.optBoolean("isEnabled", true)
                        )
                    )
                }
            }
        } else {
            emptyList()
        }
        return EditorDocument(
            cropStatusBar = cropStatusBar,
            items = items
        )
    }
}
