package com.lebaillyapp.beatvibrator.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lebaillyapp.beatvibrator.R
import com.lebaillyapp.beatvibrator.ui.theme.MainFont
import kotlin.math.roundToLong

/**
 * # MicroPlayerComponent
 *
 * Composant micro-player compact affichant :
 * - un bouton play/pause,
 * - le temps écoulé et la durée,
 * - le titre du fichier et les états de chargement ou d'erreur,
 * - une barre de progression personnalisée.
 *
 * Les états externes (lecture, progression, temps, actions) sont injectés depuis le parent
 * pour respecter une séparation de la logique et de la vue (ex : ViewModel).
 *
 * @param modifier Modificateur Jetpack Compose à appliquer au conteneur principal.
 * @param songTitle Titre de la chanson affiché (par défaut "Unknown Song").
 * @param status Message de chargement ou d'erreur, si présent.
 * @param playEnabled Indique si le bouton de lecture est disponible.
 * @param isPlaying Indique si la lecture est en cours (état externe).
 * @param seekEnabled Whether the track can be scrubbed.
 * @param onSeek Requested playback position in milliseconds.
 * @param elapsedTimeMillis Temps écoulé en millisecondes depuis le début de la piste.
 * @param totalDurationMillis Durée totale de la piste en millisecondes.
 * @param onTogglePlayPause Callback déclenché lors de l'appui sur play / pause.
 * @param elevation Élévation de la carte pour l'ombre (par défaut 8.dp).
 */
@Composable
fun MicroPlayerComponent(
    modifier: Modifier = Modifier,
    songTitle: String = "Unknown Song",
    status: String?,
    playEnabled: Boolean,
    isPlaying: Boolean, // L'état de lecture/pause est passé en paramètre
    seekEnabled: Boolean,
    onSeek: (Long) -> Unit,
    elapsedTimeMillis: Long, // Le temps écoulé est passé en paramètre
    totalDurationMillis: Long, // La durée totale est passée en paramètre
    onTogglePlayPause: () -> Unit, // Le callback pour l'action play/pause
    elevation: Dp = 8.dp
) {

    var scrubPosition by remember(songTitle, totalDurationMillis, seekEnabled) { mutableStateOf<Long?>(null) }
    val shownPosition = scrubPosition ?: elapsedTimeMillis
    val progress = if (totalDurationMillis > 0L) (shownPosition.toDouble() / totalDurationMillis).toFloat().coerceIn(0f, 1f) else 0f
    val seekLabel = stringResource(R.string.audio_seek)
    Card(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp)
            .heightIn(min = 80.dp),
        shape = RoundedCornerShape(8.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = elevation)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.linearGradient(
                        colors = listOf(
                            Color(0xFF292525),
                            Color(0x2F2E1FFF)
                        )
                    )
                )
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Utilise le paramètre isPlaying et le callback onTogglePlayPause
                PlayPauseButton(
                    isPlaying = isPlaying,
                    enabled = playEnabled,
                    onTogglePlay = onTogglePlayPause,
                    modifier = Modifier.size(60.dp)
                )

                Spacer(Modifier.width(12.dp))

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = songTitle,
                        color = Color.White,
                        fontSize = 16.sp,
                        fontFamily = MainFont,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = status ?: stringResource(
                            R.string.audio_time_range,
                            formatPlaybackTime(shownPosition),
                            if (totalDurationMillis > 0L) formatPlaybackTime(totalDurationMillis) else "--:--",
                        ),
                        color = Color(0xFFD7D6DB),
                        fontSize = 13.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Slider(
                        value = progress,
                        onValueChange = { scrubPosition = (it.toDouble() * totalDurationMillis).roundToLong() },
                        onValueChangeFinished = {
                            scrubPosition?.let(onSeek)
                            scrubPosition = null
                        },
                        enabled = seekEnabled,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics { contentDescription = seekLabel },
                        colors = SliderDefaults.colors(thumbColor = Color(0xFFC6FF00), activeTrackColor = Color(0xFFC6FF00)),
                    )
                }
            }
        }
    }
}

/**
 * ## PlayPauseButton
 * Bouton circulaire avec ombre interne simulée, affichant l'icône Play ou Pause selon l'état.
 *
 * @param isPlaying Indique si la lecture est en cours. Change l'icône affichée.
 * @param onTogglePlay Callback déclenché lorsqu'on clique sur le bouton.
 * @param modifier Modificateur à appliquer au conteneur du bouton.
 */
@Composable
fun PlayPauseButton(
    isPlaying: Boolean,
    enabled: Boolean,
    onTogglePlay: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .size(65.dp)
            .clip(CircleShape)
            .background(Color.White)
            .drawBehind {
                val radius = size.minDimension / 2f
                val centerX = size.width / 2f
                val centerY = size.height / 2f

                val innerShadowBrush = Brush.radialGradient(
                    0.0f to Color.Black.copy(alpha = 0.0f),
                    0.9f to Color.Black.copy(alpha = 0.10f),
                    0.98f to Color.Black.copy(alpha = 0.30f),
                    1.0f to Color.Black.copy(alpha = 0.60f),
                    center = Offset(centerX, centerY),
                    radius = radius
                )

                drawCircle(
                    brush = innerShadowBrush,
                    radius = radius,
                    center = Offset(centerX, centerY)
                )
            },
        contentAlignment = Alignment.Center
    ) {
        IconButton(
            onClick = onTogglePlay,
            enabled = enabled,
            modifier = Modifier.fillMaxSize()
        ) {
            Icon(
                imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                contentDescription = stringResource(if (isPlaying) R.string.audio_pause else R.string.audio_play),
                tint = Color(0xFF3F3E49).copy(alpha = if (enabled) 1f else 0.45f),
                modifier = Modifier.size(30.dp)
            )
        }
    }
}

private fun formatPlaybackTime(positionMs: Long): String =
    String.format("%02d:%02d", (positionMs / 60_000), (positionMs / 1000) % 60)

/**
 * ## CustomProgressBar
 * Barre de progression customisée avec coin arrondi.
 *
 * @param modifier Modificateur à appliquer à la barre.
 * @param progress Fraction de progression (0.0f..1.0f).
 * @param height Hauteur de la barre.
 * @param trackColor Couleur du fond (piste) de la progression.
 * @param progressColor Couleur du segment progressif.
 * @param cornerRadius Rayon des coins arrondis.
 */
@Composable
fun CustomProgressBar(
    modifier: Modifier = Modifier,
    progress: Float,
    height: Dp = 4.dp,
    trackColor: Color = Color(0xFF4C4C4C),
    progressColor: Color = Color(0xFFC0C0C0),
    cornerRadius: Dp = 2.dp
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(cornerRadius))
            .background(trackColor)
            .drawBehind {
                val progressWidth = size.width * progress
                drawRoundRect(
                    color = progressColor,
                    size = Size(width = progressWidth, height = size.height),
                    cornerRadius = CornerRadius(cornerRadius.toPx(), cornerRadius.toPx())
                )
            }
    )
}
