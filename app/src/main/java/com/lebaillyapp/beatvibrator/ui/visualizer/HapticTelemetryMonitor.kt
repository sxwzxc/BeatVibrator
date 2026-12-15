package com.lebaillyapp.beatvibrator.ui.visualizer

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Equalizer
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.ShowChart
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lebaillyapp.beatvibrator.R
import com.lebaillyapp.beatvibrator.domain.HapticAnalysisMode
import com.lebaillyapp.beatvibrator.domain.HapticAnalysisProfile
import com.lebaillyapp.beatvibrator.domain.HapticCapabilities
import com.lebaillyapp.beatvibrator.domain.HapticFeelMode
import com.lebaillyapp.beatvibrator.domain.HapticEcgSample
import com.lebaillyapp.beatvibrator.domain.HapticEcgSampler
import com.lebaillyapp.beatvibrator.domain.HapticOutputMode
import com.lebaillyapp.beatvibrator.domain.MiHapticPatternBuilder
import com.lebaillyapp.beatvibrator.domain.TrackSpectrogram
import com.lebaillyapp.beatvibrator.domain.VibrationProfile
import com.lebaillyapp.beatvibrator.domain.VibrationPulse
import java.util.Locale
import kotlin.math.roundToInt

private enum class SpectrumDisplayMode {
    SPECTROGRAM,
    BARS,
    OFF,
}

private const val HISTORY_WINDOW_MS = 4_500L
private const val LOOKAHEAD_WINDOW_MS = 1_200L
private const val TOTAL_WINDOW_MS = HISTORY_WINDOW_MS + LOOKAHEAD_WINDOW_MS
private const val PLAYHEAD_FRACTION = HISTORY_WINDOW_MS.toFloat() / TOTAL_WINDOW_MS.toFloat()

private val MonitorBg = Color(0xFF10141A)
private val PanelBg = Color(0xFF151B24)
private val PanelBorder = Color(0xFF253041)
private val GridLine = Color(0xFF1F2A38)
private val AxisText = Color(0xFF8393A7)
private val AccentLime = Color(0xFFC6FF00)
private val AccentCyan = Color(0xFF1DE9B6)
private val AccentAmber = Color(0xFFFFB74D)
private val TextPrimary = Color(0xFFF1F5F9)
private val TextSecondary = Color(0xFF94A3B8)

/**
 * High-precision Haptic ECG oscilloscope paired with a time-aligned audio spectrum monitor.
 *
 * Reads the live ExoPlayer millisecond clock on every display frame (`withFrameNanos`) so
 * the ECG trace aligns tightly with the actual motor drive envelope and spectrum.
 */
@Composable
internal fun HapticTelemetryMonitor(
    pulses: List<VibrationPulse>,
    spectrogram: TrackSpectrogram,
    profile: VibrationProfile,
    analysis: HapticAnalysisProfile,
    capabilities: HapticCapabilities,
    isPlaying: Boolean,
    isPreparing: Boolean,
    fallbackPositionMs: Long,
    exactPositionMs: () -> Long,
    modifier: Modifier = Modifier,
) {
    var spectrumMode by rememberSaveable { mutableStateOf(SpectrumDisplayMode.SPECTROGRAM) }
    var livePositionMs by remember { mutableLongStateOf(fallbackPositionMs) }

    LaunchedEffect(isPlaying, fallbackPositionMs) {
        livePositionMs = exactPositionMs()
        if (isPlaying) {
            while (true) {
                withFrameNanos {
                    livePositionMs = exactPositionMs()
                }
            }
        }
    }

    val sampler = remember(pulses, profile, capabilities, spectrogram) {
        HapticEcgSampler(pulses, profile, capabilities, spectrogram)
    }

    val currentSample = remember(sampler, livePositionMs) {
        sampler.sampleAt(livePositionMs)
    }

    val feelLabel = stringResource(
        if (profile.feelMode == HapticFeelMode.MELODY) {
            R.string.vibration_feel_melody_title
        } else {
            R.string.vibration_feel_beat_title
        },
    )
    val modeTag = when {
        !profile.enabled -> stringResource(R.string.telemetry_mode_muted)
        profile.outputMode == HapticOutputMode.AUDIO_COUPLED && capabilities.usesHardwareAudioCoupledPath ->
            stringResource(R.string.telemetry_mode_audio_hal)
        profile.outputMode == HapticOutputMode.MIHAPTIC_WAVEFORM && capabilities.miHapticAvailable ->
            "${stringResource(R.string.telemetry_mode_mihaptic)} · $feelLabel"
        else -> "${stringResource(R.string.telemetry_mode_waveform)} · $feelLabel"
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MonitorBg)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TelemetryHeader(
            sample = currentSample,
            modeTag = modeTag,
            spectrumMode = spectrumMode,
            onSelectSpectrumMode = { spectrumMode = it },
        )

        // Primary panel: real-time millisecond-accurate Haptic ECG oscilloscope.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(if (spectrumMode == SpectrumDisplayMode.OFF) 1f else 0.56f)
                .clip(RoundedCornerShape(8.dp))
                .background(PanelBg)
                .padding(horizontal = 6.dp, vertical = 6.dp),
        ) {
            val showGateLine = profile.enabled &&
                profile.sensitivityPercent < 100 &&
                !(profile.outputMode == HapticOutputMode.AUDIO_COUPLED && capabilities.usesHardwareAudioCoupledPath)
            val gateDriveHeight = if (showGateLine) {
                MiHapticPatternBuilder.effectiveDrive(
                    profile.sensitivityThreshold(),
                    profile.strengthPercent,
                    profile.responseCurve,
                )
            } else {
                null
            }
            HapticEcgCanvas(
                sampler = sampler,
                nowMs = livePositionMs,
                currentSample = currentSample,
                gateDriveHeight = gateDriveHeight,
                modifier = Modifier.fillMaxSize(),
            )
            EcgAxisLabels(
                isPreparing = isPreparing,
                hasData = pulses.isNotEmpty() || spectrogram.frameCount > 0,
                modifier = Modifier.fillMaxSize(),
            )
        }

        // Comparison panel: synchronized time-aligned spectrogram or live 24-band spectrum bars.
        if (spectrumMode != SpectrumDisplayMode.OFF) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(0.44f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(PanelBg)
                    .padding(horizontal = 6.dp, vertical = 6.dp),
            ) {
                when (spectrumMode) {
                    SpectrumDisplayMode.SPECTROGRAM -> {
                        SynchronizedSpectrogramCanvas(
                            spectrogram = spectrogram,
                            analysis = analysis,
                            nowMs = livePositionMs,
                            modifier = Modifier.fillMaxSize(),
                        )
                        SpectrogramAxisLabels(modifier = Modifier.fillMaxSize())
                    }

                    SpectrumDisplayMode.BARS -> {
                        LiveSpectrumBarsCanvas(
                            spectrogram = spectrogram,
                            analysis = analysis,
                            nowMs = livePositionMs,
                            modifier = Modifier.fillMaxSize(),
                        )
                        BarsAxisLabels(modifier = Modifier.fillMaxSize())
                    }

                    SpectrumDisplayMode.OFF -> Unit
                }
            }
        }
    }
}

@Composable
private fun TelemetryHeader(
    sample: HapticEcgSample,
    modeTag: String,
    spectrumMode: SpectrumDisplayMode,
    onSelectSpectrumMode: (SpectrumDisplayMode) -> Unit,
) {
    val activeColor = sharpnessToColor(sample.sharpness, sample.amplitude)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = String.format(Locale.US, "L%02d/32", sample.level),
                    color = if (sample.level > 0) activeColor else TextSecondary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                )
                Text(
                    text = String.format(Locale.US, "%03d/255", sample.amplitude255),
                    color = TextPrimary,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                )
                Text(
                    text = String.format(Locale.US, "F%02d%%", (sample.sharpness * 100f).roundToInt()),
                    color = TextSecondary,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                )
            }
            Text(
                text = modeTag,
                color = AccentCyan,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        // Compact segmented spectrum view switcher (Spectrogram / Bars / ECG-only).
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = PanelBg,
            border = BorderStroke(1.dp, PanelBorder),
        ) {
            Row(modifier = Modifier.padding(2.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                ModeIconChip(
                    icon = Icons.Rounded.GraphicEq,
                    label = stringResource(R.string.telemetry_view_spectrogram),
                    selected = spectrumMode == SpectrumDisplayMode.SPECTROGRAM,
                    onClick = { onSelectSpectrumMode(SpectrumDisplayMode.SPECTROGRAM) },
                )
                ModeIconChip(
                    icon = Icons.Rounded.Equalizer,
                    label = stringResource(R.string.telemetry_view_bars),
                    selected = spectrumMode == SpectrumDisplayMode.BARS,
                    onClick = { onSelectSpectrumMode(SpectrumDisplayMode.BARS) },
                )
                ModeIconChip(
                    icon = Icons.Rounded.ShowChart,
                    label = stringResource(R.string.telemetry_view_ecg_only),
                    selected = spectrumMode == SpectrumDisplayMode.OFF,
                    onClick = { onSelectSpectrumMode(SpectrumDisplayMode.OFF) },
                )
            }
        }
    }
}

@Composable
private fun ModeIconChip(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val bg = if (selected) AccentLime.copy(alpha = 0.18f) else Color.Transparent
    val tint = if (selected) AccentLime else TextSecondary
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun HapticEcgCanvas(
    sampler: HapticEcgSampler,
    nowMs: Long,
    currentSample: HapticEcgSample,
    gateDriveHeight: Float?,
    modifier: Modifier = Modifier,
) {
    val pastPath = remember { Path() }
    val pastFillPath = remember { Path() }
    val futurePath = remember { Path() }
    val dashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(6f, 6f), 0f) }

    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w <= 4f || h <= 4f) return@Canvas

        val padTop = 10.dp.toPx()
        val padBottom = 14.dp.toPx()
        val plotHeight = (h - padTop - padBottom).coerceAtLeast(8f)
        val baselineY = h - padBottom
        val playheadX = w * PLAYHEAD_FRACTION
        val windowStartMs = nowMs - HISTORY_WINDOW_MS

        // Horizontal intensity grid lines (25%, 50%, 75%, 100%).
        for (step in 1..4) {
            val y = baselineY - plotHeight * (step / 4f)
            drawLine(
                color = GridLine,
                start = Offset(0f, y),
                end = Offset(w, y),
                strokeWidth = 1.dp.toPx(),
                pathEffect = dashEffect,
            )
        }

        // Baseline
        drawLine(
            color = PanelBorder,
            start = Offset(0f, baselineY),
            end = Offset(w, baselineY),
            strokeWidth = 1.dp.toPx(),
        )

        // Subtle sensitivity trigger-gate reference line showing the minimum intensity needed to vibrate.
        if (gateDriveHeight != null && gateDriveHeight > 0.02f) {
            val gateY = baselineY - (gateDriveHeight.coerceIn(0f, 1f) * plotHeight)
            drawLine(
                color = AccentAmber.copy(alpha = 0.55f),
                start = Offset(0f, gateY),
                end = Offset(w, gateY),
                strokeWidth = 1.dp.toPx(),
                pathEffect = dashEffect,
            )
        }

        // Vertical 1-second time markers aligned to real track seconds.
        val firstGridSec = ((windowStartMs / 1000L) * 1000L) + 1000L
        var gridMs = firstGridSec
        val windowEndMs = nowMs + LOOKAHEAD_WINDOW_MS
        while (gridMs <= windowEndMs) {
            val x = ((gridMs - windowStartMs).toFloat() / TOTAL_WINDOW_MS) * w
            if (x in 0f..w) {
                drawLine(
                    color = GridLine,
                    start = Offset(x, padTop),
                    end = Offset(x, baselineY),
                    strokeWidth = 1.dp.toPx(),
                )
            }
            gridMs += 1000L
        }

        // High-precision peak-preserving ECG sampling (~2.2 px per point => ~5-8 ms resolution).
        val sampleCount = (w / 2.2f).roundToInt().coerceIn(140, 460)
        val msPerStep = TOTAL_WINDOW_MS.toFloat() / sampleCount
        val playheadIdx = (sampleCount * PLAYHEAD_FRACTION).roundToInt().coerceIn(1, sampleCount - 1)

        pastPath.reset()
        pastFillPath.reset()
        futurePath.reset()

        var playheadY = baselineY

        for (i in 0..sampleCount) {
            val x = (i.toFloat() / sampleCount) * w
            val tStart = windowStartMs + (i * msPerStep).toLong()
            val tEnd = windowStartMs + ((i + 1) * msPerStep).toLong()
            val sample = sampler.sampleBucketPeak(tStart, tEnd)
            val y = baselineY - (sample.amplitude.coerceIn(0f, 1f) * plotHeight)

            if (i == 0) {
                pastPath.moveTo(x, y)
                pastFillPath.moveTo(x, baselineY)
                pastFillPath.lineTo(x, y)
            } else if (i <= playheadIdx) {
                pastPath.lineTo(x, y)
                pastFillPath.lineTo(x, y)
            }

            if (i == playheadIdx) {
                playheadY = y
                pastFillPath.lineTo(x, baselineY)
                pastFillPath.close()
                futurePath.moveTo(x, y)
            } else if (i > playheadIdx) {
                futurePath.lineTo(x, y)
            }

            // Highlight crisp high-intensity peaks with sharpness-encoded accent ticks.
            if (i <= playheadIdx && sample.amplitude >= 0.14f) {
                val peakColor = sharpnessToColor(sample.sharpness, sample.amplitude)
                drawLine(
                    color = peakColor.copy(alpha = 0.24f * sample.amplitude),
                    start = Offset(x, baselineY),
                    end = Offset(x, y),
                    strokeWidth = (w / sampleCount).coerceAtLeast(1.5f),
                )
            }
        }

        // Soft vertical gradient fill beneath past ECG history.
        drawPath(
            path = pastFillPath,
            brush = Brush.verticalGradient(
                colors = listOf(AccentLime.copy(alpha = 0.20f), Color.Transparent),
                startY = padTop,
                endY = baselineY,
            ),
        )

        // Subtle outer glow on past ECG line.
        drawPath(
            path = pastPath,
            color = AccentLime.copy(alpha = 0.26f),
            style = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )

        // Razor-sharp main ECG trace (past history up to NOW).
        drawPath(
            path = pastPath,
            brush = Brush.horizontalGradient(
                colors = listOf(AccentCyan.copy(alpha = 0.72f), AccentLime),
                startX = 0f,
                endX = playheadX,
            ),
            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )

        // Translucent lookahead ECG trace (upcoming 1.2s).
        drawPath(
            path = futurePath,
            color = AccentLime.copy(alpha = 0.36f),
            style = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )

        // Glowing NOW playhead cursor.
        drawLine(
            color = AccentLime.copy(alpha = 0.85f),
            start = Offset(playheadX, padTop),
            end = Offset(playheadX, baselineY),
            strokeWidth = 1.2.dp.toPx(),
        )

        // Live pulsing motor-output bead on the NOW playhead.
        val liveY = baselineY - (currentSample.amplitude.coerceIn(0f, 1f) * plotHeight)
        val dotY = if (currentSample.amplitude > 0.01f) liveY else playheadY
        val dotColor = sharpnessToColor(currentSample.sharpness, currentSample.amplitude)
        val baseRadius = 3.5.dp.toPx() + currentSample.amplitude * 4.5.dp.toPx()
        drawCircle(
            color = dotColor.copy(alpha = 0.28f),
            radius = baseRadius * 1.9f,
            center = Offset(playheadX, dotY),
        )
        drawCircle(
            color = dotColor,
            radius = baseRadius,
            center = Offset(playheadX, dotY),
        )
    }
}

@Composable
private fun SynchronizedSpectrogramCanvas(
    spectrogram: TrackSpectrogram,
    analysis: HapticAnalysisProfile,
    nowMs: Long,
    modifier: Modifier = Modifier,
) {
    val dashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(8f, 6f), 0f) }

    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w <= 4f || h <= 4f) return@Canvas

        val padTop = 6.dp.toPx()
        val padBottom = 6.dp.toPx()
        val plotHeight = (h - padTop - padBottom).coerceAtLeast(8f)
        val playheadX = w * PLAYHEAD_FRACTION
        val windowStartMs = nowMs - HISTORY_WINDOW_MS

        if (spectrogram.frameCount > 0) {
            val cols = (w / 3.2.dp.toPx()).roundToInt().coerceIn(72, 160)
            val bands = spectrogram.bandCount
            val colWidth = w / cols
            val rowHeight = plotHeight / bands
            val msPerCol = TOTAL_WINDOW_MS.toFloat() / cols

            for (c in 0 until cols) {
                val timeMs = windowStartMs + ((c + 0.5f) * msPerCol).toLong()
                if (timeMs < 0L || timeMs > spectrogram.durationMs) continue
                val frameIdx = (timeMs / spectrogram.frameStepMs).toInt().coerceIn(0, spectrogram.frameCount - 1)
                val x = c * colWidth
                val alphaScale = if (timeMs <= nowMs) 1f else 0.45f

                for (b in 0 until bands) {
                    val v = spectrogram.valueAt(frameIdx, b)
                    if (v < 0.04f) continue
                    val y = padTop + plotHeight - (b + 1) * rowHeight
                    drawRect(
                        color = spectrogramColor(v).copy(alpha = alphaScale),
                        topLeft = Offset(x, y),
                        size = Size(colWidth + 0.6f, rowHeight + 0.5f),
                    )
                }
            }
        }

        // Mark active frequency band limits when user selects a fixed frequency band.
        if (analysis.mode != HapticAnalysisMode.AUTO) {
            val band = analysis.band
            val lowY = padTop + plotHeight * (1f - spectrogram.normalizedFrequencyPosition(band.lowHz.toFloat()))
            val highY = padTop + plotHeight * (1f - spectrogram.normalizedFrequencyPosition(band.highHz.toFloat()))
            drawBandBracket(lowY, w, dashEffect)
            drawBandBracket(highY, w, dashEffect)
        }

        // Synchronized NOW playhead vertically aligned with the ECG above.
        drawLine(
            color = AccentLime.copy(alpha = 0.85f),
            start = Offset(playheadX, padTop),
            end = Offset(playheadX, padTop + plotHeight),
            strokeWidth = 1.2.dp.toPx(),
        )
    }
}

private fun DrawScope.drawBandBracket(y: Float, width: Float, dashEffect: PathEffect) {
    drawLine(
        color = AccentAmber.copy(alpha = 0.8f),
        start = Offset(0f, y),
        end = Offset(width, y),
        strokeWidth = 1.1.dp.toPx(),
        pathEffect = dashEffect,
    )
}

@Composable
private fun LiveSpectrumBarsCanvas(
    spectrogram: TrackSpectrogram,
    analysis: HapticAnalysisProfile,
    nowMs: Long,
    modifier: Modifier = Modifier,
) {
    val barValues = remember(spectrogram.bandCount) { FloatArray(spectrogram.bandCount.coerceAtLeast(1)) }
    val peakHold = remember(spectrogram) { FloatArray(spectrogram.bandCount.coerceAtLeast(1)) }

    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w <= 4f || h <= 4f) return@Canvas

        val padTop = 8.dp.toPx()
        val padBottom = 16.dp.toPx()
        val plotHeight = (h - padTop - padBottom).coerceAtLeast(8f)
        val baselineY = h - padBottom
        val bands = spectrogram.bandCount.coerceAtLeast(1)

        spectrogram.sampleColumnAtMs(nowMs, barValues)

        val gap = 3.dp.toPx()
        val barWidth = ((w - gap * (bands - 1)) / bands).coerceAtLeast(2f)
        val activeLow = if (analysis.mode == HapticAnalysisMode.AUTO) 0f
            else spectrogram.normalizedFrequencyPosition(analysis.band.lowHz.toFloat())
        val activeHigh = if (analysis.mode == HapticAnalysisMode.AUTO) 1f
            else spectrogram.normalizedFrequencyPosition(analysis.band.highHz.toFloat())

        for (b in 0 until bands) {
            val v = barValues[b].coerceIn(0f, 1f)
            val prevPeak = peakHold[b]
            peakHold[b] = if (v >= prevPeak) v else (prevPeak - 0.025f).coerceAtLeast(v)

            val normFreq = b.toFloat() / (bands - 1).coerceAtLeast(1)
            val inBand = normFreq in (activeLow - 0.03f)..(activeHigh + 0.03f)
            val x = b * (barWidth + gap)
            val barH = (v * plotHeight).coerceAtLeast(2.dp.toPx())
            val color = if (inBand) spectrogramColor(v.coerceAtLeast(0.28f)) else AxisText.copy(alpha = 0.25f)

            drawRoundRect(
                color = color,
                topLeft = Offset(x, baselineY - barH),
                size = Size(barWidth, barH),
                cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx()),
            )

            if (peakHold[b] > 0.06f && inBand) {
                val capY = baselineY - peakHold[b] * plotHeight
                drawRect(
                    color = AccentLime,
                    topLeft = Offset(x, capY - 2.dp.toPx()),
                    size = Size(barWidth, 2.dp.toPx()),
                )
            }
        }
    }
}

@Composable
private fun EcgAxisLabels(
    isPreparing: Boolean,
    hasData: Boolean,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.padding(horizontal = 4.dp, vertical = 2.dp)) {
        Column(
            modifier = Modifier.fillMaxHeight().padding(top = 4.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            AxisTag("100%")
            AxisTag("50%")
            AxisTag("0%")
        }
        Text(
            text = stringResource(R.string.telemetry_ecg_label),
            color = AxisText,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.align(Alignment.TopEnd),
        )
        if (isPreparing) {
            Text(
                text = stringResource(R.string.audio_loading),
                color = AccentCyan,
                fontSize = 12.sp,
                modifier = Modifier.align(Alignment.Center),
            )
        } else if (!hasData) {
            Text(
                text = stringResource(R.string.telemetry_empty),
                color = AxisText,
                fontSize = 12.sp,
                modifier = Modifier.align(Alignment.Center),
            )
        }
    }
}

@Composable
private fun SpectrogramAxisLabels(modifier: Modifier = Modifier) {
    Box(modifier = modifier.padding(horizontal = 4.dp, vertical = 2.dp)) {
        Column(
            modifier = Modifier.fillMaxHeight().padding(vertical = 2.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            AxisTag("8k")
            AxisTag("1.5k")
            AxisTag("250")
            AxisTag("30Hz")
        }
        Text(
            text = stringResource(R.string.telemetry_spectrogram_label),
            color = AxisText,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.align(Alignment.TopEnd),
        )
    }
}

@Composable
private fun BarsAxisLabels(modifier: Modifier = Modifier) {
    Box(modifier = modifier.padding(horizontal = 4.dp, vertical = 2.dp)) {
        Text(
            text = stringResource(R.string.telemetry_bars_label),
            color = AxisText,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.align(Alignment.TopEnd),
        )
        Row(
            modifier = Modifier.fillMaxWidth().align(Alignment.BottomCenter).height(14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            AxisTag("30Hz")
            AxisTag("150Hz")
            AxisTag("600Hz")
            AxisTag("2.4k")
            AxisTag("8k")
        }
    }
}

@Composable
private fun AxisTag(text: String) {
    Text(
        text = text,
        color = AxisText,
        fontSize = 9.sp,
        fontFamily = FontFamily.Monospace,
        maxLines = 1,
    )
}

private fun sharpnessToColor(sharpness: Float, amplitude: Float): Color {
    if (amplitude <= 0.02f) return AccentLime
    val s = sharpness.coerceIn(0f, 1f)
    return if (s < 0.45f) {
        lerp(AccentAmber, AccentLime, s / 0.45f)
    } else {
        lerp(AccentLime, AccentCyan, (s - 0.45f) / 0.55f)
    }
}

private fun spectrogramColor(value: Float): Color {
    val v = value.coerceIn(0f, 1f)
    return when {
        v < 0.28f -> lerp(Color(0xFF141D29), Color(0xFF0E4F5C), v / 0.28f)
        v < 0.62f -> lerp(Color(0xFF0E4F5C), AccentCyan, (v - 0.28f) / 0.34f)
        v < 0.88f -> lerp(AccentCyan, AccentLime, (v - 0.62f) / 0.26f)
        else -> lerp(AccentLime, Color(0xFFF6FFD6), (v - 0.88f) / 0.12f)
    }
}
