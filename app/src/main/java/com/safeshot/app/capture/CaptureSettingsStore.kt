package com.safeshot.app.capture

import android.content.Context

object CaptureSettingsStore {
    private const val PREF_NAME = "safeshot_capture_prefs"
    private const val KEY_OHO_DELAY_MS = "oho_delay_ms"
    private const val KEY_TILE_DELAY_MS = "tile_delay_ms"

    const val DEFAULT_OHO_DELAY_MS = 180L
    const val DEFAULT_TILE_DELAY_MS = 500L

    fun getOhoDelayMs(context: Context): Long {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_OHO_DELAY_MS, DEFAULT_OHO_DELAY_MS)
    }

    fun setOhoDelayMs(context: Context, delayMs: Long) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_OHO_DELAY_MS, delayMs.coerceIn(0L, 400L))
            .apply()
    }

    fun getTileDelayMs(context: Context): Long {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_TILE_DELAY_MS, DEFAULT_TILE_DELAY_MS)
    }

    fun setTileDelayMs(context: Context, delayMs: Long) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_TILE_DELAY_MS, delayMs.coerceIn(200L, 800L))
            .apply()
    }
}
