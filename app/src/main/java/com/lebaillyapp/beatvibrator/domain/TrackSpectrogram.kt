package com.lebaillyapp.beatvibrator.domain

import kotlin.math.ln

/**
 * Compact, memory-efficient logarithmic spectrogram captured alongside haptic analysis
 * (~288 KB for a 5-minute track at 25 ms step and 24 frequency bands).
 */
internal class TrackSpectrogram(
    val frameStepMs: Int,
    val bandCount: Int,
    val minHz: Float,
    val maxHz: Float,
    val data: ByteArray,
) {
    val frameCount: Int
        get() = if (bandCount > 0) data.size / bandCount else 0

    val durationMs: Long
        get() = frameCount.toLong() * frameStepMs

    fun valueAt(frameIndex: Int, bandIndex: Int): Float {
        if (frameIndex !in 0 until frameCount || bandIndex !in 0 until bandCount) return 0f
        return (data[frameIndex * bandCount + bandIndex].toInt() and 0xFF) / 255f
    }

    fun sampleBandAtMs(timeMs: Long, bandIndex: Int): Float {
        if (frameCount == 0 || timeMs < 0L || bandIndex !in 0 until bandCount) return 0f
        val exactFrame = timeMs.toFloat() / frameStepMs
        val idx0 = exactFrame.toInt().coerceIn(0, frameCount - 1)
        val idx1 = (idx0 + 1).coerceAtMost(frameCount - 1)
        val frac = (exactFrame - idx0).coerceIn(0f, 1f)
        val v0 = valueAt(idx0, bandIndex)
        val v1 = valueAt(idx1, bandIndex)
        return v0 + (v1 - v0) * frac
    }

    fun sampleColumnAtMs(timeMs: Long, out: FloatArray) {
        val count = minOf(out.size, bandCount)
        if (frameCount == 0 || timeMs < 0L) {
            for (b in 0 until count) out[b] = 0f
            return
        }
        val exactFrame = timeMs.toFloat() / frameStepMs
        val idx0 = exactFrame.toInt().coerceIn(0, frameCount - 1)
        val idx1 = (idx0 + 1).coerceAtMost(frameCount - 1)
        val frac = (exactFrame - idx0).coerceIn(0f, 1f)
        val base0 = idx0 * bandCount
        val base1 = idx1 * bandCount
        for (b in 0 until count) {
            val v0 = (data[base0 + b].toInt() and 0xFF) / 255f
            val v1 = (data[base1 + b].toInt() and 0xFF) / 255f
            out[b] = v0 + (v1 - v0) * frac
        }
    }

    /** Normalized vertical position [0 = minHz .. 1 = maxHz] on a logarithmic frequency axis. */
    fun normalizedFrequencyPosition(hz: Float): Float {
        val safeMin = minHz.coerceAtLeast(1f)
        val safeMax = maxHz.coerceAtLeast(safeMin * 1.1f)
        val clamped = hz.coerceIn(safeMin, safeMax)
        return ((ln(clamped) - ln(safeMin)) / (ln(safeMax) - ln(safeMin))).coerceIn(0f, 1f)
    }

    companion object {
        const val DEFAULT_FRAME_STEP_MS = 25
        const val DEFAULT_BAND_COUNT = 24
        const val DEFAULT_MIN_HZ = 30f
        const val DEFAULT_MAX_HZ = 8_000f

        val EMPTY = TrackSpectrogram(
            frameStepMs = DEFAULT_FRAME_STEP_MS,
            bandCount = DEFAULT_BAND_COUNT,
            minHz = DEFAULT_MIN_HZ,
            maxHz = DEFAULT_MAX_HZ,
            data = ByteArray(0),
        )
    }
}

internal data class TrackHapticsAnalysisResult(
    val pulses: List<VibrationPulse>,
    val spectrogram: TrackSpectrogram,
)
