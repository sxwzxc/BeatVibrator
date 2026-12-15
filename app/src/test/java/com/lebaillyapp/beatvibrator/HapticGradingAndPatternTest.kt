package com.lebaillyapp.beatvibrator

import com.lebaillyapp.beatvibrator.data.service.DspAnalysisService
import com.lebaillyapp.beatvibrator.data.service.HAPTIC_CANDIDATE_THRESHOLD
import com.lebaillyapp.beatvibrator.data.service.PostProcessingService
import com.lebaillyapp.beatvibrator.data.service.extractHapticCandidates
import com.lebaillyapp.beatvibrator.domain.FrequencyBand
import com.lebaillyapp.beatvibrator.domain.HapticCandidate
import com.lebaillyapp.beatvibrator.domain.HapticTexture
import com.lebaillyapp.beatvibrator.domain.MiHapticPatternBuilder
import com.lebaillyapp.beatvibrator.domain.VibrationPulse
import com.lebaillyapp.beatvibrator.domain.audioProcess.DecodingResult
import com.lebaillyapp.beatvibrator.domain.dsp.BpmDetector
import com.lebaillyapp.beatvibrator.domain.dsp.ButterworthFilter
import com.lebaillyapp.beatvibrator.domain.dsp.DspConfig
import com.lebaillyapp.beatvibrator.domain.dsp.FFT
import com.lebaillyapp.beatvibrator.domain.dsp.OnsetDetector
import com.lebaillyapp.beatvibrator.domain.dsp.RmsCalculator
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

class HapticGradingAndPatternTest {
    @Test
    fun processCandidatesPreservesFineGrainedDynamicLevelsAcrossQuietToLoud() = runBlocking {
        // 12 evenly spaced hits ramping from very soft (0.025) to loud drop (0.48)
        val rawLevels = listOf(0.025f, 0.038f, 0.055f, 0.078f, 0.105f, 0.14f, 0.185f, 0.235f, 0.295f, 0.36f, 0.42f, 0.48f)
        val candidates = rawLevels.mapIndexed { idx, rms ->
            HapticCandidate(
                timeMs = idx * 450L,
                rawRms = rms,
                peakAmplitude = rms * 1.6f,
                sharpness = 0.25f + idx * 0.05f,
                attackSharpness = 0.7f,
                naturalDurationMs = 70L,
                decayRatio = 0.65f,
            )
        }

        val pulses = PostProcessingService().processCandidates(candidates)
        assertEquals(rawLevels.size, pulses.size)

        // Quiet hits must stay gently low while loud hits reach near-full strength.
        assertTrue("Expected soft opening beat <= 0.28, got ${pulses.first().intensity}", pulses.first().intensity <= 0.28f)
        assertTrue("Expected loud peak beat >= 0.90, got ${pulses.last().intensity}", pulses.last().intensity >= 0.90f)

        // Intensity should increase monotonically and produce many distinct perceptual levels.
        for (i in 1 until pulses.size) {
            assertTrue(
                "Expected monotonic intensity at $i (${pulses[i - 1].intensity} -> ${pulses[i].intensity})",
                pulses[i].intensity > pulses[i - 1].intensity,
            )
        }
        val distinctLevels = pulses.map { it.level }.distinct().size
        assertTrue("Expected at least 10 distinct levels, got $distinctLevels", distinctLevels >= 10)
    }

    @Test
    fun processCandidatesClassifiesTransientPunchAndSustainedTextures() = runBlocking {
        val candidates = listOf(
            HapticCandidate(100L, 0.20f, 0.45f, sharpness = 0.85f, attackSharpness = 0.88f, naturalDurationMs = 28L, decayRatio = 0.72f),
            HapticCandidate(500L, 0.35f, 0.65f, sharpness = 0.32f, attackSharpness = 0.78f, naturalDurationMs = 95L, decayRatio = 0.75f),
            HapticCandidate(1000L, 0.28f, 0.36f, sharpness = 0.20f, attackSharpness = 0.24f, naturalDurationMs = 170L, decayRatio = 0.55f, isSwell = true),
        )
        val pulses = PostProcessingService().processCandidates(candidates)
        assertEquals(3, pulses.size)
        assertEquals(HapticTexture.TRANSIENT, pulses[0].texture)
        assertEquals(HapticTexture.PUNCH, pulses[1].texture)
        assertEquals(HapticTexture.SUSTAINED, pulses[2].texture)
    }

    @Test
    fun extractHapticCandidatesSeparatesLowBassFromHighMidSharpness() = runBlocking {
        val sampleRate = 16_000
        val band = FrequencyBand(40, 3_500)
        val config = DspConfig(lowPassCutoff = band.highHz.toFloat(), onsetThreshold = HAPTIC_CANDIDATE_THRESHOLD)
        val dsp = DspAnalysisService(
            ButterworthFilter(config.lowPassCutoff), RmsCalculator(), OnsetDetector(), FFT(), BpmDetector(), config,
        )

        val pcm = FloatArray(sampleRate * 2)
        // Low 75 Hz sub-bass hit at 300 ms
        val lowStart = (300 * sampleRate) / 1000
        repeat(sampleRate * 12 / 100) { i ->
            val t = i.toDouble() / sampleRate
            pcm[lowStart + i] = (0.35 * sin(2 * PI * 75 * t) * exp(-14 * t)).toFloat()
        }
        // Crisp 1600 Hz mid-high attack at 1100 ms
        val highStart = (1100 * sampleRate) / 1000
        repeat(sampleRate * 5 / 100) { i ->
            val t = i.toDouble() / sampleRate
            pcm[highStart + i] = (0.35 * sin(2 * PI * 1600 * t) * exp(-35 * t)).toFloat()
        }

        val decoded = DecodingResult(listOf(pcm), sampleRate, 1, pcm.size.toLong(), 2f, 0L)
        val analysis = dsp.analyseAudio(decoded, estimateTempo = false, highPassHz = band.lowHz)
        val candidates = extractHapticCandidates(analysis, 0L, 0, pcm.size, band)
            .filter { !it.isSwell }

        assertTrue("Expected at least 2 onset candidates, got ${candidates.size}", candidates.size >= 2)
        val lowCandidate = candidates.minBy { kotlin.math.abs(it.timeMs - 300L) }
        val highCandidate = candidates.minBy { kotlin.math.abs(it.timeMs - 1100L) }
        assertTrue(
            "Expected high-mid hit (${highCandidate.sharpness}) sharper than low bass (${lowCandidate.sharpness})",
            highCandidate.sharpness > lowCandidate.sharpness + 0.2f,
        )
    }

    @Test
    fun miHapticHeJsonMatchesOfficialSpecConstraints() {
        val tap = VibrationPulse(
            timeMs = 200L,
            intensity = 0.65f,
            durationMs = 26L,
            sharpness = 0.85f,
            attackSharpness = 0.90f,
            texture = HapticTexture.TRANSIENT,
        )
        val tapJson = MiHapticPatternBuilder.buildPulseHeJson(tap, strengthPercent = 100)
        assertTrue(tapJson.contains("\"Version\":1"))
        assertTrue(tapJson.contains("\"Type\":\"transient\""))
        assertEquals(1, Regex("\"Event\":").findAll(tapJson).count())

        val punch = VibrationPulse(
            timeMs = 500L,
            intensity = 0.78f,
            durationMs = 110L,
            sharpness = 0.42f,
            attackSharpness = 0.85f,
            decayRatio = 0.70f,
            texture = HapticTexture.PUNCH,
        )
        val heJson = MiHapticPatternBuilder.buildPulseHeJson(punch, strengthPercent = 100)

        assertTrue(heJson.contains("\"Version\":1"))
        assertTrue(heJson.contains("\"Type\":\"continuous\""))
        assertTrue(heJson.contains("\"Curve\":[{\"Time\":0,\"Intensity\":0,"))
        assertTrue(heJson.contains("{\"Time\":110,\"Intensity\":0,"))
        // Strict HE 1.0: single non-overlapping event with exactly 4 Curve control points.
        assertEquals(1, Regex("\"Event\":").findAll(heJson).count())
        assertEquals(4, Regex("\"Time\":").findAll(heJson).count())

        val previewJson = MiHapticPatternBuilder.buildPreviewHeJson(strengthPercent = 90)
        val previewEvents = Regex("\"Event\":").findAll(previewJson).count()
        assertTrue("Preview event count must be in 1..16, got $previewEvents", previewEvents in 1..16)
        val previewRelTimes = Regex("\"RelativeTime\":(\\d+)").findAll(previewJson).map { it.groupValues[1].toInt() }.toList()
        assertEquals("Preview events must have strictly distinct non-overlapping RelativeTime", previewRelTimes.size, previewRelTimes.distinct().size)
    }

    @Test
    fun waveformEnvelopeProducesNonFlatMultiStepCurves() {
        val punch = VibrationPulse(
            timeMs = 200L,
            intensity = 0.85f,
            durationMs = 96L,
            sharpness = 0.35f,
            attackSharpness = 0.82f,
            decayRatio = 0.72f,
            texture = HapticTexture.PUNCH,
        )
        val envelope = MiHapticPatternBuilder.buildWaveformEnvelope(punch, strengthPercent = 100)
        assertEquals(envelope.timings.size, envelope.amplitudes.size)
        assertTrue("Expected multi-segment waveform, got ${envelope.timings.size}", envelope.timings.size >= 5)
        assertEquals(96L, envelope.timings.sum())
        assertTrue(envelope.timings.all { it > 0L })
        assertTrue(envelope.amplitudes.all { it in 1..255 })
        assertTrue(
            "Expected decaying envelope tail (${envelope.amplitudes.last()} < ${envelope.amplitudes.max()})",
            envelope.amplitudes.last() < envelope.amplitudes.max(),
        )
    }
}
