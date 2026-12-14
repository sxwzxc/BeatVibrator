package com.lebaillyapp.beatvibrator

import com.lebaillyapp.beatvibrator.domain.HapticPulseCursor
import com.lebaillyapp.beatvibrator.domain.VibrationPulse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HapticPulseCursorTest {
    private val pulses = listOf(100L, 250L, 400L).map { VibrationPulse(it, 0.75f, 80L) }

    @Test
    fun slightlyLateFirstClockTickStillPlaysTheOpeningBeat() {
        val first = VibrationPulse(0L, 1f, 80L)
        val cursor = HapticPulseCursor(listOf(first, pulses[0]), 18L, allowOpeningBeat = true)

        assertEquals(first.copy(durationMs = 62L), cursor.advance(18L))
        assertNull(cursor.advance(25L))
    }

    @Test
    fun firstReadingAtMidTrackDoesNotPickUpOldBeats() {
        val cursor = HapticPulseCursor(pulses, 270L, allowOpeningBeat = true)
        assertNull(cursor.advance(270L))
        assertEquals(400L, cursor.nextTimeMs)
    }

    @Test
    fun emitsAtOrAfterAHitOnlyOnce() {
        val cursor = HapticPulseCursor(pulses, 0L)
        assertNull(cursor.advance(99L))
        assertEquals(pulses[0], cursor.advance(100L))
        assertNull(cursor.advance(110L))
        assertEquals(250L, cursor.nextTimeMs)
    }

    @Test
    fun resumeOrSeekDoesNotReplayPastPulses() {
        val cursor = HapticPulseCursor(pulses, 260L)
        assertNull(cursor.advance(260L))
        assertEquals(400L, cursor.nextTimeMs)
        assertEquals(pulses[2], cursor.advance(400L))
    }

    @Test
    fun latePollSkipsOldHitsAndOnlyPlaysTheRemainingDuration() {
        val cursor = HapticPulseCursor(pulses, 0L)
        assertEquals(pulses[1].copy(durationMs = 58L), cursor.advance(272L))
        assertNull(cursor.advance(500L))
        assertNull(cursor.nextTimeMs)
    }
}
