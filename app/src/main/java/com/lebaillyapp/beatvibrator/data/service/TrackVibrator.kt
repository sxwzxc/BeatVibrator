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
import com.lebaillyapp.beatvibrator.domain.MiHapticPatternBuilder
import com.lebaillyapp.beatvibrator.domain.VibrationProfile
import com.lebaillyapp.beatvibrator.domain.VibrationPulse
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt

@Singleton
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
        val stepMs = 28L
        val chunkSteps = 18 // 504 ms dual-modulated waveform chunk (84 ms margin over 420 ms cadence)
        val cadenceMs = 420L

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
                    if (remaining > cadenceMs + 140L || remaining < -140L) {
                        vibrator.cancel()
                        nextHandoffMs = null
                    } else if (remaining > 0L) {
                        delay(remaining.coerceIn(4L, 16L))
                        continue
                    }
                }

                val chunk = sampler.sampleWaveformChunk(now, stepMs = stepMs, stepCount = chunkSteps)
                if (chunk != null) {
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
            if (vibrator.hasAmplitudeControl()) {
                // Use the dual-modulated (amplitude + pulse-width/PWM) preview so gentle-vs-strong contrast is unmistakable.
                miHaptic.stop()
                val envelope = MiHapticPatternBuilder.buildPreviewEnvelope(
                    profile.strengthPercent,
                    profile.feelMode,
                    profile.responseCurve,
                )
                vibrateEffect(vibrator, VibrationEffect.createWaveform(envelope.timings, envelope.amplitudes, -1))
                return
            }
            if (profile.outputMode == HapticOutputMode.MIHAPTIC_WAVEFORM && miHaptic.available) {
                val heJson = MiHapticPatternBuilder.buildPreviewHeJson(
                    profile.strengthPercent,
                    profile.feelMode,
                    profile.responseCurve,
                )
                if (miHaptic.playHeJson(heJson, amplitude255 = 255)) return
            }
            miHaptic.stop()
            vibrateEffect(vibrator, VibrationEffect.createOneShot(profile.scaledDurationMs(90L), VibrationEffect.DEFAULT_AMPLITUDE))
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
        val drive = MiHapticPatternBuilder.effectiveDrive(
            pulse.intensity,
            profile.strengthPercent,
            profile.responseCurve,
        )

        // 1. For gentle hits (drive < 0.42), prefer AIDL hardware RTP Composition primitives
        //    which directly modulate DAC gain on Xiaomi/Android X-axis linear motors.
        if (!continuousFallback && !pulse.isContinuousContour && drive < 0.42f) {
            buildPrimitiveEffect(vibrator, pulse, drive)?.let { primitiveEffect ->
                miHaptic.stop()
                vibrateEffect(vibrator, primitiveEffect)
                return
            }
        }

        // 2. For medium-to-strong beats on Xiaomi MiHaptic, pass BOTH kinetic-scaled duration
        //    and dynamic hardware amplitude255 to HapticPlayer.start(1, 0, amplitude255).
        if (!continuousFallback && !pulse.isContinuousContour && profile.outputMode == HapticOutputMode.MIHAPTIC_WAVEFORM && miHaptic.available) {
            val kineticDuration = (pulse.durationMs * (0.35f + 0.65f * drive)).roundToInt().toLong().coerceAtLeast(24L)
            val scaledPulse = pulse.copy(durationMs = kineticDuration)
            val heJson = MiHapticPatternBuilder.buildPulseHeJson(scaledPulse, profile.strengthPercent, profile.responseCurve)
            val hwAmplitude = (20f + drive * 235f).roundToInt().coerceIn(20, 255)
            if (miHaptic.playHeJson(heJson, amplitude255 = hwAmplitude)) return
        }

        // 3. Release any active Xiaomi DynamicEffect lock and play dual-modulated (amplitude + PWM + kinetic width) waveform.
        miHaptic.stop()
        val effect = if (vibrator.hasAmplitudeControl()) {
            val envelope = if (continuousFallback || pulse.isContinuousContour) {
                MiHapticPatternBuilder.buildWaveformEnvelope(
                    pulse = pulse,
                    strengthPercent = profile.strengthPercent,
                    continuousMode = continuousFallback,
                    responseCurve = profile.responseCurve,
                )
            } else {
                MiHapticPatternBuilder.buildPhysicalBeatWaveform(
                    pulse = pulse,
                    strengthPercent = profile.strengthPercent,
                    responseCurve = profile.responseCurve,
                )
            }
            VibrationEffect.createWaveform(envelope.timings, envelope.amplitudes, -1)
        } else {
            val scaledDuration = (pulse.durationMs * (0.20f + 0.80f * drive)).roundToInt().toLong().coerceAtLeast(8L)
            VibrationEffect.createOneShot(scaledDuration, VibrationEffect.DEFAULT_AMPLITUDE)
        }
        vibrateEffect(vibrator, effect)
    }

    private fun buildPrimitiveEffect(
        vibrator: Vibrator,
        pulse: VibrationPulse,
        drive: Float,
    ): VibrationEffect? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val scale = drive.coerceIn(0.08f, 0.72f)
        val primitiveId = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && pulse.sharpness < 0.34f ->
                VibrationEffect.Composition.PRIMITIVE_LOW_TICK
            pulse.sharpness >= 0.75f -> VibrationEffect.Composition.PRIMITIVE_TICK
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
