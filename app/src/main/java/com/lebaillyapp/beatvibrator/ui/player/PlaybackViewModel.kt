package com.lebaillyapp.beatvibrator.ui.player

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.lebaillyapp.beatvibrator.R
import com.lebaillyapp.beatvibrator.data.service.AudioPlaybackService
import com.lebaillyapp.beatvibrator.data.service.PlaybackSessionService
import com.lebaillyapp.beatvibrator.data.service.PlayerState
import com.lebaillyapp.beatvibrator.data.service.TrackHapticsAnalyzer
import com.lebaillyapp.beatvibrator.data.service.TrackVibrator
import com.lebaillyapp.beatvibrator.domain.HapticAnalysisProfile
import com.lebaillyapp.beatvibrator.domain.HapticCapabilities
import com.lebaillyapp.beatvibrator.domain.HapticFeelMode
import com.lebaillyapp.beatvibrator.domain.HapticOutputMode
import com.lebaillyapp.beatvibrator.domain.TrackHapticsAnalysisResult
import com.lebaillyapp.beatvibrator.domain.TrackSpectrogram
import com.lebaillyapp.beatvibrator.domain.VibrationProfile
import com.lebaillyapp.beatvibrator.domain.VibrationPulse
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

@HiltViewModel
class PlaybackViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val playback: AudioPlaybackService,
    private val analyzer: TrackHapticsAnalyzer,
    private val vibrator: TrackVibrator,
) : ViewModel() {
    private data class AnalyzedTrackHaptics(
        val pulses: List<VibrationPulse> = emptyList(),
        val spectrogram: TrackSpectrogram = TrackSpectrogram.EMPTY,
        val hasEmbeddedHaptics: Boolean = false,
    )

    private data class HapticPlaybackState(
        val trackHaptics: AnalyzedTrackHaptics,
        val profile: VibrationProfile,
        val playing: Boolean,
        val foreground: Boolean,
    )

    private val session = MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackSessionService::class.java)))
        .buildAsync()
    private val preparingHaptics = MutableStateFlow(false)
    private val startError = MutableStateFlow<PlayerState.Error?>(null)
    val playerState = combine(playback.playerState, preparingHaptics, startError) { state, preparing, error ->
        error ?: if (preparing) PlayerState.Preparing else state
    }.stateIn(viewModelScope, SharingStarted.Eagerly, PlayerState.Idle)
    val positionMs = playback.currentPositionMs
    val durationMs = playback.durationMs
    val seekable = playback.seekable

    private val _trackName = MutableStateFlow(playback.track.value?.title)
    val trackName = _trackName.asStateFlow()
    private var nameLookup: Job? = null
    private var preparation: Job? = null
    private var selectedUri = playback.track.value?.uri
    private var startWhenReady = false
    private val trackHaptics = MutableStateFlow(AnalyzedTrackHaptics())
    private val inForeground = MutableStateFlow(false)
    private val vibrationPreferences = context.getSharedPreferences("vibration", Context.MODE_PRIVATE)
    private val _analysis = MutableStateFlow(with(vibrationPreferences) {
        HapticAnalysisProfile.restore(getString("analysis_mode", null), getInt("analysis_low", 80), getInt("analysis_high", 1000))
    })
    internal val analysis = _analysis.asStateFlow()
    private val _vibration = MutableStateFlow(VibrationProfile.restore(vibrationPreferences.getString("profile", null)))
    internal val vibration = _vibration.asStateFlow()
    internal val hasMotor = vibrator.available
    internal val adjustableStrength = vibrator.canAdjustStrength
    internal val hapticPulses = trackHaptics
        .map { it.pulses }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    internal val trackSpectrogram = trackHaptics
        .map { it.spectrogram }
        .stateIn(viewModelScope, SharingStarted.Eagerly, TrackSpectrogram.EMPTY)
    private val activePulses = combine(trackHaptics, _vibration) { state, profile ->
        val threshold = profile.sensitivityThreshold()
        state.pulses.filter { it.intensity >= threshold }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    internal val detectedBeats = activePulses
        .map { it.size }
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)
    internal val detectedLevels = activePulses
        .map { pulses -> pulses.map { it.level }.distinct().size }
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)
    internal val hapticCapabilities = trackHaptics
        .map { state -> buildCapabilities(state.hasEmbeddedHaptics) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, buildCapabilities(false))

    /** Reads the live millisecond clock directly from ExoPlayer for smooth 60/120 fps ECG rendering. */
    fun exactPositionMs(): Long = playback.positionWhilePlaying() ?: playback.currentPositionMs.value

    private fun buildCapabilities(hasEmbeddedHaptics: Boolean): HapticCapabilities = HapticCapabilities(
        miHapticAvailable = vibrator.miHapticAvailable,
        audioHapticPlaybackSupported = playback.audioHapticPlaybackSupported,
        hapticGeneratorAvailable = playback.hapticGeneratorAvailable,
        trackHasHapticChannels = hasEmbeddedHaptics,
    )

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

    internal fun testMotor() {
        if (inForeground.value) vibrator.preview(_vibration.value)
    }

    init {
        selectedUri?.let(::analyzeTrack)
        viewModelScope.launch {
            combine(
                trackHaptics,
                _vibration,
                playback.transportPlaying,
                inForeground,
                playback.positionDiscontinuity,
            ) { haptics, profile, playing, foreground, _ ->
                HapticPlaybackState(haptics, profile, playing, foreground)
            }.collectLatest { state ->
                val activeAudioCoupled = state.playing &&
                    state.foreground &&
                    state.profile.enabled &&
                    state.profile.outputMode == HapticOutputMode.AUDIO_COUPLED

                playback.setAudioCoupledHaptics(
                    active = activeAudioCoupled,
                    hasEmbeddedHaptics = state.trackHaptics.hasEmbeddedHaptics,
                )

                if (!state.playing || !state.foreground || !state.profile.enabled) {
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
                            // Avoid competing Vibrator HAL calls while Android Audio HAL drives the motor.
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

    fun setForeground(value: Boolean) {
        inForeground.value = value
        if (!value) {
            playback.setAudioCoupledHaptics(false, trackHaptics.value.hasEmbeddedHaptics)
            vibrator.cancel()
        }
    }

    fun openTrack(uri: Uri) {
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
        analyzeTrack(uri)
        nameLookup = viewModelScope.launch {
            val name = withContext(Dispatchers.IO) { readDisplayName(uri) }
            if (!name.isNullOrBlank()) _trackName.value = name
        }
    }

    internal fun changeAnalysis(profile: HapticAnalysisProfile) {
        val previous = _analysis.value
        if (previous == profile) return
        _analysis.value = profile
        vibrationPreferences.edit().putString("analysis_mode", profile.mode.name)
            .putInt("analysis_low", profile.custom.lowHz).putInt("analysis_high", profile.custom.highHz).apply()
        if (previous.mode != profile.mode || previous.band != profile.band) selectedUri?.let(::analyzeTrack)
    }

    private fun analyzeTrack(uri: Uri) {
        preparation?.cancel()
        trackHaptics.value = AnalyzedTrackHaptics()
        preparingHaptics.value = startWhenReady
        val analysisProfile = _analysis.value
        val feelMode = _vibration.value.feelMode
        preparation = viewModelScope.launch {
            val hasEmbeddedHaptics = if (vibrator.available) detectEmbeddedHaptics(uri) else false
            val analysisResult = prepareHaptics(uri, analysisProfile, feelMode)
            if (startWhenReady) {
                try {
                    checkNotNull(withTimeoutOrNull(10_000L) { awaitSession() }) { "Playback session unavailable" }
                    inForeground.first { it }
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

    private suspend fun awaitSession(): MediaController = suspendCancellableCoroutine { continuation ->
        session.addListener({ continuation.resumeWith(runCatching { session.get() }) }, context.mainExecutor)
    }

    fun togglePlayPause() {
        if (_trackName.value == null) return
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
        if (!seekable.value || preparingHaptics.value) return
        vibrator.cancel()
        playback.seekTo(positionMs)
    }

    override fun onCleared() {
        playback.setAudioCoupledHaptics(false, trackHaptics.value.hasEmbeddedHaptics)
        vibrator.cancel()
        MediaController.releaseFuture(session)
    }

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
