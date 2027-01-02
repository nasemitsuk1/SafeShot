package com.safeshot.app.bypass

object DumpsysBatteryParser {
    private val BATTERY_MISC_EVENT_REGEX = Regex(
        pattern = """^\s*batteryMiscEvent\s*[:=]\s*(0x[0-9a-fA-F]+|\d+)""",
        options = setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
    )
    private val MISC_LINE_REGEX = Regex(
        pattern = """^\s*misc(?:_event)?\s*[:=]\s*(0x[0-9a-fA-F]+|\d+)""",
        options = setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
    )
    private val INLINE_MISC_REGEX = Regex(
        pattern = """\bmisc\s*[:=]\s*(0x[0-9a-fA-F]+|\d+)""",
        option = RegexOption.IGNORE_CASE
    )
    private val DIRECT_CHARGING_STATUS_LINE_REGEX = Regex(
        pattern = """direct_charging_chg_status\s*[:=]\s*([A-Z0-9_]+)""",
        option = RegexOption.IGNORE_CASE
    )
    private val KNOWN_STATUS_TOKEN_REGEX = Regex(
        pattern = """\b(PT_MODE|PTMODE_CHANGE|CV_MODE)\b"""
    )
    private val CHARGE_COUNTER_REGEX = Regex(
        pattern = """^\s*charge\s*counter\s*[:=]\s*(-?\d+)""",
        options = setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
    )
    private val CURRENT_NOW_REGEX = Regex(
        pattern = """^\s*current\s*now\s*[:=]\s*(-?\d+)""",
        options = setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
    )

    fun parse(output: String): DumpsysBatterySnapshot {
        val miscEvent = BATTERY_MISC_EVENT_REGEX.find(output)?.groupValues?.getOrNull(1)?.let(::parseIntFlexible)
            ?: MISC_LINE_REGEX.find(output)?.groupValues?.getOrNull(1)?.let(::parseIntFlexible)
            ?: INLINE_MISC_REGEX.findAll(output).lastOrNull()?.groupValues?.getOrNull(1)?.let(::parseIntFlexible)
        val directStatus = DIRECT_CHARGING_STATUS_LINE_REGEX.find(output)
            ?.groupValues?.getOrNull(1)?.uppercase()
            ?: KNOWN_STATUS_TOKEN_REGEX.find(output)?.groupValues?.getOrNull(1)
        val chargeCounter = CHARGE_COUNTER_REGEX.find(output)?.groupValues?.getOrNull(1)?.toLongOrNull()
        val currentNow = CURRENT_NOW_REGEX.find(output)?.groupValues?.getOrNull(1)?.toLongOrNull()

        val summaryParts = buildList {
            if (miscEvent != null) add("misc=0x${miscEvent.toUInt().toString(16)}")
            if (directStatus != null) add("status=$directStatus")
            if (chargeCounter != null) add("counter=$chargeCounter")
            if (currentNow != null) add("current=$currentNow")
        }

        return DumpsysBatterySnapshot(
            miscEvent = miscEvent,
            directChargingStatus = directStatus,
            chargeCounterMicroAh = chargeCounter,
            currentNowMicroAmps = currentNow,
            rawSummary = summaryParts.joinToString(" · ")
        )
    }

    private fun parseIntFlexible(token: String): Int? {
        return if (token.startsWith("0x", ignoreCase = true)) {
            token.substring(2).toLongOrNull(16)?.toInt()
        } else {
            token.toLongOrNull()?.toInt()
        }
    }
}
