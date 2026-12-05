package com.swonal.kiosk.net

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CutoutAttributionTest {

    private val grace = 500L

    @Test
    fun `no cutout reported counts for no set`() {
        val c = CutoutAttribution(grace)
        c.onReleased(1, nowMs = 1000)
        assertFalse(c.isCutout(1))
        assertFalse(c.isCutout(0))
    }

    @Test
    fun `a cutout counts for the engagement it was reported in`() {
        val c = CutoutAttribution(grace)
        // Reported during the lift, or after its release but before the next engage
        c.onCutout(currentSeq = 1, nowMs = 1000)
        c.onReleased(1, nowMs = 1010)
        assertTrue(c.isCutout(1))
        assertFalse(c.isCutout(2))
    }

    @Test
    fun `a late cutout after a quick re-engage counts for the released set and the new one`() {
        val c = CutoutAttribution(grace)
        c.onReleased(1, nowMs = 1000)
        // Lifter re-engaged (seq 2) before the report arrived, still within the released set's grace
        c.onCutout(currentSeq = 2, nowMs = 1300)
        assertTrue(c.isCutout(1)) // the released set isn't adjusted from a cutout it may have had
        assertTrue(c.isCutout(2)) // nor the new one, which it may belong to
        assertFalse(c.isCutout(3))
    }

    @Test
    fun `a cutout after the grace period counts only for the current engagement`() {
        val c = CutoutAttribution(grace)
        c.onReleased(1, nowMs = 1000)
        c.onCutout(currentSeq = 2, nowMs = 1501)
        assertFalse(c.isCutout(1))
        assertTrue(c.isCutout(2))
    }

    @Test
    fun `a newer cutout never erases an earlier verdict before its save reads it`() {
        val c = CutoutAttribution(grace)
        c.onReleased(1, nowMs = 1000)
        c.onCutout(currentSeq = 2, nowMs = 1200)
        c.onReleased(2, nowMs = 5000)
        // A later cutout (set 3), while set 1's queued save hasn't read its verdict yet
        c.onCutout(currentSeq = 3, nowMs = 9000)
        assertTrue(c.isCutout(1))
        assertTrue(c.isCutout(2))
        assertTrue(c.isCutout(3))
        assertFalse(c.isCutout(4))
    }

    @Test
    fun `only the most recent verdicts are kept`() {
        val c = CutoutAttribution(grace, kept = 3)
        (1L..5L).forEach { c.onCutout(currentSeq = it, nowMs = it * 10_000) }
        assertFalse(c.isCutout(1))
        assertFalse(c.isCutout(2))
        assertTrue(c.isCutout(3))
        assertTrue(c.isCutout(5))
    }
}
