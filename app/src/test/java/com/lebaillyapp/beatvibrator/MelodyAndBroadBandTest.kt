package com.lebaillyapp.beatvibrator

import com.lebaillyapp.beatvibrator.data.service.PostProcessingService
import com.lebaillyapp.beatvibrator.domain.HapticAnalysisMode
import com.lebaillyapp.beatvibrator.domain.HapticCapabilities
import com.lebaillyapp.beatvibrator.domain.HapticEcgSampler
import com.lebaillyapp.beatvibrator.domain.HapticFeelMode
import com.lebaillyapp.beatvibrator.domain.HapticTexture
import com.lebaillyapp.beatvibrator.domain.MelodyContourFrame
import com.lebaillyapp.beatvibrator.domain.MiHapticPatternBuilder
import com.lebaillyapp.beatvibrator.domain.VibrationProfile
import com.lebaillyapp.beatvibrator.domain.VibrationPulse
import com.lebaillyapp.beatvibrator.domain.dsp.SmartMusicHapticsEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin

class MelodyAndBroadBandTest {
    @Test
    fun broadSpectrumModeAt44100HzDetectsBassMidAndTrebleEvents() {
        val sampleRate = 44_100
        val engine = SmartMusicHapticsEngine(sampleRate)
        val pcm = FloatArray(sampleRate * 3)

        // 75 Hz bass kick at 400 ms, 660 Hz midrange attack at 1200 ms, 3200 Hz bright hit at 2000 ms
        val hits = listOf(400L to 75.0, 1200L to 660.0, 2000L to 3200.0)
        for ((timeMs, freq) in hits) {
            val start = (timeMs * sampleRate / 1000).toInt()
            val len = sampleRate * 12 / 100
            for (i in 0 until len) {
                val t = i.toDouble() / sampleRate
                pcm[start + i] += (0.35 * sin(2 * PI * freq * t) * exp(-16.0 * t)).toFloat()
            }
        }

        val broadBand = HapticAnalysisMode.BROAD.band!!
        val candidates = engine.analyzeWindow(pcm, 0L, 0, pcm.size, fixedBand = broadBand)
        assertTrue("Expected all 3 wide-spectrum hits detected, got ${candidates.size}", candidates.size >= 3)

        for ((expectedMs, _) in hits) {
            val closest = candidates.minBy { abs(it.timeMs - expectedMs) }
            assertTrue(
                "Broad spectrum missed hit near $expectedMs ms (closest ${closest.timeMs} ms)",
                abs(closest.timeMs - expectedMs) <= 75L,
            )
        }
    }

    @Test
    fun overdriveStrengthUpTo200PercentBoostsDriveAndEnvelopePower() {
        val midDrive100 = MiHapticPatternBuilder.effectiveDrive(0.45f, 100)
        val midDrive200 = MiHapticPatternBuilder.effectiveDrive(0.45f, 200)
        assertTrue("Expected 200% drive ($midDrive200) >> 100% drive ($midDrive100)", midDrive200 > midDrive100 + 0.30f)

        val punch = VibrationPulse(
            timeMs = 500L,
            intensity = 0.78f,
            durationMs = 100L,
            sharpness = 0.35f,
            attackSharpness = 0.80f,
            decayRatio = 0.70f,
            texture = HapticTexture.PUNCH,
        )
        val env100 = MiHapticPatternBuilder.buildWaveformEnvelope(punch, strengthPercent = 100)
        val env200 = MiHapticPatternBuilder.buildWaveformEnvelope(punch, strengthPercent = 200)
        val avg100 = env100.amplitudes.average()
        val avg200 = env200.amplitudes.average()
        assertTrue("Expected 200% mean waveform power ($avg200) > 100% ($avg100)", avg200 > avg100 * 1.25)

        val sampler100 = HapticEcgSampler(
            listOf(punch),
            VibrationProfile(audioDelayMs = 0, strengthPercent = 100),
            HapticCapabilities(miHapticAvailable = true),
        )
        val sampler200 = HapticEcgSampler(
            listOf(punch),
            VibrationProfile(audioDelayMs = 0, strengthPercent = 200),
            HapticCapabilities(miHapticAvailable = true),
        )
        val midTail100 = sampler100.sampleAt(555L).amplitude
        val midTail200 = sampler200.sampleAt(555L).amplitude
        assertTrue("Expected ECG to reflect 200% boost ($midTail200 > $midTail100)", midTail200 > midTail100 * 1.25f)
    }

    @Test
    fun melodyModeProducesContinuousFlowingContourForLegatoPhrase() = runBlocking {
        val sampleRate = 16_000
        val engine = SmartMusicHapticsEngine(sampleRate)
        val pcm = FloatArray(sampleRate * 3)

        // Continuous 1.2-second legato melody phrase from 400 ms to 1600 ms gliding smoothly from 330 Hz -> 880 Hz
        val start = (400 * sampleRate) / 1000
        val len = (1200 * sampleRate) / 1000
        var phase = 0.0
        for (i in 0 until len) {
            val progress = i.toDouble() / len
            val freq = 330.0 + 550.0 * progress
            val env = sin(PI * progress).coerceAtLeast(0.0)
            phase += 2.0 * PI * freq / sampleRate
            pcm[start + i] = (0.32 * (0.25 + 0.75 * env) * sin(phase)).toFloat()
        }

        val melodyFrames = mutableListOf<MelodyContourFrame>()
        engine.analyzeWindow(
            samples = pcm,
            offsetSamples = 0L,
            startSample = 0,
            endSample = pcm.size,
            fixedBand = null,
            onMelodyFrame = { timeMs, energy, sharpness, flatness ->
                melodyFrames += MelodyContourFrame(timeMs, energy, sharpness, flatness)
            },
        )
        // Downsample to 25 ms buckets as TrackHapticsAnalyzer does
        val bucketed = melodyFrames
            .groupBy { it.timeMs / 25L }
            .entries
            .sortedBy { it.key }
            .map { (bucket, list) ->
                val maxE = list.maxOf { it.energy }
                val avgS = list.map { it.sharpness }.average().toFloat()
                val maxF = list.maxOf { it.flatness }
                MelodyContourFrame(bucket * 25L, maxE, avgS, maxF)
            }

        val phrases = PostProcessingService().processMelodyContour(bucketed)
        assertTrue("Expected at least 1 continuous melody phrase, got ${phrases.size}", phrases.isNotEmpty())
        val mainPhrase = phrases.maxBy { it.durationMs }
        assertTrue("Expected continuous contour flag", mainPhrase.isContinuousContour)
        assertTrue("Expected sustained legato duration >= 850 ms, got ${mainPhrase.durationMs} ms", mainPhrase.durationMs >= 850L)

        // Pitch sharpness should rise from the opening of the glide to the end.
        assertTrue(
            "Expected rising pitch contour (${mainPhrase.curvePoints.first().sharpness} -> ${mainPhrase.curvePoints.last().sharpness})",
            mainPhrase.curvePoints.last().sharpness > mainPhrase.curvePoints.first().sharpness + 0.12f,
        )

        // HE 1.0 JSON must remain spec-compliant (<= 16 curve points, starting and ending at Intensity 0).
        val heJson = MiHapticPatternBuilder.buildPulseHeJson(mainPhrase, strengthPercent = 140)
        assertTrue(heJson.contains("\"Type\":\"continuous\""))
        assertTrue(heJson.contains("\"Curve\":[{\"Time\":0,\"Intensity\":0,"))
        assertTrue(heJson.contains("{\"Time\":${mainPhrase.durationMs},\"Intensity\":0,"))
        val curvePointsCount = Regex("\"Time\":").findAll(heJson).count()
        assertTrue("HE curve point count must be in 3..16, got $curvePointsCount", curvePointsCount in 3..16)

        // Android waveform must span the full continuous duration smoothly.
        val envelope = MiHapticPatternBuilder.buildWaveformEnvelope(mainPhrase, strengthPercent = 140)
        assertEquals(mainPhrase.durationMs, envelope.timings.sum())
        assertTrue("Expected smooth multi-step continuous waveform (>= 25 steps), got ${envelope.timings.size}", envelope.timings.size >= 25)

        // ECG sampler must stay continuously active right through the middle of the legato phrase.
        val sampler = HapticEcgSampler(
            phrases,
            VibrationProfile(audioDelayMs = 0, strengthPercent = 120, feelMode = HapticFeelMode.MELODY),
            HapticCapabilities(miHapticAvailable = true),
        )
        assertTrue("Expected continuous mid-phrase ECG output", sampler.sampleAt(1_000L).amplitude > 0.35f)
        assertEquals(0f, sampler.sampleAt(2_300L).amplitude, 1e-4f)
    }

    @Test
    fun longContinuousMelodySplitsSeamlesslyAtNaturalValley() = runBlocking {
        // 3.0 seconds continuous phrase (120 frames x 25 ms) with a gentle valley around 1200 ms (index 48)
        val frames = List(120) { i ->
            val timeMs = i * 25L
            val valley = if (i in 44..52) 0.10f else 0.32f
            MelodyContourFrame(timeMs = timeMs, energy = valley, sharpness = 0.55f, flatness = 0.15f)
        }
        val phrases = PostProcessingService().processMelodyContour(frames)
        assertTrue("Expected long 3s phrase split into >= 2 chunks, got ${phrases.size}", phrases.size >= 2)
        // Verify zero-gap seamless handoff between chunks.
        for (i in 0 until phrases.lastIndex) {
            val endOfCurrent = phrases[i].timeMs + phrases[i].durationMs
            assertEquals("Expected seamless handoff at chunk $i", phrases[i + 1].timeMs, endOfCurrent)
        }
    }
}
