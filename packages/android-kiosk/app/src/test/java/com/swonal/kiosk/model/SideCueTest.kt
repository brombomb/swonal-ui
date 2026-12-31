package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class SideCueTest {
    @Test
    fun `the log button names the side it logs`() {
        assertEquals("Log Side 1", SideCue.logLabel(1, awaitingSwitch = false))
        assertEquals("Log Side 2", SideCue.logLabel(2, awaitingSwitch = false))
    }

    @Test
    fun `a logged Side 1 still on screen is not offered for logging again`() {
        assertEquals("Side 1 Logged ✓", SideCue.logLabel(1, awaitingSwitch = true))
    }

    @Test
    fun `other moves keep the usual button and countdown`() {
        assertNull(SideCue.logLabel(null, awaitingSwitch = false))
        assertEquals("Logging set in 3s", SideCue.countdownLabel(null, 3))
    }

    @Test
    fun `the countdown names the side and is no longer than the full button label`() {
        assertEquals("Side 2 logs in 10s", SideCue.countdownLabel(2, 10))
        assertEquals("Complete & Log Set".length, SideCue.countdownLabel(2, 10).length)
    }

    @Test
    fun `the dial says Side 2 until the first rep`() {
        assertEquals("NOW SIDE 2", SideCue.dialNote(2, awaitingSwitch = false, sideDone = false, setReps = 0))
        assertNull(SideCue.dialNote(2, awaitingSwitch = false, sideDone = false, setReps = 1))
    }

    @Test
    fun `a held step asks for the switch and Next, as its set line does`() {
        assertEquals("SWITCH, TAP NEXT", SideCue.dialNote(1, awaitingSwitch = true, sideDone = true, setReps = 0))
        // Also after a rep too many on it
        assertEquals("SWITCH, TAP NEXT", SideCue.dialNote(1, awaitingSwitch = true, sideDone = true, setReps = 1))
        assertNull(SideCue.dialNote(null, awaitingSwitch = true, sideDone = true, setReps = 0))
    }

    @Test
    fun `no note on Side 1, a logged Side 2, or other moves`() {
        assertNull(SideCue.dialNote(1, awaitingSwitch = false, sideDone = false, setReps = 0))
        assertNull(SideCue.dialNote(2, awaitingSwitch = false, sideDone = true, setReps = 0))
        assertNull(SideCue.dialNote(null, awaitingSwitch = false, sideDone = false, setReps = 0))
    }

    @Test
    fun `the note is shown only with the weight known to be off`() {
        assertEquals("NOW SIDE 2", SideCue.shownNote("NOW SIDE 2", weightOn = false, statusUnknown = false))
        assertNull(SideCue.shownNote("NOW SIDE 2", weightOn = true, statusUnknown = false))
        assertNull(SideCue.shownNote("NOW SIDE 2", weightOn = false, statusUnknown = true))
    }
}
