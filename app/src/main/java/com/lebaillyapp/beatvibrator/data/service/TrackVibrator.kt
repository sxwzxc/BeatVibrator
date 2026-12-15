package com.lebaillyapp.beatvibrator.data.service

import android.content.Context
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.annotation.MainThread
import com.lebaillyapp.beatvibrator.domain.HapticOutputMode
import com.lebaillyapp.beatvibrator.domain.HapticPulseCursor
import com.lebaillyapp.beatvibrator.domain.HapticTexture
import com.lebaillyapp.beatvibrator.domain.MiHapticPatternBuilder
import com.lebaillyapp.beatvibrator.domain.VibrationProfile
import com.lebaillyapp.beatvibrator.domain.VibrationPulse
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import javax.inject.Inject
import kotlin.math.roundToInt

class TrackVibrator @Inject constructor(
    @ApplicationContext context: Context,
    private val miHaptic: MiHapticEngine,
) {
    private val motor = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
    } else {
        context.getSystemService(Vibrator::class.java)
    })?.takeIf { it.hasVibrator() }

    val available: Boolean get() = motor != null
    val canAdjustStrength: Boolean get() = motor?.hasAmplitudeControl() == true
    val miHapticAvailable: Boolean get() = motor != null && miHaptic.available

    @MainThread
    internal suspend fun follow(
        pulses: List<VibrationPulse>,
        profile: VibrationProfile,
        position: () -> Long?,
        continuousFallback: Boolean = false,
    ) {
        val vibrator = motor ?: return
        val threshold = profile.sensitivityThreshold()
        val adjusted = pulses.asSequence().filter { it.intensity >= threshold }.map { pulse ->
            pulse.copy(
                timeMs = profile.pulseTimeMs(pulse.timeMs),
                durationMs = profile.resolvedDurationMs(pulse),
            )
        }.toList()
        if (adjusted.isEmpty()) return

        var start = position()
        while (start == null) {
            delay(12L)
            start = position()
        }
        val cursor = HapticPulseCursor(adjusted, start, allowOpeningBeat = true)
        if (cursor.nextTimeMs == null) return
        try {
            while (true) {
                val now = position()
                if (now == null) {
                    delay(12L)
                    continue
                }
                cursor.advance(now)?.let { pulse ->
                    playPulse(vibrator, pulse, profile, continuousFallback)
                }
                val next = cursor.nextTimeMs ?: awaitCancellation()
                delay((next - now).coerceIn(2L, 10L))
            }
        } catch (_: SecurityException) {
            // System restrictions on vibration should never stop audio playback.
        } finally {
            cancel()
        }
    }

    @MainThread
    internal fun preview(profile: VibrationProfile) {
        val vibrator = motor ?: return
        try {
            if (profile.outputMode == HapticOutputMode.MIHAPTIC_WAVEFORM && miHaptic.available) {
                val heJson = MiHapticPatternBuilder.buildPreviewHeJson(profile.strengthPercent, profile.feelMode)
                if (miHaptic.playHeJson(heJson)) return
            }
            if (vibrator.hasAmplitudeControl()) {
                val envelope = MiHapticPatternBuilder.buildPreviewEnvelope(profile.strengthPercent, profile.feelMode)
                vibrateEffect(vibrator, VibrationEffect.createWaveform(envelope.timings, envelope.amplitudes, -1))
            } else {
                vibrateEffect(vibrator, VibrationEffect.createOneShot(profile.scaledDurationMs(90L), VibrationEffect.DEFAULT_AMPLITUDE))
            }
        } catch (_: SecurityException) {
            // Keep the settings dialog usable if vibration is denied.
        }
    }

    private fun playPulse(
        vibrator: Vibrator,
        pulse: VibrationPulse,
        profile: VibrationProfile,
        continuousFallback: Boolean,
    ) {
        if (!continuousFallback && profile.outputMode == HapticOutputMode.MIHAPTIC_WAVEFORM && miHaptic.available) {
            val heJson = MiHapticPatternBuilder.buildPulseHeJson(pulse, profile.strengthPercent)
            if (miHaptic.playHeJson(heJson)) return
        }

        // Only use light hardware UI primitives for short discrete beat taps at normal strength;
        // continuous melody phrases and >110% overdrive use full-torque multi-step waveforms.
        if (
            !continuousFallback &&
            !pulse.isContinuousContour &&
            profile.strengthPercent <= 110 &&
            pulse.texture == HapticTexture.TRANSIENT &&
            pulse.durationMs <= 38L
        ) {
            buildPrimitiveEffect(vibrator, pulse, profile.strengthPercent)?.let { primitiveEffect ->
                vibrateEffect(vibrator, primitiveEffect)
                return
            }
        }

        val effect = if (vibrator.hasAmplitudeControl()) {
            val envelope = MiHapticPatternBuilder.buildWaveformEnvelope(
                pulse = pulse,
                strengthPercent = profile.strengthPercent,
                continuousMode = continuousFallback,
            )
            VibrationEffect.createWaveform(envelope.timings, envelope.amplitudes, -1)
        } else {
            val scaledDuration = (pulse.durationMs * (0.45f + 0.55f * pulse.intensity)).roundToInt().toLong().coerceAtLeast(12L)
            VibrationEffect.createOneShot(scaledDuration, VibrationEffect.DEFAULT_AMPLITUDE)
        }
        vibrateEffect(vibrator, effect)
    }

    private fun buildPrimitiveEffect(
        vibrator: Vibrator,
        pulse: VibrationPulse,
        strengthPercent: Int,
    ): VibrationEffect? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val scale = MiHapticPatternBuilder.effectiveDrive(pulse.intensity, strengthPercent).coerceIn(0.10f, 1f)
        val primitiveId = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && pulse.sharpness < 0.30f ->
                VibrationEffect.Composition.PRIMITIVE_THUD
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && pulse.sharpness < 0.58f ->
                VibrationEffect.Composition.PRIMITIVE_LOW_TICK
            pulse.sharpness >= 0.80f -> VibrationEffect.Composition.PRIMITIVE_TICK
            else -> VibrationEffect.Composition.PRIMITIVE_CLICK
        }
        return if (vibrator.areAllPrimitivesSupported(primitiveId)) {
            VibrationEffect.startComposition().addPrimitive(primitiveId, scale).compose()
        } else {
            null
        }
    }

    private fun vibrateEffect(vibrator: Vibrator, effect: VibrationEffect) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_MEDIA))
        } else {
            vibrator.vibrate(effect)
        }
    }

    fun cancel() {
        miHaptic.stop()
        try {
            motor?.cancel()
        } catch (_: SecurityException) {
            // The OS can deny the vibration request.
        }
    }
}
