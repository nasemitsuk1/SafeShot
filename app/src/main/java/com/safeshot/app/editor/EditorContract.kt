package com.safeshot.app.editor

import com.safeshot.app.model.EditorDocument

/**
 * Layer 2 reserved contract for the redaction canvas and step-by-step Undo/Redo state machine.
 */
interface EditorStateController {
    val document: EditorDocument
    fun undo()
    fun redo()
}
