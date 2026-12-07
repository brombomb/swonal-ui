package com.swonal.kiosk.model

import com.swonal.kiosk.model.RepCuePolicy.RepCue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class RepCuePolicyTest {

    /** The cue each rep plays when a set is counted one rep per frame, from 1 to [reps]. */
    private fun cuesOneByOne(reps: Int, target: Int?): List<RepCue> =
        (1..reps).map { RepCuePolicy.cueFor(it - 1, it, target) }

    @Test
    fun `routine set of 10 - plain beeps, the 2 reps before the target closing in, the target distinct`() {
        val expected = List(7) { RepCue.REP } + listOf(RepCue.CLOSING_IN, RepCue.CLOSING_IN, RepCue.TARGET_REACHED)
        assertEquals(expected, cuesOneByOne(10, 10))
    }

    @Test
    fun `reps past the target keep counting with the plain beep`() {
        val cues = cuesOneByOne(13, 10)
        assertEquals(RepCue.TARGET_REACHED, cues[9])
        assertEquals(listOf(RepCue.REP, RepCue.REP, RepCue.REP), cues.subList(10, 13))
        // The target cue plays once per set, however many reps follow.
        assertEquals(1, cues.count { it == RepCue.TARGET_REACHED })
    }

    @Test
    fun `free lift has no target - every rep is the plain beep`() {
        assertEquals(List(15) { RepCue.REP }, cuesOneByOne(15, null))
    }

    @Test
    fun `short sets - every rep before the last closes in`() {
        assertEquals(listOf(RepCue.CLOSING_IN, RepCue.CLOSING_IN, RepCue.TARGET_REACHED), cuesOneByOne(3, 3))
        assertEquals(listOf(RepCue.CLOSING_IN, RepCue.TARGET_REACHED), cuesOneByOne(2, 2))
        assertEquals(listOf(RepCue.TARGET_REACHED), cuesOneByOne(1, 1))
        assertEquals(listOf(RepCue.REP, RepCue.CLOSING_IN, RepCue.CLOSING_IN, RepCue.TARGET_REACHED), cuesOneByOne(4, 4))
    }

    @Test
    fun `a target below 1 counts as no target`() {
        assertEquals(RepCue.REP, RepCuePolicy.cueFor(0, 1, 0))
        assertEquals(RepCue.REP, RepCuePolicy.cueFor(2, 3, -5))
    }

    @Test
    fun `a jump of two reps is cued for where the count lands`() {
        // The V1 board reports its first rep late (0 then 2).
        assertEquals(RepCue.REP, RepCuePolicy.cueFor(0, 2, 10))
        assertEquals(RepCue.CLOSING_IN, RepCuePolicy.cueFor(6, 8, 10))
        // Jumping onto or over the target still plays the target cue, once.
        assertEquals(RepCue.TARGET_REACHED, RepCuePolicy.cueFor(8, 10, 10))
        assertEquals(RepCue.TARGET_REACHED, RepCuePolicy.cueFor(9, 11, 10))
        assertEquals(RepCue.TARGET_REACHED, RepCuePolicy.cueFor(0, 2, 2))
        assertEquals(RepCue.REP, RepCuePolicy.cueFor(10, 12, 10))
    }

    @Test
    fun `no counted rep plays the plain beep`() {
        assertEquals(RepCue.REP, RepCuePolicy.cueFor(0, 0, 2))
    }

    @Test
    fun `an end-of-set chime waits for a weight-off cue that just played`() {
        val gap = RepCuePolicy.WEIGHT_OFF_CUE_GAP_MS
        assertEquals(gap, RepCuePolicy.endOfSetCueDelayMs(10_000L, 10_000L))
        assertEquals(gap - 40L, RepCuePolicy.endOfSetCueDelayMs(10_040L, 10_000L))
        assertEquals(0L, RepCuePolicy.endOfSetCueDelayMs(10_000L + gap, 10_000L))
        assertEquals(0L, RepCuePolicy.endOfSetCueDelayMs(60_000L, 10_000L))
        // Never a weight-off cue: no wait. A clock reading before it: at most the full gap.
        assertEquals(0L, RepCuePolicy.endOfSetCueDelayMs(10_000L, -1L))
        assertEquals(gap, RepCuePolicy.endOfSetCueDelayMs(9_000L, 10_000L))
    }
}
