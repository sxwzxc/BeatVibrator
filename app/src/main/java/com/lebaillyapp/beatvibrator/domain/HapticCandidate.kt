package com.lebaillyapp.beatvibrator.domain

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
)
