package com.safeshot.app.editor

import android.graphics.RectF
import com.safeshot.app.model.EditorDocument
import com.safeshot.app.model.RedactionItem
import com.safeshot.app.model.RedactionSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Step-by-step Undo/Redo state holder for SafeShot Editor.
 * All RedactionItem coordinates are stored strictly in original image pixel space.
 */
class DefaultEditorStateController(
    initialDocument: EditorDocument
) : EditorStateController {

    private var baseDocument: EditorDocument = initialDocument.deepCopy()
    private val history = mutableListOf<EditorDocument>()
    private var historyIndex = 0
    private var manualCounter = 1
    private var hasPendingPreviewMutation = false

    private val _uiState = MutableStateFlow(
        EditorUiState(
            document = baseDocument.deepCopy(),
            selectedId = baseDocument.items.firstOrNull { it.isEnabled }?.id,
            canUndo = false,
            canRedo = false
        )
    )
    override val uiState: StateFlow<EditorUiState> = _uiState.asStateFlow()

    init {
        history.add(baseDocument.deepCopy())
        syncManualCounter(baseDocument)
    }

    override fun selectItem(id: String?) {
        val current = _uiState.value
        if (current.selectedId == id) return
        _uiState.value = current.copy(selectedId = id)
    }

    override fun toggleItemEnabled(id: String) {
        val current = _uiState.value
        val updatedItems = current.document.items.map { item ->
            if (item.id == id) {
                item.copy(
                    bounds = RectF(item.bounds),
                    isEnabled = !item.isEnabled
                )
            } else {
                item.copy(bounds = RectF(item.bounds))
            }
        }
        val toggled = updatedItems.firstOrNull { it.id == id } ?: return
        val nextDoc = current.document.copy(items = updatedItems)
        val nextSelected = if (toggled.isEnabled) toggled.id else null
        commitDocument(nextDoc, nextSelected)
    }

    override fun addManualItem(boundsPx: RectF): RedactionItem {
        val num = manualCounter++
        val newItem = RedactionItem(
            id = "manual_$num",
            bounds = RectF(boundsPx),
            label = "Manual #$num",
            source = RedactionSource.MANUAL,
            isEnabled = true
        )
        val current = _uiState.value
        val nextItems = current.document.items.map { it.copy(bounds = RectF(it.bounds)) } + newItem
        val nextDoc = current.document.copy(items = nextItems)
        commitDocument(nextDoc, newItem.id)
        return newItem
    }

    override fun updateItemBoundsPreview(id: String, newBoundsPx: RectF) {
        val current = _uiState.value
        val updatedItems = current.document.items.map { item ->
            if (item.id == id) {
                item.copy(bounds = RectF(newBoundsPx))
            } else {
                item
            }
        }
        hasPendingPreviewMutation = true
        _uiState.value = current.copy(
            document = current.document.copy(items = updatedItems),
            selectedId = id
        )
    }

    override fun commitBoundsChange() {
        if (!hasPendingPreviewMutation) return
        hasPendingPreviewMutation = false
        val current = _uiState.value
        commitDocument(current.document.deepCopy(), current.selectedId)
    }

    override fun revertBoundsPreview() {
        if (!hasPendingPreviewMutation) return
        hasPendingPreviewMutation = false
        val snapshot = history[historyIndex].deepCopy()
        val currentSelected = _uiState.value.selectedId
        val validSelected = currentSelected?.takeIf { id -> snapshot.items.any { it.id == id && it.isEnabled } }
        _uiState.value = _uiState.value.copy(
            document = snapshot,
            selectedId = validSelected
        )
    }

    override fun toggleCropStatusBar() {
        val current = _uiState.value
        val nextDoc = current.document.deepCopy().copy(
            cropStatusBar = !current.document.cropStatusBar
        )
        commitDocument(nextDoc, current.selectedId)
    }

    override fun replaceBaseDocument(doc: EditorDocument) {
        val copy = doc.deepCopy()
        baseDocument = copy.deepCopy()
        syncManualCounter(copy)
        history.clear()
        history.add(copy)
        historyIndex = 0
        hasPendingPreviewMutation = false
        _uiState.value = EditorUiState(
            document = copy.deepCopy(),
            selectedId = copy.items.firstOrNull { it.isEnabled }?.id,
            canUndo = false,
            canRedo = false
        )
    }

    override fun applyInitialDetection(detectedItems: List<RedactionItem>) {
        if (detectedItems.isEmpty()) return
        val detectedCopies = detectedItems.map { it.copy(bounds = RectF(it.bounds)) }
        val hasUserEdits = history.size > 1 || historyIndex > 0 || hasPendingPreviewMutation
        if (!hasUserEdits) {
            val baseWithDetected = baseDocument.deepCopy().copy(items = detectedCopies)
            replaceBaseDocument(baseWithDetected)
            return
        }

        // User already edited (e.g. with transition animation disabled); preserve their work
        // by prepending detected items without wiping undo history or manual boxes.
        baseDocument = baseDocument.deepCopy().copy(items = detectedCopies)
        syncManualCounter(baseDocument)
        val current = _uiState.value
        val existingIds = current.document.items.mapTo(HashSet()) { it.id }
        val newAutoItems = detectedCopies.filter { it.id !in existingIds }
        if (newAutoItems.isEmpty()) return

        val mergedItems = newAutoItems + current.document.items.map { it.copy(bounds = RectF(it.bounds)) }
        val mergedDoc = current.document.copy(items = mergedItems)
        for (i in history.indices) {
            val histIds = history[i].items.mapTo(HashSet()) { it.id }
            val prefix = detectedCopies
                .filter { it.id !in histIds }
                .map { it.copy(bounds = RectF(it.bounds)) }
            history[i] = history[i].copy(items = prefix + history[i].items)
        }
        _uiState.value = current.copy(
            document = mergedDoc,
            selectedId = current.selectedId ?: newAutoItems.firstOrNull { it.isEnabled }?.id
        )
    }

    override fun undo() {
        if (historyIndex <= 0) return
        historyIndex--
        hasPendingPreviewMutation = false
        val snapshot = history[historyIndex].deepCopy()
        _uiState.value = EditorUiState(
            document = snapshot,
            selectedId = null,
            canUndo = historyIndex > 0,
            canRedo = historyIndex < history.lastIndex
        )
    }

    override fun redo() {
        if (historyIndex >= history.lastIndex) return
        historyIndex++
        hasPendingPreviewMutation = false
        val snapshot = history[historyIndex].deepCopy()
        _uiState.value = EditorUiState(
            document = snapshot,
            selectedId = null,
            canUndo = historyIndex > 0,
            canRedo = historyIndex < history.lastIndex
        )
    }

    override fun reset() {
        hasPendingPreviewMutation = false
        commitDocument(baseDocument.deepCopy(), baseDocument.items.firstOrNull { it.isEnabled }?.id)
    }

    private fun commitDocument(doc: EditorDocument, selectedId: String?) {
        hasPendingPreviewMutation = false
        while (history.lastIndex > historyIndex) {
            history.removeAt(history.lastIndex)
        }
        history.add(doc.deepCopy())
        historyIndex = history.lastIndex
        _uiState.value = EditorUiState(
            document = doc.deepCopy(),
            selectedId = selectedId,
            canUndo = historyIndex > 0,
            canRedo = historyIndex < history.lastIndex
        )
    }

    private fun syncManualCounter(doc: EditorDocument) {
        for (item in doc.items) {
            if (item.id.startsWith("manual_")) {
                val n = item.id.removePrefix("manual_").toIntOrNull()
                if (n != null && n >= manualCounter) {
                    manualCounter = n + 1
                }
            }
        }
    }

    private fun EditorDocument.deepCopy(): EditorDocument {
        return EditorDocument(
            cropStatusBar = cropStatusBar,
            items = items.map { it.copy(bounds = RectF(it.bounds)) }
        )
    }
}
