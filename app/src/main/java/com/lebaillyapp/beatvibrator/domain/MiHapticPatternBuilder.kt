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

    /**
     * Maps normalized pulse intensity and user strength (10..200%) into effective motor drive [0..1].
     * Above 100%, applies soft-knee overdrive gain so quiet and medium beats hit noticeably harder
     * without flat-clipping top-end musical dynamics.
     */
    fun effectiveDrive(intensity: Float, strengthPercent: Int): Float {
        val base = intensity.coerceIn(0.05f, 1f).pow(0.86f)
        val gain = (strengthPercent / 100f).coerceIn(0.10f, 2.00f)
        if (gain <= 1.0f) {
            return (base * gain).coerceIn(0.05f, 1f)
        }
        val boosted = base * gain
        return if (boosted <= 0.82f) {
            boosted.coerceIn(0.05f, 1f)
        } else {
            val excess = boosted - 0.82f
            (0.82f + 0.18f * (1f - exp((-excess * 3.8f).toDouble()).toFloat())).coerceIn(0.05f, 1f)
        }
    }

    /** Normalized overdrive amount in [0..1] when strengthPercent exceeds 100% (101..200%). */
    fun overdriveFactor(strengthPercent: Int): Float =
        ((strengthPercent - 100) / 100f).coerceIn(0f, 1f)

    fun buildPulseHeJson(pulse: VibrationPulse, strengthPercent: Int): String {
        if (pulse.isContinuousContour) {
            return buildContinuousMelodyHeJson(pulse, strengthPercent)
        }

        val scaled = effectiveDrive(pulse.intensity, strengthPercent)
        val overdrive = overdriveFactor(strengthPercent)
        val baseIntensity = (scaled * 100f).roundToInt().coerceIn(8, 100)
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
    private fun buildContinuousMelodyHeJson(pulse: VibrationPulse, strengthPercent: Int): String {
        val totalDurationMs = pulse.durationMs.coerceIn(45L, 2_200L).toInt()
        val scaledPeak = effectiveDrive(pulse.intensity, strengthPercent)
        val overdrive = overdriveFactor(strengthPercent)
        val segmentCount = ((totalDurationMs + MAX_HE_CONTINUOUS_SEGMENT_MS - 1) / MAX_HE_CONTINUOUS_SEGMENT_MS)
            .coerceIn(1, MAX_HE_EVENTS)
        val segDuration = (totalDurationMs / segmentCount).coerceAtLeast(40)
        val fullnessExponent = (1f - 0.38f * overdrive).coerceIn(0.58f, 1f)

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

            val segPeakLocal = maxOf(aStart, a1, a2, aEnd, 0.08f).pow(fullnessExponent)
            val segIntensity = (scaledPeak * segPeakLocal * 100f).roundToInt().coerceIn(8, 100)
            val segBaseFreq = (12f + ((s1 + s2) * 0.5f).coerceIn(0f, 1f) * 84f).roundToInt().coerceIn(10, 96)

            val norm1 = (a1.pow(fullnessExponent) / segPeakLocal).coerceIn(0.12f, 1f)
            val norm2 = (a2.pow(fullnessExponent) / segPeakLocal).coerceIn(0.12f, 1f)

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
     * Builds a strictly non-overlapping 4-point HE 1.0 preview pattern tailored to [feelMode].
     */
    fun buildPreviewHeJson(strengthPercent: Int, feelMode: HapticFeelMode = HapticFeelMode.BEAT): String {
        if (feelMode == HapticFeelMode.MELODY) {
            val melodyPeak = (effectiveDrive(0.95f, strengthPercent) * 100f).roundToInt().coerceIn(14, 100)
            val events = listOf(
                continuousEventJson(
                    relativeTimeMs = 0,
                    durationMs = 350,
                    intensity = (melodyPeak * 0.78f).roundToInt().coerceIn(12, 100),
                    frequency = 44,
                    curve = listOf(
                        CurvePoint(0, 0f, -14),
                        CurvePoint(90, 0.55f, 0),
                        CurvePoint(260, 1.0f, 18),
                        CurvePoint(350, 0f, 22),
                    ),
                ),
                continuousEventJson(
                    relativeTimeMs = 360,
                    durationMs = 350,
                    intensity = melodyPeak,
                    frequency = 64,
                    curve = listOf(
                        CurvePoint(0, 0f, 12),
                        CurvePoint(90, 1.0f, 18),
                        CurvePoint(240, 0.62f, -6),
                        CurvePoint(350, 0f, -20),
                    ),
                ),
            )
            return wrapHeDocument("BeatVibrator melody preview", events)
        }

        val light = (effectiveDrive(0.28f, strengthPercent) * 100f).roundToInt().coerceIn(10, 100)
        val medium = (effectiveDrive(0.62f, strengthPercent) * 100f).roundToInt().coerceIn(16, 100)
        val heavy = (effectiveDrive(1.00f, strengthPercent) * 100f).roundToInt().coerceIn(22, 100)
        // Strictly non-overlapping timestamps so Xiaomi HE 1.0 plays all three tiers cleanly.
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
    ): WaveformEnvelope {
        if (pulse.isContinuousContour) {
            return buildContinuousMelodyEnvelope(pulse, strengthPercent)
        }

        val scaled = effectiveDrive(pulse.intensity, strengthPercent)
        val overdrive = overdriveFactor(strengthPercent)
        val peakAmplitude = (scaled * 255f).roundToInt().coerceIn(14, 255)
        val totalMs = (pulse.durationMs * (1f + 0.16f * overdrive)).roundToInt().toLong().coerceIn(18L, 360L)

        if (totalMs <= 22L) {
            val attackMs = (totalMs / 2L).coerceAtLeast(6L)
            val tailMs = (totalMs - attackMs).coerceAtLeast(6L)
            val tailRatio = (0.55f + 0.30f * overdrive).coerceIn(0.5f, 0.9f)
            return WaveformEnvelope(
                timings = longArrayOf(attackMs, tailMs),
                amplitudes = intArrayOf(peakAmplitude, (peakAmplitude * tailRatio).roundToInt().coerceIn(10, 255)),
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

    private fun buildContinuousMelodyEnvelope(pulse: VibrationPulse, strengthPercent: Int): WaveformEnvelope {
        val totalMs = pulse.durationMs.coerceIn(40L, 2_200L)
        val scaledPeak = effectiveDrive(pulse.intensity, strengthPercent)
        val overdrive = overdriveFactor(strengthPercent)
        val peakAmp = (scaledPeak * 255f).roundToInt().coerceIn(18, 255)

        val stepCount = (totalMs / 20L).toInt().coerceIn(4, 110)
        val baseStep = (totalMs / stepCount).coerceAtLeast(8L)
        val remainder = (totalMs - baseStep * stepCount).coerceAtLeast(0L)
        val timings = LongArray(stepCount) { idx -> baseStep + if (idx < remainder) 1L else 0L }
        val fullnessExponent = (1f - 0.42f * overdrive).coerceIn(0.55f, 1f)

        var elapsed = 0L
        val amplitudes = IntArray(stepCount) { idx ->
            val midMs = elapsed + timings[idx] / 2L
            elapsed += timings[idx]
            val local = interpolateCurve(pulse.curvePoints, midMs).first
                .coerceIn(0.05f, 1f)
                .pow(fullnessExponent)
            (18f + (peakAmp - 18f).coerceAtLeast(0f) * local).roundToInt().coerceIn(18, 255)
        }
        return WaveformEnvelope(timings = timings, amplitudes = amplitudes)
    }

    fun buildPreviewEnvelope(
        strengthPercent: Int,
        feelMode: HapticFeelMode = HapticFeelMode.BEAT,
    ): WaveformEnvelope {
        if (feelMode == HapticFeelMode.MELODY) {
            val peak = (effectiveDrive(0.95f, strengthPercent) * 255f).roundToInt().coerceIn(32, 255)
            val curve = floatArrayOf(0.24f, 0.38f, 0.56f, 0.74f, 0.90f, 1.0f, 0.92f, 0.78f, 0.62f, 0.46f, 0.30f, 0.18f)
            return WaveformEnvelope(
                timings = LongArray(curve.size) { 55L },
                amplitudes = IntArray(curve.size) { i -> (18f + (peak - 18f) * curve[i]).roundToInt().coerceIn(18, 255) },
            )
        }

        val light = (effectiveDrive(0.28f, strengthPercent) * 255f).roundToInt().coerceIn(22, 255)
        val mid = (effectiveDrive(0.62f, strengthPercent) * 255f).roundToInt().coerceIn(34, 255)
        val heavy = (effectiveDrive(1.00f, strengthPercent) * 255f).roundToInt().coerceIn(48, 255)
        return WaveformEnvelope(
            timings = longArrayOf(
                14L, 14L, 120L,
                16L, 22L, 24L, 20L, 115L,
                20L, 28L, 32L, 34L, 30L,
            ),
            amplitudes = intArrayOf(
                light, (light * 0.48f).roundToInt().coerceAtLeast(10), 0,
                mid, (mid * 0.88f).roundToInt().coerceAtLeast(12), (mid * 0.58f).roundToInt().coerceAtLeast(10), (mid * 0.26f).roundToInt().coerceAtLeast(8), 0,
                heavy, (heavy * 0.94f).roundToInt().coerceAtLeast(14), (heavy * 0.72f).roundToInt().coerceAtLeast(12), (heavy * 0.44f).roundToInt().coerceAtLeast(10), (heavy * 0.18f).roundToInt().coerceAtLeast(8),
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
