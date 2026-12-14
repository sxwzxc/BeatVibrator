package com.lebaillyapp.beatvibrator

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.lebaillyapp.beatvibrator.data.service.PlayerState
import com.lebaillyapp.beatvibrator.ui.player.PlaybackPanel
import com.lebaillyapp.beatvibrator.ui.player.PlaybackViewModel
import com.lebaillyapp.beatvibrator.ui.player.VibrationSettingsDialog
import com.lebaillyapp.beatvibrator.ui.pullToLoad.PullToLoadScreen
import com.lebaillyapp.beatvibrator.ui.theme.BeatVibratorTheme
import com.lebaillyapp.beatvibrator.ui.visualizer.PulseVisualizer
import com.lebaillyapp.beatvibrator.ui.visualizer.customShape.BulgedRoundedRectangleShape
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/**
 * Point d'entrée principal de l'application. Cette activité gère la configuration de l'interface
 * utilisateur, notamment la couleur de la barre système, l'arrière-plan dynamique en fonction
 * du glissement, et l'intégration des différents composants de l'application.
 *
 * Elle utilise [dagger.hilt.android.AndroidEntryPoint] pour l'injection de dépendances.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    private lateinit var pickAudioLauncher: ActivityResultLauncher<Array<String>>
    private val playback: PlaybackViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        pickAudioLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: SecurityException) {
                    // Some providers only offer a temporary read grant.
                }
                lifecycleScope.launch { lifecycle.withResumed { playback.openTrack(uri) } }
            }
        }

        enableEdgeToEdge()
        setContent {
            BeatVibratorTheme {
                val desiredBarColor = Color(0xFFBABABA)
                SetSystemBarsColor(
                    statusBarColor = desiredBarColor,
                    navigationBarColor = desiredBarColor,
                    useLightStatusBarIcons = true,
                    useLightNavigationBarIcons = true
                )

                val startColor = Color(0xFFC6FF00)
                val endColor = Color(0xFF1DE9B6)
                var pullOffset by remember { mutableFloatStateOf(0f) }
                val pullThreshold = 650f
                val progress = (pullOffset / pullThreshold).coerceIn(0f, 1f)
                val backgroundColor = lerp(startColor, endColor, progress)
                val playerState by playback.playerState.collectAsState()

                Scaffold(
                    modifier = Modifier.background(backgroundColor),
                    containerColor = Color.Transparent,
                    bottomBar = {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            PlayerControls(playback = playback, onChooseAudio = ::launchAudioPicker)
                        }
                    },
                ) { insets ->
                    PullToLoadScreen(
                        modifier = Modifier.padding(insets).fillMaxSize(),
                        onOffsetChanged = { offset -> pullOffset = offset },
                        onActionTriggered = ::launchAudioPicker
                    ) {
                        Card(
                            modifier = Modifier.fillMaxSize(),
                            shape = RoundedCornerShape(
                                topStart = 30.dp,
                                topEnd = 30.dp,
                                bottomStart = 20.dp,
                                bottomEnd = 20.dp
                            ),
                            colors = CardDefaults.cardColors(containerColor = Color(0xFFBABABA)),
                            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
                        ) {
                            BoxWithConstraints(
                                modifier = Modifier.fillMaxSize().padding(16.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                val coverSize = minOf(310.dp, maxWidth, maxHeight)
                                if (coverSize > 0.dp) {
                                    PulseVisualizerScreen(
                                        modifier = Modifier.size(coverSize),
                                        showPulses = playerState == PlayerState.Playing,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    @Composable
    private fun PulseVisualizerScreen(modifier: Modifier, showPulses: Boolean) {
        val context = LocalContext.current

        val backgroundImageBitmap: ImageBitmap = remember {
            BitmapFactory.decodeResource(context.resources, R.drawable.cover_example_2).asImageBitmap()
        }

        val customBulgedShape = remember {
            BulgedRoundedRectangleShape(
                cornerRadius = 25.dp,
                bulgeAmount = 0.03f
            )
        }


        Card(
            modifier = modifier,
            shape = customBulgedShape,
            colors = CardDefaults.cardColors(containerColor = Color(0xFFBABABA)),
            elevation = CardDefaults.cardElevation(defaultElevation = 6.dp)
        ) {
            if (showPulses && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                PulseVisualizer(
                    modifier = Modifier.fillMaxSize(),
                    bitmap = backgroundImageBitmap,
                    shaderResId = R.raw.pulse_visualizer,
                    shape = customBulgedShape,
                )
            } else {
                Image(
                    bitmap = backgroundImageBitmap,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
    override fun onStart() {
        super.onStart()
        playback.setForeground(true)
    }

    override fun onStop() {
        playback.setForeground(false)
        super.onStop()
    }

    private fun launchAudioPicker() {
        pickAudioLauncher.launch(arrayOf("audio/*"))
    }
}

@Composable
private fun PlayerControls(
    playback: PlaybackViewModel,
    onChooseAudio: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by playback.playerState.collectAsState()
    val title by playback.trackName.collectAsState()
    val position by playback.positionMs.collectAsState()
    val duration by playback.durationMs.collectAsState()
    val seekable by playback.seekable.collectAsState()
    var showVibrationSettings by rememberSaveable { mutableStateOf(false) }

    PlaybackPanel(
        modifier = modifier,
        title = title ?: stringResource(R.string.no_audio_selected),
        selected = title != null,
        state = state,
        position = position,
        duration = duration,
        seekable = seekable,
        onSeek = playback::seekTo,
        onChooseAudio = onChooseAudio,
        onTogglePlayPause = playback::togglePlayPause,
        onOpenVibrationSettings = { showVibrationSettings = true },
    )

    if (showVibrationSettings) {
        val profile by playback.vibration.collectAsState()
        val analysis by playback.analysis.collectAsState()
        val capabilities by playback.hapticCapabilities.collectAsState()
        val beats by playback.detectedBeats.collectAsState()
        val levels by playback.detectedLevels.collectAsState()
        val ready = title != null && state != PlayerState.Preparing
        VibrationSettingsDialog(
            profile = profile,
            analysis = analysis,
            capabilities = capabilities,
            supported = playback.hasMotor,
            adjustableStrength = playback.adjustableStrength,
            analyzedBeats = beats.takeIf { ready },
            analyzedLevels = levels.takeIf { ready },
            onChange = playback::changeVibration,
            onAnalysisChange = playback::changeAnalysis,
            onPreview = playback::testMotor,
            onClose = { showVibrationSettings = false },
        )
    }
}

/**
 * Un composable qui définit la couleur et le style des barres système.
 */
@Composable
fun SetSystemBarsColor(
    statusBarColor: Color,
    navigationBarColor: Color,
    useLightStatusBarIcons: Boolean = false,
    useLightNavigationBarIcons: Boolean = false
) {
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            WindowCompat.setDecorFitsSystemWindows(window, false)

            window.statusBarColor = statusBarColor.toArgb()
            window.navigationBarColor = navigationBarColor.toArgb()

            WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = useLightStatusBarIcons
            WindowCompat.getInsetsController(window, view).isAppearanceLightNavigationBars = useLightNavigationBarIcons
        }
    }
}
