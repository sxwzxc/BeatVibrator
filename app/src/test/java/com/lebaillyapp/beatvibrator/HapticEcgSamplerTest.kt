package com.lebaillyapp.beatvibrator

import com.lebaillyapp.beatvibrator.domain.HapticCapabilities
import com.lebaillyapp.beatvibrator.domain.HapticCurvePoint
import com.lebaillyapp.beatvibrator.domain.HapticEcgSampler
import com.lebaillyapp.beatvibrator.domain.HapticFeelMode
import com.lebaillyapp.beatvibrator.domain.HapticOutputMode
import com.lebaillyapp.beatvibrator.domain.HapticResponseCurve
import com.lebaillyapp.beatvibrator.domain.HapticTexture
import com.lebaillyapp.beatvibrator.domain.TrackSpectrogram
import com.lebaillyapp.beatvibrator.domain.VibrationProfile
import com.lebaillyapp.beatvibrator.domain.VibrationPulse
import com.lebaillyapp.beatvibrator.domain.dsp.SmartMusicHapticsEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class HapticEcgSamplerTest {
    private val defaultCaps = HapticCapabilities(miHapticAvailable = true)

    @Test
    fun samplerMatchesMotorTimingSensitivityAndStrengthExactly() {
        val soft = VibrationPulse(timeMs = 500L, intensity = 0.20f, durationMs = 60L, sharpness = 0.7f, texture = HapticTexture.TRANSIENT)
        val strong = VibrationPulse(timeMs = 1_000L, intensity = 0.90f, durationMs = 100L, sharpness = 0.25f, texture = HapticTexture.PUNCH)
        val profile = VibrationProfile(
            enabled = true,
            strengthPercent = 80,
            sensitivityPercent = 50, // threshold = 0.68 - 0.31 = 0.37 -> filters out soft (0.20)
            lengthPercent = 120,     // strong duration becomes 120 ms
            timingMs = 100,          // strong fires at 1100 ms
            outputMode = HapticOutputMode.MIHAPTIC_WAVEFORM,
            responseCurve = HapticResponseCurve.LOGARITHMIC,
        )

        val sampler = HapticEcgSampler(listOf(soft, strong), profile, defaultCaps)

        // Filtered-out soft hit must remain completely flat.
        assertEquals(0f, sampler.sampleAt(600L).amplitude, 1e-4f)
        assertEquals(0, sampler.sampleAt(600L).level)

        // Before shifted onset (1090 ms) -> silent.
        assertEquals(0f, sampler.sampleAt(1_090L).amplitude, 1e-4f)

        // Near attack peak of shifted strong pulse (~1118 ms) -> logarithmic curve scaled by 80% strength (~0.55).
        val peak = sampler.sampleBucketPeak(1_100L, 1_130L)
        assertTrue("Expected log peak in 0.48..0.68, got ${peak.amplitude}", peak.amplitude in 0.48f..0.68f)
        assertTrue("Expected level >= 16, got ${peak.level}", peak.level >= 16)

        // Linear curve at the same intensity produces a higher mid-high value (~0.72).
        val linearSampler = HapticEcgSampler(
            listOf(soft, strong),
            profile.copy(responseCurve = HapticResponseCurve.LINEAR),
            defaultCaps,
        )
        val linearPeak = linearSampler.sampleBucketPeak(1_100L, 1_130L)
        assertTrue("Expected linear peak (${linearPeak.amplitude}) > log peak (${peak.amplitude})", linearPeak.amplitude > peak.amplitude + 0.10f)

        // Tail near end of 120 ms duration (1205 ms) must decay below peak, and after 1225 ms return to zero.
        val tail = sampler.sampleAt(1_205L)
        assertTrue("Expected tail (${tail.amplitude}) < peak (${peak.amplitude})", tail.amplitude > 0.01f && tail.amplitude < peak.amplitude)
        assertEquals(0f, sampler.sampleAt(1_225L).amplitude, 1e-4f)
    }

    @Test
    fun disabledProfileProducesFlatBaseline() {
        val pulse = VibrationPulse(timeMs = 400L, intensity = 1f, durationMs = 100L, texture = HapticTexture.PUNCH)
        val sampler = HapticEcgSampler(listOf(pulse), VibrationProfile(enabled = false), defaultCaps)
        assertEquals(0f, sampler.sampleBucketPeak(400L, 650L).amplitude, 1e-4f)
    }

    @Test
    fun bucketPeakPreservesShortTransientSpikes() {
        val crisp = VibrationPulse(
            timeMs = 1_000L,
            intensity = 0.85f,
            durationMs = 20L,
            sharpness = 0.90f,
            attackSharpness = 0.95f,
            texture = HapticTexture.TRANSIENT,
        )
        val profile = VibrationProfile(timingMs = 0, strengthPercent = 100, sensitivityPercent = 100)
        val sampler = HapticEcgSampler(listOf(crisp), profile, defaultCaps)

        val bucket = sampler.sampleBucketPeak(995L, 1_025L)
        assertTrue("Short 20 ms transient spike must not be missed (got ${bucket.amplitude})", bucket.amplitude >= 0.55f)
        assertEquals(HapticTexture.TRANSIENT, bucket.texture)
    }

    @Test
    fun spectrogramCaptureSeparatesLowBassAndHighToneBands() {
        val sampleRate = 16_000
        val engine = SmartMusicHapticsEngine(sampleRate)
        val pcm = FloatArray(sampleRate * 2)
        // First half: pure 75 Hz bass; second half: pure 2400 Hz tone.
        for (i in 0 until sampleRate) {
            pcm[i] = (0.4 * sin(2 * PI * 75 * i / sampleRate)).toFloat()
        }
        for (i in sampleRate until pcm.size) {
            pcm[i] = (0.4 * sin(2 * PI * 2400 * i / sampleRate)).toFloat()
        }

        val lowSums = FloatArray(TrackSpectrogram.DEFAULT_BAND_COUNT)
        val highSums = FloatArray(TrackSpectrogram.DEFAULT_BAND_COUNT)
        engine.analyzeWindow(pcm, 0L, 0, pcm.size, fixedBand = null, onSpectrumFrame = { timeMs, bands ->
            if (timeMs in 200L..800L) {
                for (b in bands.indices) lowSums[b] += bands[b]
            } else if (timeMs in 1_200L..1_800L) {
                for (b in bands.indices) highSums[b] += bands[b]
            }
        })

        val lowPeakBand = lowSums.indices.maxBy { lowSums[it] }
        val highPeakBand = highSums.indices.maxBy { highSums[it] }
        assertTrue(
            "Expected 2400 Hz peak band ($highPeakBand) far above 75 Hz peak band ($lowPeakBand)",
            highPeakBand >= lowPeakBand + 10,
        )
    }

    @Test
    fun lowerSensitivityDemandsHigherBandIntensityInBothBeatAndMelodyModes() {
        // Threshold rises strictly as sensitivity decreases (100% -> 0.04, 0% -> 0.92).
        val highSensThreshold = VibrationProfile(sensitivityPercent = 100).sensitivityThreshold()
        val midSensThreshold = VibrationProfile(sensitivityPercent = 50).sensitivityThreshold()
        val lowSensThreshold = VibrationProfile(sensitivityPercent = 0).sensitivityThreshold()
        assertEquals(0.04f, highSensThreshold, 1e-4f)
        assertEquals(0.48f, midSensThreshold, 1e-4f)
        assertEquals(0.92f, lowSensThreshold, 1e-4f)

        // Melody phrase sweeping smoothly from 0.25 -> 0.95 -> 0.25 over 1000 ms
        val phrase = VibrationPulse(
            timeMs = 1_000L,
            intensity = 0.95f,
            durationMs = 1_000L,
            texture = HapticTexture.SUSTAINED,
            curvePoints = listOf(
                HapticCurvePoint(0L, 0.26f, 0.4f),
                HapticCurvePoint(500L, 1.00f, 0.7f),
                HapticCurvePoint(1_000L, 0.26f, 0.4f),
            ),
        )

        // At 30% sensitivity (threshold = 0.656), quiet start (0.25) and quiet end (0.25) must be gated to 0,
        // while the loud crescendo peak (0.95) still triggers cleanly.
        val strictSampler = HapticEcgSampler(
            pulses = listOf(phrase),
            profile = VibrationProfile(timingMs = 0, sensitivityPercent = 30, feelMode = HapticFeelMode.MELODY),
            capabilities = defaultCaps,
        )
        assertEquals(0f, strictSampler.sampleAt(1_020L).amplitude, 1e-4f)
        assertTrue("Loud peak (0.95) must exceed 30% sensitivity gate", strictSampler.sampleAt(1_500L).amplitude > 0.50f)
        assertEquals(0f, strictSampler.sampleAt(1_980L).amplitude, 1e-4f)

        // At 90% sensitivity (threshold = 0.128), even the gentle opening (0.25) triggers.
        val relaxedSampler = HapticEcgSampler(
            pulses = listOf(phrase),
            profile = VibrationProfile(timingMs = 0, sensitivityPercent = 90, feelMode = HapticFeelMode.MELODY),
            capabilities = defaultCaps,
        )
        assertTrue("Gentle opening (0.25) should trigger at 90% sensitivity", relaxedSampler.sampleAt(1_020L).amplitude > 0.04f)
    }
}
