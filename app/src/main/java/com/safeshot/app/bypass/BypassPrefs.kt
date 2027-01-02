package com.safeshot.app.bypass

import android.content.Context

object BypassPrefs {
    private const val PREF_NAME = "safeshot_bypass_prefs"
    private const val KEY_ENABLED = "bypass_enabled"
    private const val KEY_ONLY_WHILE_USING_PHONE = "bypass_only_while_using_phone"
    private const val KEY_KEEP_ACTIVE = "bypass_keep_active"
    private const val KEY_REHANDSHAKE_PULSE = "bypass_rehandshake_pulse"
    private const val KEY_PC_QUOTA_ENABLED = "bypass_pc_quota_enabled"
    private const val KEY_PC_QUOTA_TARGET = "bypass_pc_quota_target"
    private const val KEY_HYSTERESIS = "bypass_hysteresis"

    const val MIN_TARGET_PERCENT = 40
    const val MAX_TARGET_PERCENT = 95
    const val DEFAULT_TARGET_PERCENT = 80
    const val DEFAULT_HYSTERESIS_PERCENT = 3

    fun load(context: Context): BypassConfig {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return BypassConfig(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            onlyWhileUsingPhone = prefs.getBoolean(KEY_ONLY_WHILE_USING_PHONE, true),
            keepActiveGuardEnabled = prefs.getBoolean(KEY_KEEP_ACTIVE, true),
            rehandshakePulseEnabled = prefs.getBoolean(KEY_REHANDSHAKE_PULSE, true),
            pcQuotaEnabled = prefs.getBoolean(KEY_PC_QUOTA_ENABLED, false),
            pcQuotaTargetPercent = prefs.getInt(KEY_PC_QUOTA_TARGET, DEFAULT_TARGET_PERCENT)
                .coerceIn(MIN_TARGET_PERCENT, MAX_TARGET_PERCENT),
            hysteresisPercent = prefs.getInt(KEY_HYSTERESIS, DEFAULT_HYSTERESIS_PERCENT)
                .coerceIn(1, 10)
        )
    }

    fun save(context: Context, config: BypassConfig) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, config.enabled)
            .putBoolean(KEY_ONLY_WHILE_USING_PHONE, config.onlyWhileUsingPhone)
            .putBoolean(KEY_KEEP_ACTIVE, config.keepActiveGuardEnabled)
            .putBoolean(KEY_REHANDSHAKE_PULSE, config.rehandshakePulseEnabled)
            .putBoolean(KEY_PC_QUOTA_ENABLED, config.pcQuotaEnabled)
            .putInt(
                KEY_PC_QUOTA_TARGET,
                config.pcQuotaTargetPercent.coerceIn(MIN_TARGET_PERCENT, MAX_TARGET_PERCENT)
            )
            .putInt(KEY_HYSTERESIS, config.hysteresisPercent.coerceIn(1, 10))
            .apply()
    }

    fun isEnabled(context: Context): Boolean = load(context).enabled
}
