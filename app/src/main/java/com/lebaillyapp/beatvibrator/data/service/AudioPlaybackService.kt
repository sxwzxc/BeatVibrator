package com.lebaillyapp.beatvibrator.data.service

import android.content.Context
import android.net.Uri
import androidx.annotation.MainThread
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Représente l'état simplifié du player audio.
 *
 * Utilisé pour communiquer via [StateFlow] l'état courant du player à l'UI ou à d'autres consommateurs.
 */
sealed interface PlayerState {
    /** Player prêt mais inactif, aucune lecture lancée. */
    object Idle : PlayerState

    /** Player en cours de préparation (buffering, chargement des médias). */
    object Preparing : PlayerState

    /** Player en lecture active. */
    object Playing : PlayerState

    /** Player en pause. */
    object Paused : PlayerState

    /** Player arrêté (lecture terminée ou stoppée). */
    object Stopped : PlayerState

    /** Player en erreur. */
    data class Error(val throwable: Throwable) : PlayerState
}

/**
 * ## Service de lecture audio basé sur Media3 ExoPlayer (version 1.7.1).
 *
 * Ce service encapsule un lecteur audio complet, exposant son état via des [StateFlow]s,
 * et permettant le contrôle via une API simple (play, pause, stop, release).
 *
 * Ce service est conçu pour être injecté via Hilt et utilisé dans le ViewModel ou ailleurs.
 *
 * ### Responsabilités :
 * - Initialiser, préparer et jouer un fichier audio local (via URI).
 * - Exposer l'état du player ([PlayerState]), la position et la durée actuelle.
 * - Gérer la libération des ressources explicitement via [release].
 * - Suivre et rapporter les erreurs rencontrées pendant la lecture.
 * - Conserver le fichier à la fin de la lecture pour permettre sa réécoute.
 *
 * ### Notes :
 * - Le cycle de vie du player est géré manuellement : il faut appeler [release]
 *   lorsque le player n'est plus utilisé (ex : destruction du ViewModel).
 * - Utilisation des coroutines et flow pour l'exposition reactive des états.
 * - Annotations `@MainThread` indiquent que les appels doivent se faire sur le thread UI.
 * - Certaines APIs Media3 sont marquées `@UnstableApi` et peuvent changer.
 *
 * @property context Contexte application injecté via Hilt, utilisé pour instancier ExoPlayer.
 */
@Singleton
class AudioPlaybackService @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    /** CoroutineScope lié au thread principal avec SupervisorJob pour éviter la propagation d'erreurs. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Instance interne du player Media3 ExoPlayer, null si non initialisé. */
    private var player: ExoPlayer? = null

    /** Etat interne mutable, exposé via [playerState] en lecture seule. */
    private val _playerState = MutableStateFlow<PlayerState>(PlayerState.Idle)
    val playerState: StateFlow<PlayerState> = _playerState.asStateFlow()

    /** Position courante en millisecondes de la lecture, exposée via Flow. */
    private val _currentPositionMs = MutableStateFlow(0L)
    val currentPositionMs: StateFlow<Long> = _currentPositionMs.asStateFlow()

    /** Durée totale du média en millisecondes, exposée via Flow. */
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

    @MainThread
    fun positionWhilePlaying(): Long? = player?.takeIf { it.isPlaying }?.currentPosition

    /** Job coroutine pour la mise à jour périodique de la position pendant la lecture. */
    private var positionJob: Job? = null

    /**
     * Démarre ou reprend la lecture du fichier audio référencé par [uri].
     *
     * Initialise le player si besoin, configure les attributs audio,
     * prépare la source média et lance la lecture en mode "playWhenReady".
     *
     * Lance également une coroutine pour mettre à jour la position et la durée.
     *
     * @param uri URI local du fichier audio à jouer.
     *
     * @throws IllegalArgumentException si l'URI est invalide ou non accessible.
     */
    @OptIn(UnstableApi::class)
    @MainThread
    internal fun sessionPlayer(): ExoPlayer = player ?: ExoPlayer.Builder(context).build().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true
            )
            setHandleAudioBecomingNoisy(true)
            addListener(playerListener)
            player = this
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

    /**
     * Met en pause la lecture si le player est en lecture.
     *
     * Ne fait rien si le player n'est pas initialisé ou déjà en pause.
     */
    @MainThread
    fun pause() {
        player?.let { p ->
            p.pause()
        }
    }

    /**
     * Reprend la lecture si le player est en pause et prêt.
     *
     * Ne fait rien si le player n'est pas initialisé ou déjà en lecture.
     */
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

    /**
     * Stoppe la lecture en cours, remet la position à zéro,
     * et met le player dans l'état [PlayerState.Stopped].
     *
     * Annule également la mise à jour périodique de la position.
     */
    @MainThread
    fun stop() {
        player?.let { p ->
            p.stop()
            _playerState.value = PlayerState.Stopped
            _currentPositionMs.value = 0L
        }
        positionJob?.cancel()
    }

    /**
     * Permet de naviguer à une position spécifique dans le fichier audio.
     *
     * @param positionMs Position en millisecondes où positionner la lecture.
     */
    @MainThread
    fun seekTo(positionMs: Long) {
        player?.takeIf { it.isCurrentMediaItemSeekable && it.duration > 0L }
            ?.let { it.seekTo(positionMs.coerceIn(0L, it.duration)) }
    }

    /**
     * Libère les ressources du player ExoPlayer.
     *
     * Cette méthode doit être appelée impérativement lors de la destruction
     * du ViewModel ou de l'application pour éviter les fuites mémoire.
     *
     * Annule la mise à jour périodique et remet les flows à leur état initial.
     */
    @MainThread
    fun release() {
        positionJob?.cancel()
        positionJob = null
        player?.run {
            removeListener(playerListener)
            release()
        }
        player = null
        _transportPlaying.value = false
        _seekable.value = false
        _track.value = null
        _playerState.value = PlayerState.Idle
        _currentPositionMs.value = 0L
        _durationMs.value = 0L
    }

    /**
     * Construit un [MediaSource] pour Media3 ExoPlayer à partir d'un [Uri] local.
     *
     * Utilise un [DefaultDataSource.Factory] et un [ProgressiveMediaSource.Factory]
     * pour lire les fichiers classiques (MP3, WAV, etc).
     *
     * @param uri URI du fichier audio local.
     * @return MediaSource prêt à être utilisé par ExoPlayer.
     */
    @OptIn(UnstableApi::class)
    private fun buildMediaSource(uri: Uri, title: String): MediaSource {
        val dataSourceFactory = DefaultDataSource.Factory(context)
        val item = MediaItem.Builder().setUri(uri)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(title).build()).build()
        return ProgressiveMediaSource.Factory(dataSourceFactory).createMediaSource(item)
    }

    /**
     * Listener ExoPlayer pour suivre les changements d'état et erreurs.
     *
     * Met à jour le [StateFlow] interne [_playerState] en fonction
     * des événements reçus du player.
     */
    private val playerListener = object : Player.Listener {

        override fun onEvents(player: Player, events: Player.Events) {
            _seekable.value = player.isCurrentMediaItemSeekable && player.duration > 0L
        }

        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            _currentPositionMs.value = newPosition.positionMs
            _positionDiscontinuity.value++
        }

        override fun onPlaybackStateChanged(state: Int) {
            when (state) {
                Player.STATE_BUFFERING -> _playerState.value = PlayerState.Preparing
                Player.STATE_READY -> {
                    // Mettre à jour la durée dès que possible
                    _durationMs.value = player?.duration?.takeIf { it != C.TIME_UNSET } ?: 0L

                    if (player?.isPlaying == true) {
                        _playerState.value = PlayerState.Playing
                    } else {
                        _playerState.value = PlayerState.Paused
                    }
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
}
