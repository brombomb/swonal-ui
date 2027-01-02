package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class TimeUnderTensionTrackerTest {

    @Test
    fun `accumulates engaged telemetry ticks including final disengage frame`() {
        val tracker = TimeUnderTensionTracker()
        assertNull(tracker.elapsedSeconds())

        // Disengaged ticks before engage do not accumulate
        tracker.recordTelemetry(false, 1000L)
        tracker.recordTelemetry(false, 1500L)
        assertNull(tracker.elapsedSeconds())

        // Engaged from t=2000 to t=6200 (4200 ms -> 4s), including disengage frame
        tracker.recordTelemetry(true, 2000L)
        tracker.recordTelemetry(true, 3000L)
        tracker.recordTelemetry(true, 4500L)
        tracker.recordTelemetry(true, 6000L)
        tracker.recordTelemetry(false, 6200L)
        assertEquals(4, tracker.elapsedSeconds())

        // Disengaged ticks after disengage do not add time
        tracker.recordTelemetry(false, 9000L)
        assertEquals(4, tracker.elapsedSeconds())

        // Re-engaging in the same set continues accumulating (+1800ms -> 6000ms -> 6s)
        tracker.recordTelemetry(true, 10000L)
        tracker.recordTelemetry(true, 11000L)
        tracker.recordTelemetry(false, 11800L)
        assertEquals(6, tracker.elapsedSeconds())

        tracker.reset()
        assertNull(tracker.elapsedSeconds())
    }

    @Test
    fun `clamps suspend gaps and rounds small positive tension to 1 second`() {
        val tracker = TimeUnderTensionTracker()
        tracker.recordTelemetry(true, 1000L)
        tracker.recordTelemetry(false, 1050L)
        assertEquals(1, tracker.elapsedSeconds())

        tracker.reset()
        tracker.recordTelemetry(true, 1000L)
        tracker.recordTelemetry(false, 61000L)
        assertEquals((TimeUnderTensionTracker.MAX_TICK_DELTA_MS / 1000L).toInt(), tracker.elapsedSeconds())
    }

    @Test
    fun `sanitizes sums and formats TUT cleanly`() {
        assertNull(TimeUnderTensionTracker.sanitizeSeconds(null))
        assertNull(TimeUnderTensionTracker.sanitizeSeconds(-1))
        assertNull(TimeUnderTensionTracker.sanitizeSeconds(TimeUnderTensionTracker.MAX_TUT_SEC + 1))
        assertEquals(0, TimeUnderTensionTracker.sanitizeSeconds(0))
        assertEquals(42, TimeUnderTensionTracker.sanitizeSeconds(42))
        assertEquals(TimeUnderTensionTracker.MAX_TUT_SEC, TimeUnderTensionTracker.sanitizeSeconds(TimeUnderTensionTracker.MAX_TUT_SEC))

        assertNull(TimeUnderTensionTracker.formatTut(null))
        assertNull(TimeUnderTensionTracker.formatTut(0))
        assertNull(TimeUnderTensionTracker.formatTut(-3))
        assertEquals("42s", TimeUnderTensionTracker.formatTut(42))
        assertEquals("1m", TimeUnderTensionTracker.formatTut(60))
        assertEquals("1m 15s", TimeUnderTensionTracker.formatTut(75))

        assertNull(TimeUnderTensionTracker.sumSeconds(emptyList()))
        assertNull(TimeUnderTensionTracker.sumSeconds(listOf(null, 0)))
        assertEquals(75, TimeUnderTensionTracker.sumSeconds(listOf(30, null, 45)))
    }
}
