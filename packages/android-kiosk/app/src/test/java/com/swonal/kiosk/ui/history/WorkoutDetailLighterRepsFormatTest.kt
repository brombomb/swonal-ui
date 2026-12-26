package com.swonal.kiosk.ui.history

import com.swonal.kiosk.db.history.HistorySet
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class WorkoutDetailLighterRepsFormatTest {

    private fun set(weightLb: Double, reps: Int, assistedReps: Int, mode: String) = HistorySet(
        id = "s", sessionId = "w", exerciseId = "e", exerciseName = "Press", muscleGroup = "Chest", accessory = null,
        setNumber = 1, mode = mode, weightLb = weightLb, reps = reps, volumeLb = 0.0, timestampMs = 0L, assistedReps = assistedReps
    )

    @Test
    fun `a set's lighter reps get their own line, named by its assist`() {
        assertEquals("+ 12 Burnout", WorkoutDetailFormat.lighterLine(set(65.0, 8, 12, "chains+burnout")))
        assertEquals("+ 6 Spotter", WorkoutDetailFormat.lighterLine(set(66.0, 0, 6, "spotter")))
        assertEquals("+ 2 lighter", WorkoutDetailFormat.lighterLine(set(65.0, 8, 2, "standard")))
        assertNull(WorkoutDetailFormat.lighterLine(set(65.0, 10, 0, "burnout")))
    }

    @Test
    fun `a set on one line adds its lighter reps after the full-weight reps`() {
        assertEquals("65 lb × 8 + 12 Burnout", WorkoutDetailFormat.oneLine(set(65.0, 8, 12, "chains+burnout"), false, "LB"))
        assertEquals("8 reps + 12 Burnout", WorkoutDetailFormat.oneLine(set(0.0, 8, 12, "burnout"), true, "LB"))
        assertEquals("30 kg × 0 + 6 Spotter", WorkoutDetailFormat.oneLine(set(66.0, 0, 6, "spotter"), false, "KG"))
    }

    @Test
    fun `a set without lighter reps reads as before`() {
        assertEquals("65 lb × 10", WorkoutDetailFormat.oneLine(set(65.0, 10, 0, "burnout"), false, "LB"))
        assertEquals("15 reps", WorkoutDetailFormat.oneLine(set(0.0, 15, 0, "standard"), true, "LB"))
    }

    @Test
    fun `the Edit dialog says its reps are full-weight reps when the set has lighter reps`() {
        assertEquals(
            "Press · Set 1 · Reps here are full-weight reps; the 12 Burnout reps stay as logged",
            WorkoutDetailFormat.editLabel("Press · Set 1", set(65.0, 8, 12, "chains+burnout"))
        )
        assertEquals(
            "Press · Set 3 · Reps here are full-weight reps; the 1 lighter rep stays as logged",
            WorkoutDetailFormat.editLabel("Press · Set 3", set(65.0, 8, 1, "chains"))
        )
        assertEquals("Press · Set 2", WorkoutDetailFormat.editLabel("Press · Set 2", set(65.0, 8, 0, "standard")))
    }
}
