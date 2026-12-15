package com.lebaillyapp.beatvibrator.data.service

import android.content.Context
import android.media.AudioManager
import android.media.AudioTrack
import android.media.audiofx.HapticGenerator
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.annotation.MainThread
import androidx.annotation.OptIn
import androidx.annotation.RequiresApi
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackProvider
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Représente l'état simplifié du player audio.
 */
sealed interface PlayerState {
    object Idle : PlayerState
    object Preparing : PlayerState
    object Playing : PlayerState
    object Paused : PlayerState
    object Stopped : PlayerState
    data class Error(val throwable: Throwable) : PlayerState
}

/**
 * Audio playback service powered by Media3 ExoPlayer (1.7.1) with support for
 * Android native Audio-coupled haptics:
 * - Unmutes AudioTrack haptic channels via `AudioAttributes.Builder.setHapticChannelsMuted(false)` (Android 10+)
 * - Attaches real-time `HapticGenerator` to the player's `AudioSessionId` (Android 12+)
 */
@Singleton
@OptIn(UnstableApi::class)
class AudioPlaybackService @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var player: ExoPlayer? = null

    private val _playerState = MutableStateFlow<PlayerState>(PlayerState.Idle)
    val playerState: StateFlow<PlayerState> = _playerState.asStateFlow()

    private val _currentPositionMs = MutableStateFlow(0L)
    val currentPositionMs: StateFlow<Long> = _currentPositionMs.asStateFlow()

    private val _durationMs = MutableStateFlow(0L)
    val durationMs: StateFlow<Long> = _durationMs.asStateFlow()

    private val _positionDiscontinuity = MutableStateFlow(0L)
    val positionDiscontinuity = _positionDiscontinuity.asStateFlow()

    private val _transportPlaying = MutableStateFlow(false)
    val transportPlaying = _transportPlaying.asStateFlow()

    private val _seekable = MutableStateFlow(false)
    val seekable = _seekable.asStateFlow()

    internal data class Track(val uri: Uri, val title: String)

    private val _track = MutableStateFlow<Track?>(null)
    internal val track = _track.asStateFlow()

    @Volatile
    private var audioCoupledRequested: Boolean = false

    @Volatile
    private var trackHasEmbeddedHaptics: Boolean = false

    private var activeAudioSessionId: Int = AudioManager.AUDIO_SESSION_ID_GENERATE
    private val hapticGeneratorController: HapticGeneratorController? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) HapticGeneratorController() else null

    val audioHapticPlaybackSupported: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            runCatching { AudioManager.isHapticPlaybackSupported() }.getOrDefault(false)

    val hapticGeneratorAvailable: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            runCatching { HapticGenerator.isAvailable() }.getOrDefault(false)

    @MainThread
    fun positionWhilePlaying(): Long? = player?.takeIf { it.isPlaying }?.currentPosition

    private var positionJob: Job? = null

    @OptIn(UnstableApi::class)
    private val audioTrackProvider = HapticAwareAudioTrackProvider(
        shouldUnmuteHapticChannels = {
            // Keep haptic channels unmuted for regular streams so HapticGenerator toggles
            // instantaneously without rebuilding AudioTrack; for tracks with embedded OGG
            // haptic channels, honor the user's Audio-coupled haptics toggle.
            audioCoupledRequested || !trackHasEmbeddedHaptics
        },
    )

    @OptIn(UnstableApi::class)
    @MainThread
    internal fun sessionPlayer(): ExoPlayer = player ?: run {
        val renderersFactory = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioTrackProvider(audioTrackProvider)
                .build()
        }

        ExoPlayer.Builder(context, renderersFactory).build().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true,
            )
            setHandleAudioBecomingNoisy(true)
            setWakeMode(C.WAKE_MODE_LOCAL)
            addListener(playerListener)
            addAnalyticsListener(analyticsListener)
            activeAudioSessionId = audioSessionId
            player = this
            syncHapticGenerator()
        }
    }

    /**
     * Controls Android native Audio-coupled haptics (`setHapticChannelsMuted(false)` and `HapticGenerator`).
     * When a track already carries embedded OGG haptic channels (`ANDROID_HAPTIC`), `HapticGenerator`
     * is kept off so it does not overwrite the authored haptic stream.
     */
    @OptIn(UnstableApi::class)
    @MainThread
    internal fun setAudioCoupledHaptics(active: Boolean, hasEmbeddedHaptics: Boolean) {
        val embeddedChanged = trackHasEmbeddedHaptics != hasEmbeddedHaptics
        val requestChanged = audioCoupledRequested != active
        audioCoupledRequested = active
        trackHasEmbeddedHaptics = hasEmbeddedHaptics

        player?.let { current ->
            if (activeAudioSessionId == AudioManager.AUDIO_SESSION_ID_GENERATE) {
                activeAudioSessionId = current.audioSessionId
            }
            if ((requestChanged || embeddedChanged) && hasEmbeddedHaptics && current.playbackState == Player.STATE_READY) {
                // Recreate AudioTrack when toggling embedded OGG haptic channel mute mid-track.
                val resumePos = current.currentPosition
                val wasPlaying = current.playWhenReady
                current.stop()
                current.prepare()
                if (resumePos > 0L) current.seekTo(resumePos)
                current.playWhenReady = wasPlaying
            }
        }
        syncHapticGenerator()
    }

    @OptIn(UnstableApi::class)
    @MainThread
    fun play(uri: Uri, autoPlay: Boolean = true, title: String = "") {
        val currentPlayer = sessionPlayer()
        _track.value = Track(uri, title)
        _seekable.value = false

        _currentPositionMs.value = 0L
        _durationMs.value = 0L
        _playerState.value = PlayerState.Preparing

        val mediaSource = buildMediaSource(uri, title)

        currentPlayer.apply {
            playWhenReady = autoPlay
            setMediaSource(mediaSource)
            prepare()
        }
    }

    @MainThread
    fun pause() {
        player?.pause()
    }

    @MainThread
    fun resume() {
        player?.let { p ->
            when (p.playbackState) {
                Player.STATE_ENDED -> p.seekToDefaultPosition()
                Player.STATE_IDLE -> p.prepare()
            }
            p.play()
        }
    }

    @MainThread
    fun stop() {
        player?.let { p ->
            p.stop()
            _playerState.value = PlayerState.Stopped
            _currentPositionMs.value = 0L
        }
        positionJob?.cancel()
        releaseHapticGenerator()
    }

    @MainThread
    fun seekTo(positionMs: Long) {
        player?.takeIf { it.isCurrentMediaItemSeekable && it.duration > 0L }
            ?.let { it.seekTo(positionMs.coerceIn(0L, it.duration)) }
    }

    @OptIn(UnstableApi::class)
    @MainThread
    fun release() {
        positionJob?.cancel()
        positionJob = null
        releaseHapticGenerator()
        player?.run {
            removeAnalyticsListener(analyticsListener)
            removeListener(playerListener)
            release()
        }
        player = null
        activeAudioSessionId = AudioManager.AUDIO_SESSION_ID_GENERATE
        audioCoupledRequested = false
        trackHasEmbeddedHaptics = false
        _transportPlaying.value = false
        _seekable.value = false
        _track.value = null
        _playerState.value = PlayerState.Idle
        _currentPositionMs.value = 0L
        _durationMs.value = 0L
    }

    @OptIn(UnstableApi::class)
    private fun buildMediaSource(uri: Uri, title: String): MediaSource {
        val dataSourceFactory = DefaultDataSource.Factory(context)
        val item = MediaItem.Builder().setUri(uri)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(title).build()).build()
        return ProgressiveMediaSource.Factory(dataSourceFactory).createMediaSource(item)
    }

    @MainThread
    private fun syncHapticGenerator() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val controller = hapticGeneratorController ?: return
        val shouldRunGenerator = audioCoupledRequested &&
            !trackHasEmbeddedHaptics &&
            hapticGeneratorAvailable &&
            activeAudioSessionId != AudioManager.AUDIO_SESSION_ID_GENERATE &&
            activeAudioSessionId > 0

        if (shouldRunGenerator) {
            controller.enable(activeAudioSessionId)
        } else {
            controller.release()
        }
    }

    @MainThread
    private fun releaseHapticGenerator() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            hapticGeneratorController?.release()
        }
    }

    @OptIn(UnstableApi::class)
    private val analyticsListener = object : AnalyticsListener {
        override fun onAudioSessionIdChanged(eventTime: AnalyticsListener.EventTime, audioSessionId: Int) {
            activeAudioSessionId = audioSessionId
            syncHapticGenerator()
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            _seekable.value = player.isCurrentMediaItemSeekable && player.duration > 0L
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            _currentPositionMs.value = newPosition.positionMs
            _positionDiscontinuity.value++
        }

        override fun onPlaybackStateChanged(state: Int) {
            when (state) {
                Player.STATE_BUFFERING -> _playerState.value = PlayerState.Preparing
                Player.STATE_READY -> {
                    _durationMs.value = player?.duration?.takeIf { it != C.TIME_UNSET } ?: 0L
                    _playerState.value = if (player?.isPlaying == true) PlayerState.Playing else PlayerState.Paused
                }
                Player.STATE_ENDED -> {
                    _playerState.value = PlayerState.Stopped
                }
                Player.STATE_IDLE -> {
                    if (_playerState.value !is PlayerState.Error) {
                        _playerState.value = PlayerState.Idle
                    }
                }
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _transportPlaying.value = isPlaying
            positionJob?.cancel()
            val currentPlayer = player ?: return
            _currentPositionMs.value = currentPlayer.currentPosition
            if (!isPlaying) {
                if (currentPlayer.playbackState == Player.STATE_READY) {
                    _playerState.value = PlayerState.Paused
                }
                return
            }

            _playerState.value = PlayerState.Playing
            positionJob = scope.launch {
                while (isActive && currentPlayer.isPlaying) {
                    _currentPositionMs.value = currentPlayer.currentPosition
                    _durationMs.value = currentPlayer.duration.coerceAtLeast(0L)
                    delay(200L)
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            _playerState.value = PlayerState.Error(error)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private class HapticGeneratorController {
        private var generator: HapticGenerator? = null
        private var attachedSessionId: Int = AudioManager.AUDIO_SESSION_ID_GENERATE

        fun enable(audioSessionId: Int) {
            if (generator != null && attachedSessionId != audioSessionId) {
                release()
            }
            try {
                val active = generator ?: HapticGenerator.create(audioSessionId)?.also {
                    generator = it
                    attachedSessionId = audioSessionId
                }
                active?.setEnabled(true)
            } catch (error: Throwable) {
                Log.w(TAG, "Unable to enable HapticGenerator: ${error.javaClass.simpleName}")
                release()
            }
        }

        fun release() {
            val existing = generator ?: return
            generator = null
            attachedSessionId = AudioManager.AUDIO_SESSION_ID_GENERATE
            runCatching { existing.setEnabled(false) }
            runCatching { existing.release() }
        }
    }

    @OptIn(UnstableApi::class)
    private class HapticAwareAudioTrackProvider(
        private val shouldUnmuteHapticChannels: () -> Boolean,
    ) : DefaultAudioTrackProvider() {
        override fun customizeAudioTrackBuilder(audioTrackBuilder: AudioTrack.Builder): AudioTrack.Builder {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val attributes = android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                    .setHapticChannelsMuted(!shouldUnmuteHapticChannels())
                    .build()
                audioTrackBuilder.setAudioAttributes(attributes)
            }
            return audioTrackBuilder
        }
    }

    private companion object {
        const val TAG = "AudioPlaybackService"
    }
}
