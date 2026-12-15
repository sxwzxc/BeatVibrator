package com.lebaillyapp.beatvibrator.data.service

import com.lebaillyapp.beatvibrator.domain.HapticCandidate
import com.lebaillyapp.beatvibrator.domain.HapticCurvePoint
import com.lebaillyapp.beatvibrator.domain.MelodyContourFrame
import com.lebaillyapp.beatvibrator.domain.HapticMusicalRole
import com.lebaillyapp.beatvibrator.domain.HapticTexture
import com.lebaillyapp.beatvibrator.domain.VibrationPulse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.round

/**
 * ## PostProcessingService
 *
 * Transforms raw onset/candidate events into crisp, expressive, fine-grained [VibrationPulse]
 * sequences with track-wide perceptual dynamic grading, anti-mud density sculpting, musical role
 * texture shaping, and clean inter-beat breathing gaps.
 */
@Singleton
class PostProcessingService @Inject constructor() {

    sealed class PostProcessState {
        object Idle : PostProcessState()
        data class Processing(val step: String) : PostProcessState()
        data class Completed(val pulses: List<VibrationPulse>) : PostProcessState()
        data class Error(val message: String) : PostProcessState()
    }

    private val _state = MutableStateFlow<PostProcessState>(PostProcessState.Idle)
    val state: StateFlow<PostProcessState> = _state.asStateFlow()

    companion object {
        // Legacy onset pipeline constants
        private const val MIN_INTERVAL_MS = 80L
        private const val MERGE_WINDOW_MS = 120L
        private const val MIN_INTENSITY = 0.08f
        private const val BASE_DURATION_MS = 40L
        private const val MAX_DURATION_MS = 100L
        private const val MIN_DURATION_MS = 20L

        // Fine-grained adaptive candidate sculpting constants
        private const val CANDIDATE_MIN_INTERVAL_MS = 56L
        private const val CANDIDATE_MERGE_WINDOW_MS = 62L
        private const val CANDIDATE_MIN_RMS = 0.0018f
        private const val DYNAMIC_RANGE_DB = 26f
        private const val LOCAL_CONTEXT_WINDOW_MS = 1_500L
        private const val DENSITY_WINDOW_MS = 1_000L
        private const val MAX_EVENTS_PER_SECOND = 7
        private const val MIN_BREATHING_GAP_MS = 22L

        // Continuous melody phrase segmentation constants
        private const val MELODY_FRAME_STEP_MS = 25L
        private const val MELODY_ENTER_GATE = 0.13f
        private const val MELODY_HOLD_GATE = 0.07f
        private const val MELODY_MAX_DIP_FRAMES = 4
        private const val MELODY_MIN_PHRASE_MS = 60L
        private const val MELODY_MIN_SPLIT_MS = 750L
        private const val MELODY_MAX_CHUNK_MS = 1_500L
    }

    /**
     * Converts rich unnormalized [HapticCandidate]s across the full track into finely graded
     * [VibrationPulse] events spanning 32 perceptual tiers, distinct musical textures, and
     * clean rhythmic separation.
     */
    internal suspend fun processCandidates(
        candidates: List<HapticCandidate>,
    ): List<VibrationPulse> = withContext(Dispatchers.Default) {
        try {
            _state.value = PostProcessState.Processing("Grading haptic dynamics")
            if (candidates.isEmpty()) return@withContext emptyList<VibrationPulse>()

            val sorted = candidates
                .filter { it.rawRms.isFinite() && it.rawRms >= CANDIDATE_MIN_RMS }
                .sortedBy { it.timeMs }
            if (sorted.isEmpty()) return@withContext emptyList<VibrationPulse>()

            val merged = limitPerceptualDensity(mergeCloseCandidates(sorted))
            if (merged.isEmpty()) return@withContext emptyList<VibrationPulse>()

            val rmsValues = merged.map { it.rawRms }.sorted()
            val ceiling = percentile(rmsValues, 0.99f).coerceAtLeast(CANDIDATE_MIN_RMS * 2f)
            val floor = (percentile(rmsValues, 0.08f) * 0.65f).coerceIn(CANDIDATE_MIN_RMS * 0.5f, ceiling * 0.7f)
            val effectiveRangeDb = if (rmsValues.size >= 4) {
                val measuredSpan = (20f * log10((ceiling / floor).coerceAtLeast(1.2f))).coerceIn(10f, DYNAMIC_RANGE_DB)
                maxOf(measuredSpan, 14f)
            } else {
                DYNAMIC_RANGE_DB
            }

            val graded = merged.mapIndexed { index, candidate ->
                // 1. Track-wide perceptual dB loudness (preserves quiet verses vs loud chorus drops)
                val dbFromCeiling = 20f * log10((candidate.rawRms / ceiling).coerceAtLeast(1e-4f))
                val globalNorm = ((dbFromCeiling + effectiveRangeDb) / effectiveRangeDb).coerceIn(0f, 1f)

                // 2. Centered local accent contrast + musical saliency modulation, tapered near extremes
                //    so steady loud choruses reach full intensity without early clipping.
                val localAvg = localNeighborhoodRms(merged, index)
                val accentRatio = (candidate.rawRms / localAvg.coerceAtLeast(1e-4f)).coerceIn(0.45f, 2.2f)
                val accentDb = 20f * log10(accentRatio)
                val headroomTaper = (1f - abs(2f * globalNorm - 1f)).coerceIn(0.15f, 1f)
                val accentDelta = (accentDb / 40f).coerceIn(-0.08f, 0.08f) * headroomTaper
                val saliencyDelta = ((candidate.saliency.coerceIn(0f, 1f) - 0.5f) * 0.14f) * headroomTaper

                val blended = if (merged.size >= 4) {
                    (globalNorm + accentDelta + saliencyDelta).coerceIn(0f, 1f)
                } else {
                    globalNorm
                }

                // Gentle perceptual curve keeping fine granularity across soft, mid, and strong hits.
                val intensity = (0.06f + 0.94f * blended.pow(1.05f)).coerceIn(0.06f, 1.0f)

                val texture = classifyTexture(candidate)
                val durationMs = when (texture) {
                    HapticTexture.TRANSIENT -> candidate.naturalDurationMs.coerceIn(18L, 48L)
                    HapticTexture.PUNCH -> candidate.naturalDurationMs.coerceIn(32L, 155L)
                    HapticTexture.SUSTAINED -> candidate.naturalDurationMs.coerceIn(85L, 210L)
                }

                VibrationPulse(
                    timeMs = candidate.timeMs,
                    intensity = intensity,
                    durationMs = durationMs,
                    sharpness = candidate.sharpness.coerceIn(0f, 1f),
                    attackSharpness = candidate.attackSharpness.coerceIn(0f, 1f),
                    decayRatio = candidate.decayRatio.coerceIn(0.25f, 0.88f),
                    texture = texture,
                    level = VibrationPulse.intensityToLevel(intensity),
                )
            }

            // Sculpt clean inter-beat breathing gaps so consecutive beats feel crisp instead of muddy.
            val pulses = sculptBreathingRoom(graded)
            _state.value = PostProcessState.Completed(pulses)
            pulses
        } catch (e: Exception) {
            _state.value = PostProcessState.Error("Post-processing error: ${e.message}")
            emptyList()
        }
    }

    /**
     * Converts continuous 25 ms [MelodyContourFrame] streams into seamless, flowing
     * [VibrationPulse] phrases whose [HapticCurvePoint]s track crescendos, legatos, and pitch glides.
     */
    internal suspend fun processMelodyContour(
        frames: List<MelodyContourFrame>,
    ): List<VibrationPulse> = withContext(Dispatchers.Default) {
        try {
            _state.value = PostProcessState.Processing("Shaping continuous melody contour")
            if (frames.size < 3) return@withContext emptyList<VibrationPulse>()

            val sorted = frames.sortedBy { it.timeMs }
            val n = sorted.size
            val smoothEnergy = FloatArray(n)
            val smoothSharp = FloatArray(n)

            for (i in 0 until n) {
                val ePrev = sorted[(i - 1).coerceAtLeast(0)].energy
                val eCurr = sorted[i].energy
                val eNext = sorted[(i + 1).coerceAtMost(n - 1)].energy
                smoothEnergy[i] = (0.25f * ePrev + 0.50f * eCurr + 0.25f * eNext).coerceAtLeast(0f)

                var sSum = 0f
                var wSum = 0f
                for (d in -2..2) {
                    val idx = (i + d).coerceIn(0, n - 1)
                    val w = sorted[idx].energy.coerceAtLeast(1e-4f)
                    sSum += sorted[idx].sharpness * w
                    wSum += w
                }
                smoothSharp[i] = (sSum / wSum.coerceAtLeast(1e-4f)).coerceIn(0f, 1f)
            }

            val activeEnergies = smoothEnergy.filter { it.isFinite() && it >= CANDIDATE_MIN_RMS }.sorted()
            if (activeEnergies.isEmpty()) return@withContext emptyList<VibrationPulse>()

            val ceiling = percentile(activeEnergies, 0.98f).coerceAtLeast(CANDIDATE_MIN_RMS * 2f)
            val floor = (percentile(activeEnergies, 0.12f) * 0.65f).coerceIn(CANDIDATE_MIN_RMS * 0.5f, ceiling * 0.65f)
            val rangeDb = (20f * log10((ceiling / floor).coerceAtLeast(1.3f))).coerceIn(14f, DYNAMIC_RANGE_DB)

            val norm = FloatArray(n) { i ->
                val e = smoothEnergy[i]
                if (!e.isFinite() || e < CANDIDATE_MIN_RMS) {
                    0f
                } else {
                    val db = 20f * log10((e / ceiling).coerceAtLeast(1e-4f))
                    ((db + rangeDb) / rangeDb).coerceIn(0f, 1f)
                }
            }

            // Hysteresis phrase segmentation: preserves legato notes across brief <100 ms dips.
            val phraseRanges = mutableListOf<IntRange>()
            var idx = 0
            while (idx < n) {
                if (norm[idx] < MELODY_ENTER_GATE) {
                    idx++
                    continue
                }
                val start = idx
                var lastActive = idx
                var dipCount = 0
                idx++
                while (idx < n) {
                    if (norm[idx] >= MELODY_HOLD_GATE) {
                        lastActive = idx
                        dipCount = 0
                    } else {
                        dipCount++
                        if (dipCount > MELODY_MAX_DIP_FRAMES) break
                    }
                    idx++
                }
                val spanMs = (sorted[lastActive].timeMs - sorted[start].timeMs) + MELODY_FRAME_STEP_MS
                if (spanMs >= MELODY_MIN_PHRASE_MS && lastActive > start) {
                    phraseRanges += (start..lastActive)
                }
            }

            val pulses = mutableListOf<VibrationPulse>()
            for (range in phraseRanges) {
                var chunkStart = range.first
                while (chunkStart < range.last) {
                    val startTime = sorted[chunkStart].timeMs
                    val remainingEndTime = sorted[range.last].timeMs + MELODY_FRAME_STEP_MS
                    val chunkEnd = if (remainingEndTime - startTime <= MELODY_MAX_CHUNK_MS) {
                        range.last
                    } else {
                        // Prefer splitting long continuous melodies at a natural local energy valley.
                        var bestSplit = chunkStart + 1
                        var bestVal = Float.MAX_VALUE
                        var k = chunkStart + 1
                        while (k <= range.last) {
                            val elapsed = sorted[k].timeMs - startTime
                            if (elapsed >= MELODY_MIN_SPLIT_MS && elapsed <= MELODY_MAX_CHUNK_MS) {
                                if (norm[k] < bestVal) {
                                    bestVal = norm[k]
                                    bestSplit = k
                                }
                            }
                            if (elapsed > MELODY_MAX_CHUNK_MS) break
                            k++
                        }
                        if (bestVal == Float.MAX_VALUE) {
                            (k - 1).coerceIn(chunkStart + 1, range.last)
                        } else {
                            bestSplit
                        }
                    }

                    pulses += buildMelodyPulse(sorted, norm, smoothSharp, chunkStart, chunkEnd, isContinued = chunkEnd < range.last)
                    if (chunkEnd >= range.last) break
                    chunkStart = chunkEnd
                }
            }

            _state.value = PostProcessState.Completed(pulses)
            pulses
        } catch (e: Exception) {
            _state.value = PostProcessState.Error("Melody contour error: ${e.message}")
            emptyList()
        }
    }

    private fun buildMelodyPulse(
        frames: List<MelodyContourFrame>,
        norm: FloatArray,
        smoothSharp: FloatArray,
        fromIdx: Int,
        toIdx: Int,
        isContinued: Boolean,
    ): VibrationPulse {
        val startMs = frames[fromIdx].timeMs
        val endMs = if (isContinued) frames[toIdx].timeMs else (frames[toIdx].timeMs + MELODY_FRAME_STEP_MS)
        val durationMs = (endMs - startMs).coerceIn(50L, 2_000L)

        var peakNorm = 0.08f
        var sharpWeighted = 0f
        var weightSum = 0f
        for (k in fromIdx..toIdx) {
            val v = norm[k]
            if (v > peakNorm) peakNorm = v
            val w = v.coerceAtLeast(0.05f)
            sharpWeighted += smoothSharp[k] * w
            weightSum += w
        }

        val pulseIntensity = (0.08f + 0.92f * peakNorm.pow(1.02f)).coerceIn(0.08f, 1.0f)
        val meanSharpness = (sharpWeighted / weightSum.coerceAtLeast(1e-4f)).coerceIn(0f, 1f)

        val count = (toIdx - fromIdx + 1).coerceAtLeast(2)
        val targetPoints = count.coerceAtMost(24)
        val curvePoints = ArrayList<HapticCurvePoint>(targetPoints)
        for (p in 0 until targetPoints) {
            val frac = p.toFloat() / (targetPoints - 1).coerceAtLeast(1)
            val srcIdx = (fromIdx + (frac * (toIdx - fromIdx)).toInt()).coerceIn(fromIdx, toIdx)
            val relTime = if (p == 0) {
                0L
            } else if (p == targetPoints - 1) {
                durationMs
            } else {
                (frames[srcIdx].timeMs - startMs).coerceIn(1L, (durationMs - 1L).coerceAtLeast(1L))
            }
            val localNorm = (norm[srcIdx] / peakNorm).coerceIn(0.08f, 1f)
            curvePoints += HapticCurvePoint(
                timeMs = relTime,
                intensity = localNorm,
                sharpness = smoothSharp[srcIdx],
            )
        }

        return VibrationPulse(
            timeMs = startMs,
            intensity = pulseIntensity,
            durationMs = durationMs,
            sharpness = meanSharpness,
            attackSharpness = 0.25f,
            decayRatio = 0.55f,
            texture = HapticTexture.SUSTAINED,
            level = VibrationPulse.intensityToLevel(pulseIntensity),
            curvePoints = curvePoints,
        )
    }

    /**
     * Legacy onset post-processing preserved for backward compatibility with direct (timeMs, rms) inputs.
     */
    suspend fun processOnsets(
        onsets: List<Pair<Long, Float>>,
        bpm: Int? = null,
        division: Int = 4
    ): List<VibrationPulse> = withContext(Dispatchers.Default) {
        try {
            _state.value = PostProcessState.Processing("Tri des onsets")
            if (onsets.isEmpty()) return@withContext emptyList<VibrationPulse>()

            val sorted = onsets.sortedBy { it.first }
            val pulses = mutableListOf<VibrationPulse>()

            var lastTime = -MIN_INTERVAL_MS
            var i = 0

            _state.value = PostProcessState.Processing("Fusion et compression")

            while (i < sorted.size) {
                val (baseTime, baseAmp) = sorted[i]

                if (baseAmp < MIN_INTENSITY || baseTime - lastTime < MIN_INTERVAL_MS) {
                    i++
                    continue
                }

                var mergedTime = baseTime
                var mergedAmp = baseAmp
                var count = 1

                var j = i + 1
                while (j < sorted.size && sorted[j].first - baseTime < MERGE_WINDOW_MS) {
                    mergedAmp += sorted[j].second
                    mergedTime += sorted[j].first
                    count++
                    j++
                }

                mergedAmp /= count
                mergedTime /= count

                val compressedAmp = mergedAmp.coerceIn(0f, 1f).pow(0.82f)

                val dynamicDuration = (BASE_DURATION_MS + (compressedAmp * (MAX_DURATION_MS - BASE_DURATION_MS)))
                    .toLong()
                    .coerceIn(MIN_DURATION_MS, MAX_DURATION_MS)

                val finalTime = bpm?.let {
                    val gridMs = 60_000f / it / division
                    round(mergedTime / gridMs) * gridMs
                }?.toLong() ?: mergedTime.toLong()

                val intensity = compressedAmp.coerceIn(0.15f, 1.0f)
                pulses.add(
                    VibrationPulse(
                        timeMs = finalTime,
                        intensity = intensity,
                        durationMs = dynamicDuration,
                        level = VibrationPulse.intensityToLevel(intensity),
                    )
                )

                lastTime = baseTime
                i = j
            }

            val sortedPulses = pulses.sortedBy { it.timeMs }
            _state.value = PostProcessState.Completed(sortedPulses)
            sortedPulses
        } catch (e: Exception) {
            _state.value = PostProcessState.Error("Erreur post-processing: ${e.message}")
            emptyList()
        }
    }

    private fun mergeCloseCandidates(sorted: List<HapticCandidate>): List<HapticCandidate> {
        val merged = mutableListOf<HapticCandidate>()
        var lastEmittedTime = -CANDIDATE_MIN_INTERVAL_MS
        var i = 0
        while (i < sorted.size) {
            val anchor = sorted[i]
            if (anchor.timeMs - lastEmittedTime < CANDIDATE_MIN_INTERVAL_MS) {
                i++
                continue
            }

            var dominant = anchor
            var dominantScore = candidateImpact(anchor)
            var weightedSharpness = anchor.sharpness * dominantScore
            var totalWeight = dominantScore
            var maxDuration = anchor.naturalDurationMs

            var j = i + 1
            while (j < sorted.size && sorted[j].timeMs - anchor.timeMs < CANDIDATE_MERGE_WINDOW_MS) {
                val next = sorted[j]
                val nextScore = candidateImpact(next)
                if (nextScore > dominantScore) {
                    dominant = next
                    dominantScore = nextScore
                }
                weightedSharpness += next.sharpness * nextScore
                totalWeight += nextScore
                if (next.naturalDurationMs > maxDuration) maxDuration = next.naturalDurationMs
                j++
            }

            // Preserve the dominant musical peak's exact onset timestamp and role so rhythms lock cleanly.
            merged += dominant.copy(
                sharpness = (weightedSharpness / totalWeight.coerceAtLeast(1e-5f)).coerceIn(0f, 1f),
                naturalDurationMs = maxDuration,
            )
            lastEmittedTime = dominant.timeMs
            i = j
        }
        return merged
    }

    /**
     * Prevents overly dense noisy sections from turning the linear motor into continuous buzz
     * by retaining only the most musically salient events inside any 1-second rolling window.
     */
    private fun limitPerceptualDensity(events: List<HapticCandidate>): List<HapticCandidate> {
        if (events.size <= MAX_EVENTS_PER_SECOND) return events
        val kept = mutableListOf<HapticCandidate>()
        for (candidate in events) {
            val windowStart = candidate.timeMs - DENSITY_WINDOW_MS
            val recentIndices = mutableListOf<Int>()
            for (idx in kept.lastIndex downTo 0) {
                if (kept[idx].timeMs < windowStart) break
                recentIndices += idx
            }
            if (recentIndices.size < MAX_EVENTS_PER_SECOND) {
                kept += candidate
            } else {
                val weakestIdx = recentIndices.minBy { candidateImpact(kept[it]) }
                if (candidateImpact(candidate) > candidateImpact(kept[weakestIdx]) * 1.08f) {
                    kept.removeAt(weakestIdx)
                    kept += candidate
                }
            }
        }
        return kept
    }

    /**
     * Leaves a short clean silent pause before each upcoming beat so linear motors stop cleanly
     * and every rhythmic hit feels distinct rather than blurring into the next one.
     */
    private fun sculptBreathingRoom(pulses: List<VibrationPulse>): List<VibrationPulse> {
        if (pulses.size <= 1) return pulses
        return pulses.mapIndexed { index, pulse ->
            val next = pulses.getOrNull(index + 1) ?: return@mapIndexed pulse
            val gapMs = next.timeMs - pulse.timeMs
            val maxAllowedDuration = (gapMs - MIN_BREATHING_GAP_MS).coerceAtLeast(18L)
            if (pulse.durationMs > maxAllowedDuration) {
                pulse.copy(durationMs = maxAllowedDuration)
            } else {
                pulse
            }
        }
    }

    private fun candidateImpact(candidate: HapticCandidate): Float {
        val roleWeight = when (candidate.role) {
            HapticMusicalRole.KICK_BASS -> 1.15f
            HapticMusicalRole.MELODY_LEAD -> 1.12f
            HapticMusicalRole.SNARE_SNAP -> 1.05f
            HapticMusicalRole.GROOVE -> 0.95f
            HapticMusicalRole.SWELL -> 0.85f
        }
        return candidate.rawRms * (0.62f + 0.38f * candidate.saliency.coerceIn(0f, 1f)) * roleWeight
    }

    private fun localNeighborhoodRms(events: List<HapticCandidate>, index: Int): Float {
        val centerMs = events[index].timeMs
        var sum = 0f
        var count = 0
        var left = index
        while (left >= 0 && abs(centerMs - events[left].timeMs) <= LOCAL_CONTEXT_WINDOW_MS) {
            sum += events[left].rawRms
            count++
            left--
        }
        var right = index + 1
        while (right < events.size && abs(events[right].timeMs - centerMs) <= LOCAL_CONTEXT_WINDOW_MS) {
            sum += events[right].rawRms
            count++
            right++
        }
        return if (count > 0) sum / count else events[index].rawRms
    }

    private fun classifyTexture(candidate: HapticCandidate): HapticTexture = when {
        candidate.isSwell || candidate.role == HapticMusicalRole.SWELL ->
            HapticTexture.SUSTAINED

        candidate.role == HapticMusicalRole.SNARE_SNAP ->
            HapticTexture.TRANSIENT

        candidate.role == HapticMusicalRole.KICK_BASS ->
            HapticTexture.PUNCH

        candidate.attackSharpness < 0.36f && candidate.naturalDurationMs >= 85L ->
            HapticTexture.SUSTAINED

        candidate.naturalDurationMs <= 46L && candidate.attackSharpness >= 0.56f ->
            HapticTexture.TRANSIENT

        else -> HapticTexture.PUNCH
    }

    private fun percentile(sortedAsc: List<Float>, fraction: Float): Float {
        if (sortedAsc.isEmpty()) return 0f
        if (sortedAsc.size == 1) return sortedAsc[0]
        val pos = fraction.coerceIn(0f, 1f) * (sortedAsc.size - 1)
        val low = pos.toInt()
        val high = (low + 1).coerceAtMost(sortedAsc.lastIndex)
        val weight = pos - low
        return sortedAsc[low] * (1f - weight) + sortedAsc[high] * weight
    }
}
