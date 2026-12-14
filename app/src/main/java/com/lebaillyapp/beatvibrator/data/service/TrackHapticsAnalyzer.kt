package com.lebaillyapp.beatvibrator.data.service

import android.net.Uri
import com.lebaillyapp.beatvibrator.domain.FrequencyBand
import com.lebaillyapp.beatvibrator.domain.VibrationPulse
import com.lebaillyapp.beatvibrator.domain.audioProcess.DecodingResult
import com.lebaillyapp.beatvibrator.domain.dsp.AnalysisResult
import com.lebaillyapp.beatvibrator.domain.dsp.BpmDetector
import com.lebaillyapp.beatvibrator.domain.dsp.ButterworthFilter
import com.lebaillyapp.beatvibrator.domain.dsp.DspConfig
import com.lebaillyapp.beatvibrator.domain.dsp.FFT
import com.lebaillyapp.beatvibrator.domain.dsp.OnsetDetector
import com.lebaillyapp.beatvibrator.domain.dsp.RmsCalculator
import javax.inject.Inject

// Gather quieter attacks once; playback sensitivity can then filter them without decoding again.
internal const val HAPTIC_CANDIDATE_THRESHOLD = 0.045f

class TrackHapticsAnalyzer @Inject constructor(
    private val decoder: AudioProcessorService,
    private val postProcessing: PostProcessingService,
) {
    internal suspend fun analyze(uri: Uri, band: FrequencyBand): List<VibrationPulse> {
        val events = mutableListOf<Pair<Long, Float>>()
        var window: PcmWindow? = null
        decoder.scanAudioFile(uri) { samples, sampleRate ->
            require(sampleRate in 8_000..384_000) { "Unsupported sample rate for haptic analysis" }
            val upper = minOf(band.highHz.toFloat(), sampleRate * 0.48f)
            if (band.lowHz >= upper) return@scanAudioFile
            val active = window ?: PcmWindow(sampleRate, band.lowHz, upper, events).also { window = it }
            require(active.sampleRate == sampleRate) { "Audio sample rate changed during analysis" }
            active.append(samples)
        }
        window?.finish()
        return postProcessing.processOnsets(events)
    }
}

private class PcmWindow(
    val sampleRate: Int,
    private val lowHz: Int,
    highHz: Float,
    private val events: MutableList<Pair<Long, Float>>,
) {
    private val config = DspConfig(lowPassCutoff = highHz, onsetThreshold = HAPTIC_CANDIDATE_THRESHOLD)
    private val dsp = DspAnalysisService(
        ButterworthFilter(config.lowPassCutoff), RmsCalculator(), OnsetDetector(), FFT(), BpmDetector(), config,
    )
    private val overlap = sampleRate / 5
    private val buffer = FloatArray(sampleRate * 8 + 2 * overlap)
    private var filled = 0
    private var offset = 0L

    suspend fun append(samples: FloatArray) {
        var consumed = 0
        while (consumed < samples.size) {
            val count = minOf(samples.size - consumed, buffer.size - filled)
            samples.copyInto(buffer, filled, consumed, consumed + count)
            consumed += count
            filled += count
            if (filled == buffer.size) {
                val step = buffer.size - 2 * overlap
                // Keep context on both sides of each boundary, but emit each region once.
                analyzeWindow(filled - overlap)
                buffer.copyInto(buffer, 0, step, filled)
                offset += step
                filled -= step
            }
        }
    }

    suspend fun finish() = analyzeWindow(filled)

    private suspend fun analyzeWindow(end: Int) {
        val start = if (offset == 0L) 0 else overlap
        if (end <= start || filled == 0) return
        val pcm = if (filled == buffer.size) buffer else buffer.copyOf(filled)
        val decoded = DecodingResult(listOf(pcm), sampleRate, 1, filled.toLong(), filled.toFloat() / sampleRate, 0L)
        // Keep attacks at their recorded timestamps, without snapping to a BPM grid.
        val analysis = dsp.analyseAudio(decoded, estimateTempo = false, highPassHz = lowHz)
        events += weightedOnsets(analysis, offset, start, end)
    }
}

internal fun weightedOnsets(analysis: AnalysisResult, offset: Long, start: Int, end: Int): List<Pair<Long, Float>> {
    val config = analysis.config
    return analysis.onsets.mapNotNull { fluxIndex ->
        // The flux index compares two FFT frames; the attack belongs to the newer frame.
        val sample = (fluxIndex + 1) * config.hopSize + config.fftSize / 2
        if (sample !in start until end) return@mapNotNull null
        val first = sample / config.rmsHopSize
        val last = minOf((sample + analysis.sampleRate / 25) / config.rmsHopSize, analysis.rmsValues.lastIndex)
        val strength = (first..last).maxOfOrNull { analysis.rmsValues[it] } ?: return@mapNotNull null
        if (!strength.isFinite() || strength <= 0f) return@mapNotNull null
        (offset + sample) * 1000L / analysis.sampleRate to strength
    }
}
