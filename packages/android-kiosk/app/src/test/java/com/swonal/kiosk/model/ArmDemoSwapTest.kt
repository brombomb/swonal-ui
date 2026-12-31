package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ArmDemoSwapTest {

    private val swap = ArmDemoSwap()

    private fun at(
        ms: Long, arms: ArmsAsk = ArmsAsk.RIGHT, exercise: String? = "press", lifter: String? = "alex",
        demo: Boolean = true, weight: Boolean = false
    ) = swap.showsDemo(lifter, exercise, arms, demo, weight, ms)

    @Test
    fun `the demo comes after a second of right arms`() {
        assertFalse(at(0))
        assertFalse(at(999))
        assertTrue(at(1_000))
        assertTrue(at(60_000))
    }

    @Test
    fun `an arm off its target brings the diagram back at once, and the wait starts again`() {
        at(0)
        assertTrue(at(1_000))
        assertFalse(at(1_001, ArmsAsk.NOT_RIGHT))
        assertFalse(at(1_002))
        assertFalse(at(2_001))
        assertTrue(at(2_002))
    }

    @Test
    fun `a reading that hovers at the limit never brings the demo`() {
        var now = 0L
        repeat(20) {
            assertFalse(at(now, ArmsAsk.RIGHT))
            assertFalse(at(now + 900, ArmsAsk.RIGHT))
            assertFalse(at(now + 950, ArmsAsk.NOT_RIGHT))
            now += 1_000
        }
    }

    @Test
    fun `a tap keeps the diagram until the next exercise`() {
        at(0)
        assertTrue(at(1_000))
        swap.dismiss()
        assertFalse(at(1_001))
        assertFalse(at(5_000, ArmsAsk.NOT_RIGHT))
        assertFalse(at(10_000))
        assertFalse(at(20_000))
        assertFalse(at(20_001, exercise = "row"))
        assertTrue(at(21_001, exercise = "row"))
    }

    @Test
    fun `another lifter, or another exercise with the arms already there, waits again`() {
        at(0)
        assertTrue(at(1_000))
        swap.dismiss()
        assertFalse(at(2_000, lifter = "sam"))
        assertTrue(at(3_000, lifter = "sam"))
        assertFalse(at(3_001, exercise = "row", lifter = "sam"))
    }

    @Test
    fun `without a demo to show the diagram stays`() {
        assertFalse(at(0, demo = false))
        assertFalse(at(5_000, demo = false))
        // It becomes available (the setting is turned back on, the screen wakes): the arms are read for a second first.
        assertFalse(at(5_001))
        assertTrue(at(6_001))
        assertFalse(at(6_002, ArmsAsk.NOTHING, demo = false))
    }

    @Test
    fun `going out of sight starts the wait again`() {
        at(0)
        assertTrue(at(1_000))
        swap.restartWait()
        assertFalse(at(1_001))
        assertTrue(at(2_001))
    }

    @Test
    fun `with the weight on, what shows stays`() {
        at(0)
        assertTrue(at(1_000))
        assertTrue(at(1_001, ArmsAsk.NOT_RIGHT, weight = true))
        // Weight off with the arms still right: no second wait, so nothing flickers. Moved arms show at once.
        assertTrue(at(2_000))
        assertFalse(at(2_001, ArmsAsk.NOT_RIGHT))
        // The diagram stays too.
        assertFalse(at(2_002, weight = true))
        assertFalse(at(9_000, weight = true))
        assertFalse(at(9_001))
        assertTrue(at(10_001))
        // A tap still works.
        swap.dismiss()
        assertFalse(at(10_002, weight = true))
    }

    @Test
    fun `a wait already running finishes under the weight`() {
        assertFalse(at(0))
        assertFalse(at(500, weight = true))
        assertTrue(at(1_000, weight = true))
        assertTrue(at(5_000, ArmsAsk.NOT_RIGHT, weight = true))
    }

    @Test
    fun `under the weight a wait is neither started nor kept once an arm moves`() {
        assertFalse(at(0, weight = true))
        assertFalse(at(5_000, weight = true))
        assertFalse(at(6_000))
        assertFalse(at(6_500, ArmsAsk.NOT_RIGHT, weight = true))
        assertFalse(at(9_000, weight = true))
        assertFalse(at(9_001))
        assertTrue(at(10_001))
    }

    private val curl = Exercise(
        id = "curl", name = "Biceps Curl", muscleGroup = "Arms", accessory = "HANDLES",
        recommendedHeight = 1, recommendedRotation = 3, recommendedAngle = 3
    )

    private fun inPlace(ex: Exercise, left: Boolean, right: Boolean): Boolean {
        fun axis(target: Int) = ArmAxis(if (left) target else target + 1, if (right) target else target + 1)
        val frame = TelemetryFrame(accessory = "HANDLES", armPositions = ArmPositions(height = axis(1), rotation = axis(3), angle = axis(3)))
        return armsInPlace(ArmAlignmentHelper.evaluate(frame, ex), ex.sides)
    }

    @Test
    fun `which arms have to be in place`() {
        val together = curl
        val oneSide = curl.copy(unilateral = true, sides = ExerciseFields.SIDES_ONE_SIDE)
        val alternating = curl.copy(unilateral = true, sides = ExerciseFields.SIDES_ALTERNATING)
        // A row from before `sides`: one-side.
        val legacy = curl.copy(unilateral = true)
        for ((ex, one) in listOf(together to false, oneSide to true, alternating to false, legacy to true)) {
            assertEquals(one, inPlace(ex, left = true, right = false), "${ex.sides} left")
            assertEquals(one, inPlace(ex, left = false, right = true), "${ex.sides} right")
            assertTrue(inPlace(ex, left = true, right = true), "${ex.sides} both")
            assertFalse(inPlace(ex, left = false, right = false), "${ex.sides} neither")
        }
        assertFalse(armsInPlace(null, ExerciseFields.SIDES_TOGETHER))
    }

    @Test
    fun `a move with no arms to set shows its demo at once, and can be tapped away`() {
        assertTrue(at(0, ArmsAsk.NOTHING, exercise = "push-up"))
        swap.dismiss()
        assertFalse(at(1, ArmsAsk.NOTHING, exercise = "push-up"))
    }
}
