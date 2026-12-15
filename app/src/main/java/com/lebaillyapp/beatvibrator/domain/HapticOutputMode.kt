package com.lebaillyapp.beatvibrator.domain

internal enum class HapticOutputMode {
    /** Xiaomi MiHaptic HE 1.0 dynamic waveform mode (with rich Android waveform fallback). */
    MIHAPTIC_WAVEFORM,

    /** Android native Audio-coupled haptics (OGG haptic channels + Android 12+ HapticGenerator). */
    AUDIO_COUPLED,
}

internal enum class HapticFeelMode {
    /** Discrete rhythmic impacts with crisp attacks and breathing room (drums, percussive grooves). */
    BEAT,

    /** Continuous flowing intensity and pitch contour following long notes, vocals, and legato phrases. */
    MELODY,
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
