package com.swonal.kiosk.model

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
    fun `a move with no arms to set shows its demo at once, and can be tapped away`() {
        assertTrue(at(0, ArmsAsk.NOTHING, exercise = "push-up"))
        swap.dismiss()
        assertFalse(at(1, ArmsAsk.NOTHING, exercise = "push-up"))
    }
}
