package com.safeshot.app.capture

import com.safeshot.app.model.CaptureResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * In-process capture session store to avoid passing large Bitmaps through Intents
 * and triggering TransactionTooLargeException.
 */
object CaptureSessionStore {
    private val _latestResult = MutableStateFlow<CaptureResult?>(null)
    val latestResult: StateFlow<CaptureResult?> = _latestResult.asStateFlow()

    fun update(result: CaptureResult) {
        _latestResult.value = result
    }

    fun clear() {
        _latestResult.value = null
    }
}
