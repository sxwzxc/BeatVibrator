package com.lebaillyapp.beatvibrator

import com.lebaillyapp.beatvibrator.domain.HapticOutputMode
import com.lebaillyapp.beatvibrator.domain.VibrationProfile
import org.junit.Assert.assertEquals
import org.junit.Test

class VibrationProfileTest {
    @Test
    fun settingsSurviveSavingAndRestore() {
        val profile = VibrationProfile(
            enabled = false,
            strengthPercent = 55,
            sensitivityPercent = 72,
            lengthPercent = 125,
            timingMs = -35,
            audioDelayMs = 240,
            outputMode = HapticOutputMode.AUDIO_COUPLED,
        )
        assertEquals(profile, VibrationProfile.restore(profile.serialize()))
    }

    @Test
    fun existingProfilesKeepTheirSettingsAndReceiveTheDefaultAudioDelay() {
        val restored = VibrationProfile.restore("0,55,72,125,-35")
        assertEquals(
            VibrationProfile(false, 55, 72, 125, -35, audioDelayMs = 120, outputMode = HapticOutputMode.MIHAPTIC_WAVEFORM),
            restored,
        )
    }

    @Test
    fun sixFieldProfilesRestoreWithDefaultOutputMode() {
        val restored = VibrationProfile.restore("1,80,70,110,15,200")
        assertEquals(
            VibrationProfile(true, 80, 70, 110, 15, audioDelayMs = 200, outputMode = HapticOutputMode.MIHAPTIC_WAVEFORM),
            restored,
        )
    }

    @Test
    fun unknownOutputModeFallsBackSafely() {
        val restored = VibrationProfile.restore("1,80,70,110,15,200,UNKNOWN_ENGINE")
        assertEquals(HapticOutputMode.MIHAPTIC_WAVEFORM, restored.outputMode)
    }

    @Test
    fun playbackDelayIsAddedBeforeFineSyncTrim() {
        assertEquals(1120L, VibrationProfile().pulseTimeMs(1000L))
        assertEquals(1090L, VibrationProfile(timingMs = -30).pulseTimeMs(1000L))
        assertEquals(1000L, VibrationProfile(audioDelayMs = 0).pulseTimeMs(1000L))
        assertEquals(0L, VibrationProfile(audioDelayMs = 0, timingMs = -50).pulseTimeMs(25L))
    }

    @Test
    fun invalidAndOutOfRangeSavedSettingsAreSafe() {
        assertEquals(VibrationProfile(), VibrationProfile.restore("incomplete"))
        assertEquals(VibrationProfile(true, 100, 0, 175, -200), VibrationProfile.restore("1,200,-10,900,-300"))
        assertEquals(500, VibrationProfile.restore("1,100,85,100,0,650").audioDelayMs)
    }
}
