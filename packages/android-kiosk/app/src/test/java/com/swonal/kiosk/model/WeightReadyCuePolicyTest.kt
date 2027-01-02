package com.swonal.kiosk.model

import com.swonal.kiosk.audio.SwonalSoundEngine
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WeightReadyCuePolicyTest {

    @Test
    fun `does not play on cold connect without a pending load`() {
        val policy = WeightReadyCuePolicy()
        assertFalse(policy.hasPending)
        assertFalse(policy.onFrame(45.0, weightEnabled = false, heldForSwitchLoad = false, nowMs = 1_000L))
        assertFalse(policy.onFrame(45.0, weightEnabled = false, heldForSwitchLoad = false, nowMs = 5_000L))
        assertFalse(policy.onFrame(50.0, weightEnabled = false, heldForSwitchLoad = false, nowMs = 10_000L))
    }

    @Test
    fun `plays once when commanded target weight confirms while disengaged`() {
        val policy = WeightReadyCuePolicy()
        policy.onWeightCommanded(55.0, nowMs = 1_000L)
        assertTrue(policy.hasPending)

        // Old weight still reported by motor board.
        assertFalse(policy.onFrame(45.0, weightEnabled = false, heldForSwitchLoad = false, nowMs = 1_033L))
        // Target reached, but still within settle window.
        assertFalse(policy.onFrame(55.0, weightEnabled = false, heldForSwitchLoad = false, nowMs = 1_200L))
        // Settle window elapsed and target confirmed -> fires once.
        assertTrue(policy.onFrame(55.0, weightEnabled = false, heldForSwitchLoad = false, nowMs = 1_250L))
        assertFalse(policy.hasPending)
    }

    @Test
    fun `respects 0_25 lb confirmation tolerance`() {
        val policy = WeightReadyCuePolicy()
        policy.onWeightCommanded(50.0, nowMs = 1_000L)

        // Outside tolerance -> does not confirm.
        assertFalse(policy.onFrame(50.26, weightEnabled = false, heldForSwitchLoad = false, nowMs = 1_500L))
        assertFalse(policy.onFrame(49.74, weightEnabled = false, heldForSwitchLoad = false, nowMs = 1_533L))
        assertTrue(policy.hasPending)

        // Within tolerance -> confirms once.
        assertTrue(policy.onFrame(50.25, weightEnabled = false, heldForSwitchLoad = false, nowMs = 1_566L))
        assertFalse(policy.hasPending)
    }

    @Test
    fun `does not replay on subsequent identical 30 Hz frames`() {
        val policy = WeightReadyCuePolicy()
        policy.onWeightCommanded(60.0, nowMs = 1_000L)

        assertTrue(policy.onFrame(60.0, weightEnabled = false, heldForSwitchLoad = false, nowMs = 1_300L))
        // Subsequent 30 Hz frames with identical confirmed weight must never replay.
        for (i in 1..10) {
            assertFalse(policy.onFrame(60.0, weightEnabled = false, heldForSwitchLoad = false, nowMs = 1_300L + i * 33L))
        }
    }

    @Test
    fun `does not play while weight is engaged and does not fire stale chime on later disengage`() {
        val policy = WeightReadyCuePolicy()
        policy.onWeightCommanded(65.0, nowMs = 1_000L)

        // Weight engaged when frame arrives -> must not play and clears pending state.
        assertFalse(policy.onFrame(65.0, weightEnabled = true, heldForSwitchLoad = false, nowMs = 1_300L))
        assertFalse(policy.hasPending)

        // Later when lifter finishes the set and disengages -> must not chime on top of WEIGHT_DISENGAGE.
        assertFalse(policy.onFrame(65.0, weightEnabled = false, heldForSwitchLoad = false, nowMs = 15_000L))
    }

    @Test
    fun `waits while held for switch load and plays once switch hold clears`() {
        val policy = WeightReadyCuePolicy()
        policy.onWeightCommanded(70.0, nowMs = 1_000L)

        assertFalse(policy.onFrame(70.0, weightEnabled = false, heldForSwitchLoad = true, nowMs = 1_300L))
        assertTrue(policy.hasPending)
        assertTrue(policy.onFrame(70.0, weightEnabled = false, heldForSwitchLoad = false, nowMs = 1_333L))
        assertFalse(policy.hasPending)
    }

    @Test
    fun `handles rapid successive weight changes without double firing`() {
        val policy = WeightReadyCuePolicy()
        var firedCount = 0

        // Rapid +5 taps every 100 ms with immediate board telemetry confirmation.
        policy.onWeightCommanded(45.0, nowMs = 1_000L)
        if (policy.onFrame(45.0, weightEnabled = false, heldForSwitchLoad = false, nowMs = 1_033L)) firedCount++
        if (policy.onFrame(45.0, weightEnabled = false, heldForSwitchLoad = false, nowMs = 1_066L)) firedCount++

        policy.onWeightCommanded(50.0, nowMs = 1_100L)
        if (policy.onFrame(50.0, weightEnabled = false, heldForSwitchLoad = false, nowMs = 1_133L)) firedCount++
        if (policy.onFrame(50.0, weightEnabled = false, heldForSwitchLoad = false, nowMs = 1_166L)) firedCount++

        policy.onWeightCommanded(55.0, nowMs = 1_200L)
        if (policy.onFrame(55.0, weightEnabled = false, heldForSwitchLoad = false, nowMs = 1_233L)) firedCount++
        if (policy.onFrame(55.0, weightEnabled = false, heldForSwitchLoad = false, nowMs = 1_400L)) firedCount++
        assertEquals(0, firedCount)

        // Once the latest tap settles (>= 250 ms after 1_200), fires exactly once.
        if (policy.onFrame(55.0, weightEnabled = false, heldForSwitchLoad = false, nowMs = 1_450L)) firedCount++
        if (policy.onFrame(55.0, weightEnabled = false, heldForSwitchLoad = false, nowMs = 1_483L)) firedCount++
        assertEquals(1, firedCount)
    }

    @Test
    fun `slow motor load fires on first confirming frame after settle window`() {
        val policy = WeightReadyCuePolicy()
        policy.onWeightCommanded(80.0, nowMs = 1_000L)

        // Motor takes 500 ms to reach 80 lb.
        assertFalse(policy.onFrame(45.0, weightEnabled = false, heldForSwitchLoad = false, nowMs = 1_300L))
        assertFalse(policy.onFrame(45.0, weightEnabled = false, heldForSwitchLoad = false, nowMs = 1_450L))
        assertTrue(policy.onFrame(80.0, weightEnabled = false, heldForSwitchLoad = false, nowMs = 1_500L))
    }

    @Test
    fun `clear cancels pending confirmation`() {
        val policy = WeightReadyCuePolicy()
        policy.onWeightCommanded(50.0, nowMs = 1_000L)
        policy.clear()
        assertFalse(policy.hasPending)
        assertFalse(policy.onFrame(50.0, weightEnabled = false, heldForSwitchLoad = false, nowMs = 1_500L))
    }

    @Test
    fun `WEIGHT_READY cue uses normal media stream and is not a celebration or alarm cue`() {
        assertFalse(SwonalSoundEngine.Cue.WEIGHT_READY in SwonalSoundEngine.CELEBRATION_CUES)
        assertFalse(SwonalSoundEngine.Cue.WEIGHT_READY in SwonalSoundEngine.AWARD_CUES)
        assertFalse(SwonalSoundEngine.Cue.WEIGHT_READY in SwonalSoundEngine.ALARM_CUES)
    }
}
