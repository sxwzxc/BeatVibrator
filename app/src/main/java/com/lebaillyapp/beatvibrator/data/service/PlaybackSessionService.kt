package com.lebaillyapp.beatvibrator.data.service

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.lebaillyapp.beatvibrator.MainActivity
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class PlaybackSessionService : MediaSessionService() {
    @Inject lateinit var playback: AudioPlaybackService
    @Inject lateinit var haptics: HapticPlaybackCoordinator
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        haptics.ensureRunning()
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaSession.Builder(this, playback.sessionPlayer())
            .setSessionActivity(openApp)
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onDestroy() {
        haptics.onSessionDestroyed()
        session?.release()
        session = null
        playback.release()
        super.onDestroy()
    }
}
