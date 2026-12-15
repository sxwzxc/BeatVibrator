package com.lebaillyapp.beatvibrator.data.service

import android.content.Context
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.annotation.MainThread
import com.lebaillyapp.beatvibrator.domain.HapticCapabilities
import com.lebaillyapp.beatvibrator.domain.HapticEcgSampler
import com.lebaillyapp.beatvibrator.domain.HapticFeelMode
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
        val hasContinuousPhrases = profile.feelMode == HapticFeelMode.MELODY ||
            continuousFallback ||
            pulses.any { it.isContinuousContour }

        if (hasContinuousPhrases && vibrator.hasAmplitudeControl()) {
            // Stream 20 ms amplitude waveforms directly from the exact ECG sampler so continuous
            // melody waves follow every rise, hold, swell, and fade 1-to-1 without HE 1.0 4-point caps.
            followContinuousWaveform(vibrator, pulses, profile, position)
            return
        }

        followDiscreteBeats(vibrator, pulses, profile, position, continuousFallback)
    }

    @MainThread
    private suspend fun followContinuousWaveform(
        vibrator: Vibrator,
        pulses: List<VibrationPulse>,
        profile: VibrationProfile,
        position: () -> Long?,
    ) {
        // Clear any lingering Xiaomi DynamicEffect lock so Android AIDL createWaveform runs freely.
        miHaptic.stop()

        val sampler = HapticEcgSampler(
            pulses = pulses,
            profile = profile,
            capabilities = HapticCapabilities(miHapticAvailable = false),
        )
        val stepMs = 20L
        val chunkSteps = 24 // 480 ms waveform chunk (80 ms safety margin over 400 ms handoff cadence)
        val cadenceMs = 400L

        try {
            var nextHandoffMs: Long? = null
            while (true) {
                val now = position()
                if (now == null) {
                    vibrator.cancel()
                    nextHandoffMs = null
                    delay(12L)
                    continue
                }

                val target = nextHandoffMs
                if (target != null) {
                    val remaining = target - now
                    if (remaining > cadenceMs + 120L || remaining < -120L) {
                        // Playback jumped (seek or discontinuity); cancel and re-sync immediately.
                        vibrator.cancel()
                        nextHandoffMs = null
                    } else if (remaining > 0L) {
                        delay(remaining.coerceIn(4L, 16L))
                        continue
                    }
                }

                val chunk = sampler.sampleWaveformChunk(now, stepMs = stepMs, stepCount = chunkSteps)
                if (chunk != null) {
                    // Directly hand off to the next 480 ms waveform without cancel() to avoid brake clicks.
                    vibrateEffect(vibrator, VibrationEffect.createWaveform(chunk.timings, chunk.amplitudes, -1))
                    nextHandoffMs = now + cadenceMs
                    delay(16L)
                } else {
                    nextHandoffMs = null
                    val nextActive = sampler.nextActiveStartMs(now)
                    if (nextActive == null) {
                        delay(25L)
                    } else {
                        delay((nextActive - now).coerceIn(6L, 25L))
                    }
                }
            }
        } catch (_: SecurityException) {
            // System restrictions on vibration should never stop audio playback.
        } finally {
            cancel()
        }
    }

    @MainThread
    private suspend fun followDiscreteBeats(
        vibrator: Vibrator,
        pulses: List<VibrationPulse>,
        profile: VibrationProfile,
        position: () -> Long?,
        continuousFallback: Boolean,
    ) {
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
            // For continuous Melody preview, use smooth multi-step waveform matching real Melody playback.
            if (profile.feelMode == HapticFeelMode.MELODY && vibrator.hasAmplitudeControl()) {
                miHaptic.stop()
                val envelope = MiHapticPatternBuilder.buildPreviewEnvelope(profile.strengthPercent, profile.feelMode, profile.responseCurve)
                vibrateEffect(vibrator, VibrationEffect.createWaveform(envelope.timings, envelope.amplitudes, -1))
                return
            }
            if (profile.outputMode == HapticOutputMode.MIHAPTIC_WAVEFORM && miHaptic.available) {
                val heJson = MiHapticPatternBuilder.buildPreviewHeJson(profile.strengthPercent, profile.feelMode, profile.responseCurve)
                if (miHaptic.playHeJson(heJson)) return
            }
            miHaptic.stop()
            if (vibrator.hasAmplitudeControl()) {
                val envelope = MiHapticPatternBuilder.buildPreviewEnvelope(profile.strengthPercent, profile.feelMode, profile.responseCurve)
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
        if (!continuousFallback && !pulse.isContinuousContour && profile.outputMode == HapticOutputMode.MIHAPTIC_WAVEFORM && miHaptic.available) {
            val heJson = MiHapticPatternBuilder.buildPulseHeJson(pulse, profile.strengthPercent, profile.responseCurve)
            if (miHaptic.playHeJson(heJson)) return
        }

        // Release any active Xiaomi DynamicEffect lock before issuing standard Vibrator calls.
        miHaptic.stop()

        if (
            !continuousFallback &&
            !pulse.isContinuousContour &&
            profile.strengthPercent <= 110 &&
            pulse.texture == HapticTexture.TRANSIENT &&
            pulse.durationMs <= 38L
        ) {
            buildPrimitiveEffect(vibrator, pulse, profile)?.let { primitiveEffect ->
                vibrateEffect(vibrator, primitiveEffect)
                return
            }
        }

        val effect = if (vibrator.hasAmplitudeControl()) {
            val envelope = MiHapticPatternBuilder.buildWaveformEnvelope(
                pulse = pulse,
                strengthPercent = profile.strengthPercent,
                continuousMode = continuousFallback,
                responseCurve = profile.responseCurve,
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
        profile: VibrationProfile,
    ): VibrationEffect? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val scale = MiHapticPatternBuilder.effectiveDrive(pulse.intensity, profile.strengthPercent, profile.responseCurve).coerceIn(0.06f, 1f)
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
