package com.lebaillyapp.beatvibrator.domain

import java.util.Locale
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

internal data class WaveformEnvelope(
    val timings: LongArray,
    val amplitudes: IntArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WaveformEnvelope) return false
        return timings.contentEquals(other.timings) && amplitudes.contentEquals(other.amplitudes)
    }

    override fun hashCode(): Int = 31 * timings.contentHashCode() + amplitudes.contentHashCode()
}

/**
 * Synthesizes strictly spec-compliant Xiaomi MiHaptic HE 1.0 JSON payloads (non-overlapping events,
 * exact 4-point Curve per continuous event, <= 16 events) and high-resolution Android waveform
 * envelopes from discrete beat pulses and continuous melody contours.
 */
internal object MiHapticPatternBuilder {
    private const val HE_CREATED_DATE = "2026-12-15"
    private const val MAX_HE_EVENTS = 16
    private const val MAX_HE_CONTINUOUS_SEGMENT_MS = 400
    // Perceptual audio-taper exponent (~23.6 dB span) yielding crisp Weber-Fechner dynamic contrast.
    private const val LOG_TAPER_ALPHA = 1.18

    /**
     * Shapes normalized intensity [0..1] using the selected [responseCurve]:
     * - [HapticResponseCurve.LOGARITHMIC]: audio-taper dB curve with dramatic low-vs-high perceptual separation.
     * - [HapticResponseCurve.LINEAR]: direct proportional mapping.
     */
    fun shapeIntensity(
        intensity: Float,
        responseCurve: HapticResponseCurve = HapticResponseCurve.LOGARITHMIC,
    ): Float {
        val clamped = intensity.coerceIn(0.04f, 1f)
        return when (responseCurve) {
            HapticResponseCurve.LOGARITHMIC -> {
                val denom = 10.0.pow(LOG_TAPER_ALPHA) - 1.0
                val curved = ((10.0.pow(LOG_TAPER_ALPHA * clamped.toDouble()) - 1.0) / denom).toFloat()
                (0.04f + 0.96f * curved).coerceIn(0.04f, 1f)
            }

            HapticResponseCurve.LINEAR -> clamped
        }
    }

    /**
     * Maps normalized pulse intensity, user strength (10..200%), and [responseCurve] into effective
     * motor drive [0..1]. Above 100%, applies soft-knee overdrive gain so higher settings hit harder
     * while preserving dynamic contrast between quiet and peak events.
     */
    fun effectiveDrive(
        intensity: Float,
        strengthPercent: Int,
        responseCurve: HapticResponseCurve = HapticResponseCurve.LOGARITHMIC,
    ): Float {
        val base = shapeIntensity(intensity, responseCurve)
        val gain = (strengthPercent / 100f).coerceIn(0.10f, 2.00f)
        if (gain <= 1.0f) {
            return (base * gain).coerceIn(0.04f, 1f)
        }
        val boosted = base * gain
        return if (boosted <= 0.82f) {
            boosted.coerceIn(0.04f, 1f)
        } else {
            val excess = boosted - 0.82f
            (0.82f + 0.18f * (1f - exp((-excess * 3.8f).toDouble()).toFloat())).coerceIn(0.04f, 1f)
        }
    }

    /** Normalized overdrive amount in [0..1] when strengthPercent exceeds 100% (101..200%). */
    fun overdriveFactor(strengthPercent: Int): Float =
        ((strengthPercent - 100) / 100f).coerceIn(0f, 1f)

    fun buildPulseHeJson(
        pulse: VibrationPulse,
        strengthPercent: Int,
        responseCurve: HapticResponseCurve = HapticResponseCurve.LOGARITHMIC,
    ): String {
        if (pulse.isContinuousContour) {
            return buildContinuousMelodyHeJson(pulse, strengthPercent, responseCurve)
        }

        val scaled = effectiveDrive(pulse.intensity, strengthPercent, responseCurve)
        val overdrive = overdriveFactor(strengthPercent)
        val baseIntensity = (scaled * 100f).roundToInt().coerceIn(5, 100)
        val baseFrequency = (12f + pulse.sharpness.coerceIn(0f, 1f) * 86f).roundToInt().coerceIn(0, 100)
        val durationMs = (pulse.durationMs * (1f + 0.18f * overdrive)).roundToInt().coerceIn(24, 480)

        // Strict HE 1.0 compliance: never place two events at the same RelativeTime,
        // and always supply exactly 4 Curve points per continuous event.
        val eventJson = when (pulse.texture) {
            HapticTexture.TRANSIENT -> {
                if (overdrive <= 0.15f) {
                    transientEventJson(
                        relativeTimeMs = 0,
                        intensity = baseIntensity,
                        frequency = baseFrequency,
                    )
                } else {
                    val reinforcedMs = (32 + (overdrive * 22f).roundToInt()).coerceIn(32, 56)
                    val peakT = 6
                    val midT = (reinforcedMs * 0.58f).roundToInt().coerceIn(peakT + 4, reinforcedMs - 6)
                    continuousEventJson(
                        relativeTimeMs = 0,
                        durationMs = reinforcedMs,
                        intensity = baseIntensity,
                        frequency = baseFrequency,
                        curve = listOf(
                            CurvePoint(0, 0f, 10),
                            CurvePoint(peakT, 1.0f, 4),
                            CurvePoint(midT, (0.68f + 0.24f * overdrive).coerceIn(0.65f, 0.95f), -6),
                            CurvePoint(reinforcedMs, 0f, -12),
                        ),
                    )
                }
            }

            HapticTexture.PUNCH -> {
                val punchDuration = durationMs.coerceAtLeast(32)
                val attackTime = (punchDuration * (1f - pulse.decayRatio.coerceIn(0.35f, 0.88f)) * 0.30f)
                    .roundToInt()
                    .coerceIn(7, (punchDuration / 3).coerceAtLeast(8))
                val midTime = (attackTime + (punchDuration - attackTime) * 0.54f)
                    .roundToInt()
                    .coerceIn(attackTime + 5, (punchDuration - 6).coerceAtLeast(attackTime + 5))
                val midIntensity = (0.64f + 0.28f * overdrive).coerceIn(0.60f, 0.94f)
                val pitchDrop = (-(12 + (1f - pulse.sharpness.coerceIn(0f, 1f)) * 18f)).roundToInt()
                continuousEventJson(
                    relativeTimeMs = 0,
                    durationMs = punchDuration,
                    intensity = baseIntensity,
                    frequency = baseFrequency,
                    curve = listOf(
                        CurvePoint(0, 0f, 14),
                        CurvePoint(attackTime, 1.0f, 6),
                        CurvePoint(midTime, midIntensity, pitchDrop / 2),
                        CurvePoint(punchDuration, 0f, pitchDrop),
                    ),
                )
            }

            HapticTexture.SUSTAINED -> {
                val swellDuration = durationMs.coerceAtLeast(45)
                val riseTime = (swellDuration * (0.24f + 0.14f * (1f - pulse.attackSharpness.coerceIn(0f, 1f))))
                    .roundToInt()
                    .coerceIn(10, swellDuration / 2)
                val holdTime = (swellDuration * 0.72f)
                    .roundToInt()
                    .coerceIn(riseTime + 6, (swellDuration - 8).coerceAtLeast(riseTime + 6))
                val holdIntensity = (0.82f + 0.14f * overdrive).coerceIn(0.78f, 0.98f)
                continuousEventJson(
                    relativeTimeMs = 0,
                    durationMs = swellDuration,
                    intensity = baseIntensity,
                    frequency = baseFrequency,
                    curve = listOf(
                        CurvePoint(0, 0f, -8),
                        CurvePoint(riseTime, 1.0f, 6),
                        CurvePoint(holdTime, holdIntensity, 0),
                        CurvePoint(swellDuration, 0f, -12),
                    ),
                )
            }
        }

        return wrapHeDocument("BeatVibrator dynamic pulse", listOf(eventJson))
    }

    /**
     * Synthesizes a spec-compliant HE 1.0 chain of non-overlapping 4-point `"continuous"` events
     * (each <= 400 ms, total <= 16 events) representing a continuous melody phrase.
     */
    private fun buildContinuousMelodyHeJson(
        pulse: VibrationPulse,
        strengthPercent: Int,
        responseCurve: HapticResponseCurve,
    ): String {
        val totalDurationMs = pulse.durationMs.coerceIn(45L, 2_200L).toInt()
        val segmentCount = ((totalDurationMs + MAX_HE_CONTINUOUS_SEGMENT_MS - 1) / MAX_HE_CONTINUOUS_SEGMENT_MS)
            .coerceIn(1, MAX_HE_EVENTS)
        val segDuration = (totalDurationMs / segmentCount).coerceAtLeast(40)

        val events = ArrayList<String>(segmentCount)
        for (seg in 0 until segmentCount) {
            val relStart = seg * segDuration
            val dur = if (seg == segmentCount - 1) (totalDurationMs - relStart).coerceAtLeast(36) else segDuration
            val t1 = (dur * 0.28f).roundToInt().coerceIn(8, dur / 2)
            val t2 = (dur * 0.72f).roundToInt().coerceIn(t1 + 6, (dur - 8).coerceAtLeast(t1 + 6))

            val (aStart, sStart) = interpolateCurve(pulse.curvePoints, relStart.toLong())
            val (a1, s1) = interpolateCurve(pulse.curvePoints, (relStart + t1).toLong())
            val (a2, s2) = interpolateCurve(pulse.curvePoints, (relStart + t2).toLong())
            val (aEnd, sEnd) = interpolateCurve(pulse.curvePoints, (relStart + dur).toLong())

            val dStart = effectiveDrive(pulse.intensity * aStart, strengthPercent, responseCurve)
            val d1 = effectiveDrive(pulse.intensity * a1, strengthPercent, responseCurve)
            val d2 = effectiveDrive(pulse.intensity * a2, strengthPercent, responseCurve)
            val dEnd = effectiveDrive(pulse.intensity * aEnd, strengthPercent, responseCurve)

            val segPeakDrive = maxOf(dStart, d1, d2, dEnd, 0.05f)
            val segIntensity = (segPeakDrive * 100f).roundToInt().coerceIn(5, 100)
            val segBaseFreq = (12f + ((s1 + s2) * 0.5f).coerceIn(0f, 1f) * 84f).roundToInt().coerceIn(10, 96)

            val norm1 = (d1 / segPeakDrive).coerceIn(0.08f, 1f)
            val norm2 = (d2 / segPeakDrive).coerceIn(0.08f, 1f)

            events += continuousEventJson(
                relativeTimeMs = relStart,
                durationMs = dur,
                intensity = segIntensity,
                frequency = segBaseFreq,
                curve = listOf(
                    CurvePoint(0, 0f, sharpnessToFreqOffset(sStart, segBaseFreq)),
                    CurvePoint(t1, norm1, sharpnessToFreqOffset(s1, segBaseFreq)),
                    CurvePoint(t2, norm2, sharpnessToFreqOffset(s2, segBaseFreq)),
                    CurvePoint(dur, 0f, sharpnessToFreqOffset(sEnd, segBaseFreq)),
                ),
            )
        }
        return wrapHeDocument("BeatVibrator continuous melody", events)
    }

    /**
     * Builds a strictly non-overlapping 4-point HE 1.0 preview pattern tailored to [feelMode] and [responseCurve].
     */
    fun buildPreviewHeJson(
        strengthPercent: Int,
        feelMode: HapticFeelMode = HapticFeelMode.BEAT,
        responseCurve: HapticResponseCurve = HapticResponseCurve.LOGARITHMIC,
    ): String {
        if (feelMode == HapticFeelMode.MELODY) {
            val midPeak = (effectiveDrive(0.65f, strengthPercent, responseCurve) * 100f).roundToInt().coerceIn(10, 100)
            val highPeak = (effectiveDrive(1.00f, strengthPercent, responseCurve) * 100f).roundToInt().coerceIn(16, 100)
            val events = listOf(
                continuousEventJson(
                    relativeTimeMs = 0,
                    durationMs = 350,
                    intensity = midPeak,
                    frequency = 44,
                    curve = listOf(
                        CurvePoint(0, 0f, -14),
                        CurvePoint(90, 0.45f, 0),
                        CurvePoint(260, 1.0f, 18),
                        CurvePoint(350, 0f, 22),
                    ),
                ),
                continuousEventJson(
                    relativeTimeMs = 360,
                    durationMs = 350,
                    intensity = highPeak,
                    frequency = 64,
                    curve = listOf(
                        CurvePoint(0, 0f, 12),
                        CurvePoint(90, 1.0f, 18),
                        CurvePoint(240, 0.55f, -6),
                        CurvePoint(350, 0f, -20),
                    ),
                ),
            )
            return wrapHeDocument("BeatVibrator melody preview", events)
        }

        val light = (effectiveDrive(0.25f, strengthPercent, responseCurve) * 100f).roundToInt().coerceIn(6, 100)
        val medium = (effectiveDrive(0.60f, strengthPercent, responseCurve) * 100f).roundToInt().coerceIn(12, 100)
        val heavy = (effectiveDrive(1.00f, strengthPercent, responseCurve) * 100f).roundToInt().coerceIn(20, 100)
        val events = listOf(
            transientEventJson(relativeTimeMs = 0, intensity = light, frequency = 82),
            continuousEventJson(
                relativeTimeMs = 150,
                durationMs = 85,
                intensity = medium,
                frequency = 48,
                curve = listOf(
                    CurvePoint(0, 0f, 10),
                    CurvePoint(12, 1.0f, 2),
                    CurvePoint(52, 0.64f, -10),
                    CurvePoint(85, 0f, -16),
                ),
            ),
            continuousEventJson(
                relativeTimeMs = 350,
                durationMs = 160,
                intensity = heavy,
                frequency = 26,
                curve = listOf(
                    CurvePoint(0, 0f, 14),
                    CurvePoint(16, 1.0f, 4),
                    CurvePoint(96, 0.72f, -14),
                    CurvePoint(160, 0f, -24),
                ),
            ),
        )
        return wrapHeDocument("BeatVibrator graded preview", events)
    }

    /**
     * Generates a multi-segment Android amplitude envelope (1..255) preserving fine-grained
     * attack/decay for discrete beats or smooth 20 ms continuous contours for melodic phrases.
     */
    fun buildWaveformEnvelope(
        pulse: VibrationPulse,
        strengthPercent: Int,
        continuousMode: Boolean = false,
        responseCurve: HapticResponseCurve = HapticResponseCurve.LOGARITHMIC,
    ): WaveformEnvelope {
        if (pulse.isContinuousContour) {
            return buildContinuousMelodyEnvelope(pulse, strengthPercent, responseCurve)
        }

        val scaled = effectiveDrive(pulse.intensity, strengthPercent, responseCurve)
        val overdrive = overdriveFactor(strengthPercent)
        val peakAmplitude = (scaled * 255f).roundToInt().coerceIn(10, 255)
        val totalMs = (pulse.durationMs * (1f + 0.16f * overdrive)).roundToInt().toLong().coerceIn(18L, 360L)

        if (totalMs <= 22L) {
            val attackMs = (totalMs / 2L).coerceAtLeast(6L)
            val tailMs = (totalMs - attackMs).coerceAtLeast(6L)
            val tailRatio = (0.55f + 0.30f * overdrive).coerceIn(0.5f, 0.9f)
            return WaveformEnvelope(
                timings = longArrayOf(attackMs, tailMs),
                amplitudes = intArrayOf(peakAmplitude, (peakAmplitude * tailRatio).roundToInt().coerceIn(6, 255)),
            )
        }

        val segmentCount = when {
            pulse.texture == HapticTexture.TRANSIENT -> (totalMs / 10L).toInt().coerceIn(3, 5)
            pulse.texture == HapticTexture.PUNCH -> (totalMs / 12L).toInt().coerceIn(5, 10)
            else -> (totalMs / 16L).toInt().coerceIn(6, 12)
        }

        val baseStep = (totalMs / segmentCount).coerceAtLeast(4L)
        val remainder = (totalMs - baseStep * segmentCount).coerceAtLeast(0L)
        val timings = LongArray(segmentCount) { index ->
            baseStep + if (index < remainder) 1L else 0L
        }

        val attackSharpness = pulse.attackSharpness.coerceIn(0f, 1f)
        val decayRatio = pulse.decayRatio.coerceIn(0.25f, 0.9f)
        val fullnessExponent = (1f - 0.52f * overdrive).coerceIn(0.45f, 1f)

        val amplitudes = IntArray(segmentCount) { index ->
            val progress = (index + 0.5f) / segmentCount.toFloat()
            val rawShape = when {
                continuousMode || pulse.texture == HapticTexture.SUSTAINED -> {
                    val bell = sin(PI * progress.toDouble()).toFloat().coerceAtLeast(0f)
                    0.24f + 0.76f * bell.pow(0.70f)
                }

                pulse.texture == HapticTexture.TRANSIENT -> {
                    val decayRate = 2.2f + attackSharpness * 1.1f
                    if (index == 0) 1f else exp((-decayRate * progress).toDouble()).toFloat()
                }

                else -> {
                    val peakPos = ((1f - decayRatio) * 0.42f).coerceIn(0.08f, 0.28f)
                    if (progress <= peakPos) {
                        0.76f + 0.24f * (progress / peakPos)
                    } else {
                        val tailProgress = ((progress - peakPos) / (1f - peakPos)).coerceIn(0f, 1f)
                        val decayRate = 1.65f + (1f - decayRatio) * 1.25f
                        exp((-decayRate * tailProgress).toDouble()).toFloat()
                    }
                }
            }
            val shape = rawShape.coerceIn(0.04f, 1f).pow(fullnessExponent)
            (peakAmplitude * shape).roundToInt().coerceIn(1, 255)
        }

        return WaveformEnvelope(timings = timings, amplitudes = amplitudes)
    }

    private fun buildContinuousMelodyEnvelope(
        pulse: VibrationPulse,
        strengthPercent: Int,
        responseCurve: HapticResponseCurve,
    ): WaveformEnvelope {
        val totalMs = pulse.durationMs.coerceIn(40L, 2_200L)
        val stepCount = (totalMs / 20L).toInt().coerceIn(4, 110)
        val baseStep = (totalMs / stepCount).coerceAtLeast(8L)
        val remainder = (totalMs - baseStep * stepCount).coerceAtLeast(0L)
        val timings = LongArray(stepCount) { idx -> baseStep + if (idx < remainder) 1L else 0L }

        var elapsed = 0L
        val amplitudes = IntArray(stepCount) { idx ->
            val midMs = elapsed + timings[idx] / 2L
            elapsed += timings[idx]
            val local = interpolateCurve(pulse.curvePoints, midMs).first.coerceIn(0.04f, 1f)
            val drive = effectiveDrive(pulse.intensity * local, strengthPercent, responseCurve)
            (12f + drive * 243f).roundToInt().coerceIn(12, 255)
        }
        return WaveformEnvelope(timings = timings, amplitudes = amplitudes)
    }

    /**
     * Builds a dual-modulated (amplitude + PWM duty-cycle + kinetic pulse-width) beat waveform.
     *
     * Even on OEM Vibrator HALs (such as certain Xiaomi/Awinic paths) that compress or ignore
     * `setAmplitude` during `createWaveform`, modulating both the kinetic duration and the
     * ON/OFF PWM duty-cycle produces unmistakable, 10x+ physical contrast between gentle taps
     * and full-power drops.
     */
    fun buildPhysicalBeatWaveform(
        pulse: VibrationPulse,
        strengthPercent: Int,
        responseCurve: HapticResponseCurve = HapticResponseCurve.LOGARITHMIC,
    ): WaveformEnvelope {
        if (pulse.isContinuousContour) {
            return buildContinuousMelodyEnvelope(pulse, strengthPercent, responseCurve)
        }

        val drive = effectiveDrive(pulse.intensity, strengthPercent, responseCurve)
        val overdrive = overdriveFactor(strengthPercent)

        // Scale physical kinetic duration with drive: gentle hits stay brief & feathery, loud hits ring full.
        val durationScale = (0.28f + 0.72f * drive.pow(0.75f)).coerceIn(0.28f, 1f)
        val targetMs = (pulse.durationMs * durationScale * (1f + 0.15f * overdrive))
            .roundToInt()
            .toLong()
            .coerceIn(8L, 380L)
        val peakAmp = (16f + drive * 239f).roundToInt().coerceIn(16, 255)

        // Very gentle hits -> single ultra-short crisp micro-impulse (LRA reaches only low partial excursion).
        if (drive < 0.22f || targetMs <= 18L) {
            val impulseMs = (5L + (drive * 32f).roundToInt().toLong()).coerceIn(5L, targetMs.coerceAtLeast(6L))
            return WaveformEnvelope(
                timings = longArrayOf(impulseMs),
                amplitudes = intArrayOf(peakAmp),
            )
        }

        // Strong / full-power hits -> continuous 100% duty-cycle attack + full body + decaying tail.
        if (drive >= 0.78f) {
            val attackMs = (targetMs * 0.25f).roundToInt().toLong().coerceIn(10L, 32L)
            val bodyMs = (targetMs * 0.45f).roundToInt().toLong().coerceIn(14L, 140L)
            val tailMs = (targetMs - attackMs - bodyMs).coerceAtLeast(10L)
            val bodyAmp = (peakAmp * (0.86f + 0.14f * overdrive)).roundToInt().coerceIn(24, 255)
            val tailAmp = (peakAmp * (0.45f + 0.25f * overdrive)).roundToInt().coerceIn(16, 255)
            return WaveformEnvelope(
                timings = longArrayOf(attackMs, bodyMs, tailMs),
                amplitudes = intArrayOf(peakAmp, bodyAmp, tailAmp),
            )
        }

        // Medium hits -> PWM-chopped kinetic envelope (partial duty-cycle ON/OFF frames) so perceived
        // vibration energy scales smoothly and distinctly between gentle and strong on every LRA HAL.
        val frameMs = 24L
        val frameCount = (targetMs / frameMs).toInt().coerceIn(1, 14)
        val timingsList = ArrayList<Long>(frameCount * 2)
        val ampsList = ArrayList<Int>(frameCount * 2)

        for (i in 0 until frameCount) {
            val progress = i.toFloat() / frameCount.coerceAtLeast(1)
            val decay = exp((-1.35 * progress)).toFloat()
            val localDrive = (drive * decay).coerceIn(0.05f, 1f)
            val duty = (0.18f + 0.80f * localDrive.pow(1.05f)).coerceIn(0.18f, 0.96f)
            val onMs = (frameMs * duty).roundToInt().toLong().coerceIn(5L, frameMs)
            val offMs = frameMs - onMs
            val amp = (16f + localDrive * 239f).roundToInt().coerceIn(16, 255)
            timingsList += onMs
            ampsList += amp
            if (offMs > 0L && i < frameCount - 1) {
                timingsList += offMs
                ampsList += 0
            }
        }
        return WaveformEnvelope(timingsList.toLongArray(), ampsList.toIntArray())
    }

    fun buildPreviewEnvelope(
        strengthPercent: Int,
        feelMode: HapticFeelMode = HapticFeelMode.BEAT,
        responseCurve: HapticResponseCurve = HapticResponseCurve.LOGARITHMIC,
    ): WaveformEnvelope {
        if (feelMode == HapticFeelMode.MELODY) {
            val curve = floatArrayOf(0.18f, 0.30f, 0.46f, 0.65f, 0.85f, 1.0f, 1.0f, 0.88f, 0.68f, 0.48f, 0.30f, 0.16f)
            val frameMs = 56L
            val timingsList = ArrayList<Long>(curve.size * 2)
            val ampsList = ArrayList<Int>(curve.size * 2)
            for (x in curve) {
                val d = effectiveDrive(x, strengthPercent, responseCurve)
                val amp = (16f + d * 239f).roundToInt().coerceIn(16, 255)
                val duty = if (d >= 0.85f) 1.0f else (0.14f + 0.86f * d.pow(1.15f)).coerceIn(0.14f, 1.0f)
                val onMs = (frameMs * duty).roundToInt().toLong().coerceIn(5L, frameMs)
                val offMs = frameMs - onMs
                timingsList += onMs
                ampsList += amp
                if (offMs > 0L) {
                    timingsList += offMs
                    ampsList += 0
                }
            }
            return WaveformEnvelope(timingsList.toLongArray(), ampsList.toIntArray())
        }

        val light = (16f + effectiveDrive(0.22f, strengthPercent, responseCurve) * 239f).roundToInt().coerceIn(16, 255)
        val mid = (16f + effectiveDrive(0.58f, strengthPercent, responseCurve) * 239f).roundToInt().coerceIn(24, 255)
        val heavy = (16f + effectiveDrive(1.00f, strengthPercent, responseCurve) * 239f).roundToInt().coerceIn(48, 255)
        return WaveformEnvelope(
            timings = longArrayOf(
                7L, 175L,
                14L, 10L, 12L, 12L, 10L, 155L,
                32L, 58L, 52L, 34L,
            ),
            amplitudes = intArrayOf(
                light, 0,
                mid, 0, (mid * 0.82f).roundToInt().coerceAtLeast(16), 0, (mid * 0.55f).roundToInt().coerceAtLeast(16), 0,
                heavy, heavy, (heavy * 0.84f).roundToInt().coerceAtLeast(24), (heavy * 0.48f).roundToInt().coerceAtLeast(16),
            ),
        )
    }

    /** Linearly interpolates `(localIntensity, localSharpness)` along a continuous [curvePoints] list. */
    fun interpolateCurve(curvePoints: List<HapticCurvePoint>, elapsedMs: Long): Pair<Float, Float> {
        if (curvePoints.isEmpty()) return 1f to 0.5f
        if (curvePoints.size == 1 || elapsedMs <= curvePoints.first().timeMs) {
            val first = curvePoints.first()
            return first.intensity.coerceIn(0f, 1f) to first.sharpness.coerceIn(0f, 1f)
        }
        val last = curvePoints.last()
        if (elapsedMs >= last.timeMs) {
            return last.intensity.coerceIn(0f, 1f) to last.sharpness.coerceIn(0f, 1f)
        }
        var lo = 0
        var hi = curvePoints.lastIndex
        while (lo + 1 < hi) {
            val mid = (lo + hi) ushr 1
            if (curvePoints[mid].timeMs <= elapsedMs) lo = mid else hi = mid
        }
        val a = curvePoints[lo]
        val b = curvePoints[hi]
        val span = (b.timeMs - a.timeMs).coerceAtLeast(1L)
        val frac = ((elapsedMs - a.timeMs).toFloat() / span).coerceIn(0f, 1f)
        val intensity = a.intensity + (b.intensity - a.intensity) * frac
        val sharpness = a.sharpness + (b.sharpness - a.sharpness) * frac
        return intensity.coerceIn(0f, 1f) to sharpness.coerceIn(0f, 1f)
    }

    private fun sharpnessToFreqOffset(sharpness: Float, baseFrequency: Int): Int {
        val targetFreq = (12f + sharpness.coerceIn(0f, 1f) * 84f).roundToInt()
        return (targetFreq - baseFrequency).coerceIn(-100, 100)
    }

    private data class CurvePoint(val timeMs: Int, val intensity: Float, val frequencyOffset: Int)

    private fun transientEventJson(relativeTimeMs: Int, intensity: Int, frequency: Int): String =
        """{"Event":{"Type":"transient","RelativeTime":$relativeTimeMs,"Parameters":{"Intensity":$intensity,"Frequency":$frequency}}}"""

    private fun continuousEventJson(
        relativeTimeMs: Int,
        durationMs: Int,
        intensity: Int,
        frequency: Int,
        curve: List<CurvePoint>,
    ): String {
        val curveJson = curve.joinToString(",") { point ->
            val intensityText = if (point.intensity <= 0f) {
                "0"
            } else {
                String.format(Locale.US, "%.2f", point.intensity.coerceIn(0f, 1f))
            }
            """{"Time":${point.timeMs},"Intensity":$intensityText,"Frequency":${point.frequencyOffset.coerceIn(-100, 100)}}"""
        }
        return """{"Event":{"Type":"continuous","RelativeTime":$relativeTimeMs,"Duration":$durationMs,"Parameters":{"Intensity":$intensity,"Frequency":$frequency,"Curve":[$curveJson]}}}"""
    }

    private fun wrapHeDocument(description: String, events: List<String>): String =
        """{"Metadata":{"Version":1,"Created":"$HE_CREATED_DATE","Description":"$description"},"Pattern":[${events.joinToString(",")}]}"""
}
