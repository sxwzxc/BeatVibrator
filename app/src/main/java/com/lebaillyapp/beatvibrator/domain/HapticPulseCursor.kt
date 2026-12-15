package com.lebaillyapp.beatvibrator.domain

internal class HapticPulseCursor(
    private val pulses: List<VibrationPulse>,
    startMs: Long,
    allowOpeningBeat: Boolean = false,
) {
    private var index = firstAtOrAfter(if (allowOpeningBeat && startMs in 0L..40L) 0L else startMs)
    val nextTimeMs: Long? get() = pulses.getOrNull(index)?.timeMs

    fun advance(positionMs: Long): VibrationPulse? {
        var due: VibrationPulse? = null
        while (index < pulses.size && pulses[index].timeMs <= positionMs) {
            val pulse = pulses[index++]
            val lateness = positionMs - pulse.timeMs
            val remaining = pulse.durationMs - lateness
            if (lateness <= 40L && remaining > 0L) {
                val shiftedCurve = if (lateness > 0L && pulse.isContinuousContour) {
                    pulse.curvePoints.map { pt ->
                        pt.copy(timeMs = (pt.timeMs - lateness).coerceIn(0L, remaining))
                    }
                } else {
                    pulse.curvePoints
                }
                due = pulse.copy(durationMs = remaining, curvePoints = shiftedCurve)
            }
        }
        return due
    }

    private fun firstAtOrAfter(positionMs: Long): Int {
        var lower = 0
        var upper = pulses.size
        while (lower < upper) {
            val middle = (lower + upper) ushr 1
            if (pulses[middle].timeMs < positionMs) lower = middle + 1 else upper = middle
        }
        return lower
    }
}
