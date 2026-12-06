package com.swonal.kiosk.model

import com.swonal.kiosk.model.RepAdjustPolicy.Buttons
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class RepAdjustPolicyTest {

    @Test
    fun `between sets, with nothing held, both are disabled`() {
        assertEquals(Buttons(minus = false, plus = false), RepAdjustPolicy.buttons(locked = false, weightOn = false, setReps = 0, adjustment = 0))
    }

    @Test
    fun `weight on - +1 works from the first rep the board misses, -1 once there is a rep`() {
        assertEquals(Buttons(minus = false, plus = true), RepAdjustPolicy.buttons(locked = false, weightOn = true, setReps = 0, adjustment = 0))
        assertEquals(Buttons(minus = true, plus = true), RepAdjustPolicy.buttons(locked = false, weightOn = true, setReps = 3, adjustment = 0))
    }

    @Test
    fun `weight off with a held count - both work until the set is logged`() {
        assertEquals(Buttons(minus = true, plus = true), RepAdjustPolicy.buttons(locked = false, weightOn = false, setReps = 10, adjustment = 0))
        // Taken down to 0 by hand: +1 can still bring it back.
        assertEquals(Buttons(minus = false, plus = true), RepAdjustPolicy.buttons(locked = false, weightOn = false, setReps = 0, adjustment = -2))
    }

    @Test
    fun `locked - never`() {
        assertEquals(Buttons(minus = false, plus = false), RepAdjustPolicy.buttons(locked = true, weightOn = true, setReps = 5, adjustment = 1))
    }

    @Test
    fun `+1 stops at the most a set can log`() {
        assertEquals(
            Buttons(minus = true, plus = false),
            RepAdjustPolicy.buttons(locked = false, weightOn = true, setReps = SetRepsPolicy.MAX_REPS, adjustment = 0)
        )
    }

    @Test
    fun `the label names a correction`() {
        assertEquals("COMPLETED REPS", RepAdjustPolicy.label(0))
        assertEquals("COMPLETED REPS · 2 ADDED", RepAdjustPolicy.label(2))
        assertEquals("COMPLETED REPS · 1 REMOVED", RepAdjustPolicy.label(-1))
    }
}
