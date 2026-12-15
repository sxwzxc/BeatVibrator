package com.lebaillyapp.beatvibrator.ui.player

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.lebaillyapp.beatvibrator.data.service.AudioPlaybackService
import com.lebaillyapp.beatvibrator.data.service.HapticPlaybackCoordinator
import com.lebaillyapp.beatvibrator.data.service.PlaybackSessionService
import com.lebaillyapp.beatvibrator.domain.HapticAnalysisProfile
import com.lebaillyapp.beatvibrator.domain.VibrationProfile
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.suspendCancellableCoroutine
import javax.inject.Inject

@HiltViewModel
class PlaybackViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val playback: AudioPlaybackService,
    private val coordinator: HapticPlaybackCoordinator,
) : ViewModel() {
    private val session = MediaController.Builder(
        context,
        SessionToken(context, ComponentName(context, PlaybackSessionService::class.java)),
    ).buildAsync()

    val playerState = coordinator.playerState
    val positionMs = playback.currentPositionMs
    val durationMs = playback.durationMs
    val seekable = playback.seekable
    val trackName = coordinator.trackName

    internal val analysis = coordinator.analysis
    internal val vibration = coordinator.vibration
    internal val hasMotor = coordinator.hasMotor
    internal val adjustableStrength = coordinator.adjustableStrength
    internal val hapticPulses = coordinator.hapticPulses
    internal val trackSpectrogram = coordinator.trackSpectrogram
    internal val detectedBeats = coordinator.detectedBeats
    internal val detectedLevels = coordinator.detectedLevels
    internal val hapticCapabilities = coordinator.hapticCapabilities

    /** Reads the live millisecond clock directly from ExoPlayer for smooth 60/120 fps ECG rendering. */
    fun exactPositionMs(): Long = playback.positionWhilePlaying() ?: playback.currentPositionMs.value

    internal fun changeVibration(profile: VibrationProfile) = coordinator.changeVibration(profile)

    internal fun changeAnalysis(profile: HapticAnalysisProfile) = coordinator.changeAnalysis(profile)

    internal fun testMotor() = coordinator.testMotor()

    fun openTrack(uri: Uri) {
        coordinator.openTrack(uri) { awaitSession() }
    }

    fun togglePlayPause() = coordinator.togglePlayPause()

    fun pause() = coordinator.pause()

    fun seekTo(positionMs: Long) = coordinator.seekTo(positionMs)

    private suspend fun awaitSession(): MediaController = suspendCancellableCoroutine { continuation ->
        session.addListener({ continuation.resumeWith(runCatching { session.get() }) }, context.mainExecutor)
    }

    override fun onCleared() {
        // Only release the UI controller binding; background/lock-screen vibration stays alive in PlaybackSessionService.
        MediaController.releaseFuture(session)
    }
}
