package com.lebaillyapp.beatvibrator.domain

internal enum class HapticMusicalRole {
    /** Deep low-end beat anchor (kick drum, sub-bass drop). */
    KICK_BASS,

    /** Crisp percussive backbeat or bright transient (snare crack, clap, hi-hat accent). */
    SNARE_SNAP,

    /** Tonal lead melody, vocal attack, piano/guitar note change. */
    MELODY_LEAD,

    /** Balanced rhythmic groove event (default / fixed-band onset). */
    GROOVE,

    /** Smooth sustained harmonic or vocal phrase swell. */
    SWELL,
}

/**
 * Unnormalized per-event acoustic features extracted during track scanning,
 * used for track-wide dynamic grading into fine-grained [VibrationPulse] tiers.
 */
internal data class HapticCandidate(
    val timeMs: Long,
    val rawRms: Float,
    val peakAmplitude: Float,
    val sharpness: Float,
    val attackSharpness: Float,
    val naturalDurationMs: Long,
    val decayRatio: Float,
    val isSwell: Boolean = false,
    val saliency: Float = 0.5f,
    val role: HapticMusicalRole = HapticMusicalRole.GROOVE,
)

/**
 * A single 25 ms continuous melody contour sample capturing background-subtracted melodic
 * energy, instantaneous pitch sharpness, and spectral flatness for Melody mode phrasing.
 */
internal data class MelodyContourFrame(
    val timeMs: Long,
    val energy: Float,
    val sharpness: Float,
    val flatness: Float,
)
