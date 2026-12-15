package com.lebaillyapp.beatvibrator

import com.lebaillyapp.beatvibrator.data.service.PostProcessingService
import com.lebaillyapp.beatvibrator.domain.HapticCandidate
import com.lebaillyapp.beatvibrator.domain.HapticMusicalRole
import com.lebaillyapp.beatvibrator.domain.HapticTexture
import com.lebaillyapp.beatvibrator.domain.dsp.SmartMusicHapticsEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin

class SmartMusicHapticsEngineTest {
    private val sampleRate = 16_000

    @Test
    fun silenceProducesZeroCandidates() {
        val engine = SmartMusicHapticsEngine(sampleRate)
        val pcm = FloatArray(sampleRate * 2)
        val candidates = engine.analyzeWindow(pcm, 0L, 0, pcm.size, fixedBand = null)
        assertTrue("Expected no candidates for silence, got ${candidates.size}", candidates.isEmpty())
    }

    @Test
    fun quietSoloMelodyNotesAreCleanlyDetected() {
        val engine = SmartMusicHapticsEngine(sampleRate)
        val pcm = FloatArray(sampleRate * 3)
        val notes = listOf(400L to 440.0, 1000L to 554.37, 1600L to 659.25, 2200L to 880.0)
        for ((timeMs, freq) in notes) {
            val start = (timeMs * sampleRate / 1000).toInt()
            val len = sampleRate * 28 / 100
            for (i in 0 until len) {
                val t = i.toDouble() / sampleRate
                // Very quiet acoustic/piano-like note (0.018 amplitude), far below legacy fixed threshold.
                val env = (1.0 - exp(-90.0 * t)) * exp(-7.5 * t)
                pcm[start + i] += (0.018 * env * (sin(2 * PI * freq * t) + 0.35 * sin(2 * PI * freq * 2 * t))).toFloat()
            }
        }

        val candidates = engine.analyzeWindow(pcm, 0L, 0, pcm.size, fixedBand = null)
        assertTrue("Expected at least 4 quiet notes detected, got ${candidates.size}", candidates.size >= 4)
        for ((expectedMs, _) in notes) {
            val closest = candidates.minBy { abs(it.timeMs - expectedMs) }
            assertTrue(
                "Expected detection near $expectedMs ms, closest was ${closest.timeMs} ms",
                abs(closest.timeMs - expectedMs) <= 65L,
            )
        }
    }

    @Test
    fun noisyBackgroundStillLocksOntoMainMelodyAndTracksPitchSharpness() = runBlocking {
        val engine = SmartMusicHapticsEngine(sampleRate)
        val pcm = FloatArray(sampleRate * 3)
        val rng = Random(42L)
        // Continuous loud broadband background noise bed
        for (i in pcm.indices) {
            pcm[i] = ((rng.nextFloat() * 2f - 1f) * 0.14f)
        }

        // Clear rising main melody notes (C5 -> E5 -> G5 -> C6) over the noisy background
        val melody = listOf(450L to 523.25, 1050L to 659.25, 1650L to 783.99, 2250L to 1046.50)
        for ((timeMs, freq) in melody) {
            val start = (timeMs * sampleRate / 1000).toInt()
            val len = sampleRate * 25 / 100
            for (i in 0 until len) {
                val t = i.toDouble() / sampleRate
                val env = (1.0 - exp(-100.0 * t)) * exp(-6.5 * t)
                pcm[start + i] += (0.28 * env * (sin(2 * PI * freq * t) + 0.3 * sin(2 * PI * freq * 2 * t))).toFloat()
            }
        }

        val candidates = engine.analyzeWindow(pcm, 0L, 0, pcm.size, fixedBand = null)
        val pulses = PostProcessingService().processCandidates(candidates)

        // Should catch all 4 melody notes cleanly without spamming dozens of false noise hits.
        assertTrue("Expected 4..10 pulses over noisy bed, got ${pulses.size}", pulses.size in 4..10)
        val matched = melody.map { (expectedMs, _) ->
            val closest = pulses.minBy { abs(it.timeMs - expectedMs) }
            assertTrue(
                "Expected melody note near $expectedMs ms, closest was ${closest.timeMs} ms",
                abs(closest.timeMs - expectedMs) <= 75L,
            )
            closest
        }
        assertTrue(
            "Expected high note (${matched.last().sharpness}) sharper than low note (${matched.first().sharpness})",
            matched.last().sharpness > matched.first().sharpness + 0.08f,
        )
    }

    @Test
    fun alternatingKickAndSnareGrooveProducesDistinctTactileSignatures() = runBlocking {
        val engine = SmartMusicHapticsEngine(sampleRate)
        val pcm = FloatArray(sampleRate * 3)
        val rng = Random(99L)

        // 120 BPM groove: Kick at 400, 1400, 2400 ms; Snare at 900, 1900 ms
        val kicks = listOf(400L, 1400L, 2400L)
        val snares = listOf(900L, 1900L)

        for (timeMs in kicks) {
            val start = (timeMs * sampleRate / 1000).toInt()
            val len = sampleRate * 14 / 100
            for (i in 0 until len) {
                val t = i.toDouble() / sampleRate
                val freq = 55.0 + 45.0 * exp(-25.0 * t)
                pcm[start + i] += (0.45 * sin(2 * PI * freq * t) * exp(-14.0 * t)).toFloat()
            }
        }
        for (timeMs in snares) {
            val start = (timeMs * sampleRate / 1000).toInt()
            val len = sampleRate * 6 / 100
            var prev = 0f
            for (i in 0 until len) {
                val t = i.toDouble() / sampleRate
                // High-passed crisp noise burst simulating a snare crack
                val white = (rng.nextFloat() * 2f - 1f)
                val highPassed = white - prev * 0.85f
                prev = white
                pcm[start + i] += (0.38 * highPassed * exp(-42.0 * t)).toFloat()
            }
        }

        val candidates = engine.analyzeWindow(pcm, 0L, 0, pcm.size, fixedBand = null)
        val pulses = PostProcessingService().processCandidates(candidates)
        assertTrue("Expected at least 5 groove hits, got ${pulses.size}", pulses.size >= 5)

        val kickPulses = kicks.map { t -> pulses.minBy { abs(it.timeMs - t) } }
        val snarePulses = snares.map { t -> pulses.minBy { abs(it.timeMs - t) } }

        for ((expected, hit) in kicks.zip(kickPulses)) {
            assertTrue("Kick near $expected ms missed (got ${hit.timeMs})", abs(hit.timeMs - expected) <= 65L)
            assertEquals(HapticTexture.PUNCH, hit.texture)
        }
        for ((expected, hit) in snares.zip(snarePulses)) {
            assertTrue("Snare near $expected ms missed (got ${hit.timeMs})", abs(hit.timeMs - expected) <= 65L)
        }

        val avgKickSharpness = kickPulses.map { it.sharpness }.average()
        val avgSnareSharpness = snarePulses.map { it.sharpness }.average()
        assertTrue(
            "Expected snares ($avgSnareSharpness) substantially crisper than kicks ($avgKickSharpness)",
            avgSnareSharpness > avgKickSharpness + 0.35,
        )
    }

    @Test
    fun postProcessingSculptsBreathingGapsAndLimitsExcessiveDensity() = runBlocking {
        // Rapid burst of 12 candidates inside 1 second with long natural durations
        val crowded = (0 until 12).map { idx ->
            HapticCandidate(
                timeMs = 100L + idx * 75L,
                rawRms = if (idx % 3 == 0) 0.35f else 0.12f,
                peakAmplitude = 0.4f,
                sharpness = 0.5f,
                attackSharpness = 0.7f,
                naturalDurationMs = 140L,
                decayRatio = 0.7f,
                saliency = if (idx % 3 == 0) 0.9f else 0.35f,
                role = HapticMusicalRole.GROOVE,
            )
        }

        val pulses = PostProcessingService().processCandidates(crowded)
        // Anti-mud density cap keeps at most 7 most salient hits inside a 1-second span.
        assertTrue("Expected <= 7 pulses per second, got ${pulses.size}", pulses.size <= 7)

        // Every consecutive pair must preserve a clean breathing pause (>= 22 ms or minimum 18 ms duration).
        for (i in 0 until pulses.size - 1) {
            val gap = pulses[i + 1].timeMs - pulses[i].timeMs
            assertTrue(
                "Pulse $i duration ${pulses[i].durationMs}ms collided with gap ${gap}ms",
                pulses[i].durationMs <= (gap - 22L).coerceAtLeast(18L),
            )
        }
    }
}
