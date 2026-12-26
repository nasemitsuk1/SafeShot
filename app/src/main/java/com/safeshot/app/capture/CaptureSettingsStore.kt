package com.safeshot.app.capture

import android.content.Context
import com.safeshot.app.animation.LumaVeilThemeMode
import com.safeshot.app.animation.RedactionExportStyle

object CaptureSettingsStore {
    private const val PREF_NAME = "safeshot_capture_prefs"
    private const val KEY_OHO_DELAY_MS = "oho_delay_ms"
    private const val KEY_TILE_DELAY_MS = "tile_delay_ms"
    private const val KEY_AUTO_CROP_STATUS_BAR = "auto_crop_status_bar"
    private const val KEY_SAVE_ORIGINAL_ENABLED = "save_original_enabled"
    private const val KEY_REDACTION_EXPORT_STYLE = "redaction_export_style"
    private const val KEY_ANIMATION_ENABLED = "luma_veil_enabled"
    private const val KEY_ANIMATION_DURATION_MS = "luma_veil_duration_ms"
    private const val KEY_ANIMATION_THEME_MODE = "luma_veil_theme_mode"
    private const val KEY_ANIMATION_ALTERNATE_NEXT_DARK = "luma_veil_alternate_next_dark"
    private const val KEY_SHARE_ONLY_DEFAULT = "share_only_default"
    private const val KEY_LIVE_CAPSULE_MODE_ENABLED = "live_capsule_mode_enabled"
    private const val KEY_FLOATING_BAR_FIRST_ENABLED = "floating_bar_first_enabled"

    const val DEFAULT_OHO_DELAY_MS = 180L
    const val DEFAULT_TILE_DELAY_MS = 500L
    const val DEFAULT_AUTO_CROP_STATUS_BAR = false
    const val DEFAULT_SAVE_ORIGINAL_ENABLED = true
    const val DEFAULT_ANIMATION_ENABLED = true
    const val DEFAULT_ANIMATION_DURATION_MS = 1000L
    const val DEFAULT_SHARE_ONLY_DEFAULT = true
    const val DEFAULT_LIVE_CAPSULE_MODE_ENABLED = false
    const val DEFAULT_FLOATING_BAR_FIRST_ENABLED = true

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

    fun getAutoCropStatusBar(context: Context): Boolean {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_CROP_STATUS_BAR, DEFAULT_AUTO_CROP_STATUS_BAR)
    }

    fun setAutoCropStatusBar(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_CROP_STATUS_BAR, enabled)
            .apply()
    }

    fun getAnimationEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ANIMATION_ENABLED, DEFAULT_ANIMATION_ENABLED)
    }

    fun setAnimationEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ANIMATION_ENABLED, enabled)
            .apply()
    }

    fun getAnimationDurationMs(context: Context): Long {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_ANIMATION_DURATION_MS, DEFAULT_ANIMATION_DURATION_MS)
            .coerceIn(450L, 2200L)
    }

    fun setAnimationDurationMs(context: Context, durationMs: Long) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_ANIMATION_DURATION_MS, durationMs.coerceIn(450L, 2200L))
            .apply()
    }

    fun getAnimationThemeMode(context: Context): LumaVeilThemeMode {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ANIMATION_THEME_MODE, LumaVeilThemeMode.SYSTEM.storageKey)
        return LumaVeilThemeMode.fromKey(raw)
    }

    fun setAnimationThemeMode(context: Context, mode: LumaVeilThemeMode) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ANIMATION_THEME_MODE, mode.storageKey)
            .apply()
    }

    fun getSaveOriginalEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SAVE_ORIGINAL_ENABLED, DEFAULT_SAVE_ORIGINAL_ENABLED)
    }

    fun setSaveOriginalEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SAVE_ORIGINAL_ENABLED, enabled)
            .apply()
    }

    fun getRedactionExportStyle(context: Context): RedactionExportStyle {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_REDACTION_EXPORT_STYLE, RedactionExportStyle.MATCH_LUMAVEIL.storageKey)
        return RedactionExportStyle.fromKey(raw)
    }

    fun setRedactionExportStyle(context: Context, style: RedactionExportStyle) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_REDACTION_EXPORT_STYLE, style.storageKey)
            .apply()
    }

    fun consumeNextAlternatingDark(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val nextDark = prefs.getBoolean(KEY_ANIMATION_ALTERNATE_NEXT_DARK, false)
        prefs.edit().putBoolean(KEY_ANIMATION_ALTERNATE_NEXT_DARK, !nextDark).apply()
        return nextDark
    }

    fun getShareOnlyDefault(context: Context): Boolean {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SHARE_ONLY_DEFAULT, DEFAULT_SHARE_ONLY_DEFAULT)
    }

    fun setShareOnlyDefault(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SHARE_ONLY_DEFAULT, enabled)
            .apply()
    }

    fun getLiveCapsuleModeEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_LIVE_CAPSULE_MODE_ENABLED, DEFAULT_LIVE_CAPSULE_MODE_ENABLED)
    }

    fun setLiveCapsuleModeEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_LIVE_CAPSULE_MODE_ENABLED, enabled)
            .apply()
    }

    fun isFloatingBarFirstEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_FLOATING_BAR_FIRST_ENABLED, DEFAULT_FLOATING_BAR_FIRST_ENABLED)
    }

    fun setFloatingBarFirstEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_FLOATING_BAR_FIRST_ENABLED, enabled)
            .apply()
    }
}
