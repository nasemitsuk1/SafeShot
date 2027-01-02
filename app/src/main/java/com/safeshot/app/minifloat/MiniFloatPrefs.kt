package com.safeshot.app.minifloat

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

object MiniFloatPrefs {
    private const val PREF_NAME = "safeshot_minifloat_prefs"
    private const val KEY_ENABLED = "minifloat_enabled"
    private const val KEY_INITIAL_SCALE_RATIO = "minifloat_initial_scale_ratio"

    const val DEFAULT_ENABLED = true
    const val DEFAULT_INITIAL_SCALE_RATIO = 0.48f
    const val MIN_SCALE_RATIO = 0.35f
    const val MAX_SCALE_RATIO = 0.70f

    fun isEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, DEFAULT_ENABLED)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
        syncShortcutComponentState(context, enabled)
    }

    fun getInitialScaleRatio(context: Context): Float {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getFloat(KEY_INITIAL_SCALE_RATIO, DEFAULT_INITIAL_SCALE_RATIO)
            .coerceIn(MIN_SCALE_RATIO, MAX_SCALE_RATIO)
    }

    fun setInitialScaleRatio(context: Context, ratio: Float) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_INITIAL_SCALE_RATIO, ratio.coerceIn(MIN_SCALE_RATIO, MAX_SCALE_RATIO))
            .apply()
    }

    fun syncShortcutComponentState(context: Context, enabled: Boolean) {
        runCatching {
            val component = ComponentName(context, MiniFloatShortcutActivity::class.java)
            val newState = if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            context.packageManager.setComponentEnabledSetting(
                component,
                newState,
                PackageManager.DONT_KILL_APP
            )
        }
    }
}
