package com.lebaillyapp.beatvibrator.domain

internal class HapticPulseCursor(
    private val pulses: List<VibrationPulse>,
    startMs: Long,
    allowOpeningBeat: Boolean = false,
) {
    private var index = resolveInitialIndex(startMs, allowOpeningBeat)
    val nextTimeMs: Long? get() = pulses.getOrNull(index)?.timeMs

    fun advance(positionMs: Long): VibrationPulse? {
        var due: VibrationPulse? = null
        while (index < pulses.size && pulses[index].timeMs <= positionMs) {
            val pulse = pulses[index++]
            val lateness = positionMs - pulse.timeMs
            val remaining = pulse.durationMs - lateness
            if (pulse.isContinuousContour) {
                // Continuous melody phrases stay valid anywhere inside their active span.
                if (remaining >= 40L) {
                    val slicedCurve = if (lateness > 0L) {
                        sliceCurveFrom(pulse.curvePoints, lateness, remaining)
                    } else {
                        pulse.curvePoints
                    }
                    due = pulse.copy(durationMs = remaining, curvePoints = slicedCurve)
                }
            } else if (lateness <= 40L && remaining > 0L) {
                due = pulse.copy(durationMs = remaining)
            }
        }
        return due
    }

    private fun resolveInitialIndex(startMs: Long, allowOpeningBeat: Boolean): Int {
        val target = if (allowOpeningBeat && startMs in 0L..40L) 0L else startMs
        val firstAfter = firstAtOrAfter(target)
        // If playback starts or resumes in the middle of a continuous melody phrase, pick it up immediately.
        if (firstAfter > 0) {
            val prev = pulses[firstAfter - 1]
            if (prev.isContinuousContour && target < prev.timeMs + prev.durationMs - 40L) {
                return firstAfter - 1
            }
        }
        return firstAfter
    }

    private fun sliceCurveFrom(
        points: List<HapticCurvePoint>,
        offsetMs: Long,
        remainingMs: Long,
    ): List<HapticCurvePoint> {
        val (startAmp, startSharp) = MiHapticPatternBuilder.interpolateCurve(points, offsetMs)
        val result = mutableListOf(HapticCurvePoint(0L, startAmp, startSharp))
        for (pt in points) {
            if (pt.timeMs > offsetMs) {
                val shifted = (pt.timeMs - offsetMs).coerceIn(1L, remainingMs)
                result += pt.copy(timeMs = shifted)
            }
        }
        if (result.last().timeMs < remainingMs) {
            val (endAmp, endSharp) = MiHapticPatternBuilder.interpolateCurve(points, offsetMs + remainingMs)
            result += HapticCurvePoint(remainingMs, endAmp, endSharp)
        }
        return result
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
