package com.swonal.kiosk.layout

import com.swonal.kiosk.model.ArmAxis
import com.swonal.kiosk.model.ArmPositions
import com.swonal.kiosk.model.ArmsAsk
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.ExerciseFields
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** When a widget with a `when` is seen. */
class WhenRulesTest {

    private fun rules(vararg conditions: WhenCondition) = WhenRules(mapOf(LayoutWidget.SYMMETRY to conditions.toSet()))

    private fun WhenRules.at(
        ms: Long,
        arms: ArmsAsk = ArmsAsk.NOT_RIGHT,
        unlocked: Boolean = false,
        even: Boolean = false,
        exercise: String? = "row"
    ) = shown("lifter", exercise, arms, unlocked, even, ms) and 1 == 1

    @Test
    fun `arms-off holds until the arms have read right for a second, and at once when they stop`() {
        val r = rules(WhenCondition.ARMS_OFF)
        assertTrue(r.at(0))
        assertTrue(r.at(100, ArmsAsk.RIGHT))
        assertTrue(r.at(1_099, ArmsAsk.RIGHT))
        assertFalse(r.at(1_100, ArmsAsk.RIGHT))
        // Off target, unknown or old readings are all NOT_RIGHT.
        assertTrue(r.at(1_200))
        assertTrue(r.at(1_300, ArmsAsk.RIGHT))
    }

    @Test
    fun `arms-off starts over with another exercise or out of sight, and never holds off the Tonal`() {
        val r = rules(WhenCondition.ARMS_OFF)
        r.at(0, ArmsAsk.RIGHT)
        assertFalse(r.at(1_000, ArmsAsk.RIGHT))
        assertTrue(r.at(1_100, ArmsAsk.RIGHT, exercise = "press"))
        r.at(2_200, ArmsAsk.RIGHT, exercise = "press")
        r.restartWait()
        assertTrue(r.at(2_300, ArmsAsk.RIGHT, exercise = "press"))
        assertFalse(r.at(2_400, ArmsAsk.NOTHING))
    }

    @Test
    fun `arms-moving needs a live reading of an unlocked arm`() {
        val locked = ArmPositions()
        assertFalse(WhenRules.armUnlocked(true, locked))
        listOf(
            locked.copy(height = ArmAxis(4, 4, leftUnlocked = true)),
            locked.copy(height = ArmAxis(4, 4, rightUnlocked = true)),
            locked.copy(rotation = ArmAxis(2, 2, leftUnlocked = true)),
            locked.copy(rotation = ArmAxis(2, 2, rightUnlocked = true)),
            locked.copy(angle = ArmAxis(1, 1, leftUnlocked = true)),
            locked.copy(angle = ArmAxis(1, 1, rightUnlocked = true))
        ).forEach {
            assertTrue(WhenRules.armUnlocked(true, it))
            assertFalse(WhenRules.armUnlocked(false, it))
        }
        val r = rules(WhenCondition.ARMS_MOVING)
        assertFalse(r.at(0))
        assertTrue(r.at(1, unlocked = true))
    }

    @Test
    fun `even-lift is a move with both arms together, on the Tonal`() {
        val move = Exercise(id = "a", name = "A", muscleGroup = "Back")
        assertTrue(WhenRules.isEvenLift(move))
        assertTrue(WhenRules.isEvenLift(null))
        assertFalse(WhenRules.isEvenLift(move.copy(sides = ExerciseFields.SIDES_ALTERNATING, unilateral = true)))
        assertFalse(WhenRules.isEvenLift(move.copy(sides = ExerciseFields.SIDES_ONE_SIDE, unilateral = true)))
        // A row with no sides stored follows `unilateral`.
        assertFalse(WhenRules.isEvenLift(Exercise(id = "b", name = "B", muscleGroup = "Back", unilateral = true)))
        assertFalse(WhenRules.isEvenLift(move.copy(place = ExerciseFields.PLACE_OFF_TONAL)))
        val r = rules(WhenCondition.EVEN_LIFT)
        assertFalse(r.at(0))
        assertTrue(r.at(1, even = true))
    }

    @Test
    fun `any of a list is enough, and each widget has its own bit`() {
        val r = WhenRules(
            mapOf(
                LayoutWidget.SYMMETRY to setOf(WhenCondition.EVEN_LIFT, WhenCondition.ARMS_MOVING),
                LayoutWidget.SPEED to setOf(WhenCondition.EVEN_LIFT)
            )
        )
        assertEquals(listOf(LayoutWidget.SYMMETRY, LayoutWidget.SPEED), r.widgets)
        assertEquals(0b00, r.shown(null, null, ArmsAsk.NOT_RIGHT, false, false, 0))
        assertEquals(0b01, r.shown(null, null, ArmsAsk.NOT_RIGHT, true, false, 1))
        assertEquals(0b11, r.shown(null, null, ArmsAsk.NOT_RIGHT, false, true, 1))
        assertEquals(0b11, r.shown(null, null, ArmsAsk.NOT_RIGHT, true, true, 2))
    }
}
