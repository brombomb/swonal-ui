package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class SetVolumeTest {

    @Test
    fun `volume is full reps x weight plus the lighter reps' volume`() {
        assertEquals(800.0, SetVolume.volumeLb(100.0, 8))
        assertEquals(1760.0, SetVolume.volumeLb(100.0, 8, 12, 960.0))
        // Each part rounds to 0.1 lb (full reps as before); the lighter volume is capped at its reps x weight.
        assertEquals(101.2 + 33.7, SetVolume.volumeLb(33.73, 3, 1, 50.0), 1e-9)
        // The lighter part rounds a tie up, like server-app and SQLite's ROUND, so a set's volume stays on
        // the 0.1 lb grid and its workout's total reads the same stored or summed.
        assertEquals(20.0 + 14.3, SetVolume.volumeLb(20.0, 1, 1, 14.25), 1e-9)
        assertEquals(0.0, SetVolume.volumeLb(100.0, 0, 5, null))
        // Lighter reps beyond the 500-rep cap (full reps edited up) don't count.
        assertEquals(49_500.0 + 500.0, SetVolume.volumeLb(100.0, 495, 12, 960.0))
    }

    @Test
    fun `lighter reps stay within what the rep cap leaves`() {
        assertNull(SetVolume.assistedReps(null, 8))
        assertEquals(12, SetVolume.assistedReps(12, 8))
        assertEquals(0, SetVolume.assistedReps(-1, 8))
        assertEquals(5, SetVolume.assistedReps(12, 495))
        assertEquals(0, SetVolume.assistedReps(12, 500))
        assertEquals(0, SetVolume.assistedReps(12, 600))
    }

    @Test
    fun `lighter volume needs a count and stays within 0 and reps x weight`() {
        assertNull(SetVolume.assistedVolumeLb(100.0, null, 300.0))
        assertNull(SetVolume.assistedVolumeLb(100.0, 3, null))
        assertNull(SetVolume.assistedVolumeLb(100.0, 3, Double.NaN))
        assertNull(SetVolume.assistedVolumeLb(100.0, 3, Double.POSITIVE_INFINITY))
        assertEquals(250.0, SetVolume.assistedVolumeLb(100.0, 3, 250.0))
        assertEquals(300.0, SetVolume.assistedVolumeLb(100.0, 3, 1000.0))
        assertEquals(0.0, SetVolume.assistedVolumeLb(100.0, 3, -5.0))
        assertEquals(0.0, SetVolume.assistedVolumeLb(0.0, 3, 50.0))
    }
}
