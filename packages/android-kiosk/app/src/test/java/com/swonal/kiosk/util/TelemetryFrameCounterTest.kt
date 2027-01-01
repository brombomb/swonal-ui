package com.swonal.kiosk.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class TelemetryFrameCounterTest {

    private fun confirm(counter: TelemetryFrameCounter, baseline: TelemetryFrameCounter.Snapshot) =
        counter.snapshot().let { now ->
            WeightOffConfirmation.evaluate(now.frames - baseline.frames, now.offRun, engagedNow = false, timedOut = false)
        }

    @Test
    fun `a weight-on pulse between two readings is still seen`() {
        val c = TelemetryFrameCounter()
        c.record(true) // before the mark: doesn't count
        c.record(false)
        val mark = c.snapshot()
        assertFalse(TelemetryFrameCounter.weightOnBetween(mark, c.snapshot()))
        c.record(false)
        assertFalse(TelemetryFrameCounter.weightOnBetween(mark, c.snapshot()))
        c.record(true)
        c.record(false)
        c.record(false)
        // Reads off now, but one frame since the mark read on.
        assertTrue(TelemetryFrameCounter.weightOnBetween(mark, c.snapshot()))
    }

    @Test
    fun `off run resets on an engaged frame`() {
        val c = TelemetryFrameCounter()
        c.record(false); c.record(false); c.record(true); c.record(false)
        assertEquals(TelemetryFrameCounter.Snapshot(frames = 4, offRun = 1), c.snapshot())
    }

    @Test
    fun `frames recorded before the baseline never count as fresh`() {
        val c = TelemetryFrameCounter()
        // A long off run before the acknowledgement, then the baseline.
        repeat(10) { c.record(false) }
        val baseline = c.snapshot()
        // Two fresh off frames are not enough, even though the off run is 12.
        c.record(false); c.record(false)
        assertNull(confirm(c, baseline))
        c.record(false)
        assertEquals(WeightOffConfirmation.Result.CONFIRMED_OFF, confirm(c, baseline))
    }

    @Test
    fun `engaged, engaged, off after the baseline does not confirm`() {
        val c = TelemetryFrameCounter()
        val baseline = c.snapshot()
        c.record(true); c.record(true); c.record(false)
        assertNull(confirm(c, baseline))
    }

    @Test
    fun `off readings from before a lost link don't count after it`() {
        val c = TelemetryFrameCounter()
        val baseline = c.snapshot()
        repeat(3) { c.record(false) }
        c.endOffRun()
        assertNull(confirm(c, baseline))
        c.record(false); c.record(false)
        assertNull(confirm(c, baseline))
        c.record(false)
        assertEquals(WeightOffConfirmation.Result.CONFIRMED_OFF, confirm(c, baseline))
    }
}
