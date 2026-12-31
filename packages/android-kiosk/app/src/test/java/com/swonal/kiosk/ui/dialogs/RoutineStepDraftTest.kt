package com.swonal.kiosk.ui.dialogs

import com.swonal.kiosk.model.AutoAdjust
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.WorkoutBlockItem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The routine builder's step draft ([RoutineStepDraft]) keeps the per-arm weight a step saves, and works out the bar
 * total only where it is shown or typed. These tests change the library between opening the builder and saving
 * (a custom move's attachment edited BAR <-> HANDLES from the Companion, MCP or a sync refresh, safety review F1):
 * what is saved must be the per-arm weight that was loaded, or the one the lifter typed, never a total read per arm.
 */
class RoutineStepDraftTest {

    private fun custom(accessory: String) =
        Exercise(id = CUSTOM, name = "My Deadlift", muscleGroup = "Legs", accessory = accessory, unilateral = false)

    private val bar = listOf(custom("BAR"))
    private val handles = listOf(custom("HANDLES"))
    private val notLoaded = emptyList<Exercise>()

    private fun saved(perArmLb: Double) = WorkoutBlockItem(exerciseId = CUSTOM, targetWeightLb = perArmLb)

    /**
     * A weight typed as the builder does it: the keypad opens under the library [openedWith] (that is how it shows
     * and takes the number), and its result is applied under the library [appliedWith].
     */
    private fun RoutineStepDraft.type(value: Double, unit: String, openedWith: List<Exercise>, appliedWith: List<Exercise>): Boolean =
        applyWeightEntry(value, unit, auto = false, shownAsBar = isBarMove(openedWith), barNow = isBarMove(appliedWith))

    // --- untouched steps --------------------------------------------------------------------

    @Test
    fun `SAFETY an untouched step saves its loaded per-arm weight after its move stops being a bar move`() {
        for (unit in listOf("LB", "KG")) {
            for (perArm in listOf(40.0, 20.25, 22.5, 5.0, 100.0)) {
                val step = RoutineStepDraft.fromSaved(saved(perArm))
                // Opened on a bar move: shown as the bar total.
                assertEquals(Units.formatDisplayWeight(perArm * 2, unit), step.shownWeight(unit, step.isBarMove(bar)))
                // The library changes BAR -> HANDLES before Save: the step now reads per arm, and saves the same.
                assertEquals(Units.formatDisplayWeight(perArm, unit), step.shownWeight(unit, step.isBarMove(handles)))
                assertEquals(perArm, step.toBlockItem().targetWeightLb, "$perArm/arm in $unit")
            }
        }
        // The F1 example: 40/arm shown as 80 LB TOTAL, the move edited to handles: saves 40, not 80.
        val step = RoutineStepDraft.fromSaved(saved(40.0))
        assertEquals("80 LB TOTAL", step.weightLabel("LB", step.isBarMove(bar)))
        assertEquals("40 LB", step.weightLabel("LB", step.isBarMove(handles)))
        assertEquals(40.0, step.toBlockItem().targetWeightLb)
    }

    @Test
    fun `SAFETY an untouched step saves its loaded per-arm weight after its move becomes a bar move`() {
        for (unit in listOf("LB", "KG")) {
            for (perArm in listOf(40.0, 20.25, 22.5)) {
                val step = RoutineStepDraft.fromSaved(saved(perArm))
                assertEquals(Units.formatDisplayWeight(perArm, unit), step.shownWeight(unit, step.isBarMove(handles)))
                // HANDLES -> BAR: shown doubled as the total, saved unchanged (not halved).
                assertEquals(Units.formatDisplayWeight(perArm * 2, unit), step.shownWeight(unit, step.isBarMove(bar)))
                assertEquals(perArm, step.toBlockItem().targetWeightLb, "$perArm/arm in $unit")
            }
        }
    }

    @Test
    fun `SAFETY a library loaded after the builder opened changes no saved weight`() {
        // Cache empty at open (unknown move: per arm), the library arrives with the move as a bar move.
        val step = RoutineStepDraft.fromSaved(saved(40.0))
        assertFalse(step.isBarMove(notLoaded))
        assertEquals("40 LB", step.weightLabel("LB", step.isBarMove(notLoaded)))
        assertTrue(step.isBarMove(bar))
        assertEquals("80 LB TOTAL", step.weightLabel("LB", step.isBarMove(bar)))
        assertEquals(40.0, step.toBlockItem().targetWeightLb)
    }

    // --- edited steps -----------------------------------------------------------------------

    @Test
    fun `SAFETY a total typed on a bar move saves half, even after the move stops being a bar move`() {
        val step = RoutineStepDraft.fromSaved(saved(40.0))
        assertTrue(step.type(90.0, "LB", openedWith = bar, appliedWith = bar))
        assertEquals(45.0, step.targetWeightLb)
        assertEquals("90 LB TOTAL", step.weightLabel("LB", step.isBarMove(bar)))
        // BAR -> HANDLES before Save: 45 per arm, shown and saved; never the 90 typed.
        assertEquals("45 LB", step.weightLabel("LB", step.isBarMove(handles)))
        assertEquals(45.0, step.toBlockItem().targetWeightLb)

        // In kg: 41 kg total = 90.39 lb, rounded down to 90 lb total, 45 per arm.
        val kg = RoutineStepDraft.fromSaved(saved(40.0))
        assertTrue(kg.type(41.0, "KG", openedWith = bar, appliedWith = bar))
        assertEquals(45.0, kg.toBlockItem().targetWeightLb)
        // Shown as it saves (rounded down to the per-arm 0.5 lb grid): 90 lb total.
        assertEquals(Units.formatDisplayWeight(90.0, "KG"), kg.shownWeight("KG", true))
    }

    @Test
    fun `SAFETY a per-arm weight typed on a handle move saves as typed, even after the move becomes a bar move`() {
        val step = RoutineStepDraft.fromSaved(saved(40.0))
        assertTrue(step.type(50.0, "LB", openedWith = handles, appliedWith = handles))
        assertEquals("100 LB TOTAL", step.weightLabel("LB", step.isBarMove(bar)))
        assertEquals(50.0, step.toBlockItem().targetWeightLb)
    }

    @Test
    fun `SAFETY a weight typed while the move changed status is refused and changes nothing`() {
        // Keypad opened on the bar move ("90 LB TOTAL" typed); the library flips to HANDLES before Set Weight.
        val step = RoutineStepDraft.fromSaved(saved(40.0))
        assertFalse(step.type(90.0, "LB", openedWith = bar, appliedWith = handles))
        assertEquals(40.0, step.toBlockItem().targetWeightLb)
        // And the other way: 50 typed per arm for handles is not read as a 50 total (25 per arm).
        assertFalse(step.type(50.0, "LB", openedWith = handles, appliedWith = bar))
        assertEquals(40.0, step.toBlockItem().targetWeightLb)
        // A refused value doesn't make an AUTO step fixed either.
        val auto = RoutineStepDraft.fromSaved(saved(40.0).copy(autoWeight = true))
        assertFalse(auto.type(90.0, "LB", openedWith = bar, appliedWith = handles))
        assertTrue(auto.autoWeight)
    }

    @Test
    fun `retyping the number shown keeps the step's weight exactly`() {
        // 20.25/arm (saved by another client) shows as 40.5 total; typing 40.5 keeps 20.25, not 20.0.
        val step = RoutineStepDraft.fromSaved(saved(20.25))
        assertTrue(step.type(40.5, "LB", openedWith = bar, appliedWith = bar))
        assertEquals(20.25, step.toBlockItem().targetWeightLb)
        // Per arm (handles), as before the bar change: Units.routineStepWeightLbToSave.
        val kg = RoutineStepDraft.fromSaved(saved(22.5))
        assertTrue(kg.type(kg.shownWeight("KG", false), "KG", openedWith = handles, appliedWith = handles))
        assertEquals(22.5, kg.toBlockItem().targetWeightLb)
    }

    // --- move change, AUTO, load and save ---------------------------------------------------

    @Test
    fun `SAFETY changing a step's move keeps its per-arm weight, never doubling it`() {
        val library = listOf(
            Exercise(id = "ex-deadlift", name = "Deadlift", muscleGroup = "Legs", accessory = "BAR"),
            Exercise(id = "ex-bench", name = "Bench Press", muscleGroup = "Chest", accessory = "HANDLES")
        )
        val step = RoutineStepDraft(exerciseId = "ex-deadlift")
        assertTrue(step.type(80.0, "LB", openedWith = library, appliedWith = library))
        assertEquals("80 LB TOTAL", step.weightLabel("LB", step.isBarMove(library)))
        step.exerciseId = "ex-bench"
        assertEquals("40 LB", step.weightLabel("LB", step.isBarMove(library)))
        assertEquals(40.0, step.toBlockItem().targetWeightLb)
        step.exerciseId = "ex-deadlift"
        assertEquals("80 LB TOTAL", step.weightLabel("LB", step.isBarMove(library)))
        assertEquals(40.0, step.toBlockItem().targetWeightLb)
    }

    @Test
    fun `AUTO keeps the step's weight and saves the first-time weight, whatever the move`() {
        val step = RoutineStepDraft.fromSaved(saved(40.0))
        assertTrue(step.applyWeightEntry(80.0, "LB", auto = true, shownAsBar = true, barNow = false))
        assertTrue(step.autoWeight)
        assertEquals("AUTO", step.weightLabel("LB", true))
        assertEquals(40.0, step.targetWeightLb)
        assertEquals(AutoAdjust.FIXED_DEFAULT_WEIGHT_LB, step.toBlockItem().targetWeightLb)
        // A number makes it fixed again.
        assertTrue(step.type(60.0, "LB", openedWith = bar, appliedWith = bar))
        assertFalse(step.autoWeight)
        assertEquals(30.0, step.toBlockItem().targetWeightLb)
    }

    @Test
    fun `a saved step opens and saves with its own mode string, the percent the motor applies, and its attachment`() {
        val item = WorkoutBlockItem(
            exerciseId = CUSTOM, sets = 4, targetReps = 8, mode = "chains+burnout", modifierPct = 150,
            targetWeightLb = 47.3, accessory = " bar ", autoWeight = false
        )
        val step = RoutineStepDraft.fromSaved(item)
        assertEquals("chains+burnout", step.mode)
        assertEquals(Units.effectiveModifierPct("chains+burnout", 150), step.modifierPct)
        val out = step.toBlockItem()
        assertEquals(CUSTOM, out.exerciseId)
        assertEquals(4, out.sets)
        assertEquals(8, out.targetReps)
        assertEquals("chains+burnout", out.mode)
        assertEquals(Units.routineItemModifierPct("chains+burnout", step.modifierPct), out.modifierPct)
        assertEquals(47.3, out.targetWeightLb)
        assertEquals("BAR", out.accessory)
        // A legacy mode the builder doesn't know is saved as it was.
        assertEquals("spotter", RoutineStepDraft.fromSaved(item.copy(mode = "spotter")).toBlockItem().mode)
    }

    @Test
    fun `a step keeps its Both sides or One side pick when opened and saved`() {
        for (pick in listOf(null, true, false)) {
            assertEquals(pick, RoutineStepDraft.fromSaved(saved(40.0).copy(perSide = pick)).toBlockItem().perSide)
        }
    }

    @Test
    fun `a program step keeps its set prescription, note, timing and percent load when opened and saved`() {
        val targets = listOf(
            com.swonal.kiosk.model.SetTarget(reps = 8, programLoadPct = 70.0),
            com.swonal.kiosk.model.SetTarget(seconds = 30)
        )
        val item = WorkoutBlockItem(
            exerciseId = CUSTOM, sets = 3, setTargets = targets, note = "slow", sourceSet = "w1d1",
            programLoadPct = 70.0, targetSeconds = 45, autoWeight = true, targetWeightLb = Units.MIN_WEIGHT_LB
        )
        val out = RoutineStepDraft.fromSaved(item).toBlockItem()
        assertEquals(targets, out.setTargets)
        assertEquals(2, out.sets)
        assertEquals("slow", out.note)
        assertEquals("w1d1", out.sourceSet)
        assertEquals(45, out.targetSeconds)
        assertEquals(70.0, out.programLoadPct)
        // An AUTO step loaded by % stores the minimum as its first-time weight.
        assertEquals(Units.MIN_WEIGHT_LB, out.targetWeightLb)
        // The % is kept only on AUTO steps.
        val fixed = RoutineStepDraft.fromSaved(item.copy(autoWeight = false, targetWeightLb = 30.0)).toBlockItem()
        assertEquals(null, fixed.programLoadPct)
        assertEquals(30.0, fixed.targetWeightLb)
    }

    private companion object {
        const val CUSTOM = "ex-custom"
    }
}
