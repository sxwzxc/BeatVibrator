package com.lebaillyapp.beatvibrator.data.service

import android.net.Uri
import com.lebaillyapp.beatvibrator.domain.FrequencyBand
import com.lebaillyapp.beatvibrator.domain.HapticCandidate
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
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

// Gather quieter attacks once; playback sensitivity can then filter them without decoding again.
internal const val HAPTIC_CANDIDATE_THRESHOLD = 0.045f

private const val SWELL_MIN_RMS = 0.025f
private const val SWELL_MIN_GAP_MS = 160L
private const val ABS_MIN_SHARPNESS_HZ = 35f
private const val ABS_MAX_SHARPNESS_HZ = 4_000f

class TrackHapticsAnalyzer @Inject constructor(
    private val decoder: AudioProcessorService,
    private val postProcessing: PostProcessingService,
) {
    internal suspend fun analyze(uri: Uri, band: FrequencyBand): List<VibrationPulse> {
        val candidates = mutableListOf<HapticCandidate>()
        var window: PcmWindow? = null
        decoder.scanAudioFile(uri) { samples, sampleRate ->
            require(sampleRate in 8_000..384_000) { "Unsupported sample rate for haptic analysis" }
            val upper = minOf(band.highHz.toFloat(), sampleRate * 0.48f)
            if (band.lowHz >= upper) return@scanAudioFile
            val active = window ?: PcmWindow(sampleRate, band.lowHz, upper, candidates).also { window = it }
            require(active.sampleRate == sampleRate) { "Audio sample rate changed during analysis" }
            active.append(samples)
        }
        window?.finish()
        return postProcessing.processCandidates(candidates)
    }

    internal suspend fun hasEmbeddedHapticChannels(uri: Uri): Boolean =
        decoder.detectHapticChannelCount(uri) > 0
}

private class PcmWindow(
    val sampleRate: Int,
    private val lowHz: Int,
    private val highHz: Float,
    private val candidates: MutableList<HapticCandidate>,
) {
    private val config = DspConfig(lowPassCutoff = highHz, onsetThreshold = HAPTIC_CANDIDATE_THRESHOLD)
    private val dsp = DspAnalysisService(
        ButterworthFilter(config.lowPassCutoff), RmsCalculator(), OnsetDetector(), FFT(), BpmDetector(), config,
    )
    private val overlap = sampleRate / 5
    private val buffer = FloatArray(sampleRate * 8 + 2 * overlap)
    private var filled = 0
    private var offset = 0L
    private val band = FrequencyBand(lowHz, highHz.toInt().coerceAtLeast(lowHz + 1))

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
        candidates += extractHapticCandidates(analysis, offset, start, end, band)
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

/**
 * Extracts unnormalized physical RMS, spectral centroid sharpness, transient attack sharpness,
 * natural envelope decay, and sustained energy swells from a DSP analysis window.
 */
internal fun extractHapticCandidates(
    analysis: AnalysisResult,
    offset: Long,
    start: Int,
    end: Int,
    band: FrequencyBand = FrequencyBand(0, analysis.config.lowPassCutoff.toInt()),
): List<HapticCandidate> {
    val samples = analysis.filteredSamples
    val sampleRate = analysis.sampleRate
    if (samples.isEmpty() || sampleRate <= 0 || end <= start) return emptyList()

    val config = analysis.config
    val attackLen = (sampleRate * 35 / 1000).coerceAtLeast(32)
    val preLen = (sampleRate * 25 / 1000).coerceAtLeast(24)
    val stepLen = (sampleRate / 100).coerceAtLeast(16) // 10 ms decay measurement hop
    val maxDecaySteps = 22 // up to 220 ms natural tail

    val extracted = mutableListOf<HapticCandidate>()
    val occupiedTimes = mutableListOf<Long>()

    for (fluxIndex in analysis.onsets) {
        val sample = (fluxIndex + 1) * config.hopSize + config.fftSize / 2
        if (sample !in start until end || sample >= samples.size) continue

        val attackEnd = minOf(sample + attackLen, samples.size)
        val (rawRms, peakAmp) = rmsAndPeak(samples, sample, attackEnd)
        if (!rawRms.isFinite() || rawRms <= 1e-5f) continue

        val preStart = maxOf(0, sample - preLen)
        val preRms = if (sample > preStart) rmsAndPeak(samples, preStart, sample).first else 0f
        val contrast = (rawRms / (preRms + rawRms * 0.15f + 1e-4f)).coerceIn(0f, 6f) / 6f
        val crest = ((peakAmp / (rawRms + 1e-5f)) - 1f).coerceIn(0f, 3.5f) / 3.5f
        val attackSharpness = (0.62f * contrast + 0.38f * crest).coerceIn(0.05f, 1f)

        val frameIndex = (fluxIndex + 1).coerceIn(0, analysis.spectrogram.lastIndex.coerceAtLeast(0))
        val sharpness = if (analysis.spectrogram.isNotEmpty()) {
            spectralSharpness(analysis.spectrogram[frameIndex], sampleRate, config.fftSize, band)
        } else {
            0.5f
        }

        val (naturalDurationMs, decayRatio) = measureEnvelopeDecay(samples, sample, stepLen, maxDecaySteps)
        val timeMs = (offset + sample) * 1000L / sampleRate
        occupiedTimes += timeMs
        extracted += HapticCandidate(
            timeMs = timeMs,
            rawRms = rawRms,
            peakAmplitude = peakAmp,
            sharpness = sharpness,
            attackSharpness = attackSharpness,
            naturalDurationMs = naturalDurationMs,
            decayRatio = decayRatio,
            isSwell = false,
        )
    }

    // Also capture sustained bass/vocal energy swells in passages without sharp spectral-flux attacks.
    val blockLen = (sampleRate * 40 / 1000).coerceAtLeast(64)
    val clampedEnd = minOf(end, samples.size)
    if (clampedEnd - start >= blockLen * 3) {
        val blockCount = (clampedEnd - start) / blockLen
        val blockRms = FloatArray(blockCount) { idx ->
            val bStart = start + idx * blockLen
            rmsAndPeak(samples, bStart, minOf(bStart + blockLen, samples.size)).first
        }
        var lastSwellMs = -SWELL_MIN_GAP_MS
        for (idx in 1 until blockCount - 1) {
            val energy = blockRms[idx]
            if (energy < SWELL_MIN_RMS) continue
            if (energy < blockRms[idx - 1] || energy < blockRms[idx + 1]) continue
            val sustainFloor = energy * 0.55f
            if (blockRms[idx - 1] < sustainFloor && blockRms[idx + 1] < sustainFloor) continue

            val sample = start + idx * blockLen
            val timeMs = (offset + sample) * 1000L / sampleRate
            if (timeMs - lastSwellMs < SWELL_MIN_GAP_MS) continue
            if (occupiedTimes.any { abs(it - timeMs) < SWELL_MIN_GAP_MS }) continue

            val peak = rmsAndPeak(samples, sample, minOf(sample + blockLen, samples.size)).second
            val frameIndex = (sample / config.hopSize).coerceIn(0, analysis.spectrogram.lastIndex.coerceAtLeast(0))
            val sharpness = if (analysis.spectrogram.isNotEmpty()) {
                spectralSharpness(analysis.spectrogram[frameIndex], sampleRate, config.fftSize, band)
            } else {
                0.35f
            }
            val (measuredDuration, _) = measureEnvelopeDecay(samples, sample, stepLen, maxDecaySteps)
            lastSwellMs = timeMs
            extracted += HapticCandidate(
                timeMs = timeMs,
                rawRms = energy,
                peakAmplitude = peak,
                sharpness = sharpness,
                attackSharpness = 0.22f,
                naturalDurationMs = measuredDuration.coerceIn(95L, 220L),
                decayRatio = 0.55f,
                isSwell = true,
            )
        }
    }

    return extracted.sortedBy { it.timeMs }
}

private fun rmsAndPeak(samples: FloatArray, from: Int, to: Int): Pair<Float, Float> {
    if (to <= from) return 0f to 0f
    var sumSq = 0.0
    var peak = 0f
    for (i in from until to) {
        val v = samples[i]
        val av = abs(v)
        if (av > peak) peak = av
        sumSq += v.toDouble() * v.toDouble()
    }
    return sqrt(sumSq / (to - from)).toFloat() to peak
}

private fun spectralSharpness(
    magnitudes: FloatArray,
    sampleRate: Int,
    fftSize: Int,
    band: FrequencyBand,
): Float {
    if (magnitudes.isEmpty() || fftSize <= 0) return 0.5f
    val nyquist = sampleRate * 0.48f
    val minHz = maxOf(20f, band.lowHz.toFloat())
    val maxHz = minOf(band.highHz.toFloat().coerceAtLeast(minHz + 20f), nyquist)

    var weightedFreq = 0.0
    var totalWeight = 0.0
    for (bin in 1 until magnitudes.size) {
        val hz = bin * sampleRate.toFloat() / fftSize
        if (hz < minHz || hz > maxHz) continue
        val mag = magnitudes[bin].toDouble()
        val weight = mag * mag
        weightedFreq += hz * weight
        totalWeight += weight
    }
    if (totalWeight <= 1e-12) return 0.5f

    val centroidHz = (weightedFreq / totalWeight).toFloat().coerceIn(minHz, maxHz)
    val absLog = logPosition(centroidHz, ABS_MIN_SHARPNESS_HZ, ABS_MAX_SHARPNESS_HZ)
    val bandLog = logPosition(centroidHz, maxOf(minHz, 30f), maxOf(maxHz, minHz + 30f))
    return (0.55f * absLog + 0.45f * bandLog).coerceIn(0f, 1f)
}

private fun logPosition(value: Float, low: Float, high: Float): Float {
    val safeLow = low.coerceAtLeast(1f)
    val safeHigh = high.coerceAtLeast(safeLow * 1.05f)
    val clamped = value.coerceIn(safeLow, safeHigh)
    return ((ln(clamped) - ln(safeLow)) / (ln(safeHigh) - ln(safeLow))).coerceIn(0f, 1f)
}

private fun measureEnvelopeDecay(
    samples: FloatArray,
    startSample: Int,
    stepLen: Int,
    maxSteps: Int,
): Pair<Long, Float> {
    var peakStep = 0
    var peakRms = 0f
    val stepRms = FloatArray(maxSteps)
    var count = 0
    while (count < maxSteps) {
        val from = startSample + count * stepLen
        val to = minOf(from + stepLen, samples.size)
        if (to <= from) break
        val rms = rmsAndPeak(samples, from, to).first
        stepRms[count] = rms
        if (count < 4 && rms > peakRms) {
            peakRms = rms
            peakStep = count
        }
        count++
    }
    if (count == 0 || peakRms <= 1e-5f) return 45L to 0.65f

    val threshold = peakRms * 0.24f
    var decaySteps = peakStep + 1
    var prev = peakRms
    for (s in (peakStep + 1) until count) {
        val current = stepRms[s]
        // Stop early if energy fades below tail floor or a fresh attack rises sharply.
        if (current < threshold) break
        if (s >= peakStep + 2 && current > prev * 1.45f && current > peakRms * 0.5f) break
        decaySteps = s + 1
        prev = current
    }
    val durationMs = (decaySteps * 10L).coerceIn(20L, 220L)
    val tailSteps = (decaySteps - peakStep).coerceAtLeast(1)
    val decayRatio = (tailSteps.toFloat() / decaySteps.coerceAtLeast(1)).coerceIn(0.28f, 0.88f)
    return durationMs to decayRatio
}
