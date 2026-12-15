package com.lebaillyapp.beatvibrator

import com.lebaillyapp.beatvibrator.domain.HapticFeelMode
import com.lebaillyapp.beatvibrator.domain.HapticOutputMode
import com.lebaillyapp.beatvibrator.domain.HapticResponseCurve
import com.lebaillyapp.beatvibrator.domain.VibrationProfile
import org.junit.Assert.assertEquals
import org.junit.Test

class VibrationProfileTest {
    @Test
    fun settingsSurviveSavingAndRestore() {
        val profile = VibrationProfile(
            enabled = false,
            strengthPercent = 180,
            sensitivityPercent = 72,
            lengthPercent = 125,
            timingMs = 240,
            outputMode = HapticOutputMode.AUDIO_COUPLED,
            feelMode = HapticFeelMode.MELODY,
            responseCurve = HapticResponseCurve.LINEAR,
        )
        assertEquals(profile, VibrationProfile.restore(profile.serialize()))
    }

    @Test
    fun legacyFiveFieldProfileRestoresWithCurrentDefaults() {
        val restored = VibrationProfile.restore("0,55,72,125,-35")
        assertEquals(
            VibrationProfile(
                enabled = false,
                strengthPercent = 55,
                sensitivityPercent = 72,
                lengthPercent = 125,
                timingMs = -35,
                outputMode = HapticOutputMode.MIHAPTIC_WAVEFORM,
                feelMode = HapticFeelMode.BEAT,
                responseCurve = HapticResponseCurve.LOGARITHMIC,
            ),
            restored,
        )
    }

    @Test
    fun legacyProfilesWithSeparateAudioDelayMigrateIntoUnifiedSyncOffset() {
        // Legacy 6-field: timingMs=15, audioDelayMs=200 -> unified timingMs=215
        val restoredSix = VibrationProfile.restore("1,80,70,110,15,200")
        assertEquals(
            VibrationProfile(
                enabled = true,
                strengthPercent = 80,
                sensitivityPercent = 70,
                lengthPercent = 110,
                timingMs = 215,
                outputMode = HapticOutputMode.MIHAPTIC_WAVEFORM,
                feelMode = HapticFeelMode.BEAT,
                responseCurve = HapticResponseCurve.LOGARITHMIC,
            ),
            restoredSix,
        )

        // Legacy 8-field: timingMs=-20, audioDelayMs=120, AUDIO_COUPLED, MELODY -> unified timingMs=100
        val restoredEight = VibrationProfile.restore("1,150,70,110,-20,120,AUDIO_COUPLED,MELODY")
        assertEquals(
            VibrationProfile(
                enabled = true,
                strengthPercent = 150,
                sensitivityPercent = 70,
                lengthPercent = 110,
                timingMs = 100,
                outputMode = HapticOutputMode.AUDIO_COUPLED,
                feelMode = HapticFeelMode.MELODY,
                responseCurve = HapticResponseCurve.LOGARITHMIC,
            ),
            restoredEight,
        )
    }

    @Test
    fun unknownEnumsFallBackSafely() {
        val restored = VibrationProfile.restore("1,80,70,110,15,UNKNOWN_ENGINE,UNKNOWN_FEEL,UNKNOWN_CURVE")
        assertEquals(HapticOutputMode.MIHAPTIC_WAVEFORM, restored.outputMode)
        assertEquals(HapticFeelMode.BEAT, restored.feelMode)
        assertEquals(HapticResponseCurve.LOGARITHMIC, restored.responseCurve)
    }

    @Test
    fun syncOffsetShiftsPulseTimingAndNeverGoesNegative() {
        assertEquals(1000L, VibrationProfile().pulseTimeMs(1000L))
        assertEquals(1120L, VibrationProfile(timingMs = 120).pulseTimeMs(1000L))
        assertEquals(970L, VibrationProfile(timingMs = -30).pulseTimeMs(1000L))
        assertEquals(0L, VibrationProfile(timingMs = -50).pulseTimeMs(25L))
    }

    @Test
    fun invalidAndOutOfRangeSavedSettingsAreSafe() {
        assertEquals(VibrationProfile(), VibrationProfile.restore("incomplete"))
        assertEquals(VibrationProfile(true, 200, 0, 175, -200), VibrationProfile.restore("1,350,-10,900,-300"))
        assertEquals(500, VibrationProfile.restore("1,100,85,100,650").timingMs)
    }
}
