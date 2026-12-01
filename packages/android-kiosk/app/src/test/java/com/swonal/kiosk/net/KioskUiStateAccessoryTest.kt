package com.swonal.kiosk.net

import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.SharedSessionState
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.User
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class KioskUiStateAccessoryTest {

    private val bench = Exercise(id = "bench", name = "Bench Press", muscleGroup = "Chest", accessory = "BAR")
    private val row = Exercise(id = "row", name = "Row", muscleGroup = "Back", accessory = "HANDLES")

    private val steps = Units.flattenTemplateBlocks(
        listOf(
            WorkoutBlock(
                blockType = "STRAIGHT_SET",
                items = listOf(
                    WorkoutBlockItem(exerciseId = "bench", sets = 1),
                    WorkoutBlockItem(exerciseId = "row", sets = 1, accessory = "ROPE")
                )
            )
        )
    )

    private val state = KioskUiState(
        users = listOf(User(id = "ana", name = "Ana"), User(id = "ben", name = "Ben")),
        exercises = listOf(bench, row),
        sessionState = SharedSessionState(activeUserId = "ana"),
        activeExerciseId = "bench",
        routineSteps = steps,
        currentStepIdx = 0,
        preferredAccessories = mapOf("ben" to "HANDLES")
    )

    @Test
    fun `active lifter without a default gets the exercise's own accessory`() {
        assertNull(state.preferredAccessory)
        assertEquals("BAR", state.activeAccessory)
    }

    @Test
    fun `another lifter's default applies when resolving for them, like the next Work-In partner`() {
        assertEquals("HANDLES", state.accessoryFor(bench, steps[0], userId = "ben"))
        assertEquals("BAR", state.accessoryFor(bench, steps[0], userId = "ana"))
    }

    @Test
    fun `a routine item's pick beats every lifter's default`() {
        assertEquals("ROPE", state.accessoryFor(row, steps[1], userId = "ben"))
        assertEquals("ROPE", state.accessoryFor(row, steps[1]))
    }

    @Test
    fun `switching the active lifter switches whose default applies`() {
        val asBen = state.copy(sessionState = SharedSessionState(activeUserId = "ben"))
        assertEquals("HANDLES", asBen.activeAccessory)
        assertEquals("HANDLES", asBen.accessoryFor(bench))
    }

    @Test
    fun `the next set belongs to the next Work-In partner, wrapping around`() {
        val workIn = state.copy(
            sessionState = SharedSessionState(
                activeUserId = "ana",
                partnerModeEnabled = true,
                partnerUserIds = listOf("ana", "ben"),
                activePartnerIndex = 0
            )
        )
        assertEquals("ben", workIn.nextLifterId)
        assertEquals("HANDLES", workIn.accessoryFor(bench, steps[0], workIn.nextLifterId))

        val bensTurn = workIn.copy(sessionState = workIn.sessionState.copy(activeUserId = "ben", activePartnerIndex = 1))
        assertEquals("ana", bensTurn.nextLifterId)
    }

    @Test
    fun `a free-lift rotation only changes the attachment when the next partner's default does`() {
        // Row resolves to HANDLES for both (its own accessory for Ana, Ben's HANDLES default), so an
        // attachment picked by hand, say BAR, is left alone.
        assertNull(state.rotationAccessoryChange(row, fromUserId = "ana", toUserId = "ben"))
        // Bench is BAR for Ana but Ben's default is HANDLES: switch for Ben, and back for Ana.
        assertEquals("HANDLES", state.rotationAccessoryChange(bench, fromUserId = "ana", toUserId = "ben"))
        assertEquals("BAR", state.rotationAccessoryChange(bench, fromUserId = "ben", toUserId = "ana"))
        // Two lifters without defaults: never a change.
        val noDefaults = state.copy(preferredAccessories = emptyMap())
        assertNull(noDefaults.rotationAccessoryChange(bench, fromUserId = "ana", toUserId = "ben"))
    }

    @Test
    fun `without Work-In the active lifter also lifts the next set`() {
        assertEquals("ana", state.nextLifterId)
        val oneListed = state.copy(
            sessionState = SharedSessionState(activeUserId = "ana", partnerModeEnabled = true, partnerUserIds = listOf("ana"))
        )
        assertEquals("ana", oneListed.nextLifterId)
    }

    @Test
    fun `a set-log advance only proceeds from the step the set was logged against`() {
        // Same run, same step (e.g. only the PR list changed while the set was logged): advance.
        assertTrue(state.copy(lastPrBanner = "Bench Press").isSameRoutineStepAs(state))
        // The lifter stepped by hand meanwhile: that step stands.
        assertFalse(state.copy(currentStepIdx = 1).isSameRoutineStepAs(state))
        // Finished, or restarted the same routine (an equal but new step list): a different run.
        assertFalse(state.copy(routineSteps = emptyList(), currentStepIdx = 0).isSameRoutineStepAs(state))
        assertFalse(state.copy(routineSteps = steps.toList()).isSameRoutineStepAs(state))
    }
}
