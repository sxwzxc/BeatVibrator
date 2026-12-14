package com.lebaillyapp.beatvibrator.ui.player

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lebaillyapp.beatvibrator.R
import com.lebaillyapp.beatvibrator.domain.VibrationProfile
import kotlin.math.roundToInt

@Composable
internal fun VibrationSettingsDialog(
    profile: VibrationProfile,
    supported: Boolean,
    adjustableStrength: Boolean,
    analyzedBeats: Int?,
    onChange: (VibrationProfile) -> Unit,
    onPreview: () -> Unit,
    onClose: () -> Unit,
) {
    val enabled = supported && profile.enabled
    val toggleLabel = stringResource(R.string.vibration_enabled)
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.vibration_settings)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(toggleLabel, modifier = Modifier.weight(1f))
                    Switch(profile.enabled, { onChange(profile.copy(enabled = it)) }, enabled = supported,
                        modifier = Modifier.semantics { contentDescription = toggleLabel })
                }
                val status = when {
                    !supported -> stringResource(R.string.vibration_unavailable)
                    analyzedBeats == null -> null
                    analyzedBeats == 0 -> stringResource(R.string.vibration_no_beats)
                    else -> stringResource(R.string.vibration_beats, analyzedBeats)
                }
                if (status != null) Text(status, style = MaterialTheme.typography.bodySmall)

                VibrationSlider(stringResource(R.string.vibration_strength), profile.strengthPercent,
                    VibrationProfile.strengthRange, enabled && adjustableStrength) { onChange(profile.copy(strengthPercent = it)) }
                if (supported && !adjustableStrength) Text(stringResource(R.string.vibration_fixed_strength), style = MaterialTheme.typography.bodySmall)
                VibrationSlider(stringResource(R.string.vibration_sensitivity), profile.sensitivityPercent,
                    VibrationProfile.sensitivityRange, enabled) { onChange(profile.copy(sensitivityPercent = it)) }
                VibrationSlider(stringResource(R.string.vibration_length), profile.lengthPercent,
                    VibrationProfile.lengthRange, enabled) { onChange(profile.copy(lengthPercent = it)) }
                VibrationSlider(
                    label = stringResource(R.string.vibration_audio_delay),
                    value = profile.audioDelayMs,
                    range = VibrationProfile.audioDelayRange,
                    enabled = enabled,
                    valueFormat = R.string.vibration_audio_delay_ms,
                ) { onChange(profile.copy(audioDelayMs = it)) }
                VibrationSlider(stringResource(R.string.vibration_timing), profile.timingMs,
                    VibrationProfile.timingRange, enabled, valueFormat = R.string.vibration_ms) { onChange(profile.copy(timingMs = it)) }
                OutlinedButton(onClick = onPreview, enabled = supported) { Text(stringResource(R.string.vibration_preview)) }
            }
        },
        dismissButton = { TextButton({ onChange(VibrationProfile()) }, enabled = supported) { Text(stringResource(R.string.vibration_reset)) } },
        confirmButton = { TextButton(onClose) { Text(stringResource(R.string.vibration_done)) } },
    )
}

@Composable
private fun VibrationSlider(
    label: String,
    value: Int,
    range: IntRange,
    enabled: Boolean,
    @StringRes valueFormat: Int = R.string.vibration_percent,
    onChange: (Int) -> Unit,
) {
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(label, Modifier.weight(1f))
            Text(stringResource(valueFormat, value))
        }
        Slider(
            value = value.toFloat(),
            onValueChange = { onChange(it.roundToInt()) },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            enabled = enabled,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
        )
    }
}
