package com.lebaillyapp.beatvibrator

import com.lebaillyapp.beatvibrator.domain.FrequencyBand
import com.lebaillyapp.beatvibrator.domain.HapticAnalysisMode
import com.lebaillyapp.beatvibrator.domain.HapticAnalysisProfile
import com.lebaillyapp.beatvibrator.domain.dsp.ButterworthFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

class HapticAnalysisProfileTest {
    @Test
    fun presetsAndSavedCustomBandSelectDifferentRanges() {
        assertEquals(HapticAnalysisMode.AUTO, HapticAnalysisProfile().mode)
        assertTrue(HapticAnalysisProfile().isAdaptive)
        assertEquals(FrequencyBand(0, 200), HapticAnalysisProfile(HapticAnalysisMode.BASS).band)
        assertFalse(HapticAnalysisProfile(HapticAnalysisMode.BASS).isAdaptive)
        assertEquals(FrequencyBand(250, 3500), HapticAnalysisProfile(HapticAnalysisMode.VOICE).band)
        assertEquals(FrequencyBand(90, 1100), HapticAnalysisProfile.restore("CUSTOM", 90, 1100).band)
        assertEquals(FrequencyBand(7960, 8000), HapticAnalysisProfile.restore("CUSTOM", 9999, 1).band)
        assertEquals(HapticAnalysisMode.AUTO, HapticAnalysisProfile.restore("unknown", 90, 1100).mode)
    }

    @Test
    fun voiceRangeKeepsMidrangeAndRejectsBassAndTreble() {
        val band = HapticAnalysisProfile(HapticAnalysisMode.VOICE).band
        val sampleRate = 44100
        fun outputRms(hz: Int): Double {
            val samples = FloatArray(sampleRate) { sin(2 * PI * hz * it / sampleRate).toFloat() }
            val highPassed = ButterworthFilter(band.lowHz.toFloat(), highPass = true).apply(samples, sampleRate)
            val filtered = ButterworthFilter(band.highHz.toFloat()).apply(highPassed, sampleRate)
            return sqrt((sampleRate / 2 until sampleRate).sumOf { filtered[it].toDouble() * filtered[it] } / (sampleRate / 2))
        }
        assertTrue(outputRms(1000) > 0.6)
        assertTrue(outputRms(70) < 0.1)
        assertTrue(outputRms(12000) < 0.1)
    }
}
