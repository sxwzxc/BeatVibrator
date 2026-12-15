package com.lebaillyapp.beatvibrator.data.service

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import com.lebaillyapp.beatvibrator.R
import com.lebaillyapp.beatvibrator.domain.HapticAnalysisProfile
import com.lebaillyapp.beatvibrator.domain.HapticCapabilities
import com.lebaillyapp.beatvibrator.domain.HapticFeelMode
import com.lebaillyapp.beatvibrator.domain.HapticOutputMode
import com.lebaillyapp.beatvibrator.domain.TrackHapticsAnalysisResult
import com.lebaillyapp.beatvibrator.domain.TrackSpectrogram
import com.lebaillyapp.beatvibrator.domain.VibrationProfile
import com.lebaillyapp.beatvibrator.domain.VibrationPulse
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Application-scoped coordinator owning track haptic analysis, settings persistence,
 * and continuous vibration scheduling across foreground, background, and lock-screen playback.
 *
 * Driven alongside [PlaybackSessionService] (`mediaPlayback` foreground service) so vibration
 * continues seamlessly when the user switches apps or turns off the screen.
 */
@Singleton
class HapticPlaybackCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val playback: AudioPlaybackService,
    private val analyzer: TrackHapticsAnalyzer,
    private val vibrator: TrackVibrator,
) {
    private data class AnalyzedTrackHaptics(
        val pulses: List<VibrationPulse> = emptyList(),
        val spectrogram: TrackSpectrogram = TrackSpectrogram.EMPTY,
        val hasEmbeddedHaptics: Boolean = false,
    )

    private data class HapticPlaybackState(
        val trackHaptics: AnalyzedTrackHaptics,
        val profile: VibrationProfile,
        val playing: Boolean,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val vibrationPreferences = context.getSharedPreferences("vibration", Context.MODE_PRIVATE)

    private val preparingHaptics = MutableStateFlow(false)
    private val startError = MutableStateFlow<PlayerState.Error?>(null)
    val playerState: StateFlow<PlayerState> = combine(playback.playerState, preparingHaptics, startError) { state, preparing, error ->
        error ?: if (preparing) PlayerState.Preparing else state
    }.stateIn(scope, SharingStarted.Eagerly, PlayerState.Idle)

    private val _trackName = MutableStateFlow(playback.track.value?.title)
    val trackName: StateFlow<String?> = _trackName.asStateFlow()

    private val trackHaptics = MutableStateFlow(AnalyzedTrackHaptics())
    private val _analysis = MutableStateFlow(with(vibrationPreferences) {
        HapticAnalysisProfile.restore(getString("analysis_mode", null), getInt("analysis_low", 80), getInt("analysis_high", 1000))
    })
    internal val analysis: StateFlow<HapticAnalysisProfile> = _analysis.asStateFlow()

    private val _vibration = MutableStateFlow(VibrationProfile.restore(vibrationPreferences.getString("profile", null)))
    internal val vibration: StateFlow<VibrationProfile> = _vibration.asStateFlow()

    internal val hasMotor: Boolean get() = vibrator.available
    internal val adjustableStrength: Boolean get() = vibrator.canAdjustStrength

    internal val hapticPulses: StateFlow<List<VibrationPulse>> = trackHaptics
        .map { it.pulses }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    internal val trackSpectrogram: StateFlow<TrackSpectrogram> = trackHaptics
        .map { it.spectrogram }
        .stateIn(scope, SharingStarted.Eagerly, TrackSpectrogram.EMPTY)

    private val activePulses: StateFlow<List<VibrationPulse>> = combine(trackHaptics, _vibration) { state, profile ->
        val threshold = profile.sensitivityThreshold()
        state.pulses.filter { it.intensity >= threshold }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    internal val detectedBeats: StateFlow<Int> = activePulses
        .map { it.size }
        .stateIn(scope, SharingStarted.Eagerly, 0)

    internal val detectedLevels: StateFlow<Int> = activePulses
        .map { pulses -> pulses.map { it.level }.distinct().size }
        .stateIn(scope, SharingStarted.Eagerly, 0)

    internal val hapticCapabilities: StateFlow<HapticCapabilities> = trackHaptics
        .map { state -> buildCapabilities(state.hasEmbeddedHaptics) }
        .stateIn(scope, SharingStarted.Eagerly, buildCapabilities(false))

    private var nameLookup: Job? = null
    private var preparation: Job? = null
    private var hapticsLoopJob: Job? = null
    private var selectedUri: Uri? = playback.track.value?.uri
    private var startWhenReady = false

    init {
        ensureRunning()
        selectedUri?.let(::analyzeTrack)
    }

    /** Starts the background/lock-screen haptic scheduling loop if not already active. */
    fun ensureRunning() {
        if (hapticsLoopJob?.isActive == true) return
        hapticsLoopJob = scope.launch {
            combine(
                trackHaptics,
                _vibration,
                playback.transportPlaying,
                playback.positionDiscontinuity,
            ) { haptics, profile, playing, _ ->
                HapticPlaybackState(haptics, profile, playing)
            }.collectLatest { state ->
                val activeAudioCoupled = state.playing &&
                    state.profile.enabled &&
                    state.profile.outputMode == HapticOutputMode.AUDIO_COUPLED

                playback.setAudioCoupledHaptics(
                    active = activeAudioCoupled,
                    hasEmbeddedHaptics = state.trackHaptics.hasEmbeddedHaptics,
                )

                if (!state.playing || !state.profile.enabled) {
                    vibrator.cancel()
                    return@collectLatest
                }

                val capabilities = buildCapabilities(state.trackHaptics.hasEmbeddedHaptics)
                when (state.profile.outputMode) {
                    HapticOutputMode.MIHAPTIC_WAVEFORM -> {
                        if (state.trackHaptics.pulses.isNotEmpty()) {
                            vibrator.follow(
                                pulses = state.trackHaptics.pulses,
                                profile = state.profile,
                                position = playback::positionWhilePlaying,
                                continuousFallback = false,
                            )
                        }
                    }

                    HapticOutputMode.AUDIO_COUPLED -> {
                        if (capabilities.usesHardwareAudioCoupledPath) {
                            vibrator.cancel()
                        } else if (state.trackHaptics.pulses.isNotEmpty()) {
                            vibrator.follow(
                                pulses = state.trackHaptics.pulses,
                                profile = state.profile,
                                position = playback::positionWhilePlaying,
                                continuousFallback = true,
                            )
                        }
                    }
                }
            }
        }
    }

    fun onSessionDestroyed() {
        hapticsLoopJob?.cancel()
        hapticsLoopJob = null
        playback.setAudioCoupledHaptics(false, trackHaptics.value.hasEmbeddedHaptics)
        vibrator.cancel()
    }

    internal fun changeVibration(profile: VibrationProfile) {
        val previous = _vibration.value
        if (profile == previous) return
        _vibration.value = profile
        vibrationPreferences.edit().putString("profile", profile.serialize()).apply()
        if (!profile.enabled) {
            playback.setAudioCoupledHaptics(false, trackHaptics.value.hasEmbeddedHaptics)
            vibrator.cancel()
        }
        if (previous.feelMode != profile.feelMode) {
            selectedUri?.let(::analyzeTrack)
        }
    }

    internal fun changeAnalysis(profile: HapticAnalysisProfile) {
        val previous = _analysis.value
        if (previous == profile) return
        _analysis.value = profile
        vibrationPreferences.edit().putString("analysis_mode", profile.mode.name)
            .putInt("analysis_low", profile.custom.lowHz).putInt("analysis_high", profile.custom.highHz).apply()
        if (previous.mode != profile.mode || previous.band != profile.band) {
            selectedUri?.let(::analyzeTrack)
        }
    }

    internal fun testMotor() {
        vibrator.preview(_vibration.value)
    }

    fun openTrack(uri: Uri, awaitSession: suspend () -> Unit) {
        ensureRunning()
        preparation?.cancel()
        nameLookup?.cancel()
        trackHaptics.value = AnalyzedTrackHaptics()
        playback.setAudioCoupledHaptics(false, hasEmbeddedHaptics = false)
        vibrator.cancel()
        playback.pause()
        startError.value = null
        selectedUri = uri
        startWhenReady = true
        _trackName.value = context.getString(R.string.selected_audio)
        analyzeTrack(uri, awaitSession)
        nameLookup = scope.launch {
            val name = withContext(Dispatchers.IO) { readDisplayName(uri) }
            if (!name.isNullOrBlank()) _trackName.value = name
        }
    }

    fun togglePlayPause() {
        if (_trackName.value == null) return
        ensureRunning()
        when (playerState.value) {
            PlayerState.Playing -> pause()
            PlayerState.Preparing -> Unit
            else -> playback.resume()
        }
    }

    fun pause() {
        playback.pause()
        playback.setAudioCoupledHaptics(false, trackHaptics.value.hasEmbeddedHaptics)
        vibrator.cancel()
    }

    fun seekTo(positionMs: Long) {
        if (!playback.seekable.value || preparingHaptics.value) return
        vibrator.cancel()
        playback.seekTo(positionMs)
    }

    private fun analyzeTrack(uri: Uri, awaitSession: (suspend () -> Unit)? = null) {
        preparation?.cancel()
        trackHaptics.value = AnalyzedTrackHaptics()
        preparingHaptics.value = startWhenReady
        val analysisProfile = _analysis.value
        val feelMode = _vibration.value.feelMode
        preparation = scope.launch {
            val hasEmbeddedHaptics = if (vibrator.available) detectEmbeddedHaptics(uri) else false
            val analysisResult = prepareHaptics(uri, analysisProfile, feelMode)
            if (startWhenReady) {
                try {
                    if (awaitSession != null) {
                        checkNotNull(withTimeoutOrNull(10_000L) { awaitSession() }) { "Playback session unavailable" }
                    }
                    val profile = _vibration.value
                    playback.setAudioCoupledHaptics(
                        active = profile.enabled && profile.outputMode == HapticOutputMode.AUDIO_COUPLED,
                        hasEmbeddedHaptics = hasEmbeddedHaptics,
                    )
                    val title = _trackName.value ?: context.getString(R.string.selected_audio)
                    playback.play(uri, title = title)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    startError.value = PlayerState.Error(error)
                }
                startWhenReady = false
            }
            if (startError.value == null) {
                trackHaptics.value = AnalyzedTrackHaptics(
                    pulses = analysisResult.pulses,
                    spectrogram = analysisResult.spectrogram,
                    hasEmbeddedHaptics = hasEmbeddedHaptics,
                )
            }
            preparingHaptics.value = false
        }
    }

    private fun buildCapabilities(hasEmbeddedHaptics: Boolean): HapticCapabilities = HapticCapabilities(
        miHapticAvailable = vibrator.miHapticAvailable,
        audioHapticPlaybackSupported = playback.audioHapticPlaybackSupported,
        hapticGeneratorAvailable = playback.hapticGeneratorAvailable,
        trackHasHapticChannels = hasEmbeddedHaptics,
    )

    private suspend fun detectEmbeddedHaptics(uri: Uri): Boolean = try {
        withTimeoutOrNull(2_000L) { analyzer.hasEmbeddedHapticChannels(uri) } ?: false
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private suspend fun prepareHaptics(
        uri: Uri,
        profile: HapticAnalysisProfile,
        feelMode: HapticFeelMode,
    ): TrackHapticsAnalysisResult = try {
        withTimeoutOrNull(30_000L) { analyzer.analyzeWithSpectrogram(uri, profile, feelMode) }
            ?: TrackHapticsAnalysisResult(emptyList(), TrackSpectrogram.EMPTY)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w("BeatVibrator", "Haptic analysis unavailable: ${error.javaClass.simpleName}")
        TrackHapticsAnalysisResult(emptyList(), TrackSpectrogram.EMPTY)
    }

    private fun readDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }.getOrNull()
}
