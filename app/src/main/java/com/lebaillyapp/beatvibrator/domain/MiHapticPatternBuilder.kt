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
 * Synthesizes Xiaomi MiHaptic HE 1.0 JSON payloads and fine-grained Android waveform envelopes
 * from both discrete beat [VibrationPulse]s and continuous melodic phrase contours.
 */
internal object MiHapticPatternBuilder {
    private const val HE_CREATED_DATE = "2026-12-15"
    private const val MAX_HE_EVENTS = 16
    private const val MAX_HE_CURVE_POINTS = 16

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
        val baseIntensity = (scaled * 100f).roundToInt().coerceIn(6, 100)
        val baseFrequency = (12f + pulse.sharpness.coerceIn(0f, 1f) * 86f).roundToInt().coerceIn(0, 100)
        val durationMs = (pulse.durationMs * (1f + 0.18f * overdrive)).roundToInt().coerceIn(22, 480)
        val events = mutableListOf<String>()

        when (pulse.texture) {
            HapticTexture.TRANSIENT -> {
                events += transientEventJson(
                    relativeTimeMs = 0,
                    intensity = baseIntensity,
                    frequency = baseFrequency,
                )
                // Above 100% overdrive, reinforce short transients with a brief high-torque body so they punch hard.
                if (overdrive > 0.15f) {
                    val reinforceMs = (24 + (overdrive * 18f).roundToInt()).coerceIn(24, 46)
                    val reinforceIntensity = (baseIntensity * (0.65f + 0.35f * overdrive)).roundToInt().coerceIn(8, 100)
                    events += continuousEventJson(
                        relativeTimeMs = 0,
                        durationMs = reinforceMs,
                        intensity = reinforceIntensity,
                        frequency = (baseFrequency - 6).coerceIn(0, 100),
                        curve = listOf(
                            CurvePoint(0, 0f, 6),
                            CurvePoint(6, 1f, 2),
                            CurvePoint(reinforceMs - 8, 0.58f + 0.25f * overdrive, -6),
                            CurvePoint(reinforceMs, 0f, -10),
                        ),
                    )
                }
            }

            HapticTexture.PUNCH -> {
                val attackIntensity = (baseIntensity * (0.86f + 0.14f * pulse.attackSharpness.coerceIn(0f, 1f)))
                    .roundToInt()
                    .coerceIn(8, 100)
                val attackFreq = (baseFrequency + 12).coerceIn(0, 100)
                events += transientEventJson(
                    relativeTimeMs = 0,
                    intensity = attackIntensity,
                    frequency = attackFreq,
                )

                if (durationMs >= 26) {
                    val bodyFreq = (baseFrequency - 8).coerceIn(0, 100)
                    val attackTime = (durationMs * (1f - pulse.decayRatio.coerceIn(0.35f, 0.88f)) * 0.38f)
                        .roundToInt()
                        .coerceIn(6, (durationMs / 3).coerceAtLeast(6))
                    val midTime = (attackTime + (durationMs - attackTime) * 0.52f)
                        .roundToInt()
                        .coerceIn(attackTime + 4, (durationMs - 5).coerceAtLeast(attackTime + 4))
                    val midIntensity = (0.58f + 0.30f * overdrive).coerceIn(0.55f, 0.92f)
                    val pitchDrop = (-(12 + (1f - pulse.sharpness.coerceIn(0f, 1f)) * 18f)).roundToInt()
                    val curve = listOf(
                        CurvePoint(0, 0f, 10),
                        CurvePoint(attackTime, 1f, 4),
                        CurvePoint(midTime, midIntensity, pitchDrop / 2),
                        CurvePoint(durationMs, 0f, pitchDrop),
                    )
                    events += continuousEventJson(
                        relativeTimeMs = 0,
                        durationMs = durationMs,
                        intensity = baseIntensity,
                        frequency = bodyFreq,
                        curve = curve,
                    )
                }
            }

            HapticTexture.SUSTAINED -> {
                val swellDuration = durationMs.coerceAtLeast(45)
                val riseTime = (swellDuration * (0.24f + 0.14f * (1f - pulse.attackSharpness.coerceIn(0f, 1f))))
                    .roundToInt()
                    .coerceIn(10, swellDuration / 2)
                val holdTime = (swellDuration * 0.72f)
                    .roundToInt()
                    .coerceIn(riseTime + 6, (swellDuration - 8).coerceAtLeast(riseTime + 6))
                val holdIntensity = (0.80f + 0.16f * overdrive).coerceIn(0.75f, 0.98f)
                val curve = listOf(
                    CurvePoint(0, 0f, -8),
                    CurvePoint(riseTime, 1.0f, 6),
                    CurvePoint(holdTime, holdIntensity, 0),
                    CurvePoint(swellDuration, 0f, -12),
                )
                events += continuousEventJson(
                    relativeTimeMs = 0,
                    durationMs = swellDuration,
                    intensity = baseIntensity,
                    frequency = baseFrequency,
                    curve = curve,
                )
            }
        }

        return wrapHeDocument("BeatVibrator dynamic pulse", events.take(MAX_HE_EVENTS))
    }

    /**
     * Synthesizes a single seamless MiHaptic HE 1.0 `"continuous"` event whose 16-point `Curve`
     * modulates both amplitude and pitch frequency along the continuous melody contour.
     */
    private fun buildContinuousMelodyHeJson(pulse: VibrationPulse, strengthPercent: Int): String {
        val durationMs = pulse.durationMs.coerceIn(45L, 2_200L).toInt()
        val scaledPeak = effectiveDrive(pulse.intensity, strengthPercent)
        val overdrive = overdriveFactor(strengthPercent)
        val baseIntensity = (scaledPeak * 100f).roundToInt().coerceIn(8, 100)
        val baseFrequency = (12f + pulse.sharpness.coerceIn(0f, 1f) * 84f).roundToInt().coerceIn(10, 96)

        val sampled = downsampleCurvePoints(pulse.curvePoints, maxInnerPoints = MAX_HE_CURVE_POINTS - 2, durationMs = durationMs)
        val curve = ArrayList<CurvePoint>(sampled.size + 2)

        val firstFreqOffset = sharpnessToFreqOffset(sampled.first().sharpness, baseFrequency)
        curve += CurvePoint(timeMs = 0, intensity = 0f, frequencyOffset = firstFreqOffset)

        val minInnerTime = (durationMs / 24).coerceIn(8, 20)
        val maxInnerTime = (durationMs - minInnerTime).coerceAtLeast(minInnerTime + 2)
        var lastTime = 0
        for (i in sampled.indices) {
            val pt = sampled[i]
            val targetTime = pt.timeMs.toInt().coerceIn(minInnerTime, maxInnerTime)
            val clampedTime = if (targetTime <= lastTime) (lastTime + 2).coerceAtMost(maxInnerTime) else targetTime
            if (clampedTime >= durationMs) break
            val boostedLocal = pt.intensity.coerceIn(0.06f, 1f).pow(1f - 0.38f * overdrive)
            val freqOffset = sharpnessToFreqOffset(pt.sharpness, baseFrequency)
            curve += CurvePoint(timeMs = clampedTime, intensity = boostedLocal.coerceIn(0.06f, 1f), frequencyOffset = freqOffset)
            lastTime = clampedTime
            if (lastTime >= maxInnerTime) break
        }

        val lastFreqOffset = sharpnessToFreqOffset(sampled.last().sharpness, baseFrequency)
        curve += CurvePoint(timeMs = durationMs, intensity = 0f, frequencyOffset = lastFreqOffset)

        val event = continuousEventJson(
            relativeTimeMs = 0,
            durationMs = durationMs,
            intensity = baseIntensity,
            frequency = baseFrequency,
            curve = curve,
        )
        return wrapHeDocument("BeatVibrator continuous melody", listOf(event))
    }

    /**
     * Builds a graded preview pattern tailored to the active [feelMode]:
     * - BEAT: 3-tier percussive demo (light crisp tap -> medium punch -> deep heavy thump)
     * - MELODY: continuous flowing 700 ms melodic swell with rising & falling pitch contour
     */
    fun buildPreviewHeJson(strengthPercent: Int, feelMode: HapticFeelMode = HapticFeelMode.BEAT): String {
        if (feelMode == HapticFeelMode.MELODY) {
            val melodyPeak = (effectiveDrive(0.95f, strengthPercent) * 100f).roundToInt().coerceIn(14, 100)
            val event = continuousEventJson(
                relativeTimeMs = 0,
                durationMs = 700,
                intensity = melodyPeak,
                frequency = 52,
                curve = listOf(
                    CurvePoint(0, 0f, -20),
                    CurvePoint(80, 0.35f, -12),
                    CurvePoint(220, 0.72f, 8),
                    CurvePoint(360, 1.0f, 28),
                    CurvePoint(520, 0.68f, 12),
                    CurvePoint(640, 0.28f, -10),
                    CurvePoint(700, 0f, -18),
                ),
            )
            return wrapHeDocument("BeatVibrator melody preview", listOf(event))
        }

        val light = (effectiveDrive(0.28f, strengthPercent) * 100f).roundToInt().coerceIn(8, 100)
        val medium = (effectiveDrive(0.62f, strengthPercent) * 100f).roundToInt().coerceIn(14, 100)
        val heavy = (effectiveDrive(1.00f, strengthPercent) * 100f).roundToInt().coerceIn(20, 100)
        val events = listOf(
            transientEventJson(relativeTimeMs = 0, intensity = light, frequency = 82),
            transientEventJson(relativeTimeMs = 150, intensity = medium, frequency = 54),
            continuousEventJson(
                relativeTimeMs = 150,
                durationMs = 80,
                intensity = medium,
                frequency = 44,
                curve = listOf(
                    CurvePoint(0, 0f, 8),
                    CurvePoint(14, 1.0f, 0),
                    CurvePoint(48, 0.56f, -10),
                    CurvePoint(80, 0f, -16),
                ),
            ),
            transientEventJson(relativeTimeMs = 340, intensity = heavy, frequency = 36),
            continuousEventJson(
                relativeTimeMs = 340,
                durationMs = 150,
                intensity = heavy,
                frequency = 24,
                curve = listOf(
                    CurvePoint(0, 0f, 12),
                    CurvePoint(18, 1.0f, 4),
                    CurvePoint(90, 0.68f, -14),
                    CurvePoint(150, 0f, -24),
                ),
            ),
        )
        return wrapHeDocument("BeatVibrator graded preview", events)
    }

    /**
     * Generates a multi-segment Android amplitude envelope (1..255) preserving fine-grained
     * attack/decay for discrete beats or smooth continuous contours for melodic phrases.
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

    private fun buildContinuousMelodyEnvelope(pulse: VibrationPulse, strengthPercent: Int): WaveformEnvelope {
        val totalMs = pulse.durationMs.coerceIn(40L, 2_200L)
        val scaledPeak = effectiveDrive(pulse.intensity, strengthPercent)
        val overdrive = overdriveFactor(strengthPercent)
        val peakAmp = (scaledPeak * 255f).roundToInt().coerceIn(12, 255)

        val stepCount = (totalMs / 25L).toInt().coerceIn(4, 96)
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
            (peakAmp * local).roundToInt().coerceIn(1, 255)
        }
        return WaveformEnvelope(timings = timings, amplitudes = amplitudes)
    }

    fun buildPreviewEnvelope(
        strengthPercent: Int,
        feelMode: HapticFeelMode = HapticFeelMode.BEAT,
    ): WaveformEnvelope {
        if (feelMode == HapticFeelMode.MELODY) {
            val peak = (effectiveDrive(0.95f, strengthPercent) * 255f).roundToInt().coerceIn(24, 255)
            val curve = floatArrayOf(0.22f, 0.36f, 0.52f, 0.70f, 0.88f, 1.0f, 0.94f, 0.80f, 0.64f, 0.48f, 0.32f, 0.18f)
            return WaveformEnvelope(
                timings = LongArray(curve.size) { 55L },
                amplitudes = IntArray(curve.size) { i -> (peak * curve[i]).roundToInt().coerceIn(6, 255) },
            )
        }

        val light = (effectiveDrive(0.28f, strengthPercent) * 255f).roundToInt().coerceIn(14, 255)
        val mid = (effectiveDrive(0.62f, strengthPercent) * 255f).roundToInt().coerceIn(24, 255)
        val heavy = (effectiveDrive(1.00f, strengthPercent) * 255f).roundToInt().coerceIn(36, 255)
        return WaveformEnvelope(
            timings = longArrayOf(
                14L, 14L, 120L,
                16L, 22L, 24L, 20L, 115L,
                20L, 28L, 32L, 34L, 30L,
            ),
            amplitudes = intArrayOf(
                light, (light * 0.48f).roundToInt().coerceAtLeast(6), 0,
                mid, (mid * 0.88f).roundToInt().coerceAtLeast(8), (mid * 0.58f).roundToInt().coerceAtLeast(6), (mid * 0.26f).roundToInt().coerceAtLeast(4), 0,
                heavy, (heavy * 0.94f).roundToInt().coerceAtLeast(10), (heavy * 0.72f).roundToInt().coerceAtLeast(8), (heavy * 0.44f).roundToInt().coerceAtLeast(6), (heavy * 0.18f).roundToInt().coerceAtLeast(4),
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

    private fun downsampleCurvePoints(
        points: List<HapticCurvePoint>,
        maxInnerPoints: Int,
        durationMs: Int,
    ): List<HapticCurvePoint> {
        if (points.size <= maxInnerPoints) return points
        val result = ArrayList<HapticCurvePoint>(maxInnerPoints)
        for (i in 0 until maxInnerPoints) {
            val frac = i.toFloat() / (maxInnerPoints - 1).coerceAtLeast(1)
            val t = (frac * durationMs).roundToInt().toLong()
            val (amp, sharp) = interpolateCurve(points, t)
            result += HapticCurvePoint(timeMs = t, intensity = amp, sharpness = sharp)
        }
        return result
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
