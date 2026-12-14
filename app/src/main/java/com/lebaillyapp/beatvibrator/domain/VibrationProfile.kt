package com.lebaillyapp.beatvibrator.domain

internal data class VibrationProfile(
    val enabled: Boolean = true,
    val strengthPercent: Int = 100,
    val sensitivityPercent: Int = 85,
    val lengthPercent: Int = 100,
    val timingMs: Int = 0,
    val audioDelayMs: Int = DEFAULT_AUDIO_DELAY_MS,
    val outputMode: HapticOutputMode = HapticOutputMode.MIHAPTIC_WAVEFORM,
) {
    fun pulseTimeMs(beatTimeMs: Long): Long = (beatTimeMs + audioDelayMs + timingMs).coerceAtLeast(0L)

    fun serialize(): String = listOf(
        if (enabled) 1 else 0,
        strengthPercent,
        sensitivityPercent,
        lengthPercent,
        timingMs,
        audioDelayMs,
        outputMode.name,
    ).joinToString(",")

    companion object {
        private const val DEFAULT_AUDIO_DELAY_MS = 120
        val strengthRange = 10..100
        val sensitivityRange = 0..100
        val lengthRange = 50..175
        val timingRange = -200..200
        val audioDelayRange = 0..500

        fun restore(stored: String?): VibrationProfile {
            val fields = stored?.split(',') ?: return VibrationProfile()
            if (fields.size !in 5..7) return VibrationProfile()
            val numericCount = minOf(fields.size, 6)
            val values = fields.take(numericCount).map { it.toIntOrNull() ?: return VibrationProfile() }
            val restoredMode = fields.getOrNull(6)
                ?.let { name -> HapticOutputMode.entries.firstOrNull { it.name == name } }
                ?: HapticOutputMode.MIHAPTIC_WAVEFORM
            return VibrationProfile(
                enabled = values[0] != 0,
                strengthPercent = values[1].coerceIn(strengthRange),
                sensitivityPercent = values[2].coerceIn(sensitivityRange),
                lengthPercent = values[3].coerceIn(lengthRange),
                timingMs = values[4].coerceIn(timingRange),
                audioDelayMs = values.getOrNull(5)?.coerceIn(audioDelayRange) ?: DEFAULT_AUDIO_DELAY_MS,
                outputMode = restoredMode,
            )
        }
    }
}
