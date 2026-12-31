package com.swonal.kiosk.model

import com.swonal.kiosk.model.RepAdjustPolicy.Buttons
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class RepAdjustPolicyTest {

    @Test
    fun `between sets, with nothing held, both are disabled`() {
        assertEquals(Buttons(minus = false, plus = false), RepAdjustPolicy.buttons(locked = false, weightOn = false, setReps = 0, held = false))
    }

    @Test
    fun `weight on - +1 works from the first rep the board misses, -1 once there is a rep`() {
        assertEquals(Buttons(minus = false, plus = true), RepAdjustPolicy.buttons(locked = false, weightOn = true, setReps = 0, held = false))
        assertEquals(Buttons(minus = true, plus = true), RepAdjustPolicy.buttons(locked = false, weightOn = true, setReps = 3, held = true))
    }

    @Test
    fun `weight off with a held count - both work until the set is logged`() {
        assertEquals(Buttons(minus = true, plus = true), RepAdjustPolicy.buttons(locked = false, weightOn = false, setReps = 10, held = true))
        // Taken down to 0 by hand (also a set counted only by hand): +1 can still bring it back.
        assertEquals(Buttons(minus = false, plus = true), RepAdjustPolicy.buttons(locked = false, weightOn = false, setReps = 0, held = true))
    }

    @Test
    fun `locked - never`() {
        assertEquals(Buttons(minus = false, plus = false), RepAdjustPolicy.buttons(locked = true, weightOn = true, setReps = 5, held = true))
    }

    @Test
    fun `a weight-off auto-log in flight for the set - neither, weight on or off`() {
        assertEquals(
            Buttons(minus = false, plus = false),
            RepAdjustPolicy.buttons(locked = false, weightOn = false, setReps = 5, held = true, releaseLogPending = true)
        )
        assertEquals(
            Buttons(minus = false, plus = false),
            RepAdjustPolicy.buttons(locked = false, weightOn = true, setReps = 5, held = true, releaseLogPending = true)
        )
    }

    @Test
    fun `+1 stops at the most a set can log`() {
        assertEquals(
            Buttons(minus = true, plus = false),
            RepAdjustPolicy.buttons(locked = false, weightOn = true, setReps = SetRepsPolicy.MAX_REPS, held = true)
        )
    }

    @Test
    fun `the same state is the same object, so a telemetry frame allocates nothing`() {
        assertSame(
            RepAdjustPolicy.buttons(locked = false, weightOn = true, setReps = 3, held = true),
            RepAdjustPolicy.buttons(locked = false, weightOn = false, setReps = 4, held = true)
        )
    }

    @Test
    fun `on a move done off the Tonal the buttons work with the weight off and nothing held`() {
        fun offTonal(setReps: Int, locked: Boolean = false, releaseLogPending: Boolean = false) = RepAdjustPolicy.buttons(
            locked = locked, weightOn = false, setReps = setReps, held = false, releaseLogPending = releaseLogPending, offTonal = true
        )
        assertEquals(Buttons(minus = false, plus = true), offTonal(setReps = 0))
        assertEquals(Buttons(minus = true, plus = true), offTonal(setReps = 3))
        assertEquals(Buttons(minus = false, plus = false), offTonal(setReps = 3, locked = true))
        assertEquals(Buttons(minus = false, plus = false), offTonal(setReps = 3, releaseLogPending = true))
    }

    @Test
    fun `the label names a correction`() {
        assertEquals("COMPLETED REPS", RepAdjustPolicy.label(0))
        assertEquals("COMPLETED REPS · 2 ADDED", RepAdjustPolicy.label(2))
        assertEquals("COMPLETED REPS · 1 REMOVED", RepAdjustPolicy.label(-1))
    }

    @Test
    fun `tap-to-adjust dialog opens only while weight is off, unlocked, and no auto-log is pending`() {
        assertEquals(true, RepAdjustPolicy.canOpenDialog(locked = false, weightOn = false, releaseLogPending = false))
        assertEquals(false, RepAdjustPolicy.canOpenDialog(locked = false, weightOn = true, releaseLogPending = false))
        assertEquals(false, RepAdjustPolicy.canOpenDialog(locked = true, weightOn = false, releaseLogPending = false))
        assertEquals(false, RepAdjustPolicy.canOpenDialog(locked = false, weightOn = false, releaseLogPending = true))
    }

    @Test
    fun `quick presets stay compact and include routine target reps`() {
        assertEquals(listOf(5, 8, 10, 12, 15), com.swonal.kiosk.ui.dialogs.RepAdjustDialog.quickPresets(null))
        assertEquals(listOf(5, 8, 10, 12, 15), com.swonal.kiosk.ui.dialogs.RepAdjustDialog.quickPresets(10))
        assertEquals(listOf(5, 8, 10, 12, 20), com.swonal.kiosk.ui.dialogs.RepAdjustDialog.quickPresets(20))
        assertEquals(listOf(6, 8, 10, 12, 15), com.swonal.kiosk.ui.dialogs.RepAdjustDialog.quickPresets(6))
    }
}
