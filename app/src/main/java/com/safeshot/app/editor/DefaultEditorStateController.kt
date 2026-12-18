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
    private val initialDocument: EditorDocument
) : EditorStateController {

    private val history = mutableListOf<EditorDocument>()
    private var historyIndex = 0
    private var manualCounter = 1
    private var hasPendingPreviewMutation = false

    private val _uiState = MutableStateFlow(
        EditorUiState(
            document = initialDocument.deepCopy(),
            selectedId = initialDocument.items.firstOrNull { it.isEnabled }?.id,
            canUndo = false,
            canRedo = false
        )
    )
    override val uiState: StateFlow<EditorUiState> = _uiState.asStateFlow()

    init {
        history.add(initialDocument.deepCopy())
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

    override fun toggleCropStatusBar() {
        val current = _uiState.value
        val nextDoc = current.document.deepCopy().copy(
            cropStatusBar = !current.document.cropStatusBar
        )
        commitDocument(nextDoc, current.selectedId)
    }

    override fun replaceBaseDocument(doc: EditorDocument) {
        val copy = doc.deepCopy()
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
        manualCounter = 1
        hasPendingPreviewMutation = false
        commitDocument(initialDocument.deepCopy(), initialDocument.items.firstOrNull { it.isEnabled }?.id)
    }

    private fun commitDocument(doc: EditorDocument, selectedId: String?) {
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

    private fun EditorDocument.deepCopy(): EditorDocument {
        return EditorDocument(
            cropStatusBar = cropStatusBar,
            items = items.map { it.copy(bounds = RectF(it.bounds)) }
        )
    }
}
