package com.swonal.kiosk.net

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Auto-Adjust "First Set Only": which AUTO lifts [AutoAdjustFirstSetGate] lets adjust. */
class AutoAdjustFirstSetGateTest {

    private val gate = AutoAdjustFirstSetGate()

    private fun admit(liftId: Long, logged: Boolean, on: Boolean = true, session: String = "s1", lifter: String = "a", exercise: String = "bench") =
        gate.admit(session, lifter, exercise, liftId, logged, on)

    @Test
    fun `with the setting off every lift adjusts`() {
        assertTrue(admit(1, logged = false, on = false))
        assertTrue(admit(1, logged = true, on = false))
        assertTrue(admit(2, logged = false, on = false))
        assertTrue(admit(2, logged = true, on = false))
    }

    @Test
    fun `only the first logged lift adjusts, and never a raw release save`() {
        assertFalse(admit(1, logged = false))
        assertTrue(admit(1, logged = true))
        assertFalse(admit(2, logged = false))
        assertFalse(admit(2, logged = true))
        assertFalse(admit(3, logged = true))
    }

    @Test
    fun `the first logged lift noted again (a late safety cutout) is still admitted`() {
        assertTrue(admit(4, logged = true))
        assertTrue(admit(4, logged = true))
        assertFalse(admit(5, logged = true))
        assertTrue(admit(4, logged = true))
    }

    @Test
    fun `an unlogged first lift doesn't use up the adjustment`() {
        assertFalse(admit(1, logged = false))
        assertFalse(admit(2, logged = false))
        assertTrue(admit(2, logged = true))
        assertFalse(admit(3, logged = true))
    }

    @Test
    fun `the first logged lift is recorded while the setting is off, so turning it on later holds the exercise`() {
        assertTrue(admit(1, logged = true, on = false))
        assertTrue(admit(2, logged = true, on = false))
        assertFalse(admit(3, logged = true, on = true))
        assertTrue(admit(1, logged = true, on = true))
    }

    @Test
    fun `each lifter, exercise and workout session has its own first set`() {
        assertTrue(admit(1, logged = true))
        assertTrue(admit(2, logged = true, lifter = "b"))
        assertTrue(admit(3, logged = true, exercise = "row"))
        assertTrue(admit(4, logged = true, session = "s2"))
        assertFalse(admit(5, logged = true))
        assertFalse(admit(6, logged = true, lifter = "b"))
        assertFalse(admit(7, logged = true, exercise = "row"))
        assertFalse(admit(8, logged = true, session = "s2"))
    }

    @Test
    fun `keys don't collide when their parts would concatenate alike`() {
        assertTrue(gate.admit("s", "a:b", "c", 1, true, true))
        assertTrue(gate.admit("s", "a", "b:c", 2, true, true))
        assertTrue(gate.admit("s:a", "b", "c", 3, true, true))
    }

    @Test
    fun `a first set logged with no lift takes the adjustment, and never replaces a recorded first`() {
        gate.noteLoggedWithoutLift("s1", "a", "bench")
        assertFalse(admit(1, logged = true))
        assertFalse(admit(2, logged = true))
        // With the setting off nothing is held back
        assertTrue(admit(3, logged = true, on = false))
        // A lift already recorded as first stays first (a late cutout re-note is still admitted)
        assertTrue(admit(4, logged = true, exercise = "row"))
        gate.noteLoggedWithoutLift("s1", "a", "row")
        assertTrue(admit(4, logged = true, exercise = "row"))
        assertFalse(admit(5, logged = true, exercise = "row"))
    }

    @Test
    fun `past its capacity the oldest entry is dropped`() {
        val small = AutoAdjustFirstSetGate(capacity = 2)
        assertTrue(small.admit("s", "a", "e1", 1, true, true))
        assertTrue(small.admit("s", "a", "e2", 2, true, true))
        assertTrue(small.admit("s", "a", "e3", 3, true, true))
        // e1 was evicted: a new lift adjusts again; e3 is still held
        assertTrue(small.admit("s", "a", "e1", 4, true, true))
        assertFalse(small.admit("s", "a", "e3", 5, true, true))
    }
}
