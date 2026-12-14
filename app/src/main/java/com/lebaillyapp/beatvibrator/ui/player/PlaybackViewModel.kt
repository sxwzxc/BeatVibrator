package com.lebaillyapp.beatvibrator.ui.player

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lebaillyapp.beatvibrator.R
import com.lebaillyapp.beatvibrator.data.service.AudioPlaybackService
import com.lebaillyapp.beatvibrator.data.service.PlayerState
import com.lebaillyapp.beatvibrator.data.service.TrackHapticsAnalyzer
import com.lebaillyapp.beatvibrator.data.service.TrackVibrator
import com.lebaillyapp.beatvibrator.domain.VibrationPulse
import com.lebaillyapp.beatvibrator.domain.VibrationProfile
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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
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
    private val preparingHaptics = MutableStateFlow(false)
    val playerState = combine(playback.playerState, preparingHaptics) { state, preparing ->
        if (preparing) PlayerState.Preparing else state
    }.stateIn(viewModelScope, SharingStarted.Eagerly, PlayerState.Idle)
    val positionMs = playback.currentPositionMs
    val durationMs = playback.durationMs

    private val _trackName = MutableStateFlow<String?>(null)
    val trackName = _trackName.asStateFlow()
    private var nameLookup: Job? = null
    private var preparation: Job? = null
    private var autoPlay = false
    private val timeline = MutableStateFlow<List<VibrationPulse>>(emptyList())
    private val inForeground = MutableStateFlow(false)
    private val vibrationPreferences = context.getSharedPreferences("vibration", Context.MODE_PRIVATE)
    private val _vibration = MutableStateFlow(VibrationProfile.restore(vibrationPreferences.getString("profile", null)))
    internal val vibration = _vibration.asStateFlow()
    internal val hasMotor = vibrator.available
    internal val adjustableStrength = vibrator.canAdjustStrength
    internal val detectedBeats = timeline.map { it.size }.stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    internal fun changeVibration(profile: VibrationProfile) {
        if (profile == _vibration.value) return
        _vibration.value = profile
        vibrationPreferences.edit().putString("profile", profile.serialize()).apply()
        if (!profile.enabled) vibrator.cancel()
    }

    internal fun testMotor() {
        if (inForeground.value) vibrator.preview(_vibration.value)
    }

    init {
        viewModelScope.launch {
            combine(timeline, _vibration, playback.transportPlaying, inForeground, playback.positionDiscontinuity) {
                pulses, profile, playing, foreground, _ ->
                if (playing && foreground && profile.enabled && pulses.isNotEmpty()) pulses to profile else null
            }.collectLatest { active ->
                if (active != null) vibrator.follow(active.first, active.second, playback::positionWhilePlaying)
            }
        }
    }

    fun setForeground(value: Boolean) {
        inForeground.value = value
        if (!value) vibrator.cancel()
    }

    fun openTrack(uri: Uri) {
        preparation?.cancel()
        nameLookup?.cancel()
        timeline.value = emptyList()
        vibrator.cancel()
        autoPlay = true
        preparingHaptics.value = vibrator.available
        playback.release()
        _trackName.value = context.getString(R.string.selected_audio)
        preparation = viewModelScope.launch {
            timeline.value = if (vibrator.available) prepareHaptics(uri) else emptyList()
            playback.play(uri, autoPlay)
            preparingHaptics.value = false
        }
        nameLookup = viewModelScope.launch {
            val name = withContext(Dispatchers.IO) { readDisplayName(uri) }
            if (!name.isNullOrBlank()) _trackName.value = name
        }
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
        autoPlay = false
        playback.pause()
        vibrator.cancel()
    }

    override fun onCleared() {
        vibrator.cancel()
        playback.release()
    }

    private suspend fun prepareHaptics(uri: Uri): List<VibrationPulse> = try {
        withTimeoutOrNull(20_000L) { analyzer.analyze(uri) }.orEmpty()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w("BeatVibrator", "Haptic analysis unavailable: ${error.javaClass.simpleName}")
        emptyList()
    }

    private fun readDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }.getOrNull()
}
