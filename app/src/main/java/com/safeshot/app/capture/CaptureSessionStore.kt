package com.safeshot.app.capture

import com.safeshot.app.model.CaptureResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 进程内截图会话存储，避免通过 Intent 传递大 Bitmap 触发 TransactionTooLargeException。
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
