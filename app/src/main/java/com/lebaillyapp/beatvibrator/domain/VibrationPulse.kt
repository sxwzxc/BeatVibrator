package com.lebaillyapp.beatvibrator.domain

import kotlin.math.roundToInt

enum class HapticTexture {
    /** Short, crisp percussive tap (hi-hat, snare snap, light transient). */
    TRANSIENT,

    /** Defined attack transient followed by a decaying resonant body (kick, bass pluck). */
    PUNCH,

    /** Smooth rising and fading vibration for bass drops, vocals, or synth swells. */
    SUSTAINED,
}

/**
 * Represents a single fine-grained haptic vibration event.
 *
 * @param timeMs Start time of the vibration, in milliseconds relative to the start of the track.
 * @param intensity Perceptual intensity of the vibration [0..1].
 * @param durationMs Natural envelope duration of the vibration in milliseconds.
 * @param sharpness Spectral brightness / pitch feel [0..1] (0 = deep sub-bass, 1 = crisp bright).
 * @param attackSharpness Transient punchiness [0..1] (0 = soft swell, 1 = razor-sharp attack).
 * @param decayRatio Tail proportion of [durationMs] spent decaying [0.2..0.9].
 * @param texture Haptic texture classification used to shape HE curves and waveform envelopes.
 * @param level Discrete fine-grained perceptual tier in [1..MAX_HAPTIC_LEVEL].
 */
data class VibrationPulse(
    val timeMs: Long,
    val intensity: Float,
    val durationMs: Long,
    val sharpness: Float = 0.5f,
    val attackSharpness: Float = 0.6f,
    val decayRatio: Float = 0.65f,
    val texture: HapticTexture = HapticTexture.PUNCH,
    val level: Int = intensityToLevel(intensity),
) {
    companion object {
        const val MAX_HAPTIC_LEVEL = 32

        fun intensityToLevel(intensity: Float): Int =
            (intensity.coerceIn(0f, 1f) * (MAX_HAPTIC_LEVEL - 1)).roundToInt() + 1
    }
}
