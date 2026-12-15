package com.lebaillyapp.beatvibrator.domain

internal data class FrequencyBand(val lowHz: Int, val highHz: Int)

internal enum class HapticAnalysisMode(val band: FrequencyBand?) {
    AUTO(FrequencyBand(30, 8_500)),
    BASS(FrequencyBand(0, 200)),
    VOICE(FrequencyBand(250, 3_500)),
    BROAD(FrequencyBand(40, 8_000)),
    CUSTOM(null),
}

internal data class HapticAnalysisProfile(
    val mode: HapticAnalysisMode = HapticAnalysisMode.AUTO,
    val custom: FrequencyBand = FrequencyBand(80, 1_000),
) {
    val band: FrequencyBand get() = mode.band ?: custom
    val isAdaptive: Boolean get() = mode == HapticAnalysisMode.AUTO

    companion object {
        const val MIN_HZ = 40
        const val MAX_HZ = 8_000
        const val MIN_WIDTH_HZ = 40

        fun restore(mode: String?, low: Int, high: Int): HapticAnalysisProfile {
            val lowHz = low.coerceIn(MIN_HZ, MAX_HZ - MIN_WIDTH_HZ)
            return HapticAnalysisProfile(
                HapticAnalysisMode.entries.firstOrNull { it.name == mode } ?: HapticAnalysisMode.AUTO,
                FrequencyBand(lowHz, high.coerceIn(lowHz + MIN_WIDTH_HZ, MAX_HZ)),
            )
        }
    }
}
