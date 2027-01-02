package com.safeshot.app.bypass

import android.content.Context
import android.provider.Settings
import com.safeshot.app.core.shizuku.ShellCommandRunner
import com.safeshot.app.core.shizuku.ShizukuShellExecutor

interface BypassCommandBackend {
    fun isReady(): Boolean
    fun readPassThroughSetting(): Int?
    fun writePassThroughSetting(enabled: Boolean): Boolean
    fun queryDumpsysBatterySnapshot(): DumpsysBatterySnapshot?
}

class ShizukuBypassBackend(
    private val context: Context,
    private val shellRunner: ShellCommandRunner = ShizukuShellExecutor
) : BypassCommandBackend {

    override fun isReady(): Boolean = shellRunner.isAvailable()

    override fun readPassThroughSetting(): Int? {
        val directValue = runCatching {
            Settings.System.getInt(context.contentResolver, BypassConstants.PASS_THROUGH_SETTING_KEY)
        }.getOrNull()
        if (directValue != null) return directValue

        if (!shellRunner.isAvailable()) return null
        val result = shellRunner.exec(
            "settings",
            "get",
            "system",
            BypassConstants.PASS_THROUGH_SETTING_KEY,
            timeoutMs = 3_000L
        )
        if (!result.isSuccess) return null
        return result.stdout.trim().toIntOrNull()
    }

    override fun writePassThroughSetting(enabled: Boolean): Boolean {
        if (!shellRunner.isAvailable()) return false
        val value = if (enabled) "1" else "0"
        val result = shellRunner.exec(
            "settings",
            "put",
            "system",
            BypassConstants.PASS_THROUGH_SETTING_KEY,
            value,
            timeoutMs = 4_000L
        )
        return result.isSuccess
    }

    override fun queryDumpsysBatterySnapshot(): DumpsysBatterySnapshot? {
        if (!shellRunner.isAvailable()) return null
        val result = shellRunner.exec("dumpsys", "battery", timeoutMs = 4_000L)
        if (!result.isSuccess || result.stdout.isBlank()) return null
        return DumpsysBatteryParser.parse(result.stdout)
    }
}
