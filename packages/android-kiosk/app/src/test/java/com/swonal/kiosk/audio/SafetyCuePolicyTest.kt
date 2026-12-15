package com.swonal.kiosk.audio

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SafetyCuePolicyTest {

    private val safety = SwonalSoundEngine.Cue.SAFETY_CUTOUT

    @Test
    fun `the safety cue moves to the alarm stream only while the music stream is silent`() {
        assertTrue(SafetyCuePolicy.usesAlarm(safety, musicIndex = 0, stateSilent = true))
        assertTrue(SafetyCuePolicy.usesAlarm(safety, musicIndex = 0, stateSilent = false), "the stream itself is at 0")
        assertFalse(SafetyCuePolicy.usesAlarm(safety, musicIndex = 7, stateSilent = false))
        assertFalse(
            SafetyCuePolicy.usesAlarm(safety, musicIndex = 7, stateSilent = true),
            "an audible stream carries the cue at the level actually playing"
        )
    }

    @Test
    fun `an unreadable music stream falls back to the muted-or-0 state`() {
        assertTrue(SafetyCuePolicy.usesAlarm(safety, musicIndex = null, stateSilent = true))
        assertFalse(SafetyCuePolicy.usesAlarm(safety, musicIndex = null, stateSilent = false))
    }

    @Test
    fun `every other cue stays on the music stream, silent with it`() {
        SwonalSoundEngine.Cue.values().filter { it != safety }.forEach { cue ->
            assertFalse(SafetyCuePolicy.usesAlarm(cue, musicIndex = 0, stateSilent = true), cue.name)
        }
    }

    @Test
    fun `a silent alarm stream is raised to 60 percent, at least one step`() {
        assertEquals(4, SafetyCuePolicy.alarmRaiseIndex(alarmIndex = 0, alarmMax = 7)) // 7 * 0.6 = 4.2
        assertEquals(9, SafetyCuePolicy.alarmRaiseIndex(alarmIndex = 0, alarmMax = 15))
        assertEquals(1, SafetyCuePolicy.alarmRaiseIndex(alarmIndex = 0, alarmMax = 1))
    }

    @Test
    fun `an audible alarm stream, or one without a usable range, is left alone`() {
        assertNull(SafetyCuePolicy.alarmRaiseIndex(alarmIndex = 2, alarmMax = 7))
        assertNull(SafetyCuePolicy.alarmRaiseIndex(alarmIndex = 7, alarmMax = 7))
        assertNull(SafetyCuePolicy.alarmRaiseIndex(alarmIndex = 0, alarmMax = 0))
    }
}
