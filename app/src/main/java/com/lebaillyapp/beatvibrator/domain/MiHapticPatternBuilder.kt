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
 * from multi-dimensional [VibrationPulse] descriptors.
 */
internal object MiHapticPatternBuilder {
    private const val HE_CREATED_DATE = "2026-12-14"
    private const val MAX_HE_EVENTS = 16

    fun buildPulseHeJson(pulse: VibrationPulse, strengthPercent: Int): String {
        val scaled = scaledIntensity(pulse.intensity, strengthPercent)
        val baseIntensity = (scaled * 100f).roundToInt().coerceIn(5, 100)
        val baseFrequency = (12f + pulse.sharpness.coerceIn(0f, 1f) * 86f).roundToInt().coerceIn(0, 100)
        val durationMs = pulse.durationMs.coerceIn(20L, 450L).toInt()
        val events = mutableListOf<String>()

        when (pulse.texture) {
            HapticTexture.TRANSIENT -> {
                events += transientEventJson(
                    relativeTimeMs = 0,
                    intensity = baseIntensity,
                    frequency = baseFrequency,
                )
            }

            HapticTexture.PUNCH -> {
                val attackIntensity = (baseIntensity * (0.78f + 0.22f * pulse.attackSharpness.coerceIn(0f, 1f)))
                    .roundToInt()
                    .coerceIn(6, 100)
                val attackFreq = (baseFrequency + 14).coerceIn(0, 100)
                events += transientEventJson(
                    relativeTimeMs = 0,
                    intensity = attackIntensity,
                    frequency = attackFreq,
                )

                if (durationMs >= 28) {
                    val bodyIntensity = (baseIntensity * 0.92f).roundToInt().coerceIn(5, 100)
                    val bodyFreq = (baseFrequency - 8).coerceIn(0, 100)
                    val attackTime = (durationMs * (1f - pulse.decayRatio.coerceIn(0.35f, 0.88f)) * 0.45f)
                        .roundToInt()
                        .coerceIn(6, (durationMs / 3).coerceAtLeast(6))
                    val midTime = (attackTime + (durationMs - attackTime) * 0.45f)
                        .roundToInt()
                        .coerceIn(attackTime + 4, (durationMs - 4).coerceAtLeast(attackTime + 4))
                    val pitchDrop = (-(12 + (1f - pulse.sharpness.coerceIn(0f, 1f)) * 18f)).roundToInt()
                    val curve = listOf(
                        CurvePoint(0, 0f, 10),
                        CurvePoint(attackTime, 1f, 4),
                        CurvePoint(midTime, 0.42f, pitchDrop / 2),
                        CurvePoint(durationMs, 0f, pitchDrop),
                    )
                    events += continuousEventJson(
                        relativeTimeMs = 0,
                        durationMs = durationMs,
                        intensity = bodyIntensity,
                        frequency = bodyFreq,
                        curve = curve,
                    )
                }
            }

            HapticTexture.SUSTAINED -> {
                val swellDuration = durationMs.coerceAtLeast(40)
                val riseTime = (swellDuration * (0.28f + 0.14f * (1f - pulse.attackSharpness.coerceIn(0f, 1f))))
                    .roundToInt()
                    .coerceIn(10, swellDuration / 2)
                val holdTime = (swellDuration * 0.68f)
                    .roundToInt()
                    .coerceIn(riseTime + 6, (swellDuration - 8).coerceAtLeast(riseTime + 6))
                val curve = listOf(
                    CurvePoint(0, 0f, -8),
                    CurvePoint(riseTime, 0.96f, 6),
                    CurvePoint(holdTime, 0.72f, 0),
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
     * Builds a 3-tier graded demo pattern (light crisp tap -> medium punch -> deep heavy thump)
     * so the user can feel multi-level nuance directly from the settings dialog.
     */
    fun buildPreviewHeJson(strengthPercent: Int): String {
        val scale = (strengthPercent / 100f).coerceIn(0.1f, 1f)
        val light = (26f * scale).roundToInt().coerceIn(6, 100)
        val medium = (60f * scale).roundToInt().coerceIn(10, 100)
        val heavy = (96f * scale).roundToInt().coerceIn(14, 100)
        val events = listOf(
            transientEventJson(relativeTimeMs = 0, intensity = light, frequency = 82),
            transientEventJson(relativeTimeMs = 150, intensity = medium, frequency = 54),
            continuousEventJson(
                relativeTimeMs = 150,
                durationMs = 75,
                intensity = (medium * 0.85f).roundToInt().coerceIn(6, 100),
                frequency = 44,
                curve = listOf(
                    CurvePoint(0, 0f, 8),
                    CurvePoint(14, 0.95f, 0),
                    CurvePoint(44, 0.40f, -10),
                    CurvePoint(75, 0f, -16),
                ),
            ),
            transientEventJson(relativeTimeMs = 340, intensity = heavy, frequency = 36),
            continuousEventJson(
                relativeTimeMs = 340,
                durationMs = 140,
                intensity = heavy,
                frequency = 24,
                curve = listOf(
                    CurvePoint(0, 0f, 12),
                    CurvePoint(20, 1.0f, 4),
                    CurvePoint(82, 0.48f, -14),
                    CurvePoint(140, 0f, -24),
                ),
            ),
        )
        return wrapHeDocument("BeatVibrator graded preview", events)
    }

    /**
     * Generates a multi-segment Android amplitude envelope (1..255) that preserves fine-grained
     * attack, body, and decay character on standard Android LRA motors.
     */
    fun buildWaveformEnvelope(
        pulse: VibrationPulse,
        strengthPercent: Int,
        continuousMode: Boolean = false,
    ): WaveformEnvelope {
        val scaled = scaledIntensity(pulse.intensity, strengthPercent)
        val peakAmplitude = (scaled * 255f).roundToInt().coerceIn(8, 255)
        val totalMs = pulse.durationMs.coerceIn(18L, 320L)

        if (totalMs <= 22L) {
            val attackMs = (totalMs / 3L).coerceAtLeast(5L)
            val tailMs = (totalMs - attackMs).coerceAtLeast(6L)
            return WaveformEnvelope(
                timings = longArrayOf(attackMs, tailMs),
                amplitudes = intArrayOf(peakAmplitude, (peakAmplitude * 0.42f).roundToInt().coerceIn(4, 255)),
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
        val amplitudes = IntArray(segmentCount) { index ->
            val progress = (index + 0.5f) / segmentCount.toFloat()
            val shape = when {
                continuousMode || pulse.texture == HapticTexture.SUSTAINED -> {
                    val bell = sin(PI * progress.toDouble()).toFloat().coerceAtLeast(0f)
                    val warmth = 0.18f + 0.82f * bell.pow(0.75f)
                    warmth
                }

                pulse.texture == HapticTexture.TRANSIENT -> {
                    val decayRate = 2.6f + attackSharpness * 1.4f
                    if (index == 0) 1f else exp((-decayRate * progress).toDouble()).toFloat()
                }

                else -> {
                    val peakPos = ((1f - decayRatio) * 0.45f).coerceIn(0.08f, 0.30f)
                    if (progress <= peakPos) {
                        0.68f + 0.32f * (progress / peakPos)
                    } else {
                        val tailProgress = ((progress - peakPos) / (1f - peakPos)).coerceIn(0f, 1f)
                        val decayRate = 2.0f + (1f - decayRatio) * 1.6f
                        exp((-decayRate * tailProgress).toDouble()).toFloat()
                    }
                }
            }
            (peakAmplitude * shape).roundToInt().coerceIn(1, 255)
        }

        return WaveformEnvelope(timings = timings, amplitudes = amplitudes)
    }

    fun buildPreviewEnvelope(strengthPercent: Int): WaveformEnvelope {
        val scale = (strengthPercent / 100f).coerceIn(0.1f, 1f)
        val light = (52f * scale).roundToInt().coerceIn(10, 255)
        val mid = (138f * scale).roundToInt().coerceIn(16, 255)
        val heavy = (250f * scale).roundToInt().coerceIn(24, 255)
        return WaveformEnvelope(
            timings = longArrayOf(
                14L, 14L, 120L,
                16L, 20L, 22L, 20L, 115L,
                18L, 26L, 30L, 32L, 30L,
            ),
            amplitudes = intArrayOf(
                light, (light * 0.4f).roundToInt().coerceAtLeast(4), 0,
                mid, (mid * 0.82f).roundToInt().coerceAtLeast(6), (mid * 0.48f).roundToInt().coerceAtLeast(4), (mid * 0.2f).roundToInt().coerceAtLeast(2), 0,
                heavy, (heavy * 0.9f).roundToInt().coerceAtLeast(8), (heavy * 0.62f).roundToInt().coerceAtLeast(6), (heavy * 0.34f).roundToInt().coerceAtLeast(4), (heavy * 0.14f).roundToInt().coerceAtLeast(2),
            ),
        )
    }

    private fun scaledIntensity(intensity: Float, strengthPercent: Int): Float {
        val clampedIntensity = intensity.coerceIn(0.04f, 1f)
        val clampedStrength = (strengthPercent / 100f).coerceIn(0.1f, 1f)
        // Mild perceptual response curve so subtle levels remain distinct across the full slider range.
        return (clampedIntensity.pow(1.08f) * clampedStrength).coerceIn(0.04f, 1f)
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
