package com.lebaillyapp.beatvibrator

import com.lebaillyapp.beatvibrator.data.service.DspAnalysisService
import com.lebaillyapp.beatvibrator.data.service.HAPTIC_CANDIDATE_THRESHOLD
import com.lebaillyapp.beatvibrator.data.service.PostProcessingService
import com.lebaillyapp.beatvibrator.data.service.weightedOnsets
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
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin

class TrackHapticsAnalysisTest {
    private val sampleRate = 16_000
    private val config = DspConfig(onsetThreshold = HAPTIC_CANDIDATE_THRESHOLD)
    private val dsp = DspAnalysisService(
        ButterworthFilter(config.lowPassCutoff), RmsCalculator(), OnsetDetector(), FFT(), BpmDetector(), config,
    )

    @Test
    fun pulsesStayNearBassAttacksAndIncludeTheWindowOffset() = runBlocking {
        val pcm = FloatArray(sampleRate * 2)
        val kickTimes = listOf(350L, 950L)
        for (time in kickTimes) {
            val start = (time * sampleRate / 1000).toInt()
            repeat(sampleRate * 11 / 100) { i ->
                val t = i.toDouble() / sampleRate
                pcm[start + i] = (0.072 * sin(2 * PI * 80 * t) * exp(-18 * t)).toFloat()
            }
        }
        val analysis = dsp.analyseAudio(decode(pcm), estimateTempo = false)
        val events = weightedOnsets(analysis, sampleRate.toLong(), 0, pcm.size)
        val pulses = PostProcessingService().processOnsets(events)

        assertEquals(2, pulses.size)
        for ((expected, pulse) in kickTimes.zip(pulses)) {
            assertTrue(abs(pulse.timeMs - (1000L + expected)) <= 40L)
            assertTrue(pulse.intensity in 0.15f..1f)
            assertTrue(pulse.durationMs in 40L..100L)
        }
        assertEquals(1, weightedOnsets(analysis, 0L, sampleRate / 2, pcm.size).size)
    }

    @Test
    fun silenceDoesNotProducePulses() = runBlocking {
        val pcm = FloatArray(sampleRate)
        val analysis = dsp.analyseAudio(decode(pcm), estimateTempo = false)
        assertTrue(weightedOnsets(analysis, 0L, 0, pcm.size).isEmpty())
    }

    private fun decode(samples: FloatArray) = DecodingResult(
        listOf(samples), sampleRate, 1, samples.size.toLong(), samples.size.toFloat() / sampleRate, 0L,
    )
}
