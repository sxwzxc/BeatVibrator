package com.lebaillyapp.beatvibrator.domain.dsp

import com.lebaillyapp.beatvibrator.domain.FrequencyBand
import com.lebaillyapp.beatvibrator.domain.HapticCandidate
import com.lebaillyapp.beatvibrator.domain.HapticMusicalRole
import com.lebaillyapp.beatvibrator.domain.TrackSpectrogram
import java.util.Arrays
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Perceptual multi-band Music Information Retrieval (MIR) haptic analyzer.
 *
 * Designed to feel intuitive to a hearing listener across both quiet acoustic/vocal tracks
 * and loud, noisy, or heavily compressed mixes:
 * 1. Log-compressed SuperFlux novelty (2-frame x 3-bin max-filter reference) rejects vibrato
 *    and broadband noise ripples while preserving delicate quiet attacks.
 * 2. Four perceptual bands + tonal harmonic peak salience separate kicks, snares, and pitched
 *    lead melodies even inside a noisy background bed.
 * 3. Rolling local median + MAD noise-floor thresholding adapts dynamically per section.
 * 4. Autocorrelation tempo/phase coherence subtly reinforces groove-aligned beats without
 *    forcing rubato melodies onto a rigid grid.
 */
internal class SmartMusicHapticsEngine(private val sampleRate: Int) {
    private val fftSize: Int = when {
        sampleRate >= 32_000 -> 2048
        sampleRate >= 16_000 -> 1024
        else -> 512
    }
    private val hopSize: Int = fftSize / 4
    private val halfBins: Int = fftSize / 2 + 1
    private val binHz: Float = sampleRate.toFloat() / fftSize
    private val framesPerSec: Float = sampleRate.toFloat() / hopSize

    // Precomputed FFT tables reused across all streaming windows for fast mobile analysis.
    private val hamming = FloatArray(fftSize) { i ->
        (0.54 - 0.46 * cos(2.0 * PI * i / (fftSize - 1))).toFloat()
    }
    private val bitReverse = IntArray(fftSize) { idx ->
        reverseBits(idx, Integer.numberOfTrailingZeros(fftSize))
    }
    private val cosTable = DoubleArray(fftSize / 2) { k -> cos(-2.0 * PI * k / fftSize) }
    private val sinTable = DoubleArray(fftSize / 2) { k -> sin(-2.0 * PI * k / fftSize) }
    private val realBuf = DoubleArray(fftSize)
    private val imagBuf = DoubleArray(fftSize)

    // Precomputed 24-band logarithmic frequency boundaries (30..8000 Hz) for synchronized spectrogram output.
    private val specBandCount = TrackSpectrogram.DEFAULT_BAND_COUNT
    private val specMinHz = TrackSpectrogram.DEFAULT_MIN_HZ
    private val specMaxHz = minOf(TrackSpectrogram.DEFAULT_MAX_HZ, sampleRate * 0.48f).coerceAtLeast(specMinHz * 1.5f)
    private val specBandLo = IntArray(specBandCount)
    private val specBandHi = IntArray(specBandCount)

    init {
        val ratio = (specMaxHz / specMinHz).toDouble()
        for (b in 0 until specBandCount) {
            val f0 = (specMinHz * ratio.pow(b.toDouble() / specBandCount)).toFloat()
            val f1 = (specMinHz * ratio.pow((b + 1).toDouble() / specBandCount)).toFloat()
            val lo = hzToBin(f0)
            val hi = hzToBin(f1).coerceAtLeast(lo)
            specBandLo[b] = lo
            specBandHi[b] = hi
        }
    }

    /**
     * Analyzes a PCM chunk [samples] and emits candidates whose refined timestamps fall in [start, end).
     *
     * @param fixedBand When null, runs full-spectrum Smart Adaptive multi-band + tonal melody analysis.
     *                  When non-null, runs the same SuperFlux + adaptive median/MAD engine focused on [fixedBand].
     */
    fun analyzeWindow(
        samples: FloatArray,
        offsetSamples: Long,
        startSample: Int,
        endSample: Int,
        fixedBand: FrequencyBand? = null,
        onSpectrumFrame: ((timeMs: Long, logBands: FloatArray) -> Unit)? = null,
        onMelodyFrame: ((timeMs: Long, energy: Float, sharpness: Float, flatness: Float) -> Unit)? = null,
    ): List<HapticCandidate> {
        if (samples.size < fftSize || endSample <= startSample) return emptyList()
        val frameCount = (samples.size - fftSize) / hopSize + 1
        if (frameCount < 4) return emptyList()

        val logMag = Array(frameCount) { FloatArray(halfBins) }
        val linMag = Array(frameCount) { FloatArray(halfBins) }
        val magScale = 2.0 / fftSize

        for (f in 0 until frameCount) {
            val base = f * hopSize
            for (i in 0 until fftSize) {
                realBuf[i] = (samples[base + i] * hamming[i]).toDouble()
                imagBuf[i] = 0.0
            }
            fftInPlace(realBuf, imagBuf)
            val lin = linMag[f]
            val log = logMag[f]
            for (k in 0 until halfBins) {
                val m = (sqrt(realBuf[k] * realBuf[k] + imagBuf[k] * imagBuf[k]) * magScale).toFloat()
                lin[k] = m
                log[k] = ln(1f + LOG_COMPRESSION_GAMMA * m)
            }
        }

        if (onSpectrumFrame != null) {
            emitSpectrogramFrames(logMag, offsetSamples, startSample, endSample, onSpectrumFrame)
        }

        return if (fixedBand == null) {
            analyzeAdaptiveMultiBand(samples, linMag, logMag, offsetSamples, startSample, endSample, onMelodyFrame)
        } else {
            analyzeFixedBand(samples, linMag, logMag, offsetSamples, startSample, endSample, fixedBand, onMelodyFrame)
        }
    }

    private fun analyzeAdaptiveMultiBand(
        samples: FloatArray,
        linMag: Array<FloatArray>,
        logMag: Array<FloatArray>,
        offsetSamples: Long,
        startSample: Int,
        endSample: Int,
        onMelodyFrame: ((timeMs: Long, energy: Float, sharpness: Float, flatness: Float) -> Unit)?,
    ): List<HapticCandidate> {
        val frameCount = linMag.size
        val nyquist = sampleRate * 0.48f

        val kickLo = hzToBin(30f)
        val kickHi = hzToBin(minOf(145f, nyquist))
        val grooveLo = hzToBin(minOf(145f, nyquist))
        val grooveHi = hzToBin(minOf(450f, nyquist))
        val melodyLo = hzToBin(minOf(180f, nyquist))
        val melodyHi = hzToBin(minOf(2_800f, nyquist))
        val snapLoHz = minOf(1_200f, nyquist)
        val snapHiHz = minOf(8_000f, nyquist).coerceAtLeast(snapLoHz + 40f)
        val snapLo = hzToBin(snapLoHz)
        val snapHi = hzToBin(snapHiHz)
        val snapSubBands = buildLogSubBands(snapLoHz, snapHiHz, maxSubBands = 3)
        val flatLo = hzToBin(minOf(150f, nyquist))
        val flatHi = hzToBin(minOf(6_000f, nyquist))

        val kickFlux = FloatArray(frameCount)
        val grooveFlux = FloatArray(frameCount)
        val melodyFlux = FloatArray(frameCount)
        val snapFlux = FloatArray(frameCount)

        val kickEnergy = FloatArray(frameCount)
        val grooveEnergy = FloatArray(frameCount)
        val melodyEnergy = FloatArray(frameCount)
        val snapEnergy = FloatArray(frameCount)

        val melodyPeakHz = FloatArray(frameCount) { 600f }
        val flatness = FloatArray(frameCount)

        val melodyScratch = FloatArray((melodyHi - melodyLo + 1).coerceAtLeast(1))
        val topTonalFlux = FloatArray(4)

        for (f in 0 until frameCount) {
            val lin = linMag[f]
            val log = logMag[f]

            // Spectral flatness estimates background noise density (low = clean tonal, high = dense/noisy).
            flatness[f] = computeSpectralFlatness(lin, flatLo, flatHi)

            kickEnergy[f] = bandRmsEnergy(lin, kickLo, kickHi)
            grooveEnergy[f] = bandRmsEnergy(lin, grooveLo, grooveHi)
            snapEnergy[f] = bandRmsEnergy(lin, snapLo, snapHi)

            // Estimate broadband background floor inside the melody band so tonal notes stand out in noise.
            val melCount = (melodyHi - melodyLo + 1).coerceAtLeast(1)
            for (i in 0 until melCount) {
                melodyScratch[i] = lin[melodyLo + i]
            }
            Arrays.sort(melodyScratch, 0, melCount)
            val melFloor = melodyScratch[(melCount * 0.45f).toInt().coerceIn(0, melCount - 1)]

            var strongestTonalMag = 0f
            var strongestTonalBin = melodyLo
            var tonalEnergySq = 0.0
            for (k in melodyLo..melodyHi) {
                val m = lin[k]
                val excess = (m - melFloor * 1.65f).coerceAtLeast(0f)
                if (excess > 0f) {
                    val isLocalPeak = (k == melodyLo || m >= lin[k - 1]) && (k == melodyHi || m >= lin[k + 1])
                    if (isLocalPeak) {
                        tonalEnergySq += excess.toDouble() * excess.toDouble()
                        if (excess > strongestTonalMag) {
                            strongestTonalMag = excess
                            strongestTonalBin = k
                        }
                    }
                }
            }
            melodyEnergy[f] = sqrt(tonalEnergySq).toFloat()
            melodyPeakHz[f] = (strongestTonalBin * binHz).coerceIn(180f, 2_800f)

            if (onMelodyFrame != null) {
                val centerSample = f * hopSize + fftSize / 2
                if (centerSample in startSample until endSample) {
                    val noiseDamp = (1f - (flatness[f] - 0.35f).coerceIn(0f, 0.55f) * 0.9f).coerceIn(0.35f, 1f)
                    val bassSupport = (0.58f * kickEnergy[f] + 0.42f * grooveEnergy[f]) * noiseDamp
                    val contourEnergy = maxOf(melodyEnergy[f], bassSupport)
                    val contourSharpness = if (melodyEnergy[f] >= bassSupport * 0.72f && melodyEnergy[f] > 1e-4f) {
                        (0.30f + 0.58f * logPos(melodyPeakHz[f], 180f, 2_400f)).coerceIn(0.28f, 0.90f)
                    } else {
                        val lowHz = bandSpectralCentroid(lin, kickLo, grooveHi)
                        (0.08f + 0.32f * logPos(lowHz, 35f, 420f)).coerceIn(0.06f, 0.44f)
                    }
                    val timeMs = (offsetSamples + centerSample) * 1000L / sampleRate
                    onMelodyFrame(timeMs, contourEnergy, contourSharpness, flatness[f])
                }
            }

            if (f < 2) continue
            val prev1 = logMag[f - 1]
            val prev2 = logMag[f - 2]

            kickFlux[f] = superFluxMean(log, prev1, prev2, kickLo, kickHi)
            grooveFlux[f] = superFluxTopMean(log, prev1, prev2, grooveLo, grooveHi, maxTopBins = 6)

            // Use logarithmic sub-band top-K flux for crisp high-band percussion so wide treble isn't diluted.
            val rawSnap = subBandSuperFlux(log, prev1, prev2, snapSubBands)
            val snapContrast = (snapEnergy[f] / (snapEnergy[f - 1] + snapEnergy[f - 2] + 1e-4f)).coerceIn(0f, 3f)
            snapFlux[f] = if (snapContrast > 0.65f) rawSnap * (0.6f + 0.4f * (snapContrast / 3f)) else rawSnap * 0.25f

            // Tonal melody SuperFlux: focuses strictly on sharp harmonic peaks rising above the noise floor.
            // In noisy/flat mixes raise the peak-to-floor ratio so random Rayleigh noise ripples vanish.
            val minPeakRatio = 1.85f + flatness[f] * 1.45f
            topTonalFlux.fill(0f)
            for (k in melodyLo..melodyHi) {
                val m = lin[k]
                val peakRatio = m / (melFloor + 1e-4f)
                if (peakRatio < minPeakRatio) continue
                val isPeak = (k == melodyLo || m >= lin[k - 1]) && (k == melodyHi || m >= lin[k + 1])
                if (!isPeak) continue

                val diff = superFluxBin(log, prev1, prev2, k)
                if (diff <= 0f) continue
                val tonalWeight = ((peakRatio - minPeakRatio + 0.5f) / 3.0f).coerceIn(0.20f, 2.2f)
                val weighted = diff * tonalWeight
                insertTopDescending(topTonalFlux, weighted)
            }
            melodyFlux[f] = (topTonalFlux[0] * 0.50f + topTonalFlux[1] * 0.26f + topTonalFlux[2] * 0.15f + topTonalFlux[3] * 0.09f)
        }

        // Convert each band's novelty into adaptive local noise-floor prominence (quiet & noisy self-adaptation).
        val pKick = adaptiveProminence(kickFlux, flatness, minAbsFlux = 0.022f, minSpread = 0.028f)
        val pGroove = adaptiveProminence(grooveFlux, flatness, minAbsFlux = 0.018f, minSpread = 0.024f)
        val pMelody = adaptiveProminence(melodyFlux, flatness, minAbsFlux = 0.024f, minSpread = 0.032f)
        val pSnap = adaptiveProminence(snapFlux, flatness, minAbsFlux = 0.018f, minSpread = 0.026f)

        // Section-level mix adaptation: beat-driven vs melody-driven weighting.
        val sectionRadius = (1.1f * framesPerSec).roundToInt().coerceIn(12, 120)
        val combined = FloatArray(frameCount)
        val dominantRole = Array(frameCount) { HapticMusicalRole.GROOVE }

        for (f in 2 until frameCount) {
            val secFrom = (f - sectionRadius).coerceAtLeast(2)
            val secTo = (f + sectionRadius).coerceAtMost(frameCount - 1)
            val beatActivity = windowMeanPositive(pKick, secFrom, secTo) + 0.6f * windowMeanPositive(pSnap, secFrom, secTo)
            val melActivity = windowMeanPositive(pMelody, secFrom, secTo)
            val melodyDominant = melActivity > beatActivity * 0.85f && beatActivity < 0.42f

            val wKick = if (melodyDominant) 0.90f else 1.28f
            val wSnap = if (melodyDominant) 0.72f else 1.00f
            val wMelody = if (melodyDominant) 1.42f else 1.05f
            val wGroove = if (melodyDominant) 0.82f else 0.72f

            val sKick = pKick[f] * wKick
            val sGroove = pGroove[f] * wGroove
            val sMelody = pMelody[f] * wMelody
            val sSnap = pSnap[f] * wSnap

            var best = sKick
            var second = 0f
            var role = HapticMusicalRole.KICK_BASS

            fun consider(score: Float, candidateRole: HapticMusicalRole) {
                if (score > best) {
                    second = best
                    best = score
                    role = candidateRole
                } else if (score > second) {
                    second = score
                }
            }
            consider(sMelody, HapticMusicalRole.MELODY_LEAD)
            consider(sSnap, HapticMusicalRole.SNARE_SNAP)
            consider(sGroove, HapticMusicalRole.GROOVE)

            // Reject pure broadband noise bursts that have no kick, no tonal melody, and high flatness.
            val noisePenalty = if (flatness[f] > 0.62f && role != HapticMusicalRole.MELODY_LEAD && role != HapticMusicalRole.KICK_BASS) {
                0.72f
            } else {
                1f
            }

            combined[f] = (best + 0.18f * second) * noisePenalty
            dominantRole[f] = role
        }

        // Tempo / pulse-phase coherence boost when this window carries a clear periodic groove.
        applyTempoCoherenceBoost(combined)

        val peaks = pickSalientPeaks(combined, flatness, minIntervalMs = 52L)
        if (peaks.isEmpty()) return emptyList()

        val results = mutableListOf<HapticCandidate>()
        for (frame in peaks) {
            val refinedSample = refineAttackSample(samples, frame * hopSize, flatness[frame])
            if (refinedSample !in startSample until endSample) continue

            val role = dominantRole[frame]
            val roleEnergyCurve = when (role) {
                HapticMusicalRole.KICK_BASS -> kickEnergy
                HapticMusicalRole.MELODY_LEAD -> melodyEnergy
                HapticMusicalRole.SNARE_SNAP -> snapEnergy
                HapticMusicalRole.GROOVE, HapticMusicalRole.SWELL -> grooveEnergy
            }
            val rawRms = peakBandEnergy(roleEnergyCurve, frame).coerceAtLeast(
                timeDomainRms(samples, refinedSample, minOf(refinedSample + sampleRate * 28 / 1000, samples.size)) * 0.35f,
            )
            if (!rawRms.isFinite() || rawRms < MIN_CANDIDATE_ENERGY) continue

            val peakAmp = timeDomainPeak(samples, refinedSample, minOf(refinedSample + sampleRate * 25 / 1000, samples.size))
            val preEnergy = if (frame >= 2) (roleEnergyCurve[frame - 1] + roleEnergyCurve[frame - 2]) * 0.5f else 0f
            val riseContrast = (rawRms / (preEnergy + rawRms * 0.18f + 1e-4f)).coerceIn(0f, 5f) / 5f
            val attackSharpness = when (role) {
                HapticMusicalRole.SNARE_SNAP -> (0.55f + 0.45f * riseContrast).coerceIn(0.45f, 1f)
                HapticMusicalRole.KICK_BASS -> (0.45f + 0.55f * riseContrast).coerceIn(0.35f, 1f)
                HapticMusicalRole.MELODY_LEAD -> (0.28f + 0.62f * riseContrast).coerceIn(0.18f, 0.92f)
                else -> (0.32f + 0.58f * riseContrast).coerceIn(0.20f, 0.95f)
            }

            val sharpness = when (role) {
                HapticMusicalRole.KICK_BASS -> {
                    val cHz = bandSpectralCentroid(linMag[frame], kickLo, kickHi)
                    (0.08f + 0.24f * logPos(cHz, 35f, 145f)).coerceIn(0.06f, 0.34f)
                }

                HapticMusicalRole.MELODY_LEAD -> {
                    // Track actual melodic note pitch so higher notes feel crisper and lower notes feel warmer.
                    (0.32f + 0.52f * logPos(melodyPeakHz[frame], 180f, 2_400f)).coerceIn(0.30f, 0.86f)
                }

                HapticMusicalRole.SNARE_SNAP -> {
                    val cHz = bandSpectralCentroid(linMag[frame], snapLo, snapHi)
                    (0.74f + 0.24f * logPos(cHz, 1_200f, 7_500f)).coerceIn(0.72f, 0.98f)
                }

                else -> {
                    val cHz = bandSpectralCentroid(linMag[frame], grooveLo, grooveHi)
                    (0.26f + 0.32f * logPos(cHz, 145f, 450f)).coerceIn(0.24f, 0.60f)
                }
            }

            val (naturalDurationMs, decayRatio) = measureBandDecay(roleEnergyCurve, frame, role)
            val saliency = (combined[frame] / (combined[frame] + 2.4f)).coerceIn(0.18f, 1f)
            val timeMs = (offsetSamples + refinedSample) * 1000L / sampleRate

            results += HapticCandidate(
                timeMs = timeMs,
                rawRms = rawRms,
                peakAmplitude = peakAmp,
                sharpness = sharpness,
                attackSharpness = attackSharpness,
                naturalDurationMs = naturalDurationMs,
                decayRatio = decayRatio,
                isSwell = false,
                saliency = saliency,
                role = role,
            )
        }

        return results.sortedBy { it.timeMs }
    }

    private fun analyzeFixedBand(
        samples: FloatArray,
        linMag: Array<FloatArray>,
        logMag: Array<FloatArray>,
        offsetSamples: Long,
        startSample: Int,
        endSample: Int,
        band: FrequencyBand,
        onMelodyFrame: ((timeMs: Long, energy: Float, sharpness: Float, flatness: Float) -> Unit)?,
    ): List<HapticCandidate> {
        val frameCount = linMag.size
        val nyquist = sampleRate * 0.48f
        val loHz = maxOf(20f, band.lowHz.toFloat())
        val hiHz = minOf(band.highHz.toFloat().coerceAtLeast(loHz + 20f), nyquist)
        val loBin = hzToBin(loHz)
        val hiBin = hzToBin(hiHz)
        if (hiBin < loBin) return emptyList()

        // Split wide frequency bands (e.g. Broad 40..8000 Hz, Voice 250..3500 Hz) into logarithmic
        // octave sub-bands so narrow musical attacks are never diluted across hundreds of quiet bins.
        val octaves = (ln(hiHz / loHz) / ln(2f)).coerceAtLeast(0.5f)
        val subBandCount = (octaves / 0.85f).roundToInt().coerceIn(1, 8)
        val subBands = buildLogSubBands(loHz, hiHz, maxSubBands = subBandCount)

        val bandFlux = FloatArray(frameCount)
        val bandEnergy = FloatArray(frameCount)
        val flatness = FloatArray(frameCount)
        val scratch = FloatArray((hiBin - loBin + 1).coerceAtLeast(1))

        for (f in 0 until frameCount) {
            val lin = linMag[f]
            bandEnergy[f] = bandRmsEnergy(lin, loBin, hiBin)
            flatness[f] = computeSpectralFlatness(lin, loBin, hiBin)

            if (onMelodyFrame != null) {
                val centerSample = f * hopSize + fftSize / 2
                if (centerSample in startSample until endSample) {
                    val contourEnergy = if (hiBin - loBin >= 16) {
                        val cnt = hiBin - loBin + 1
                        for (i in 0 until cnt) scratch[i] = lin[loBin + i]
                        Arrays.sort(scratch, 0, cnt)
                        val floor = scratch[(cnt * 0.40f).toInt().coerceIn(0, cnt - 1)]
                        var excessSq = 0.0
                        for (k in loBin..hiBin) {
                            val ex = (lin[k] - floor * 1.45f).coerceAtLeast(0f)
                            excessSq += ex.toDouble() * ex.toDouble()
                        }
                        sqrt(excessSq * 0.5).toFloat()
                    } else {
                        bandEnergy[f]
                    }
                    val cHz = bandSpectralCentroid(lin, loBin, hiBin)
                    val sharp = (0.55f * logPos(cHz, 35f, 4_000f) + 0.45f * logPos(cHz, loHz, hiHz)).coerceIn(0f, 1f)
                    val timeMs = (offsetSamples + centerSample) * 1000L / sampleRate
                    onMelodyFrame(timeMs, contourEnergy, sharp, flatness[f])
                }
            }

            if (f >= 2) {
                bandFlux[f] = subBandSuperFlux(logMag[f], logMag[f - 1], logMag[f - 2], subBands)
            }
        }

        val prominence = adaptiveProminence(bandFlux, flatness, minAbsFlux = 0.020f, minSpread = 0.026f)
        applyTempoCoherenceBoost(prominence)
        val peaks = pickSalientPeaks(prominence, flatness, minIntervalMs = 50L)
        if (peaks.isEmpty()) return emptyList()

        val role = when {
            hiHz <= 260f -> HapticMusicalRole.KICK_BASS
            loHz >= 220f && hiHz <= 4_000f -> HapticMusicalRole.MELODY_LEAD
            else -> HapticMusicalRole.GROOVE
        }

        val results = mutableListOf<HapticCandidate>()
        for (frame in peaks) {
            val refinedSample = refineAttackSample(samples, frame * hopSize, flatness[frame])
            if (refinedSample !in startSample until endSample) continue

            val rawRms = peakBandEnergy(bandEnergy, frame)
            if (!rawRms.isFinite() || rawRms < MIN_CANDIDATE_ENERGY) continue

            val peakAmp = timeDomainPeak(samples, refinedSample, minOf(refinedSample + sampleRate * 25 / 1000, samples.size))
            val preEnergy = if (frame >= 2) (bandEnergy[frame - 1] + bandEnergy[frame - 2]) * 0.5f else 0f
            val riseContrast = (rawRms / (preEnergy + rawRms * 0.18f + 1e-4f)).coerceIn(0f, 5f) / 5f
            val attackSharpness = (0.30f + 0.65f * riseContrast).coerceIn(0.18f, 1f)

            val cHz = bandSpectralCentroid(linMag[frame], loBin, hiBin)
            val sharpness = (0.55f * logPos(cHz, 35f, 4_000f) + 0.45f * logPos(cHz, loHz, hiHz)).coerceIn(0f, 1f)
            val (naturalDurationMs, decayRatio) = measureBandDecay(bandEnergy, frame, role)
            val saliency = (prominence[frame] / (prominence[frame] + 2.4f)).coerceIn(0.18f, 1f)
            val timeMs = (offsetSamples + refinedSample) * 1000L / sampleRate

            results += HapticCandidate(
                timeMs = timeMs,
                rawRms = rawRms,
                peakAmplitude = peakAmp,
                sharpness = sharpness,
                attackSharpness = attackSharpness,
                naturalDurationMs = naturalDurationMs,
                decayRatio = decayRatio,
                isSwell = false,
                saliency = saliency,
                role = role,
            )
        }

        return results.sortedBy { it.timeMs }
    }

    private fun adaptiveProminence(
        flux: FloatArray,
        flatness: FloatArray,
        minAbsFlux: Float,
        minSpread: Float,
    ): FloatArray {
        val n = flux.size
        val prominence = FloatArray(n)
        val radius = (0.55f * framesPerSec).roundToInt().coerceIn(8, 56)
        val scratch = FloatArray(radius * 2 + 1)
        val absDev = FloatArray(radius * 2 + 1)

        for (f in 2 until n) {
            val value = flux[f]
            if (value < minAbsFlux) continue

            val from = (f - radius).coerceAtLeast(2)
            val to = (f + radius).coerceAtMost(n - 1)
            val count = to - from + 1
            for (i in 0 until count) {
                scratch[i] = flux[from + i]
            }
            Arrays.sort(scratch, 0, count)
            val median = scratch[count / 2]
            for (i in 0 until count) {
                absDev[i] = abs(flux[from + i] - median)
            }
            Arrays.sort(absDev, 0, count)
            val mad = absDev[count / 2] * 1.4826f

            // In clean/quiet passages gate gently; in noisy/flat mixes raise the gate to reject clutter.
            val noiseFactor = (1.45f + ((flatness[f] - 0.28f).coerceIn(0f, 0.65f)) * 2.1f)
            val threshold = median + mad * noiseFactor + minAbsFlux * 0.65f
            if (value > threshold) {
                prominence[f] = ((value - threshold) / (mad + minSpread)).coerceIn(0f, 12f)
            }
        }
        return prominence
    }

    private fun applyTempoCoherenceBoost(novelty: FloatArray) {
        val n = novelty.size
        val minLag = (60f * framesPerSec / 175f).roundToInt().coerceAtLeast(10)
        val maxLag = (60f * framesPerSec / 65f).roundToInt().coerceAtMost(n / 2 - 1)
        if (maxLag <= minLag + 4) return

        val corrSize = maxLag - minLag + 1
        val corr = FloatArray(corrSize)
        var bestLag = minLag
        var bestCorr = 0f

        for (lag in minLag..maxLag) {
            var sum = 0.0
            val pairs = n - lag
            for (i in 2 until pairs) {
                val a = novelty[i]
                if (a > 0f) {
                    val b = novelty[i + lag]
                    if (b > 0f) sum += a.toDouble() * b.toDouble()
                }
            }
            val score = (sum / pairs.coerceAtLeast(1)).toFloat()
            corr[lag - minLag] = score
            if (score > bestCorr) {
                bestCorr = score
                bestLag = lag
            }
        }
        if (bestCorr <= 1e-4f) return

        val sortedCorr = corr.copyOf()
        Arrays.sort(sortedCorr)
        val medianCorr = sortedCorr[sortedCorr.size / 2].coerceAtLeast(1e-5f)
        val confidence = bestCorr / medianCorr
        if (confidence < 1.45f) return

        // Find dominant beat phase within [0, bestLag)
        var bestPhase = 0
        var bestPhaseScore = -1f
        val halfLag = (bestLag / 2).coerceAtLeast(1)
        for (phase in 0 until bestLag) {
            var score = 0f
            var idx = phase
            while (idx < n) {
                score += novelty[idx]
                val half = idx + halfLag
                if (half < n) score += novelty[half] * 0.45f
                idx += bestLag
            }
            if (score > bestPhaseScore) {
                bestPhaseScore = score
                bestPhase = phase
            }
        }

        val beatTolerance = (0.032f * framesPerSec).roundToInt().coerceIn(1, 3)
        val boostScale = ((confidence - 1.45f) / 1.5f).coerceIn(0.2f, 1f)
        for (f in 2 until n) {
            if (novelty[f] <= 0f) continue
            val mod = ((f - bestPhase) % bestLag + bestLag) % bestLag
            val distBeat = minOf(mod, bestLag - mod)
            val distHalf = abs(mod - halfLag)
            when {
                distBeat <= beatTolerance -> novelty[f] *= (1f + 0.28f * boostScale)
                distHalf <= beatTolerance -> novelty[f] *= (1f + 0.14f * boostScale)
            }
        }
    }

    private fun pickSalientPeaks(
        novelty: FloatArray,
        flatness: FloatArray,
        minIntervalMs: Long,
    ): List<Int> {
        val n = novelty.size
        val minFrames = ((minIntervalMs * framesPerSec) / 1000f).roundToInt().coerceAtLeast(2)
        val peaks = mutableListOf<Int>()

        for (f in 2 until n - 1) {
            val v = novelty[f]
            val gate = 1.05f + ((flatness[f] - 0.35f).coerceIn(0f, 0.55f)) * 1.15f
            if (v < gate) continue
            if (v < novelty[f - 1] || v <= novelty[f + 1]) continue

            val prevPeak = peaks.lastOrNull()
            if (prevPeak != null && f - prevPeak < minFrames) {
                // If a substantially stronger real attack arrives right after a tiny pre-transient, replace it.
                if (v > novelty[prevPeak] * 1.35f) {
                    peaks[peaks.lastIndex] = f
                }
            } else {
                peaks += f
            }
        }
        return peaks
    }

    /**
     * Refines an FFT frame index to the sharpest energy rise knee in the time domain
     * so vibration aligns crisply with the physical transient start.
     */
    private fun refineAttackSample(samples: FloatArray, frameStart: Int, frameFlatness: Float): Int {
        val center = (frameStart + fftSize / 2).coerceIn(0, samples.lastIndex)
        // In broadband noisy backgrounds, full-band time-domain RMS is noise-dominated; keep spectral frame center.
        if (frameFlatness >= 0.48f) return center
        val searchStart = frameStart.coerceAtLeast(0)
        val searchEnd = minOf(frameStart + fftSize, samples.size)
        val blockLen = (sampleRate * 4 / 1000).coerceAtLeast(16)
        if (searchEnd - searchStart < blockLen * 2) {
            return center
        }

        val blockCount = (searchEnd - searchStart) / blockLen
        var prevRms = timeDomainRms(samples, searchStart, searchStart + blockLen)
        var bestRise = -1f
        var bestSample = (frameStart + fftSize / 2).coerceIn(0, samples.lastIndex)

        for (b in 1 until blockCount) {
            val pos = searchStart + b * blockLen
            val currRms = timeDomainRms(samples, pos, pos + blockLen)
            val rise = currRms - prevRms
            if (rise > bestRise) {
                bestRise = rise
                bestSample = pos
            }
            prevRms = currRms
        }
        return bestSample
    }

    private fun measureBandDecay(
        energyCurve: FloatArray,
        startFrame: Int,
        role: HapticMusicalRole,
    ): Pair<Long, Float> {
        val maxFrames = (0.21f * framesPerSec).roundToInt().coerceIn(6, 28)
        val endFrame = minOf(startFrame + maxFrames, energyCurve.size - 1)
        var peakFrame = startFrame
        var peakEnergy = energyCurve[startFrame]
        val peakLookahead = minOf(startFrame + 3, endFrame)
        for (f in startFrame..peakLookahead) {
            if (energyCurve[f] > peakEnergy) {
                peakEnergy = energyCurve[f]
                peakFrame = f
            }
        }
        if (peakEnergy <= 1e-5f) return 55L to 0.65f

        val tailFloor = peakEnergy * 0.28f
        var decayEnd = peakFrame + 1
        var prev = peakEnergy
        for (f in (peakFrame + 1)..endFrame) {
            val curr = energyCurve[f]
            if (curr < tailFloor) break
            if (f >= peakFrame + 2 && curr > prev * 1.45f && curr > peakEnergy * 0.55f) break
            decayEnd = f + 1
            prev = curr
        }

        val rawDurationMs = ((decayEnd - startFrame) * 1000L / framesPerSec).toLong()
        val durationMs = when (role) {
            HapticMusicalRole.SNARE_SNAP -> rawDurationMs.coerceIn(20L, 48L)
            HapticMusicalRole.KICK_BASS -> rawDurationMs.coerceIn(42L, 145L)
            HapticMusicalRole.MELODY_LEAD -> rawDurationMs.coerceIn(38L, 185L)
            else -> rawDurationMs.coerceIn(28L, 155L)
        }
        val totalFrames = (decayEnd - startFrame).coerceAtLeast(1)
        val tailFrames = (decayEnd - peakFrame).coerceAtLeast(1)
        val decayRatio = (tailFrames.toFloat() / totalFrames).coerceIn(0.30f, 0.88f)
        return durationMs to decayRatio
    }

    private fun buildLogSubBands(loHz: Float, hiHz: Float, maxSubBands: Int): List<IntRange> {
        val count = maxSubBands.coerceIn(1, 8)
        val ratio = (hiHz / loHz.coerceAtLeast(1f)).toDouble().coerceAtLeast(1.05)
        val ranges = ArrayList<IntRange>(count)
        for (i in 0 until count) {
            val f0 = (loHz * ratio.pow(i.toDouble() / count)).toFloat()
            val f1 = (loHz * ratio.pow((i + 1).toDouble() / count)).toFloat()
            val b0 = hzToBin(f0)
            val b1 = hzToBin(f1).coerceAtLeast(b0)
            ranges += (b0..b1)
        }
        return ranges
    }

    private fun subBandSuperFlux(
        curr: FloatArray,
        prev1: FloatArray,
        prev2: FloatArray,
        subBands: List<IntRange>,
    ): Float {
        if (subBands.isEmpty()) return 0f
        var best = 0f
        var sum = 0f
        for (range in subBands) {
            val value = superFluxTopMean(curr, prev1, prev2, range.first, range.last, maxTopBins = 4)
            sum += value
            if (value > best) best = value
        }
        val othersMean = if (subBands.size > 1) (sum - best) / (subBands.size - 1) else 0f
        return best + 0.30f * othersMean
    }

    private fun superFluxTopMean(
        curr: FloatArray,
        prev1: FloatArray,
        prev2: FloatArray,
        lo: Int,
        hi: Int,
        maxTopBins: Int,
    ): Float {
        if (hi < lo) return 0f
        val binCount = hi - lo + 1
        if (binCount <= maxTopBins) {
            return superFluxMean(curr, prev1, prev2, lo, hi)
        }
        val top = FloatArray(maxTopBins)
        for (k in lo..hi) {
            val diff = superFluxBin(curr, prev1, prev2, k)
            if (diff > 0f) insertTopDescending(top, diff)
        }
        var sum = 0f
        for (v in top) sum += v
        return sum / maxTopBins
    }

    private fun superFluxMean(curr: FloatArray, prev1: FloatArray, prev2: FloatArray, lo: Int, hi: Int): Float {
        if (hi < lo) return 0f
        var sum = 0f
        for (k in lo..hi) {
            sum += superFluxBin(curr, prev1, prev2, k)
        }
        return sum / (hi - lo + 1)
    }

    private fun superFluxBin(curr: FloatArray, prev1: FloatArray, prev2: FloatArray, k: Int): Float {
        val kLeft = (k - 1).coerceAtLeast(0)
        val kRight = (k + 1).coerceAtMost(curr.lastIndex)
        var ref = prev1[k]
        if (prev1[kLeft] > ref) ref = prev1[kLeft]
        if (prev1[kRight] > ref) ref = prev1[kRight]
        if (prev2[k] > ref) ref = prev2[k]
        if (prev2[kLeft] > ref) ref = prev2[kLeft]
        if (prev2[kRight] > ref) ref = prev2[kRight]
        val diff = curr[k] - ref
        return if (diff > 0f) diff else 0f
    }

    private fun bandRmsEnergy(linMag: FloatArray, lo: Int, hi: Int): Float {
        if (hi < lo) return 0f
        var sumSq = 0.0
        for (k in lo..hi) {
            val m = linMag[k].toDouble()
            sumSq += m * m
        }
        // Normalize back toward physical time-domain RMS scale.
        return sqrt(sumSq * 0.5).toFloat()
    }

    private fun peakBandEnergy(energyCurve: FloatArray, frame: Int): Float {
        var best = energyCurve[frame]
        val end = minOf(frame + 2, energyCurve.lastIndex)
        for (f in (frame + 1)..end) {
            if (energyCurve[f] > best) best = energyCurve[f]
        }
        return best
    }

    private fun bandSpectralCentroid(linMag: FloatArray, lo: Int, hi: Int): Float {
        var weighted = 0.0
        var total = 0.0
        for (k in lo..hi) {
            val w = linMag[k].toDouble() * linMag[k].toDouble()
            weighted += (k * binHz) * w
            total += w
        }
        return if (total > 1e-12) (weighted / total).toFloat() else ((lo + hi) * 0.5f * binHz)
    }

    private fun computeSpectralFlatness(linMag: FloatArray, lo: Int, hi: Int): Float {
        if (hi <= lo) return 0f
        var logSum = 0.0
        var linSum = 0.0
        val count = hi - lo + 1
        for (k in lo..hi) {
            val v = linMag[k].toDouble() + 1e-6
            logSum += ln(v)
            linSum += v
        }
        val arithMean = linSum / count
        if (arithMean <= 2e-6) return 0f
        val geoMean = exp(logSum / count)
        return (geoMean / arithMean).toFloat().coerceIn(0f, 1f)
    }

    private fun windowMeanPositive(arr: FloatArray, from: Int, to: Int): Float {
        if (to < from) return 0f
        var sum = 0f
        for (i in from..to) sum += arr[i]
        return sum / (to - from + 1)
    }

    private fun insertTopDescending(top: FloatArray, value: Float) {
        if (value <= top[top.lastIndex]) return
        var idx = top.lastIndex
        while (idx > 0 && value > top[idx - 1]) {
            top[idx] = top[idx - 1]
            idx--
        }
        top[idx] = value
    }

    private fun timeDomainRms(samples: FloatArray, from: Int, to: Int): Float {
        if (to <= from) return 0f
        var sumSq = 0.0
        for (i in from until to) {
            val v = samples[i].toDouble()
            sumSq += v * v
        }
        return sqrt(sumSq / (to - from)).toFloat()
    }

    private fun timeDomainPeak(samples: FloatArray, from: Int, to: Int): Float {
        var peak = 0f
        for (i in from until to) {
            val a = abs(samples[i])
            if (a > peak) peak = a
        }
        return peak
    }

    private fun hzToBin(hz: Float): Int =
        (hz / binHz).roundToInt().coerceIn(1, halfBins - 1)

    private fun logPos(value: Float, low: Float, high: Float): Float {
        val safeLow = low.coerceAtLeast(1f)
        val safeHigh = high.coerceAtLeast(safeLow * 1.05f)
        val clamped = value.coerceIn(safeLow, safeHigh)
        return ((ln(clamped) - ln(safeLow)) / (ln(safeHigh) - ln(safeLow))).coerceIn(0f, 1f)
    }

    private fun fftInPlace(real: DoubleArray, imag: DoubleArray) {
        val n = fftSize
        for (i in 0 until n) {
            val j = bitReverse[i]
            if (j > i) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
            }
        }
        var size = 2
        while (size <= n) {
            val half = size ushr 1
            val step = n / size
            var i = 0
            while (i < n) {
                for (j in 0 until half) {
                    val k = j * step
                    val c = cosTable[k]
                    val s = sinTable[k]
                    val r2 = real[i + j + half]
                    val i2 = imag[i + j + half]
                    val tReal = c * r2 - s * i2
                    val tImag = s * r2 + c * i2
                    real[i + j + half] = real[i + j] - tReal
                    imag[i + j + half] = imag[i + j] - tImag
                    real[i + j] += tReal
                    imag[i + j] += tImag
                }
                i += size
            }
            size = size shl 1
        }
    }

    private fun reverseBits(x: Int, bits: Int): Int {
        var y = 0
        for (i in 0 until bits) {
            y = (y shl 1) or ((x ushr i) and 1)
        }
        return y
    }

    private fun emitSpectrogramFrames(
        logMag: Array<FloatArray>,
        offsetSamples: Long,
        startSample: Int,
        endSample: Int,
        onSpectrumFrame: (timeMs: Long, logBands: FloatArray) -> Unit,
    ) {
        for (f in logMag.indices) {
            val centerSample = f * hopSize + fftSize / 2
            if (centerSample !in startSample until endSample) continue
            val log = logMag[f]
            val bands = FloatArray(specBandCount)
            for (b in 0 until specBandCount) {
                val lo = specBandLo[b]
                val hi = specBandHi[b]
                var peak = 0f
                var sum = 0f
                for (k in lo..hi) {
                    val v = log[k]
                    if (v > peak) peak = v
                    sum += v
                }
                val mean = sum / (hi - lo + 1)
                bands[b] = 0.72f * peak + 0.28f * mean
            }
            val timeMs = (offsetSamples + centerSample) * 1000L / sampleRate
            onSpectrumFrame(timeMs, bands)
        }
    }

    private companion object {
        const val LOG_COMPRESSION_GAMMA = 40f
        const val MIN_CANDIDATE_ENERGY = 0.0018f
    }
}
