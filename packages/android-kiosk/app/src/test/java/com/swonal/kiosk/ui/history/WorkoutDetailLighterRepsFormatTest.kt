package com.swonal.kiosk.ui.history

import com.swonal.kiosk.db.history.HistorySet
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class WorkoutDetailLighterRepsFormatTest {

    private fun set(weightLb: Double, reps: Int, assistedReps: Int, mode: String) = HistorySet(
        id = "s", sessionId = "w", exerciseId = "e", exerciseName = "Press", muscleGroup = "Chest", accessory = null,
        setNumber = 1, mode = mode, weightLb = weightLb, reps = reps, volumeLb = 0.0, timestampMs = 0L, assistedReps = assistedReps
    )

    @Test
    fun `a set row adds its lighter reps after the full-weight reps`() {
        assertEquals("65 lb × 8 + 12 Burnout", WorkoutDetailFormat.setText(set(65.0, 8, 12, "chains+burnout"), false, "LB"))
        assertEquals("8 reps + 12 Burnout", WorkoutDetailFormat.setText(set(0.0, 8, 12, "burnout"), true, "LB"))
        assertEquals("30 kg × 0 + 6 Spotter", WorkoutDetailFormat.setText(set(66.0, 0, 6, "spotter"), false, "KG"))
        assertEquals("65 lb × 8 + 2 lighter", WorkoutDetailFormat.setText(set(65.0, 8, 2, "standard"), false, "LB"))
    }

    @Test
    fun `a set without lighter reps reads as before`() {
        assertEquals("65 lb × 10", WorkoutDetailFormat.setText(set(65.0, 10, 0, "burnout"), false, "LB"))
        assertEquals("15 reps", WorkoutDetailFormat.setText(set(0.0, 15, 0, "standard"), true, "LB"))
    }
}
