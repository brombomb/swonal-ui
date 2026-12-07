package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ChartGestureTest {
    private val slop = 8f

    @Test
    fun `the chart holds a touch from touch-down, before its first move`() {
        val g = ChartGesture(slop)
        // A ScrollView checks its intercept on the first MOVE, so the hold must already be in place.
        assertTrue(g.down(100f, 100f))
    }

    @Test
    fun `a horizontal drag that also passes the slop vertically stays a scrub`() {
        val g = ChartGesture(slop)
        g.down(100f, 100f)
        // A fast first MOVE: past the slop on both axes, mostly horizontal.
        assertEquals(true, g.move(140f, 120f))
        assertTrue(g.scrubbing)
        // Once scrubbing, later moves change nothing (even a vertical one).
        assertNull(g.move(150f, 200f))
        assertTrue(g.scrubbing)
        assertFalse(g.end())
    }

    @Test
    fun `a vertical drag hands the gesture back to the page`() {
        val g = ChartGesture(slop)
        g.down(100f, 100f)
        assertEquals(false, g.move(110f, 140f))
        assertFalse(g.scrubbing)
        assertFalse(g.end())
    }

    @Test
    fun `a vertical drag stays vertical, even if it later turns sideways`() {
        val g = ChartGesture(slop)
        g.down(100f, 100f)
        assertEquals(false, g.move(100f, 140f))
        // Back near the start row, then sideways: a page that can't scroll never took the gesture,
        // and this must not turn into a scrub that changes the selected workout.
        assertNull(g.move(140f, 102f))
        assertFalse(g.scrubbing)
        assertFalse(g.end())
    }

    @Test
    fun `small moves within the slop stay a tap`() {
        val g = ChartGesture(slop)
        g.down(100f, 100f)
        assertNull(g.move(105f, 96f))
        assertTrue(g.end())
    }

    @Test
    fun `a new touch starts unclassified`() {
        val g = ChartGesture(slop)
        g.down(0f, 0f)
        g.move(50f, 0f)
        g.end()
        assertTrue(g.down(10f, 10f))
        assertFalse(g.scrubbing)
        assertTrue(g.end())
    }
}
