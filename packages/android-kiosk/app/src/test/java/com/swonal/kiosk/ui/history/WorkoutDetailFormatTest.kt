package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class WorkoutDetailFormatTest {

    @Test
    fun `sets read as weight x reps, bodyweight as reps`() {
        assertEquals("65 lb × 10", WorkoutDetailFormat.full(65.0, 10, false, "LB"))
        assertEquals("62.5×8", WorkoutDetailFormat.compact(62.5, 8, false, "LB"))
        assertEquals("15 reps", WorkoutDetailFormat.compact(0.0, 15, true, "LB"))
        assertEquals("30 kg × 5", WorkoutDetailFormat.full(66.0, 5, false, "KG"))
    }

    @Test
    fun `volume and duration`() {
        assertEquals("12,340", WorkoutDetailFormat.formatVolume(12_340.0, "LB"))
        assertEquals("454", WorkoutDetailFormat.formatVolume(1_000.0, "KG"))
        assertEquals("45 min", WorkoutDetailFormat.formatDuration(45 * 60_000L))
        assertEquals("1h 05m", WorkoutDetailFormat.formatDuration(65 * 60_000L))
        assertEquals("0 min", WorkoutDetailFormat.formatDuration(-5L))
    }

    @Test
    fun `partner names`() {
        assertEquals("Taylor", WorkoutDetailFormat.joinNames(listOf("Taylor")))
        assertEquals("Taylor and Sam", WorkoutDetailFormat.joinNames(listOf("Taylor", "Sam")))
        assertEquals("Taylor, Sam and Jo", WorkoutDetailFormat.joinNames(listOf("Taylor", "Sam", "Jo")))
    }
}
