package com.safeshot.app.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import com.safeshot.app.model.CaptureResult
import com.safeshot.app.model.CaptureSource
import com.safeshot.app.model.EditorDocument
import com.safeshot.app.model.RedactionItem
import com.safeshot.app.model.RedactionSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

/**
 * In-memory + Disk L2 screenshot session store.
 * Avoids TransactionTooLargeException on Intent handoffs and survives Android process death.
 */
object CaptureSessionStore {
    private const val SESSION_CACHE_DIR = "session_cache"
    private const val CAPTURE_FILE_NAME = "latest_capture.png"
    private const val META_FILE_NAME = "latest_meta.json"

    private val _latestResult = MutableStateFlow<CaptureResult?>(null)
    val latestResult: StateFlow<CaptureResult?> = _latestResult.asStateFlow()

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeGeneration = AtomicLong(0L)
    private val diskLock = Any()
    private var pendingWriteJob: Job? = null

    @JvmOverloads
    fun update(result: CaptureResult, context: Context? = null) {
        _latestResult.value = result
        if (context == null) return

        val appContext = context.applicationContext
        val bitmap = result.bitmap
        if (bitmap == null || result.error != null || bitmap.isRecycled) {
            return
        }

        val generation = writeGeneration.incrementAndGet()
        synchronized(diskLock) {
            pendingWriteJob?.cancel()
            pendingWriteJob = ioScope.launch {
                persistCaptureToDisk(
                    context = appContext,
                    result = result,
                    bitmap = bitmap,
                    generation = generation
                )
            }
        }
    }

    fun restoreIfEmpty(context: Context): CaptureResult? {
        val current = _latestResult.value
        if (current?.bitmap != null && !current.bitmap.isRecycled) {
            return current
        }

        val appContext = context.applicationContext
        return synchronized(diskLock) {
            val latest = _latestResult.value
            if (latest?.bitmap != null && !latest.bitmap.isRecycled) {
                return@synchronized latest
            }

            val dir = sessionCacheDir(appContext)
            val captureFile = File(dir, CAPTURE_FILE_NAME)
            val metaFile = File(dir, META_FILE_NAME)
            if (!captureFile.isFile || !metaFile.isFile) {
                return@synchronized null
            }

            try {
                val metaJson = metaFile.readText(Charsets.UTF_8)
                val restoredMeta = parseMetadata(metaJson) ?: return@synchronized null
                val decodedBitmap = BitmapFactory.decodeFile(captureFile.absolutePath)
                    ?: return@synchronized null
                if (decodedBitmap.isRecycled) {
                    return@synchronized null
                }

                val restored = restoredMeta.copy(bitmap = decodedBitmap)
                _latestResult.value = restored
                restored
            } catch (_: Exception) {
                null
            }
        }
    }

    suspend fun restoreIfEmptySuspend(context: Context): CaptureResult? {
        val current = _latestResult.value
        if (current?.bitmap != null && !current.bitmap.isRecycled) {
            return current
        }
        val appContext = context.applicationContext
        return withContext(Dispatchers.IO) {
            restoreIfEmpty(appContext)
        }
    }

    @JvmOverloads
    fun clear(context: Context? = null) {
        _latestResult.value = null
        val appContext = context?.applicationContext ?: return
        synchronized(diskLock) {
            writeGeneration.incrementAndGet()
            pendingWriteJob?.cancel()
            pendingWriteJob = null
            val dir = sessionCacheDir(appContext)
            File(dir, CAPTURE_FILE_NAME).delete()
            File(dir, META_FILE_NAME).delete()
            dir.listFiles()?.forEach { file ->
                if (file.name.endsWith(".tmp") || file.name.contains(".tmp.")) {
                    file.delete()
                }
            }
        }
    }

    private suspend fun persistCaptureToDisk(
        context: Context,
        result: CaptureResult,
        bitmap: Bitmap,
        generation: Long
    ) {
        val dir = sessionCacheDir(context)
        val captureTmp = File(dir, "$CAPTURE_FILE_NAME.tmp.$generation")
        val metaTmp = File(dir, "$META_FILE_NAME.tmp.$generation")
        try {
            if (!dir.exists() && !dir.mkdirs()) {
                return
            }

            val metaBytes = serializeMetadata(result).toByteArray(Charsets.UTF_8)
            val pngBytes = ByteArrayOutputStream().use { out ->
                if (bitmap.isRecycled) return
                val ok = bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                if (!ok) throw IOException("Failed to compress capture bitmap to PNG")
                out.toByteArray()
            }

            coroutineContext.ensureActive()
            if (writeGeneration.get() != generation) return

            FileOutputStream(captureTmp).use { fos ->
                fos.write(pngBytes)
                fos.fd.sync()
            }
            FileOutputStream(metaTmp).use { fos ->
                fos.write(metaBytes)
                fos.fd.sync()
            }

            coroutineContext.ensureActive()
            synchronized(diskLock) {
                if (writeGeneration.get() != generation) {
                    captureTmp.delete()
                    metaTmp.delete()
                    return
                }
                val captureTarget = File(dir, CAPTURE_FILE_NAME)
                val metaTarget = File(dir, META_FILE_NAME)
                atomicReplace(captureTmp, captureTarget)
                atomicReplace(metaTmp, metaTarget)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Best-effort L2 disk cache; never crash capture pipeline on storage failure.
        } finally {
            if (captureTmp.exists()) captureTmp.delete()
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

    private fun serializeMetadata(result: CaptureResult): String {
        val root = JSONObject().apply {
            put("source", result.source.name)
            put("capturedAtMillis", result.capturedAtMillis)
            put("elapsedMs", result.elapsedMs)
            put("appliedDelayMs", result.appliedDelayMs)
            put("statusBarHeightPx", result.statusBarHeightPx)
            if (result.warningMessage != null) {
                put("warningMessage", result.warningMessage)
            }
            result.initialDocument?.let { doc ->
                put("initialDocument", serializeDocument(doc))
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

    private fun parseMetadata(rawJson: String): CaptureResult? {
        val root = JSONObject(rawJson)
        val sourceName = root.getString("source")
        val source = CaptureSource.valueOf(sourceName)
        val capturedAtMillis = root.getLong("capturedAtMillis")
        val elapsedMs = root.getLong("elapsedMs")
        val appliedDelayMs = root.getLong("appliedDelayMs")
        val statusBarHeightPx = root.getInt("statusBarHeightPx")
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
        return CaptureResult(
            bitmap = null,
            source = source,
            capturedAtMillis = capturedAtMillis,
            elapsedMs = elapsedMs,
            appliedDelayMs = appliedDelayMs,
            statusBarHeightPx = statusBarHeightPx,
            error = null,
            warningMessage = warningMessage,
            initialDocument = initialDocument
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
