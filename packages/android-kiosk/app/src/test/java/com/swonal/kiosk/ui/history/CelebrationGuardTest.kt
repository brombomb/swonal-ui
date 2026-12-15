package com.swonal.kiosk.ui.history

import com.swonal.kiosk.audio.SwonalSoundEngine
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The pop-up's step-aside rules (design T1-T4, T10, T11), frame by frame at ~30 Hz. */
class CelebrationGuardTest {

    private val guard = CelebrationGuard()

    /** [frames] frames of the same cables, live unless [replayed]: true if any of them is a lift. */
    private fun frames(frames: Int, weightOn: Boolean, left: Double, right: Double, replayed: Boolean = false): Boolean =
        (1..frames).map { guard.onFrame(weightOn, left, right, replayed) }.any { it }

    @Test
    fun `T1 - weight off at show, the weight coming on is a lift on that frame`() {
        guard.onShown(weightOn = false, leftPos = 2.0, rightPos = 2.0, replayed = false)
        assertFalse(frames(30, weightOn = false, left = 2.0, right = 2.0)) // 1 s, weight still off
        assertTrue(guard.onFrame(weightOn = true, leftPos = 2.0, rightPos = 2.0, replayed = false))
    }

    @Test
    fun `T2 - weight on and still for 3 s is not a lift`() {
        guard.onShown(weightOn = true, leftPos = 5.0, rightPos = 5.2, replayed = false)
        assertFalse(frames(90, weightOn = true, left = 5.0, right = 5.2))
        // Small jitter within the threshold neither.
        assertFalse(frames(10, weightOn = true, left = 8.9, right = 9.1))
    }

    @Test
    fun `T3 - weight on, a cable pulled more than 4 cm out is a lift`() {
        guard.onShown(weightOn = true, leftPos = 5.0, rightPos = 5.0, replayed = false)
        assertFalse(frames(36, weightOn = true, left = 5.0, right = 5.0)) // 1,2 s still
        assertFalse(guard.onFrame(weightOn = true, leftPos = 5.0, rightPos = 9.0, replayed = false)) // exactly 4 cm
        assertTrue(guard.onFrame(weightOn = true, leftPos = 5.0, rightPos = 9.1, replayed = false))
    }

    @Test
    fun `T3 - retracting under load is not a lift, a pull from the new low point is`() {
        guard.onShown(weightOn = true, leftPos = 20.0, rightPos = 20.0, replayed = false)
        // Handles settling back after Auto-Complete: 20 -> 6 cm, far more than 4 cm, but inward.
        assertFalse(frames(5, weightOn = true, left = 6.0, right = 6.0))
        assertFalse(guard.onFrame(weightOn = true, leftPos = 10.0, rightPos = 6.0, replayed = false))
        assertTrue(guard.onFrame(weightOn = true, leftPos = 10.5, rightPos = 6.0, replayed = false))
    }

    @Test
    fun `T3 - a hinge down first, then the pull up (an RDL), hides it on the pull`() {
        guard.onShown(weightOn = true, leftPos = 30.0, rightPos = 30.0, replayed = false)
        // Lowering to the floor first: the anchor follows the cables down.
        assertFalse(frames(15, weightOn = true, left = 12.0, right = 12.0))
        assertFalse(frames(15, weightOn = true, left = 3.0, right = 3.0))
        // The pull from the bottom, still far below where it showed: a lift once 4 cm past the low point.
        assertFalse(guard.onFrame(weightOn = true, leftPos = 7.0, rightPos = 7.0, replayed = false))
        assertTrue(guard.onFrame(weightOn = true, leftPos = 7.5, rightPos = 7.5, replayed = false))
    }

    @Test
    fun `a retract with the weight off never counts, nor does pulling back to where it was`() {
        guard.onShown(weightOn = false, leftPos = 40.0, rightPos = 40.0, replayed = false)
        assertFalse(frames(10, weightOn = false, left = 2.0, right = 2.0))
        assertFalse(frames(10, weightOn = false, left = 40.0, right = 40.0))
    }

    @Test
    fun `T4 - no pop-up starts while the handles move under load`() {
        /** Mid-rep right after one frame with these cables arrives (a fresh guard each time). */
        fun midRepAfter(left: Double, right: Double, weightOn: Boolean = true, replayed: Boolean = false): Boolean {
            val fresh = CelebrationGuard()
            fresh.noteMotion(weightOn, left, right, replayed, nowMs = 1_000L)
            return fresh.liftingNow(weightOn, nowMs = 1_000L)
        }
        assertTrue(midRepAfter(left = 30.0, right = 0.0))
        assertTrue(midRepAfter(left = 0.0, right = -2.5))
        // Still (at or below 2 cm/s), or no load, or a replayed frame: it may start.
        assertFalse(midRepAfter(left = 2.0, right = -2.0))
        assertFalse(midRepAfter(left = 30.0, right = 30.0, weightOn = false))
        assertFalse(midRepAfter(left = 30.0, right = 30.0, replayed = true))
        // No frame yet: nothing says the cables are moving.
        assertFalse(guard.liftingNow(weightOn = true, nowMs = 1_000L))
    }

    @Test
    fun `T4 - a last frame that stops being replaced stops counting as mid-rep after 400 ms`() {
        // The link drops mid-rep without marking its last frame stale: the kiosk keeps that moving frame.
        guard.noteMotion(weightOn = true, leftVelocity = 30.0, rightVelocity = 0.0, replayed = false, nowMs = 1_000L)
        val lookback = CelebrationGuard.MOVING_LOOKBACK_MS
        assertTrue(guard.liftingNow(weightOn = true, nowMs = 1_000L + lookback))
        assertFalse(guard.liftingNow(weightOn = true, nowMs = 1_000L + lookback + 1))
    }

    /** One rep at ~30 Hz: moving, then [stillFrames] frames below 2 cm/s (a turnaround), from [startMs]. */
    private fun repThenStill(startMs: Long, stillFrames: Int): Long {
        var t = startMs
        repeat(10) { guard.noteMotion(weightOn = true, leftVelocity = 25.0, rightVelocity = 24.0, replayed = false, nowMs = t); t += 33 }
        repeat(stillFrames) { guard.noteMotion(weightOn = true, leftVelocity = 1.0, rightVelocity = 0.5, replayed = false, nowMs = t); t += 33 }
        return t
    }

    @Test
    fun `T4 - a rep's turnaround (a still frame or two) still counts as mid-rep`() {
        val now = repThenStill(startMs = 1_000L, stillFrames = 2)
        assertTrue(guard.liftingNow(weightOn = true, nowMs = now))
    }

    @Test
    fun `T4 - still for more than 400 ms after the last rep, a pop-up may start (a quick Complete Set tap)`() {
        val lastMoving = repThenStill(startMs = 1_000L, stillFrames = 0) - 33
        val lookback = CelebrationGuard.MOVING_LOOKBACK_MS
        assertTrue(guard.liftingNow(weightOn = true, nowMs = lastMoving + lookback))
        assertFalse(guard.liftingNow(weightOn = true, nowMs = lastMoving + lookback + 1))
        // The weight turned off right after the last rep (the release auto-log): it may start at once.
        assertFalse(guard.liftingNow(weightOn = false, nowMs = lastMoving + 33))
    }

    @Test
    fun `T4 - motion with the weight off, or on replayed frames, never counts as mid-rep`() {
        var t = 1_000L
        repeat(10) { guard.noteMotion(weightOn = false, leftVelocity = 40.0, rightVelocity = 40.0, replayed = false, nowMs = t); t += 33 }
        repeat(10) { guard.noteMotion(weightOn = true, leftVelocity = 40.0, rightVelocity = 40.0, replayed = true, nowMs = t); t += 33 }
        assertFalse(guard.liftingNow(weightOn = true, nowMs = t))
    }

    @Test
    fun `T10 - replayed or snapshot frames never count as a lift`() {
        guard.onShown(weightOn = false, leftPos = 2.0, rightPos = 2.0, replayed = false)
        assertFalse(frames(90, weightOn = true, left = 60.0, right = 60.0, replayed = true))
        // A live frame still sees the weight off: nothing has happened.
        assertFalse(guard.onFrame(weightOn = false, leftPos = 2.0, rightPos = 2.0, replayed = false))
    }

    @Test
    fun `T10 - shown on a replayed frame, the watch starts from the first live frame`() {
        // The cached frame says the weight is off, but it is on: the first live frame only anchors.
        guard.onShown(weightOn = false, leftPos = 2.0, rightPos = 2.0, replayed = true)
        assertFalse(guard.onFrame(weightOn = true, leftPos = 5.0, rightPos = 5.0, replayed = false))
        assertFalse(frames(30, weightOn = true, left = 5.0, right = 5.0))
        assertTrue(guard.onFrame(weightOn = true, leftPos = 9.5, rightPos = 5.0, replayed = false))
    }

    @Test
    fun `T11 - cables moving with the weight off are not a lift, and re-anchor`() {
        guard.onShown(weightOn = false, leftPos = 2.0, rightPos = 2.0, replayed = false)
        assertFalse(frames(10, weightOn = false, left = 80.0, right = 40.0)) // slack cables pulled out
        assertFalse(frames(10, weightOn = false, left = 1.0, right = 1.0)) // handles put away
        // The weight coming on afterwards is still a lift.
        assertTrue(guard.onFrame(weightOn = true, leftPos = 1.0, rightPos = 1.0, replayed = false))
    }

    @Test
    fun `weight off then on again while shown with the weight on is a lift`() {
        guard.onShown(weightOn = true, leftPos = 5.0, rightPos = 5.0, replayed = false)
        assertFalse(frames(3, weightOn = false, left = 5.0, right = 5.0))
        assertTrue(guard.onFrame(weightOn = true, leftPos = 5.0, rightPos = 5.0, replayed = false))
    }

    @Test
    fun `award sounds - twinkle for a big award, ding for a small one or one joining a PR card`() {
        val big = PrCelebration.Award("10 workouts done", 25, 0, 10, 35, big = true, lifterName = null, accentHex = null)
        assertEquals(SwonalSoundEngine.Cue.AWARD_BIG, CelebrationGuard.awardCueOf(big))
        assertEquals(SwonalSoundEngine.Cue.AWARD_SMALL, CelebrationGuard.awardCueOf(big.copy(points = 5, big = false)))
        val pr = PrCelebration.Celebrate("New PR!", "Bench Press · 110 lb × 8", accentHex = null)
        assertNull(CelebrationGuard.awardCueOf(pr))
        val prWithAward = pr.copy(award = PrCelebration.AwardSummary("10 workouts done", 25, 0, ""))
        assertEquals(SwonalSoundEngine.Cue.AWARD_SMALL, CelebrationGuard.awardCueOf(prWithAward))
        assertNull(CelebrationGuard.awardCueOf(PrCelebration.FirstTime("First time!", accentHex = null)))
    }
}
