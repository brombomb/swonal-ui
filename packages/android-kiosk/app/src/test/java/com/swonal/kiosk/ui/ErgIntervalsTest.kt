package com.swonal.kiosk.ui

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ErgIntervalsTest {
    @Test fun usesExactWorkRestBoundariesAndEndsAfterLastWorkInterval() {
        assertEquals(ErgPhase(1, true, 30), ergPhase(0, 30, 30, 6))
        assertEquals(ErgPhase(1, false, 30), ergPhase(30000, 30, 30, 6))
        assertEquals(ErgPhase(2, true, 30), ergPhase(60000, 30, 30, 6))
        assertEquals(ErgPhase(6, true, 1), ergPhase(329999, 30, 30, 6))
        assertNull(ergPhase(330000, 30, 30, 6))
        assertTrue(isSkiErg("Standing Ski Erg"))
    }
}
