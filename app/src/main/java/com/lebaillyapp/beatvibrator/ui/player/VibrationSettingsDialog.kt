package com.lebaillyapp.beatvibrator.ui.player

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.lebaillyapp.beatvibrator.R
import com.lebaillyapp.beatvibrator.domain.FrequencyBand
import com.lebaillyapp.beatvibrator.domain.HapticAnalysisMode
import com.lebaillyapp.beatvibrator.domain.HapticAnalysisProfile
import com.lebaillyapp.beatvibrator.domain.HapticCapabilities
import com.lebaillyapp.beatvibrator.domain.HapticFeelMode
import com.lebaillyapp.beatvibrator.domain.HapticOutputMode
import com.lebaillyapp.beatvibrator.domain.HapticResponseCurve
import com.lebaillyapp.beatvibrator.domain.VibrationProfile
import kotlin.math.roundToInt

@Composable
internal fun VibrationSettingsDialog(
    profile: VibrationProfile,
    analysis: HapticAnalysisProfile,
    capabilities: HapticCapabilities,
    supported: Boolean,
    adjustableStrength: Boolean,
    analyzedBeats: Int?,
    analyzedLevels: Int?,
    onChange: (VibrationProfile) -> Unit,
    onAnalysisChange: (HapticAnalysisProfile) -> Unit,
    onPreview: () -> Unit,
    onClose: () -> Unit,
) {
    val defaults = VibrationProfile.DEFAULT
    val enabled = supported && profile.enabled
    val directHardwareAudioMode =
        profile.outputMode == HapticOutputMode.AUDIO_COUPLED && capabilities.usesHardwareAudioCoupledPath
    val waveformControlsEnabled = enabled && !directHardwareAudioMode
    val toggleLabel = stringResource(R.string.vibration_enabled)

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.vibration_settings)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(toggleLabel, modifier = Modifier.weight(1f))
                    Switch(
                        checked = profile.enabled,
                        onCheckedChange = { onChange(profile.copy(enabled = it)) },
                        enabled = supported,
                        modifier = Modifier.semantics { contentDescription = toggleLabel },
                    )
                }

                val isMelodyMode = profile.feelMode == HapticFeelMode.MELODY
                val status = when {
                    !supported -> stringResource(R.string.vibration_unavailable)
                    analyzedBeats == null -> null
                    analyzedBeats == 0 -> stringResource(R.string.vibration_no_beats)
                    isMelodyMode && analyzedLevels != null && analyzedLevels > 1 ->
                        stringResource(R.string.vibration_phrases_with_levels, analyzedBeats, analyzedLevels)
                    isMelodyMode -> stringResource(R.string.vibration_phrases, analyzedBeats)
                    analyzedLevels != null && analyzedLevels > 1 ->
                        stringResource(R.string.vibration_beats_with_levels, analyzedBeats, analyzedLevels)
                    else -> stringResource(R.string.vibration_beats, analyzedBeats)
                }
                if (status != null) Text(status, style = MaterialTheme.typography.bodySmall)

                FeelModeSelector(
                    selected = profile.feelMode,
                    enabled = waveformControlsEnabled,
                    onSelect = { onChange(profile.copy(feelMode = it)) },
                )

                OutputModeSelector(
                    selected = profile.outputMode,
                    capabilities = capabilities,
                    enabled = enabled,
                    onSelect = { onChange(profile.copy(outputMode = it)) },
                )

                if (directHardwareAudioMode && enabled) {
                    Text(
                        text = stringResource(R.string.vibration_audio_coupled_hal_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                AnalysisSettings(analysis, waveformControlsEnabled, onAnalysisChange)

                ResponseCurveSelector(
                    selected = profile.responseCurve,
                    enabled = waveformControlsEnabled && (adjustableStrength || capabilities.miHapticAvailable),
                    onSelect = { onChange(profile.copy(responseCurve = it)) },
                )

                VibrationSlider(
                    label = stringResource(R.string.vibration_strength),
                    value = profile.strengthPercent,
                    defaultValue = defaults.strengthPercent,
                    range = VibrationProfile.strengthRange,
                    enabled = waveformControlsEnabled && (adjustableStrength || capabilities.miHapticAvailable),
                ) { onChange(profile.copy(strengthPercent = it)) }
                if (supported && !adjustableStrength && !capabilities.miHapticAvailable) {
                    Text(stringResource(R.string.vibration_fixed_strength), style = MaterialTheme.typography.bodySmall)
                }

                VibrationSlider(
                    label = stringResource(R.string.vibration_sensitivity),
                    value = profile.sensitivityPercent,
                    defaultValue = defaults.sensitivityPercent,
                    range = VibrationProfile.sensitivityRange,
                    enabled = waveformControlsEnabled,
                ) { onChange(profile.copy(sensitivityPercent = it)) }

                VibrationSlider(
                    label = stringResource(R.string.vibration_length),
                    value = profile.lengthPercent,
                    defaultValue = defaults.lengthPercent,
                    range = VibrationProfile.lengthRange,
                    enabled = waveformControlsEnabled && profile.feelMode == HapticFeelMode.BEAT,
                ) { onChange(profile.copy(lengthPercent = it)) }

                VibrationSlider(
                    label = stringResource(R.string.vibration_timing),
                    value = profile.timingMs,
                    defaultValue = defaults.timingMs,
                    range = VibrationProfile.timingRange,
                    enabled = waveformControlsEnabled,
                    valueFormat = R.string.vibration_ms,
                ) { onChange(profile.copy(timingMs = it)) }

                OutlinedButton(onClick = onPreview, enabled = supported) {
                    Text(stringResource(R.string.vibration_preview))
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    onChange(VibrationProfile())
                    onAnalysisChange(HapticAnalysisProfile())
                },
                enabled = supported,
            ) { Text(stringResource(R.string.vibration_reset)) }
        },
        confirmButton = { TextButton(onClose) { Text(stringResource(R.string.vibration_done)) } },
    )
}

@Composable
private fun FeelModeSelector(
    selected: HapticFeelMode,
    enabled: Boolean,
    onSelect: (HapticFeelMode) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = stringResource(R.string.vibration_feel_mode),
            style = MaterialTheme.typography.labelLarge,
        )
        OutputModeOption(
            title = stringResource(R.string.vibration_feel_beat_title),
            subtitle = stringResource(R.string.vibration_feel_beat_desc),
            selected = selected == HapticFeelMode.BEAT,
            enabled = enabled,
            onClick = { onSelect(HapticFeelMode.BEAT) },
        )
        OutputModeOption(
            title = stringResource(R.string.vibration_feel_melody_title),
            subtitle = stringResource(R.string.vibration_feel_melody_desc),
            selected = selected == HapticFeelMode.MELODY,
            enabled = enabled,
            onClick = { onSelect(HapticFeelMode.MELODY) },
        )
    }
}

@Composable
private fun ResponseCurveSelector(
    selected: HapticResponseCurve,
    enabled: Boolean,
    onSelect: (HapticResponseCurve) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = stringResource(R.string.vibration_curve_mode),
            style = MaterialTheme.typography.labelLarge,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CurveOptionChip(
                title = stringResource(R.string.vibration_curve_log_title),
                selected = selected == HapticResponseCurve.LOGARITHMIC,
                enabled = enabled,
                onClick = { onSelect(HapticResponseCurve.LOGARITHMIC) },
                modifier = Modifier.weight(1f),
            )
            CurveOptionChip(
                title = stringResource(R.string.vibration_curve_linear_title),
                selected = selected == HapticResponseCurve.LINEAR,
                enabled = enabled,
                onClick = { onSelect(HapticResponseCurve.LINEAR) },
                modifier = Modifier.weight(1f),
            )
        }
        Text(
            text = stringResource(
                if (selected == HapticResponseCurve.LOGARITHMIC) {
                    R.string.vibration_curve_log_desc
                } else {
                    R.string.vibration_curve_linear_desc
                },
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun CurveOptionChip(
    title: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val containerColor = if (selected) {
        MaterialTheme.colorScheme.secondaryContainer.copy(alpha = if (enabled) 0.65f else 0.25f)
    } else {
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (enabled) 0.28f else 0.14f)
    }
    val borderColor = if (selected) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = modifier
            .heightIn(min = 42.dp)
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            ),
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(text = title, style = MaterialTheme.typography.titleSmall)
        }
    }
}

@Composable
private fun OutputModeSelector(
    selected: HapticOutputMode,
    capabilities: HapticCapabilities,
    enabled: Boolean,
    onSelect: (HapticOutputMode) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = stringResource(R.string.vibration_output_mode),
            style = MaterialTheme.typography.labelLarge,
        )

        val miHapticStatus = stringResource(
            if (capabilities.miHapticAvailable) {
                R.string.vibration_output_mihaptic_ready
            } else {
                R.string.vibration_output_mihaptic_fallback
            },
        )
        OutputModeOption(
            title = stringResource(R.string.vibration_output_mihaptic_title),
            subtitle = miHapticStatus,
            selected = selected == HapticOutputMode.MIHAPTIC_WAVEFORM,
            enabled = enabled,
            onClick = { onSelect(HapticOutputMode.MIHAPTIC_WAVEFORM) },
        )

        val audioCoupledStatus = stringResource(
            when {
                capabilities.trackHasHapticChannels && capabilities.audioHapticPlaybackSupported ->
                    R.string.vibration_output_audio_ogg_ready
                capabilities.audioHapticPlaybackSupported && capabilities.hapticGeneratorAvailable ->
                    R.string.vibration_output_audio_generator_ready
                capabilities.audioHapticPlaybackSupported ->
                    R.string.vibration_output_audio_unmuted_fallback
                else ->
                    R.string.vibration_output_audio_fallback
            },
        )
        OutputModeOption(
            title = stringResource(R.string.vibration_output_audio_title),
            subtitle = audioCoupledStatus,
            selected = selected == HapticOutputMode.AUDIO_COUPLED,
            enabled = enabled,
            onClick = { onSelect(HapticOutputMode.AUDIO_COUPLED) },
        )
    }
}

@Composable
private fun OutputModeOption(
    title: String,
    subtitle: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val containerColor = if (selected) {
        MaterialTheme.colorScheme.secondaryContainer.copy(alpha = if (enabled) 0.55f else 0.25f)
    } else {
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (enabled) 0.28f else 0.14f)
    }
    val borderColor = if (selected) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier
            .fillMaxWidth()
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RadioButton(
                selected = selected,
                onClick = null,
                enabled = enabled,
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(text = title, style = MaterialTheme.typography.titleSmall)
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun AnalysisSettings(
    profile: HapticAnalysisProfile,
    enabled: Boolean,
    onChange: (HapticAnalysisProfile) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Text(stringResource(R.string.vibration_analysis_mode), style = MaterialTheme.typography.labelLarge)
    Box {
        OutlinedButton(onClick = { expanded = true }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(stringResource(profile.mode.label))
        }
        DropdownMenu(expanded && enabled, onDismissRequest = { expanded = false }) {
            HapticAnalysisMode.entries.forEach { mode ->
                DropdownMenuItem(text = { Text(stringResource(mode.label)) }, onClick = {
                    expanded = false
                    onChange(profile.copy(mode = mode))
                })
            }
        }
    }
    when (profile.mode) {
        HapticAnalysisMode.AUTO -> {
            Text(
                stringResource(R.string.vibration_mode_auto_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        HapticAnalysisMode.CUSTOM -> {
            CustomBandFields(profile.custom, enabled) { onChange(profile.copy(custom = it)) }
        }
        else -> {
            Text(
                stringResource(R.string.vibration_band_value, profile.band.lowHz, profile.band.highHz),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun CustomBandFields(band: FrequencyBand, enabled: Boolean, onApply: (FrequencyBand) -> Unit) {
    var low by rememberSaveable(band.lowHz) { mutableStateOf(band.lowHz.toString()) }
    var high by rememberSaveable(band.highHz) { mutableStateOf(band.highHz.toString()) }
    val draft = FrequencyBand(low.toIntOrNull() ?: 0, high.toIntOrNull() ?: 0)
    val valid = draft.lowHz in HapticAnalysisProfile.MIN_HZ..(HapticAnalysisProfile.MAX_HZ - HapticAnalysisProfile.MIN_WIDTH_HZ) &&
        draft.highHz in (draft.lowHz + HapticAnalysisProfile.MIN_WIDTH_HZ)..HapticAnalysisProfile.MAX_HZ
    fun clean(value: String) = value.filter { it in '0'..'9' }.take(4)
    val keyboard = KeyboardOptions(keyboardType = KeyboardType.Number)
    OutlinedTextField(
        low,
        { low = clean(it) },
        label = { Text(stringResource(R.string.vibration_band_low)) },
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
        isError = !valid,
        singleLine = true,
        keyboardOptions = keyboard,
    )
    OutlinedTextField(
        high,
        { high = clean(it) },
        label = { Text(stringResource(R.string.vibration_band_high)) },
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
        isError = !valid,
        singleLine = true,
        keyboardOptions = keyboard,
    )
    if (!valid) {
        Text(
            stringResource(R.string.vibration_band_error),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
        )
    }
    OutlinedButton(
        onClick = { onApply(draft) },
        enabled = enabled && valid && draft != band,
        modifier = Modifier.heightIn(min = 48.dp),
    ) { Text(stringResource(R.string.vibration_band_apply)) }
}

private val HapticAnalysisMode.label: Int
    get() = when (this) {
        HapticAnalysisMode.AUTO -> R.string.vibration_mode_auto
        HapticAnalysisMode.BASS -> R.string.vibration_mode_bass
        HapticAnalysisMode.VOICE -> R.string.vibration_mode_voice
        HapticAnalysisMode.BROAD -> R.string.vibration_mode_broad
        HapticAnalysisMode.CUSTOM -> R.string.vibration_mode_custom
    }

@Composable
private fun VibrationSlider(
    label: String,
    value: Int,
    defaultValue: Int,
    range: IntRange,
    enabled: Boolean,
    @StringRes valueFormat: Int = R.string.vibration_percent,
    onChange: (Int) -> Unit,
) {
    val latestOnChange by rememberUpdatedState(onChange)
    val valueColor = if (enabled && value != defaultValue) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurface
    }

    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .pointerInput(enabled, defaultValue) {
                    if (!enabled) return@pointerInput
                    detectTapGestures(onDoubleTap = { latestOnChange(defaultValue) })
                },
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(label, Modifier.weight(1f))
            Text(stringResource(valueFormat, value), color = valueColor)
        }
        // Observe taps in the Initial pass without consuming events so dragging stays untouched
        // while double-tapping directly on the slider track reliably resets to defaultValue.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .pointerInput(enabled, defaultValue) {
                    if (!enabled) return@pointerInput
                    val slop = viewConfiguration.touchSlop
                    val doubleTapWindow = viewConfiguration.doubleTapTimeoutMillis
                    var lastTapTime = 0L
                    var lastTapPos = Offset.Zero

                    awaitPointerEventScope {
                        while (true) {
                            val downEvent = awaitPointerEvent(PointerEventPass.Initial)
                            val down = downEvent.changes.firstOrNull { it.pressed && !it.previousPressed } ?: continue
                            val downTime = down.uptimeMillis
                            val downPos = down.position
                            var movedTooFar = false

                            while (true) {
                                val nextEvent = awaitPointerEvent(PointerEventPass.Initial)
                                val tracked = nextEvent.changes.firstOrNull { it.id == down.id } ?: break
                                if ((tracked.position - downPos).getDistance() > slop) {
                                    movedTooFar = true
                                }
                                if (!tracked.pressed) {
                                    val upTime = tracked.uptimeMillis
                                    val isTap = !movedTooFar && (upTime - downTime) <= 260L
                                    if (isTap) {
                                        val isDoubleTap = lastTapTime > 0L &&
                                            (upTime - lastTapTime) <= doubleTapWindow &&
                                            (tracked.position - lastTapPos).getDistance() <= slop * 2.5f
                                        if (isDoubleTap) {
                                            lastTapTime = 0L
                                            latestOnChange(defaultValue)
                                        } else {
                                            lastTapTime = upTime
                                            lastTapPos = tracked.position
                                        }
                                    } else {
                                        lastTapTime = 0L
                                    }
                                    break
                                }
                            }
                        }
                    }
                },
        ) {
            Slider(
                value = value.toFloat(),
                onValueChange = { latestOnChange(it.roundToInt()) },
                valueRange = range.first.toFloat()..range.last.toFloat(),
                enabled = enabled,
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
            )
        }
    }
}
