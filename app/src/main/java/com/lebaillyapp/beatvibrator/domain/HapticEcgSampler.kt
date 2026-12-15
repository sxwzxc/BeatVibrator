package com.lebaillyapp.beatvibrator.domain

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

internal data class HapticEcgSample(
    val amplitude: Float,
    val sharpness: Float,
    val level: Int,
    val texture: HapticTexture?,
) {
    val amplitude255: Int
        get() = (amplitude.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)

    companion object {
        val SILENT = HapticEcgSample(amplitude = 0f, sharpness = 0.5f, level = 0, texture = null)
    }
}

/**
 * Evaluates the exact real-time haptic drive envelope at millisecond precision, matching the
 * timing, sensitivity filtering, duration scaling, 10..200% overdrive gain, discrete beat
 * attack/decay curves, and continuous melody phrase contours sent to the motor.
 */
internal class HapticEcgSampler(
    pulses: List<VibrationPulse>,
    private val profile: VibrationProfile,
    private val capabilities: HapticCapabilities,
    private val spectrogram: TrackSpectrogram? = null,
) {
    private val directAudioHalMode: Boolean =
        profile.outputMode == HapticOutputMode.AUDIO_COUPLED && capabilities.usesHardwareAudioCoupledPath

    private val intensityThreshold: Float = profile.sensitivityThreshold()

    private val continuousEnvelopeMode: Boolean =
        profile.outputMode == HapticOutputMode.AUDIO_COUPLED && !capabilities.usesHardwareAudioCoupledPath

    private val activePulses: List<VibrationPulse> = if (!profile.enabled || directAudioHalMode) {
        emptyList()
    } else {
        val threshold = profile.sensitivityThreshold()
        pulses.asSequence()
            .filter { it.intensity >= threshold }
            .map { pulse ->
                pulse.copy(
                    timeMs = profile.pulseTimeMs(pulse.timeMs),
                    durationMs = profile.resolvedDurationMs(pulse),
                )
            }
            .sortedBy { it.timeMs }
            .toList()
    }

    private val maxPulseDurationMs: Long = activePulses.maxOfOrNull { it.durationMs } ?: 0L

    /** Evaluates the instantaneous motor drive at exact track timestamp [timeMs]. */
    fun sampleAt(timeMs: Long): HapticEcgSample {
        if (!profile.enabled || timeMs < 0L) return HapticEcgSample.SILENT

        if (directAudioHalMode) {
            return sampleAudioHalEstimate(timeMs)
        }
        if (activePulses.isEmpty()) return HapticEcgSample.SILENT

        val lastIdx = lastStartAtOrBefore(timeMs)
        if (lastIdx < 0) return HapticEcgSample.SILENT

        var bestAmp = 0f
        var bestSharpness = 0.5f
        var bestLevel = 0
        var bestTexture: HapticTexture? = null

        var i = lastIdx
        while (i >= 0) {
            val pulse = activePulses[i]
            val elapsed = timeMs - pulse.timeMs
            if (elapsed > maxPulseDurationMs) break
            if (elapsed in 0L..pulse.durationMs) {
                val (amp, sharp) = evaluatePulseState(pulse, elapsed)
                if (amp > bestAmp) {
                    bestAmp = amp
                    bestSharpness = sharp
                    bestLevel = VibrationPulse.intensityToLevel(amp)
                    bestTexture = pulse.texture
                }
            }
            i--
        }

        return if (bestAmp > 0.002f) {
            HapticEcgSample(
                amplitude = bestAmp.coerceIn(0f, 1f),
                sharpness = bestSharpness,
                level = bestLevel.coerceIn(1, VibrationPulse.MAX_HAPTIC_LEVEL),
                texture = bestTexture,
            )
        } else {
            HapticEcgSample.SILENT
        }
    }

    /**
     * Peak-preserving bucket sampling across [bucketStartMs, bucketEndMs] so even razor-sharp
     * 18 ms transient spikes are never aliased away on screen.
     */
    fun sampleBucketPeak(bucketStartMs: Long, bucketEndMs: Long): HapticEcgSample {
        if (!profile.enabled || bucketEndMs < 0L) return HapticEcgSample.SILENT
        val clampedStart = bucketStartMs.coerceAtLeast(0L)
        val clampedEnd = bucketEndMs.coerceAtLeast(clampedStart)

        if (directAudioHalMode) {
            return sampleAudioHalEstimate((clampedStart + clampedEnd) / 2L)
        }
        if (activePulses.isEmpty()) return HapticEcgSample.SILENT

        val span = clampedEnd - clampedStart
        val probeStep = if (span <= 6L) 2L else (span / 3L).coerceIn(2L, 6L)
        var peak = sampleAt(clampedStart)
        var t = clampedStart + probeStep
        while (t < clampedEnd) {
            val candidate = sampleAt(t)
            if (candidate.amplitude > peak.amplitude) peak = candidate
            t += probeStep
        }
        if (clampedEnd > clampedStart) {
            val endSample = sampleAt(clampedEnd)
            if (endSample.amplitude > peak.amplitude) peak = endSample
        }

        // Explicitly probe the peak instant of any discrete pulse whose onset lands inside this bucket.
        val firstInBucket = firstStartAtOrAfter(clampedStart)
        var idx = firstInBucket
        while (idx < activePulses.size && activePulses[idx].timeMs <= clampedEnd) {
            val pulse = activePulses[idx]
            val peakOffset = peakOffsetMs(pulse)
            val probeTime = (pulse.timeMs + peakOffset).coerceIn(clampedStart, clampedEnd)
            val hit = sampleAt(probeTime)
            if (hit.amplitude > peak.amplitude) peak = hit
            idx++
        }
        return peak
    }

    /**
     * Samples a dual-modulated (amplitude + PWM ON/OFF duty-cycle) [WaveformEnvelope] directly
     * from the exact ECG curve starting at [startMs].
     *
     * Combining amplitude scaling with physical LRA ON-time duty-cycle ensures unmistakable
     * gentle-vs-strong contrast even on OEM Vibrator HALs (such as Xiaomi/Awinic paths) that
     * compress or ignore `setAmplitude` during continuous `createWaveform` steps.
     * Returns null when the entire chunk is silent so the motor can rest cleanly.
     */
    fun sampleWaveformChunk(
        startMs: Long,
        stepMs: Long = 28L,
        stepCount: Int = 18,
    ): WaveformEnvelope? {
        if (!profile.enabled || stepCount <= 0 || stepMs <= 0L) return null
        val timingsList = ArrayList<Long>(stepCount * 2)
        val ampsList = ArrayList<Int>(stepCount * 2)
        var anyActive = false

        fun appendSegment(durationMs: Long, amplitude: Int) {
            if (durationMs <= 0L) return
            if (ampsList.isNotEmpty() && ampsList[ampsList.lastIndex] == amplitude) {
                timingsList[timingsList.lastIndex] = timingsList[timingsList.lastIndex] + durationMs
            } else {
                timingsList += durationMs
                ampsList += amplitude
            }
        }

        for (i in 0 until stepCount) {
            val t0 = startMs + i * stepMs
            val t1 = t0 + stepMs
            val drive = sampleBucketPeak(t0, t1).amplitude
            if (drive > 0.025f) {
                anyActive = true
                val amp = (16f + drive.coerceIn(0f, 1f) * 239f).roundToInt().coerceIn(16, 255)
                // Gentle waves use short partial-cycle ON impulses + brake gaps; strong peaks hold 100% ON.
                val duty = if (drive >= 0.86f) {
                    1.0f
                } else {
                    (0.14f + 0.86f * drive.pow(1.15f)).coerceIn(0.14f, 1.0f)
                }
                val onMs = (stepMs * duty).roundToInt().toLong().coerceIn(4L, stepMs)
                val offMs = stepMs - onMs
                appendSegment(onMs, amp)
                if (offMs > 0L) appendSegment(offMs, 0)
            } else {
                appendSegment(stepMs, 0)
            }
        }

        return if (anyActive) {
            WaveformEnvelope(timingsList.toLongArray(), ampsList.toIntArray())
        } else {
            null
        }
    }

    /** Returns the next timestamp at or after [fromMs] where an active pulse begins, or null if none remain. */
    fun nextActiveStartMs(fromMs: Long): Long? {
        if (!profile.enabled || activePulses.isEmpty()) return null
        val idx = firstStartAtOrAfter(fromMs)
        return activePulses.getOrNull(idx)?.timeMs
    }

    private fun evaluatePulseState(pulse: VibrationPulse, elapsedMs: Long): Pair<Float, Float> {
        if (pulse.isContinuousContour) {
            val (localAmp, localSharp) = MiHapticPatternBuilder.interpolateCurve(pulse.curvePoints, elapsedMs)
            val instantIntensity = (pulse.intensity * localAmp).coerceIn(0f, 1f)
            // Enforce sensitivity threshold point-by-point along the continuous melody wave so
            // lower sensitivity silences quiet valleys and only triggers when music exceeds the gate.
            if (instantIntensity < intensityThreshold) {
                return 0f to localSharp
            }
            val gateRamp = ((instantIntensity - intensityThreshold) / 0.045f).coerceIn(0.25f, 1f)
            val drive = MiHapticPatternBuilder.effectiveDrive(instantIntensity, profile.strengthPercent, profile.responseCurve) * gateRamp
            return drive.coerceIn(0f, 1f) to localSharp
        }

        val scaledPeak = MiHapticPatternBuilder.effectiveDrive(pulse.intensity, profile.strengthPercent, profile.responseCurve)
        val overdrive = MiHapticPatternBuilder.overdriveFactor(profile.strengthPercent)

        val duration = pulse.durationMs.coerceAtLeast(1L)
        val progress = (elapsedMs.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
        val attackSharpness = pulse.attackSharpness.coerceIn(0f, 1f)
        val decayRatio = pulse.decayRatio.coerceIn(0.25f, 0.9f)
        val fullnessExponent = (1f - 0.52f * overdrive).coerceIn(0.45f, 1f)

        val rawShape = when {
            continuousEnvelopeMode || pulse.texture == HapticTexture.SUSTAINED -> {
                val bell = sin(PI * progress.toDouble()).toFloat().coerceAtLeast(0f)
                bell.pow(0.70f)
            }

            pulse.texture == HapticTexture.TRANSIENT -> {
                val attackEnd = 0.14f
                if (progress <= attackEnd) {
                    progress / attackEnd
                } else {
                    val tail = ((progress - attackEnd) / (1f - attackEnd)).coerceIn(0f, 1f)
                    val decayRate = 2.2f + attackSharpness * 1.1f
                    exp((-decayRate * tail).toDouble()).toFloat() * (1f - tail * 0.10f)
                }
            }

            else -> {
                val peakPos = ((1f - decayRatio) * 0.42f).coerceIn(0.08f, 0.28f)
                if (progress <= peakPos) {
                    (progress / peakPos).pow(0.6f)
                } else {
                    val tailProgress = ((progress - peakPos) / (1f - peakPos)).coerceIn(0f, 1f)
                    val decayRate = 1.65f + (1f - decayRatio) * 1.25f
                    exp((-decayRate * tailProgress).toDouble()).toFloat() * (1f - tailProgress * 0.06f)
                }
            }
        }
        val shaped = if (rawShape <= 0f) 0f else rawShape.coerceIn(0f, 1f).pow(fullnessExponent)
        return (scaledPeak * shaped).coerceIn(0f, 1f) to pulse.sharpness
    }

    private fun peakOffsetMs(pulse: VibrationPulse): Long {
        if (pulse.isContinuousContour) {
            return pulse.curvePoints.maxByOrNull { it.intensity }?.timeMs?.coerceIn(0L, pulse.durationMs) ?: 0L
        }
        val duration = pulse.durationMs.coerceAtLeast(1L)
        val frac = when {
            continuousEnvelopeMode || pulse.texture == HapticTexture.SUSTAINED -> 0.50f
            pulse.texture == HapticTexture.TRANSIENT -> 0.14f
            else -> ((1f - pulse.decayRatio.coerceIn(0.25f, 0.9f)) * 0.42f).coerceIn(0.08f, 0.28f)
        }
        return (duration * frac).roundToInt().toLong().coerceIn(0L, duration)
    }

    /**
     * When Android Audio HAL (`HapticGenerator`) drives the motor directly, derives a live
     * audio-coupled envelope estimate from the synchronized haptic-range spectrogram bands (30..500 Hz).
     */
    private fun sampleAudioHalEstimate(timeMs: Long): HapticEcgSample {
        val spec = spectrogram ?: return HapticEcgSample.SILENT
        if (spec.frameCount == 0) return HapticEcgSample.SILENT

        val lowEnd = (spec.bandCount * 0.48f).roundToInt().coerceIn(1, spec.bandCount)
        var weightedSum = 0f
        var weightTotal = 0f
        var centroidNum = 0f
        for (b in 0 until lowEnd) {
            val energy = spec.sampleBandAtMs(timeMs, b)
            val w = 1.25f - (b.toFloat() / lowEnd) * 0.55f
            weightedSum += energy * w
            weightTotal += w
            centroidNum += energy * (b.toFloat() / (spec.bandCount - 1).coerceAtLeast(1))
        }
        val amp = (weightedSum / weightTotal.coerceAtLeast(1f)).pow(1.1f).coerceIn(0f, 1f)
        if (amp < 0.02f) return HapticEcgSample.SILENT
        val sharpness = (centroidNum / (weightedSum.coerceAtLeast(1e-4f))).coerceIn(0.08f, 0.85f)
        return HapticEcgSample(
            amplitude = amp,
            sharpness = sharpness,
            level = VibrationPulse.intensityToLevel(amp),
            texture = HapticTexture.SUSTAINED,
        )
    }

    private fun lastStartAtOrBefore(timeMs: Long): Int {
        var lo = 0
        var hi = activePulses.lastIndex
        var ans = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (activePulses[mid].timeMs <= timeMs) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }

    private fun firstStartAtOrAfter(timeMs: Long): Int {
        var lo = 0
        var hi = activePulses.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (activePulses[mid].timeMs < timeMs) lo = mid + 1 else hi = mid
        }
        return lo
    }
}
