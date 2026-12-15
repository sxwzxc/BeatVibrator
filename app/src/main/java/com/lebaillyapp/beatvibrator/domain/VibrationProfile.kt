package com.lebaillyapp.beatvibrator.domain

internal data class VibrationProfile(
    val enabled: Boolean = true,
    val strengthPercent: Int = 100,
    val sensitivityPercent: Int = 85,
    val lengthPercent: Int = 100,
    val timingMs: Int = 0,
    val outputMode: HapticOutputMode = HapticOutputMode.MIHAPTIC_WAVEFORM,
    val feelMode: HapticFeelMode = HapticFeelMode.BEAT,
    val responseCurve: HapticResponseCurve = HapticResponseCurve.LOGARITHMIC,
) {
    fun pulseTimeMs(beatTimeMs: Long): Long = (beatTimeMs + timingMs).coerceAtLeast(0L)

    /**
     * Shared minimum band-intensity trigger gate used by both the motor scheduler and the ECG visualizer.
     * Lower sensitivity demands much higher in-band music intensity to trigger vibration:
     * 100% -> 0.04 (almost everything triggers), 50% -> 0.48, 0% -> 0.92 (only loudest peaks trigger).
     */
    fun sensitivityThreshold(): Float =
        (0.92f - 0.88f * (sensitivityPercent / 100f).coerceIn(0f, 1f)).coerceIn(0.04f, 0.92f)

    /** Shared discrete pulse duration scaling used by both the motor scheduler and the ECG visualizer. */
    fun scaledDurationMs(baseMs: Long): Long = (baseMs * lengthPercent / 100L).coerceIn(16L, 450L)

    /** Preserves exact musical duration for continuous melody phrases while scaling discrete beat hits. */
    fun resolvedDurationMs(pulse: VibrationPulse): Long = if (pulse.isContinuousContour) {
        pulse.durationMs.coerceIn(40L, 2_200L)
    } else {
        scaledDurationMs(pulse.durationMs)
    }

    fun serialize(): String = listOf(
        if (enabled) 1 else 0,
        strengthPercent,
        sensitivityPercent,
        lengthPercent,
        timingMs,
        outputMode.name,
        feelMode.name,
        responseCurve.name,
    ).joinToString(",")

    companion object {
        val DEFAULT = VibrationProfile()
        val strengthRange = 10..200
        val sensitivityRange = 0..100
        val lengthRange = 50..175
        val timingRange = -200..500

        fun restore(stored: String?): VibrationProfile {
            val fields = stored?.split(',') ?: return VibrationProfile()
            if (fields.size !in 5..8) return VibrationProfile()
            val baseValues = fields.take(5).map { it.toIntOrNull() ?: return VibrationProfile() }

            // Detect legacy format where field[5] was the separate integer audioDelayMs and migrate it cleanly.
            val legacyAudioDelay = fields.getOrNull(5)?.toIntOrNull()
            val (mergedTiming, modeIdx, feelIdx, curveIdx) = if (legacyAudioDelay != null) {
                Quad(baseValues[4] + legacyAudioDelay.coerceIn(0, 500), 6, 7, -1)
            } else {
                Quad(baseValues[4], 5, 6, 7)
            }

            val restoredMode = fields.getOrNull(modeIdx)
                ?.let { name -> HapticOutputMode.entries.firstOrNull { it.name == name } }
                ?: HapticOutputMode.MIHAPTIC_WAVEFORM
            val restoredFeel = fields.getOrNull(feelIdx)
                ?.let { name -> HapticFeelMode.entries.firstOrNull { it.name == name } }
                ?: HapticFeelMode.BEAT
            val restoredCurve = if (curveIdx >= 0) {
                fields.getOrNull(curveIdx)
                    ?.let { name -> HapticResponseCurve.entries.firstOrNull { it.name == name } }
                    ?: HapticResponseCurve.LOGARITHMIC
            } else {
                HapticResponseCurve.LOGARITHMIC
            }

            return VibrationProfile(
                enabled = baseValues[0] != 0,
                strengthPercent = baseValues[1].coerceIn(strengthRange),
                sensitivityPercent = baseValues[2].coerceIn(sensitivityRange),
                lengthPercent = baseValues[3].coerceIn(lengthRange),
                timingMs = mergedTiming.coerceIn(timingRange),
                outputMode = restoredMode,
                feelMode = restoredFeel,
                responseCurve = restoredCurve,
            )
        }

        private data class Quad(val timing: Int, val modeIdx: Int, val feelIdx: Int, val curveIdx: Int)
    }
}
