package com.lebaillyapp.beatvibrator.data.service

import android.net.Uri
import com.lebaillyapp.beatvibrator.domain.FrequencyBand
import com.lebaillyapp.beatvibrator.domain.HapticAnalysisProfile
import com.lebaillyapp.beatvibrator.domain.HapticCandidate
import com.lebaillyapp.beatvibrator.domain.HapticFeelMode
import com.lebaillyapp.beatvibrator.domain.MelodyContourFrame
import com.lebaillyapp.beatvibrator.domain.TrackHapticsAnalysisResult
import com.lebaillyapp.beatvibrator.domain.TrackSpectrogram
import com.lebaillyapp.beatvibrator.domain.VibrationPulse
import com.lebaillyapp.beatvibrator.domain.dsp.AnalysisResult
import com.lebaillyapp.beatvibrator.domain.dsp.SmartMusicHapticsEngine
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

// Gather quieter attacks once; playback sensitivity can then filter them without decoding again.
internal const val HAPTIC_CANDIDATE_THRESHOLD = 0.045f

private const val SWELL_MIN_RMS = 0.025f
private const val SWELL_MIN_GAP_MS = 160L
private const val ABS_MIN_SHARPNESS_HZ = 35f
private const val ABS_MAX_SHARPNESS_HZ = 4_000f
private const val MAX_SPECTROGRAM_FRAMES = 72_000

@Singleton
class TrackHapticsAnalyzer @Inject constructor(
    private val decoder: AudioProcessorService,
    private val postProcessing: PostProcessingService,
) {
    internal suspend fun analyzeWithSpectrogram(
        uri: Uri,
        profile: HapticAnalysisProfile,
        feelMode: HapticFeelMode = HapticFeelMode.BEAT,
    ): TrackHapticsAnalysisResult {
        val fixedBand = if (profile.isAdaptive) null else profile.band
        return analyzeInternal(uri, fixedBand, feelMode)
    }

    internal suspend fun analyze(uri: Uri, profile: HapticAnalysisProfile): List<VibrationPulse> =
        analyzeWithSpectrogram(uri, profile).pulses

    internal suspend fun analyze(uri: Uri, band: FrequencyBand): List<VibrationPulse> =
        analyzeInternal(uri, band, HapticFeelMode.BEAT).pulses

    private suspend fun analyzeInternal(
        uri: Uri,
        fixedBand: FrequencyBand?,
        feelMode: HapticFeelMode,
    ): TrackHapticsAnalysisResult {
        val candidates = mutableListOf<HapticCandidate>()
        val spectrogramBuilder = SpectrogramAccumulator()
        val melodyBuilder = if (feelMode == HapticFeelMode.MELODY) MelodyContourAccumulator() else null
        var window: SmartPcmWindow? = null
        decoder.scanAudioFile(uri) { samples, sampleRate ->
            require(sampleRate in 8_000..384_000) { "Unsupported sample rate for haptic analysis" }
            val resolvedBand = fixedBand?.let { band ->
                val upper = minOf(band.highHz.toFloat(), sampleRate * 0.48f).toInt()
                if (band.lowHz >= upper) return@scanAudioFile
                FrequencyBand(band.lowHz, upper)
            }
            val active = window ?: SmartPcmWindow(
                sampleRate = sampleRate,
                fixedBand = resolvedBand,
                candidates = candidates,
                spectrogramAccumulator = spectrogramBuilder,
                melodyAccumulator = melodyBuilder,
            ).also { window = it }
            require(active.sampleRate == sampleRate) { "Audio sample rate changed during analysis" }
            active.append(samples)
        }
        window?.finish()
        val pulses = if (melodyBuilder != null) {
            postProcessing.processMelodyContour(melodyBuilder.build())
        } else {
            postProcessing.processCandidates(candidates)
        }
        return TrackHapticsAnalysisResult(
            pulses = pulses,
            spectrogram = spectrogramBuilder.build(window?.sampleRate ?: 44_100),
        )
    }

    internal suspend fun hasEmbeddedHapticChannels(uri: Uri): Boolean =
        decoder.detectHapticChannelCount(uri) > 0
}

private class SpectrogramAccumulator {
    private val stepMs = TrackSpectrogram.DEFAULT_FRAME_STEP_MS
    private val bandCount = TrackSpectrogram.DEFAULT_BAND_COUNT
    private val frames = ArrayList<FloatArray>()

    fun record(timeMs: Long, logBands: FloatArray) {
        if (timeMs < 0L) return
        val index = (timeMs / stepMs).toInt()
        if (index !in 0 until MAX_SPECTROGRAM_FRAMES) return
        while (frames.size <= index) {
            frames.add(FloatArray(bandCount))
        }
        val dst = frames[index]
        val count = minOf(bandCount, logBands.size)
        for (b in 0 until count) {
            if (logBands[b] > dst[b]) dst[b] = logBands[b]
        }
    }

    fun build(sampleRate: Int): TrackSpectrogram {
        if (frames.isEmpty()) return TrackSpectrogram.EMPTY

        // Sample up to ~2000 non-zero band values across the track to estimate P98 scale cleanly.
        val sampleStride = (frames.size / 120).coerceAtLeast(1)
        val probe = ArrayList<Float>()
        var idx = 0
        while (idx < frames.size) {
            val row = frames[idx]
            for (b in 0 until bandCount) {
                if (row[b] > 1e-4f) probe.add(row[b])
            }
            idx += sampleStride
        }
        val scale = if (probe.isEmpty()) {
            1f
        } else {
            probe.sort()
            val p98 = probe[((probe.size - 1) * 0.98f).toInt().coerceIn(0, probe.lastIndex)]
            p98.coerceAtLeast(0.35f)
        }

        val packed = ByteArray(frames.size * bandCount)
        for (f in frames.indices) {
            val row = frames[f]
            val base = f * bandCount
            for (b in 0 until bandCount) {
                val normalized = (row[b] / scale).coerceIn(0f, 1f)
                packed[base + b] = (normalized * 255f).roundToInt().coerceIn(0, 255).toByte()
            }
        }
        val maxHz = minOf(TrackSpectrogram.DEFAULT_MAX_HZ, sampleRate * 0.48f)
            .coerceAtLeast(TrackSpectrogram.DEFAULT_MIN_HZ * 1.5f)
        return TrackSpectrogram(
            frameStepMs = stepMs,
            bandCount = bandCount,
            minHz = TrackSpectrogram.DEFAULT_MIN_HZ,
            maxHz = maxHz,
            data = packed,
        )
    }
}

private class MelodyContourAccumulator {
    private val stepMs = TrackSpectrogram.DEFAULT_FRAME_STEP_MS
    private val energyMax = ArrayList<Float>()
    private val sharpWeighted = ArrayList<Float>()
    private val weightTotal = ArrayList<Float>()
    private val flatnessMax = ArrayList<Float>()

    fun record(timeMs: Long, energy: Float, sharpness: Float, flatness: Float) {
        if (timeMs < 0L || !energy.isFinite()) return
        val index = (timeMs / stepMs).toInt()
        if (index !in 0 until MAX_SPECTROGRAM_FRAMES) return
        while (energyMax.size <= index) {
            energyMax.add(0f)
            sharpWeighted.add(0f)
            weightTotal.add(0f)
            flatnessMax.add(0f)
        }
        if (energy > energyMax[index]) energyMax[index] = energy
        val w = energy.coerceAtLeast(1e-4f)
        sharpWeighted[index] = sharpWeighted[index] + sharpness.coerceIn(0f, 1f) * w
        weightTotal[index] = weightTotal[index] + w
        if (flatness > flatnessMax[index]) flatnessMax[index] = flatness
    }

    fun build(): List<MelodyContourFrame> = List(energyMax.size) { i ->
        val w = weightTotal[i]
        val sharp = if (w > 1e-5f) (sharpWeighted[i] / w).coerceIn(0f, 1f) else 0.5f
        MelodyContourFrame(
            timeMs = i.toLong() * stepMs,
            energy = energyMax[i],
            sharpness = sharp,
            flatness = flatnessMax[i],
        )
    }
}

private class SmartPcmWindow(
    val sampleRate: Int,
    private val fixedBand: FrequencyBand?,
    private val candidates: MutableList<HapticCandidate>,
    private val spectrogramAccumulator: SpectrogramAccumulator,
    private val melodyAccumulator: MelodyContourAccumulator?,
) {
    private val engine = SmartMusicHapticsEngine(sampleRate)
    // 750 ms overlap on each side ensures the +-550 ms adaptive local median/MAD filter
    // has full uninterrupted context across every chunk boundary.
    private val overlap = (sampleRate * 3) / 4
    private val buffer = FloatArray(sampleRate * 10 + 2 * overlap)
    private var filled = 0
    private var offset = 0L

    fun append(samples: FloatArray) {
        var consumed = 0
        while (consumed < samples.size) {
            val count = minOf(samples.size - consumed, buffer.size - filled)
            samples.copyInto(buffer, filled, consumed, consumed + count)
            consumed += count
            filled += count
            if (filled == buffer.size) {
                val step = buffer.size - 2 * overlap
                analyzeWindow(filled - overlap)
                buffer.copyInto(buffer, 0, step, filled)
                offset += step
                filled -= step
            }
        }
    }

    fun finish() = analyzeWindow(filled)

    private fun analyzeWindow(end: Int) {
        val start = if (offset == 0L) 0 else overlap
        if (end <= start || filled == 0) return
        val pcm = if (filled == buffer.size) buffer else buffer.copyOf(filled)
        candidates += engine.analyzeWindow(
            samples = pcm,
            offsetSamples = offset,
            startSample = start,
            endSample = end,
            fixedBand = fixedBand,
            onSpectrumFrame = spectrogramAccumulator::record,
            onMelodyFrame = melodyAccumulator?.let { acc ->
                { timeMs, energy, sharpness, flatness -> acc.record(timeMs, energy, sharpness, flatness) }
            },
        )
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
 * natural envelope decay, and sustained energy swells from a legacy [AnalysisResult] window.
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
    val stepLen = (sampleRate / 100).coerceAtLeast(16)
    val maxDecaySteps = 22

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
