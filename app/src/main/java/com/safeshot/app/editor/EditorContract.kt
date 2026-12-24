package com.safeshot.app.editor

import android.graphics.RectF
import com.safeshot.app.model.EditorDocument
import com.safeshot.app.model.RedactionItem
import kotlinx.coroutines.flow.StateFlow

data class EditorUiState(
    val document: EditorDocument = EditorDocument(),
    val selectedId: String? = null,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false
) {
    val activeCount: Int
        get() = document.items.count { it.isEnabled }
}

/**
 * Pure state-machine contract for Layer 2 (zero Compose UI dependency).
 */
interface EditorStateController {
    val uiState: StateFlow<EditorUiState>
    fun selectItem(id: String?)
    fun toggleItemEnabled(id: String)
    fun addManualItem(boundsPx: RectF): RedactionItem
    fun updateItemBoundsPreview(id: String, newBoundsPx: RectF)
    fun commitBoundsChange()
    fun revertBoundsPreview()
    fun toggleCropStatusBar()
    fun replaceBaseDocument(doc: EditorDocument)
    fun applyInitialDetection(detectedItems: List<RedactionItem>)
    fun undo()
    fun redo()
    fun reset()
}
