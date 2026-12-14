package com.lebaillyapp.beatvibrator

import com.lebaillyapp.beatvibrator.domain.VibrationProfile
import org.junit.Assert.assertEquals
import org.junit.Test

class VibrationProfileTest {
    @Test
    fun settingsSurviveSavingAndRestore() {
        val profile = VibrationProfile(false, 55, 72, 125, -35, audioDelayMs = 240)
        assertEquals(profile, VibrationProfile.restore(profile.serialize()))
    }

    @Test
    fun existingProfilesKeepTheirSettingsAndReceiveTheDefaultAudioDelay() {
        val restored = VibrationProfile.restore("0,55,72,125,-35")
        assertEquals(VibrationProfile(false, 55, 72, 125, -35, audioDelayMs = 120), restored)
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
