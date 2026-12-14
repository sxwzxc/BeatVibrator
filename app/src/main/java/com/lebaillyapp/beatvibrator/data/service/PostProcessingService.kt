package com.lebaillyapp.beatvibrator.data.service

import com.lebaillyapp.beatvibrator.domain.HapticCandidate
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
 * Transforms raw onset/candidate events into fine-grained [VibrationPulse] sequences with
 * track-wide dynamic range grading, texture classification, and natural envelope durations.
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

        // Fine-grained candidate grading constants
        private const val CANDIDATE_MIN_INTERVAL_MS = 45L
        private const val CANDIDATE_MERGE_WINDOW_MS = 55L
        private const val CANDIDATE_MIN_RMS = 0.002f
        private const val DYNAMIC_RANGE_DB = 26f
        private const val LOCAL_CONTEXT_WINDOW_MS = 1_500L
    }

    /**
     * Converts rich unnormalized [HapticCandidate]s across the full track into finely graded
     * [VibrationPulse] events spanning 32 perceptual tiers and three tactile textures.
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

            val merged = mergeCloseCandidates(sorted)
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

            val pulses = merged.mapIndexed { index, candidate ->
                // 1. Track-wide perceptual dB loudness (preserves quiet verses vs loud chorus drops)
                val dbFromCeiling = 20f * log10((candidate.rawRms / ceiling).coerceAtLeast(1e-4f))
                val globalNorm = ((dbFromCeiling + effectiveRangeDb) / effectiveRangeDb).coerceIn(0f, 1f)

                // 2. Centered local accent contrast within +-1.5s neighborhood, tapered near extremes
                //    so steady loud choruses reach full intensity without early clipping.
                val localAvg = localNeighborhoodRms(merged, index)
                val accentRatio = (candidate.rawRms / localAvg.coerceAtLeast(1e-4f)).coerceIn(0.45f, 2.2f)
                val accentDb = 20f * log10(accentRatio)
                val headroomTaper = (1f - abs(2f * globalNorm - 1f)).coerceIn(0.15f, 1f)
                val accentDelta = (accentDb / 40f).coerceIn(-0.08f, 0.08f) * headroomTaper

                val blended = if (merged.size >= 4) {
                    (globalNorm + accentDelta).coerceIn(0f, 1f)
                } else {
                    globalNorm
                }

                // Gentle perceptual curve keeping fine granularity across soft, mid, and strong hits.
                val intensity = (0.06f + 0.94f * blended.pow(1.05f)).coerceIn(0.06f, 1.0f)

                val texture = classifyTexture(candidate)
                val durationMs = when (texture) {
                    HapticTexture.TRANSIENT -> candidate.naturalDurationMs.coerceIn(18L, 50L)
                    HapticTexture.PUNCH -> candidate.naturalDurationMs.coerceIn(32L, 165L)
                    HapticTexture.SUSTAINED -> candidate.naturalDurationMs.coerceIn(85L, 220L)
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

            _state.value = PostProcessState.Completed(pulses)
            pulses
        } catch (e: Exception) {
            _state.value = PostProcessState.Error("Post-processing error: ${e.message}")
            emptyList()
        }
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
            var weightedSharpness = anchor.sharpness * anchor.rawRms
            var totalWeight = anchor.rawRms
            var maxDuration = anchor.naturalDurationMs

            var j = i + 1
            while (j < sorted.size && sorted[j].timeMs - anchor.timeMs < CANDIDATE_MERGE_WINDOW_MS) {
                val next = sorted[j]
                if (next.rawRms > dominant.rawRms) dominant = next
                weightedSharpness += next.sharpness * next.rawRms
                totalWeight += next.rawRms
                if (next.naturalDurationMs > maxDuration) maxDuration = next.naturalDurationMs
                j++
            }

            // Preserve the strongest peak's exact onset timestamp so rhythms stay razor-tight.
            merged += dominant.copy(
                sharpness = (weightedSharpness / totalWeight.coerceAtLeast(1e-5f)).coerceIn(0f, 1f),
                naturalDurationMs = maxDuration,
            )
            lastEmittedTime = dominant.timeMs
            i = j
        }
        return merged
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
        candidate.isSwell || (candidate.attackSharpness < 0.36f && candidate.naturalDurationMs >= 85L) ->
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
