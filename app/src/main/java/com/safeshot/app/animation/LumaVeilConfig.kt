package com.safeshot.app.animation

enum class LumaVeilThemeMode(val storageKey: String, val displayName: String) {
    SYSTEM("system", "System"),
    LIGHT("light", "Light"),
    DARK("dark", "Dark"),
    ALTERNATE("alternate", "Alternate"),
    RANDOM("random", "Random");

    companion object {
        fun fromKey(key: String?): LumaVeilThemeMode {
            return entries.firstOrNull { it.storageKey == key } ?: SYSTEM
        }
    }
}

enum class RedactionExportStyle(val storageKey: String, val displayName: String) {
    MATCH_LUMAVEIL("match_lumaveil", "Match LumaVeil"),
    CLASSIC_BLACK("classic_black", "Classic Black");

    companion object {
        fun fromKey(key: String?): RedactionExportStyle {
            return entries.firstOrNull { it.storageKey == key } ?: MATCH_LUMAVEIL
        }
    }
}

/**
 * Exact deobfuscated theme preset parameters from Gemini LumaVeil (GLi Light / HLi Dark).
 */
data class LumaVeilPreset(
    val isDark: Boolean,
    val bgColor: FloatArray,
    val insideBaseColor: FloatArray,
    val veilDepth: Float,
    val veilSoftness: Float,
    val veilWander: Float,
    val veilSpeed: Float,
    val particlesVisibility: Float,
    val dotSize: Float,
    val dotSpacing: Float,
    val edgeRadius: Float,
    val particleLumaSmoothMin: Float,
    val particleLumaSmoothMax: Float,
    val dispForce: Float,
    val uvSpace: Float,
    val turbSmoothMax: Float,
    val turbDriftSpeed: Float,
    val loaderRgbShift: Float,
    val loaderRgbOpacity: Float,
    val loaderRgbAngle: Float,
    val cornerRadiusVirtualPx: Float,
    val featherWidthVirtualPx: Float
) {
    companion object {
        val LIGHT = LumaVeilPreset(
            isDark = false,
            bgColor = floatArrayOf(247f / 255f, 247f / 255f, 247f / 255f),
            insideBaseColor = floatArrayOf(245f / 255f, 245f / 255f, 245f / 255f),
            veilDepth = 0.12f,
            veilSoftness = 0.20f,
            veilWander = 1.0f,
            veilSpeed = 1.1f,
            particlesVisibility = 1.0f,
            dotSize = 64f,
            dotSpacing = 0.34f,
            edgeRadius = 0.98f,
            particleLumaSmoothMin = 0.25f,
            particleLumaSmoothMax = 1.0f,
            dispForce = 0.0f,
            uvSpace = 0.004f,
            turbSmoothMax = 0.74f,
            turbDriftSpeed = 0.05f,
            loaderRgbShift = 20f,
            loaderRgbOpacity = 0.25f,
            loaderRgbAngle = 99f,
            cornerRadiusVirtualPx = 40f,
            featherWidthVirtualPx = 12f
        )

        val DARK = LumaVeilPreset(
            isDark = true,
            bgColor = floatArrayOf(11f / 255f, 11f / 255f, 11f / 255f),
            insideBaseColor = floatArrayOf(10f / 255f, 10f / 255f, 10f / 255f),
            veilDepth = 0.45f,
            veilSoftness = 0.92f,
            veilWander = 1.0f,
            veilSpeed = 0.0f,
            particlesVisibility = 0.54f,
            dotSize = 71f,
            dotSpacing = 0.51f,
            edgeRadius = 0.45f,
            particleLumaSmoothMin = 0.0f,
            particleLumaSmoothMax = 0.91f,
            dispForce = 1.95f,
            uvSpace = 0.004f,
            turbSmoothMax = 0.74f,
            turbDriftSpeed = 0.05f,
            loaderRgbShift = 23.5f,
            loaderRgbOpacity = 1.0f,
            loaderRgbAngle = 90f,
            cornerRadiusVirtualPx = 40f,
            featherWidthVirtualPx = 22f
        )
    }
}

/**
 * Choreographed wave parameters matching Gemini's KLi 3-wave cyclic table (7.5s loop period).
 */
data class LumaWaveSpec(
    val angleDeg: Float,
    val speed: Float,
    val durationSec: Float,
    val startDelaySec: Float,
    val reverse: Boolean,
    val fadeInStartSec: Float,
    val fadeInDurationSec: Float,
    val fadeOutStartSec: Float,
    val fadeOutDurationSec: Float,
    val edgeHug: Float,
    val edgeWidth: Float,
    val edgePower: Float,
    val cornerBoost: Float,
    val edgeAsym: Float,
    val peakIntensity: Float,
    val bandWidth: Float,
    val turbulence: Float,
    val turbulenceScale: Float,
    val turbulenceSpeed: Float,
    val octaves: Float
) {
    companion object {
        const val CYCLE_PERIOD_SEC = 7.5f
        const val REF_DUR = 3.4095f

        val DEFAULT_WAVES = listOf(
            LumaWaveSpec(
                angleDeg = 143.9f,
                speed = 1.0f,
                durationSec = 3.2f,
                startDelaySec = 0.0f,
                reverse = false,
                fadeInStartSec = 0.0f,
                fadeInDurationSec = 0.55f,
                fadeOutStartSec = 2.15f,
                fadeOutDurationSec = 0.95f,
                edgeHug = 0.45f,
                edgeWidth = 0.145f,
                edgePower = 1.68f,
                cornerBoost = 0.56f,
                edgeAsym = 0.85f,
                peakIntensity = 0.92f,
                bandWidth = 0.45f,
                turbulence = 0.18f,
                turbulenceScale = 0.28f,
                turbulenceSpeed = 0.75f,
                octaves = 1.1f
            ),
            LumaWaveSpec(
                angleDeg = 225.0f,
                speed = 1.0f,
                durationSec = 3.2f,
                startDelaySec = 2.5f,
                reverse = true,
                fadeInStartSec = 0.0f,
                fadeInDurationSec = 0.60f,
                fadeOutStartSec = 2.15f,
                fadeOutDurationSec = 0.95f,
                edgeHug = 0.45f,
                edgeWidth = 0.145f,
                edgePower = 1.68f,
                cornerBoost = 0.56f,
                edgeAsym = 0.85f,
                peakIntensity = 0.88f,
                bandWidth = 0.44f,
                turbulence = 0.18f,
                turbulenceScale = 0.30f,
                turbulenceSpeed = 0.75f,
                octaves = 1.1f
            ),
            LumaWaveSpec(
                angleDeg = 45.0f,
                speed = 1.0f,
                durationSec = 3.2f,
                startDelaySec = 5.0f,
                reverse = false,
                fadeInStartSec = 0.0f,
                fadeInDurationSec = 0.60f,
                fadeOutStartSec = 2.15f,
                fadeOutDurationSec = 0.95f,
                edgeHug = 0.45f,
                edgeWidth = 0.145f,
                edgePower = 1.68f,
                cornerBoost = 0.56f,
                edgeAsym = 0.85f,
                peakIntensity = 0.88f,
                bandWidth = 0.44f,
                turbulence = 0.18f,
                turbulenceScale = 0.28f,
                turbulenceSpeed = 0.75f,
                octaves = 1.1f
            )
        )
    }
}
