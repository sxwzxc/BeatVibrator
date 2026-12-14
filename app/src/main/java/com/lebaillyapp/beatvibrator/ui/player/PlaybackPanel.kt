package com.lebaillyapp.beatvibrator.ui.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Vibration
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.lebaillyapp.beatvibrator.R
import com.lebaillyapp.beatvibrator.data.service.PlayerState

@Composable
internal fun PlaybackPanel(
    title: String,
    selected: Boolean,
    state: PlayerState,
    position: Long,
    duration: Long,
    seekable: Boolean,
    onSeek: (Long) -> Unit,
    onChooseAudio: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onOpenVibrationSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val status = when (state) {
        PlayerState.Preparing -> stringResource(R.string.audio_loading)
        is PlayerState.Error -> stringResource(R.string.audio_playback_error)
        else -> null
    }

    Column(
        modifier = modifier.widthIn(max = 480.dp).navigationBarsPadding().padding(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilledTonalButton(onClick = onChooseAudio, modifier = Modifier.heightIn(min = 48.dp).weight(1f, fill = false)) {
                Icon(Icons.Rounded.FolderOpen, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.choose_audio))
            }
            FilledTonalIconButton(onClick = onOpenVibrationSettings, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Rounded.Vibration, contentDescription = stringResource(R.string.vibration_settings))
            }
        }

        MicroPlayerComponent(
            songTitle = title,
            status = status,
            isPlaying = state == PlayerState.Playing,
            playEnabled = selected && state != PlayerState.Preparing,
            seekEnabled = seekable && state != PlayerState.Preparing && state !is PlayerState.Error,
            onSeek = onSeek,
            elapsedTimeMillis = position,
            totalDurationMillis = duration,
            onTogglePlayPause = onTogglePlayPause,
        )
    }
}
