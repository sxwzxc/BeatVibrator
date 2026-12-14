package com.lebaillyapp.beatvibrator.domain

internal enum class HapticOutputMode {
    /** Xiaomi MiHaptic HE 1.0 dynamic waveform mode (with rich Android waveform fallback). */
    MIHAPTIC_WAVEFORM,

    /** Android native Audio-coupled haptics (OGG haptic channels + Android 12+ HapticGenerator). */
    AUDIO_COUPLED,
}

internal data class HapticCapabilities(
    val miHapticAvailable: Boolean = false,
    val audioHapticPlaybackSupported: Boolean = false,
    val hapticGeneratorAvailable: Boolean = false,
    val trackHasHapticChannels: Boolean = false,
) {
    /** True when the Android Audio HAL directly drives the vibrator in AUDIO_COUPLED mode. */
    val usesHardwareAudioCoupledPath: Boolean
        get() = (trackHasHapticChannels && audioHapticPlaybackSupported) || hapticGeneratorAvailable
}
