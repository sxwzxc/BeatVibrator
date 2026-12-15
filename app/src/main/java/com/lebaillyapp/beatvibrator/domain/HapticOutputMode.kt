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

internal enum class HapticResponseCurve {
    /**
     * Perceptual audio-taper logarithmic curve matching Weber-Fechner tactile perception:
     * soft passages stay whisper-light while loud beats hit with dramatic full-power contrast.
     */
    LOGARITHMIC,

    /** Direct proportional intensity mapping with fuller presence on quieter beats. */
    LINEAR,
}

internal data class HapticCapabilities(
    val miHapticAvailable: Boolean = false,
    val audioHapticPlaybackSupported: Boolean = false,
    val hapticGeneratorAvailable: Boolean = false,
    val trackHasHapticChannels: Boolean = false,
) {
    /**
     * True only when the Android Audio HAL actually routes haptic channels to the vibrator
     * (`AudioManager.isHapticPlaybackSupported()`), plus either an embedded OGG haptic stream
     * or `HapticGenerator` is available.
     */
    val usesHardwareAudioCoupledPath: Boolean
        get() = audioHapticPlaybackSupported && (trackHasHapticChannels || hapticGeneratorAvailable)
}
