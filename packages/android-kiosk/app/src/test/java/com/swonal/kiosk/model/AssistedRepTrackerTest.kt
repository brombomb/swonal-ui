package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * [AssistedRepTracker] fed as SwonalRepository feeds it: each live frame goes to [SetRepTracker] first,
 * then to the assisted tracker with the set tracker's values, on a controlled clock (33 ms a frame).
 * Covers weight and mode changes mid-set, link loss, an assist turned off, signals that can't be trusted,
 * re-engagements and new sets.
 */
class AssistedRepTrackerTest {

    /** One lifter's set on a simulated board: [boardReps] is the board's own counter. */
    private class Sim(var mode: String = "burnout", var target: Double = 100.0) {
        val reps = SetRepTracker()
        val assisted = AssistedRepTracker()
        var nowMs = 1_000L
        var boardReps = 0
        var weightOn = false
        /** The routine step's target; null in Free Lift. */
        var stepTarget: Int? = null

        fun frame(base: Double? = null, spotted: Double? = null, linkLost: Boolean = false) {
            nowMs += FRAME_MS
            reps.onFrame(boardReps, KEY, weightOn, stepTarget, target, mode)
            assisted.onFrame(
                weightOn, linkLost, target, mode, if (weightOn) base else null, if (weightOn) spotted else null,
                reps.countedReps, reps.generation, reps.countId, nowMs, reps.carriedReps
            )
        }

        /** Engage and hold full weight past the engagement's first [AssistedRepTracker.SETTLE_MS]. */
        fun engage() {
            weightOn = true
            repeat(SETTLE_FRAMES) { frame(base = target) }
        }

        /** The weight goes off: the V1 board zeroes its counter in that same frame. */
        fun release() {
            weightOn = false
            boardReps = 0
            frame()
        }

        /** One rep: [frames] frames at [base] (null: the fields are missing), then the board counts it. */
        fun rep(base: Double? = target, frames: Int = 4, spotted: Double? = null) {
            repeat(frames) { frame(base = base, spotted = spotted) }
            boardReps++
            frame(base = target)
        }

        fun fullReps(n: Int) = repeat(n) { rep(base = target) }
        fun lighterReps(n: Int, base: Double) = repeat(n) { rep(base = base) }

        /** Wait out a settle period with full-weight frames. */
        fun settle() = repeat(SETTLE_FRAMES) { frame(base = target) }

        val lighter get() = assisted.lighterRepsFor(reps.generation)
        val volume get() = assisted.lighterVolumeLbFor(reps.generation)
    }

    @Test
    fun `burnout reps after full ones are lighter, each at its lowest base weight`() {
        val s = Sim()
        s.engage()
        s.fullReps(8)
        s.rep(base = 80.0)
        s.rep(base = 75.0)
        s.rep(base = 70.0)
        assertEquals(11, s.reps.setReps)
        assertEquals(3, s.lighter)
        assertEquals(225.0, s.volume, 1e-9)
        assertEquals("burnout", s.assisted.lighterAssist)
    }

    @Test
    fun `a rep's weight is the lowest lighter frame in it`() {
        val s = Sim()
        s.engage()
        repeat(2) { s.frame(base = 90.0) }
        repeat(3) { s.frame(base = 60.0) }
        repeat(2) { s.frame(base = 85.0) }
        s.boardReps++
        s.frame(base = 100.0)
        assertEquals(1, s.lighter)
        assertEquals(60.0, s.volume, 1e-9)
    }

    @Test
    fun `lighter frames too few to count don't weigh the rep`() {
        val s = Sim()
        s.engage()
        // Two glitch frames at 10 lb, a full one, then a real dip to 80 lb
        listOf(10.0, 10.0, 100.0, 80.0, 80.0, 80.0).forEach { s.frame(base = it) }
        s.boardReps++
        s.frame(base = 100.0)
        assertEquals(1, s.lighter)
        assertEquals(80.0, s.volume, 1e-9)
    }

    @Test
    fun `spotter's spotted weight alone makes a rep lighter at target minus spotted`() {
        val s = Sim(mode = "chains+spotter")
        s.engage()
        s.rep(base = 100.0, spotted = 20.0)
        assertEquals(1, s.lighter)
        assertEquals(80.0, s.volume, 1e-9)
        assertEquals("spotter", s.assisted.lighterAssist)
    }

    @Test
    fun `a dip smaller than max(1 lb, 3 percent of the target) is not lighter`() {
        val heavy = Sim(target = 100.0)
        heavy.engage()
        heavy.rep(base = 97.5)
        assertEquals(0, heavy.lighter)
        heavy.rep(base = 97.0)
        assertEquals(1, heavy.lighter)

        val light = Sim(target = 20.0)
        light.engage()
        light.rep(base = 19.5)
        assertEquals(0, light.lighter)
        light.rep(base = 19.0)
        assertEquals(1, light.lighter)
    }

    @Test
    fun `spotted below 1 lb or within 1 lb of the target is not lighter`() {
        val s = Sim(mode = "spotter")
        s.engage()
        s.rep(base = 100.0, spotted = 0.5)
        s.rep(base = 100.0, spotted = 99.5)
        assertEquals(0, s.lighter)
    }

    @Test
    fun `a recorded V1 burnout drop, spotted reading negative, saves 2 full and 1 assisted rep`() {
        val s = Sim(target = 15.0)
        // Recorded on a V1 at 15 lb: base stays 15.0, spotted goes negative as the applied weight falls 14.8 to 9.4 lb
        s.weightOn = true
        // The ramp-up as the weight engages (applied 5.3 to 14.2 lb): spotted 0.0
        repeat(14) { s.frame(base = 15.0, spotted = 0.0) }
        repeat(60) { s.frame(base = 15.0, spotted = 0.0) }
        // The board counted its first two reps in one step
        s.boardReps = 2
        repeat(20) { s.frame(base = 15.0, spotted = 0.0) }
        doubleArrayOf(
            -0.1, -0.3, -0.5, -0.8, -1.0, -1.3, -1.5, -1.7, -2.0, -2.2, -2.4, -2.7, -2.9, -3.1,
            -3.4, -3.6, -3.8, -4.1, -4.3, -4.4, -4.5, -4.8, -4.9, -5.0, -5.3, -5.5
        ).forEach { spotted -> repeat(3) { s.frame(base = 15.0, spotted = spotted) } }
        repeat(20) { s.frame(base = 15.0, spotted = -5.5) }
        s.boardReps = 3
        s.frame(base = 15.0, spotted = -5.5)

        assertEquals(3, s.reps.setReps)
        assertEquals(1, s.lighter)
        assertEquals(9.5, s.volume, 1e-9)
        assertEquals("burnout", s.assisted.lighterAssist)
        assertEquals(AssistedRepTracker.Split(2, 1, 9.5), AssistedRepTracker.split(s.reps.setReps, s.lighter, s.volume))
    }

    @Test
    fun `negative spotted noise and a ramp-up with spotted 0 are not help`() {
        val s = Sim(target = 15.0)
        s.weightOn = true
        repeat(14) { s.frame(base = 15.0, spotted = 0.0) }
        s.settle()
        s.rep(base = 15.0, spotted = -0.1)
        s.rep(base = 15.0, spotted = -0.9)
        assertEquals(2, s.reps.setReps)
        assertEquals(0, s.lighter)
    }

    @Test
    fun `negative spotted has the same limits as positive`() {
        val s = Sim()
        s.engage()
        s.rep(base = 100.0, spotted = -0.5)
        s.rep(base = 100.0, spotted = -99.5)
        assertEquals(0, s.lighter)
        s.rep(base = 100.0, spotted = -1.0)
        s.rep(base = 100.0, spotted = -99.0)
        assertEquals(2, s.lighter)
        assertEquals(100.0, s.volume, 1e-9)
    }

    @Test
    fun `negative spotted without an assist is not help`() {
        for (mode in listOf("standard", "eccentric", "chains", "smart_flex")) {
            val s = Sim(mode = mode)
            s.engage()
            s.rep(base = 100.0, spotted = -20.0)
            assertEquals(0, s.lighter, mode)
        }
    }

    @Test
    fun `missing fields from an older daemon count every rep as full`() {
        val s = Sim()
        s.engage()
        repeat(20) { s.rep(base = null) }
        assertEquals(20, s.reps.setReps)
        assertEquals(0, s.lighter)
    }

    @Test
    fun `a lighter rep's weight never goes below 0`() {
        val s = Sim()
        s.engage()
        s.rep(base = -5.0)
        assertEquals(1, s.lighter)
        assertEquals(0.0, s.volume, 1e-9)
    }

    @Test
    fun `an assist tapped while engaged counts lighter reps only after the settle time`() {
        val s = Sim(mode = "chains")
        s.engage()
        // Without an assist a low base is never a lighter rep
        s.rep(base = 70.0)
        assertEquals(0, s.lighter)
        s.mode = "chains+burnout"
        // Inside the settle time: not judged
        s.rep(base = 70.0, frames = SETTLE_FRAMES - 2)
        assertEquals(0, s.lighter)
        s.settle()
        s.rep(base = 70.0)
        assertEquals(1, s.lighter)
    }

    @Test
    fun `a refused composite leaves the frame's old mode, so no lighter reps`() {
        val s = Sim(mode = "chains")
        s.engage()
        s.lighterReps(3, base = 60.0)
        assertEquals(0, s.lighter)
        assertNull(s.assisted.frameAssist)
    }

    @Test
    fun `a target change mid-set is not judged while the base catches up`() {
        val s = Sim()
        s.engage()
        s.target = 110.0
        // The base still reads the old target for a few hundred ms
        s.rep(base = 100.0, frames = SETTLE_FRAMES - 2)
        assertEquals(0, s.lighter)
        s.settle()
        s.rep(base = 110.0)
        assertEquals(0, s.lighter)
        s.rep(base = 90.0)
        assertEquals(1, s.lighter)
    }

    @Test
    fun `a mode tap racing a weight tap restarts the settle time for each`() {
        val s = Sim(mode = "chains")
        s.engage()
        s.target = 105.0
        repeat(SETTLE_FRAMES - 3) { s.frame(base = 100.0) }
        s.mode = "chains+burnout"
        // 500 ms after the weight tap but inside the mode tap's settle time: not judged
        s.rep(base = 100.0, frames = 6)
        assertEquals(0, s.lighter)
    }

    @Test
    fun `a reconnect that reports standard ends detection, earlier lighter reps stay`() {
        val s = Sim(mode = "eccentric+burnout")
        s.engage()
        s.lighterReps(2, base = 70.0)
        s.mode = "standard"
        s.settle()
        s.lighterReps(2, base = 70.0)
        assertEquals(4, s.reps.setReps)
        assertEquals(2, s.lighter)
    }

    @Test
    fun `experimental modes have no assist part and never count lighter reps`() {
        val s = Sim(mode = "chains_eccentric")
        s.engage()
        s.lighterReps(3, base = 60.0)
        assertEquals(0, s.lighter)
    }

    @Test
    fun `frames read while the motor link is lost are not judged`() {
        val s = Sim()
        s.engage()
        repeat(4) { s.frame(base = 60.0, linkLost = true) }
        s.boardReps++
        s.frame(base = 100.0)
        assertEquals(1, s.reps.setReps)
        assertEquals(0, s.lighter)
    }

    @Test
    fun `turning the assist off mid-set keeps earlier lighter reps and counts no new ones`() {
        val s = Sim(mode = "smart_flex+burnout")
        s.engage()
        s.lighterReps(3, base = 70.0)
        s.mode = "smart_flex"
        s.settle()
        s.lighterReps(3, base = 70.0)
        assertEquals(6, s.reps.setReps)
        assertEquals(3, s.lighter)
    }

    @Test
    fun `a rep needs at least 3 lighter frames in a row`() {
        val s = Sim()
        s.engage()
        // Two lighter frames, a full one, two lighter ones: never three in a row
        listOf(70.0, 70.0, 100.0, 70.0, 70.0).forEach { s.frame(base = it) }
        s.boardReps++
        s.frame(base = 100.0)
        assertEquals(0, s.lighter)
        s.rep(base = 70.0, frames = 3)
        assertEquals(1, s.lighter)
    }

    @Test
    fun `lighter frames before the previous rep don't carry into the next`() {
        val s = Sim()
        s.engage()
        // Two lighter frames, then the board counts the rep on a third: that rep is lighter
        repeat(2) { s.frame(base = 70.0) }
        s.boardReps++
        s.frame(base = 70.0)
        assertEquals(1, s.lighter)
        // One more lighter frame, then a full one as the next rep is counted: a run of 4 across the
        // rep boundary, but only 1 in this rep
        s.frame(base = 70.0)
        s.boardReps++
        s.frame(base = 100.0)
        assertEquals(2, s.reps.setReps)
        assertEquals(1, s.lighter)
    }

    @Test
    fun `signals already reading lighter when the weight engages disable that engagement`() {
        val s = Sim()
        // The target and mode were set a while before the engagement: no settle time left
        s.settle()
        s.weightOn = true
        // A base that reads low at rest: a stuck or misread field
        repeat(SETTLE_FRAMES) { s.frame(base = 50.0) }
        s.lighterReps(5, base = 50.0)
        assertEquals(5, s.reps.setReps)
        assertEquals(0, s.lighter)
        // The next engagement is judged again
        s.release()
        s.engage()
        s.lighterReps(2, base = 50.0)
        assertEquals(2, s.lighter)
    }

    @Test
    fun `a base still catching up with a new target as the weight engages leaves the engagement judged`() {
        val s = Sim()
        s.settle()
        // The weight goes up just as the weight engages (a step load that lands with the engage): the base lags
        s.target = 120.0
        s.weightOn = true
        repeat(8) { s.frame(base = 100.0) }
        repeat(SETTLE_FRAMES) { s.frame(base = 120.0) }
        s.fullReps(1)
        s.lighterReps(2, base = 80.0)
        assertEquals(3, s.reps.setReps)
        assertEquals(2, s.lighter)
    }

    @Test
    fun `a stuck base still disables the engagement when the settle time ends inside its first frames`() {
        val s = Sim()
        s.settle()
        // The weight changed about 250 ms before the engagement: the guard checks what is left after the settle time
        s.target = 120.0
        repeat(8) { s.frame() }
        s.weightOn = true
        repeat(SETTLE_FRAMES) { s.frame(base = 50.0) }
        s.lighterReps(3, base = 50.0)
        assertEquals(3, s.reps.setReps)
        assertEquals(0, s.lighter)
    }

    @Test
    fun `a rep before the guard ends lets detection start`() {
        val s = Sim()
        // The target was set a while before the engagement: no settle time left
        repeat(SETTLE_FRAMES) { s.frame() }
        s.weightOn = true
        s.frame(base = 100.0)
        s.boardReps++
        s.frame(base = 100.0)
        // Under 500 ms engaged, but a rep was counted: the guard is over
        s.rep(base = 60.0)
        assertEquals(2, s.reps.setReps)
        assertEquals(1, s.lighter)
    }

    @Test
    fun `the held lighter reps stay across weight off until a new engagement's first rep replaces them`() {
        val s = Sim()
        s.engage()
        s.fullReps(3)
        s.lighterReps(2, base = 70.0)
        s.release()
        assertEquals(5, s.reps.setReps)
        assertEquals(2, s.lighter)
        // Re-engage: nothing counted yet, the held count and its lighter reps stay
        s.engage()
        assertEquals(2, s.lighter)
        // The new engagement's first rep replaces the held count: latest engagement wins
        s.rep(base = 100.0)
        assertEquals(1, s.reps.setReps)
        assertEquals(0, s.lighter)
        assertEquals(0.0, s.volume, 1e-9)
    }

    @Test
    fun `a paused set that goes on keeps its lighter reps and adds the new ones`() {
        val s = Sim()
        s.stepTarget = 10
        s.engage()
        s.fullReps(3)
        s.lighterReps(2, base = 70.0)
        s.release()
        s.engage()
        s.rep(base = 100.0)
        assertEquals(6, s.reps.setReps)
        assertEquals(2, s.lighter)
        assertEquals(140.0, s.volume, 1e-9)
        assertEquals("burnout", s.assisted.lighterAssist)
        s.rep(base = 60.0)
        assertEquals(7, s.reps.setReps)
        assertEquals(3, s.lighter)
        assertEquals(200.0, s.volume, 1e-9)
        assertEquals(5 to 2, s.reps.pausedReps to s.assisted.pausedLighterReps)
        // The next set has none from before a pause.
        s.reps.reset()
        s.rep(base = 100.0)
        assertEquals(0 to 0, s.reps.pausedReps to s.assisted.pausedLighterReps)
    }

    @Test
    fun `a paused set's first new rep that is lighter is credited once, also when the board reports two at once`() {
        val s = Sim()
        s.stepTarget = 10
        s.engage()
        s.fullReps(3)
        s.release()
        s.engage()
        repeat(4) { s.frame(base = 70.0) }
        s.boardReps = 2
        s.frame(base = 100.0)
        assertEquals(5, s.reps.setReps)
        assertEquals(1, s.lighter)
        assertEquals(70.0, s.volume, 1e-9)
    }

    @Test
    fun `a held count of 1 replaced by a new engagement's first rep drops its lighter rep`() {
        val s = Sim()
        s.engage()
        s.rep(base = 70.0)
        s.release()
        assertEquals(1, s.lighter)
        s.engage()
        s.rep(base = 100.0)
        assertEquals(1, s.reps.setReps)
        assertEquals(0, s.lighter)
    }

    @Test
    fun `a new set starts at 0 lighter reps, also logged mid-lift`() {
        val s = Sim()
        s.engage()
        s.lighterReps(2, base = 70.0)
        val logged = s.reps.generation
        assertEquals(2, s.assisted.lighterRepsFor(logged))
        // Logged with the weight still on: the set tracker starts a new set
        s.reps.reset()
        assertEquals(0, s.lighter)
        s.rep(base = 100.0)
        s.rep(base = 70.0)
        assertEquals(2, s.reps.setReps)
        assertEquals(1, s.lighter)
        assertEquals(0, s.assisted.lighterRepsFor(logged))
    }

    @Test
    fun `a set reset mid-rep keeps that rep's lighter frames, since the rep counts in the new set`() {
        val s = Sim()
        s.engage()
        s.fullReps(2)
        // A lighter run long enough to weigh the rep under way, then the set is reset with the weight on
        // (a mid-lift log): the board's count at the reset is the new set's baseline
        repeat(4) { s.frame(base = 70.0) }
        s.reps.reset()
        // The board counts that rep, after full-weight frames: the new set's first rep, and lighter
        repeat(2) { s.frame(base = 100.0) }
        s.boardReps++
        s.frame(base = 100.0)
        assertEquals(1, s.reps.setReps)
        assertEquals(1, s.lighter)
        assertEquals(70.0, s.volume, 1e-9)
        // The next rep at full weight is full
        s.rep(base = 100.0)
        assertEquals(2, s.reps.setReps)
        assertEquals(1, s.lighter)
    }

    @Test
    fun `a board count that drops while engaged keeps the lighter reps held, shadowing its first reps (erring lighter)`() {
        val s = Sim()
        s.engage()
        s.fullReps(4)
        s.lighterReps(6, base = 70.0)
        assertEquals(6, s.lighter)
        // The board restarts its count without the weight going off (or a stale frame): the 6 reps held stay, and
        // readers cap them at the count, so the restarted count's first reps read lighter (erring lighter)
        s.boardReps = 1
        s.frame(base = 100.0)
        assertEquals(1, s.reps.setReps)
        assertEquals(6, s.lighter)
        assertEquals(1, AssistedRepTracker.shownLighter(s.reps.setReps, s.lighter))
        s.fullReps(3)
        s.rep(base = 70.0)
        assertEquals(5, s.reps.setReps)
        assertEquals(5, AssistedRepTracker.shownLighter(s.reps.setReps, s.lighter))
        // Past the 6 held, its reps are judged again
        repeat(5) { s.rep(base = 100.0) }
        s.rep(base = 70.0)
        assertEquals(11, s.reps.setReps)
        assertEquals(7, s.lighter)
    }

    @Test
    fun `a stale frame far behind keeps every lighter rep held`() {
        val s = Sim()
        s.engage()
        s.fullReps(8)
        s.lighterReps(12, base = 70.0)
        // A stale frame 15 reps behind, early in the next rep, then the count again
        s.boardReps = 5
        s.frame(base = 100.0)
        s.boardReps = 20
        s.frame(base = 100.0)
        assertEquals(20, s.reps.setReps)
        assertEquals(12, s.lighter)
        assertEquals(840.0, s.volume, 1e-9)
    }

    @Test
    fun `a count back from a dip while the rep under way reads lighter can only err lighter`() {
        val s = Sim()
        s.engage()
        s.fullReps(8)
        s.lighterReps(12, base = 70.0)
        // The next rep is already lighter when a stale frame 5 behind arrives and the count comes back: the 5 reps
        // counted again are judged as that rep, lighter, never fewer lighter reps than held
        repeat(4) { s.frame(base = 70.0) }
        s.boardReps = 15
        s.frame(base = 70.0)
        s.boardReps = 20
        s.frame(base = 70.0)
        assertEquals(20, s.reps.setReps)
        assertEquals(17, s.lighter)
    }

    @Test
    fun `an all-lighter set keeps every rep lighter through a dip right after a rep`() {
        val s = Sim()
        s.engage()
        s.lighterReps(20, base = 70.0)
        assertEquals(20, s.lighter)
        // A stale frame a rep behind one frame after rep 20, then the count again: too soon to read lighter
        s.boardReps = 19
        s.frame(base = 70.0)
        s.boardReps = 20
        s.frame(base = 70.0)
        s.lighterReps(8, base = 70.0)
        assertEquals(28, s.reps.setReps)
        assertEquals(28, s.lighter)
    }

    @Test
    fun `full reps then a board restart then Burnout reps count the new reps lighter`() {
        val s = Sim()
        s.engage()
        s.fullReps(10)
        // The board restarts its count without the weight going off (same count): its new reps are judged
        s.boardReps = 1
        s.frame(base = 100.0)
        s.lighterReps(9, base = 70.0)
        assertEquals(10, s.reps.setReps)
        assertEquals(9, s.lighter)
    }

    @Test
    fun `a count that dips for one frame keeps the lighter reps held`() {
        val s = Sim()
        s.engage()
        s.fullReps(8)
        s.lighterReps(12, base = 70.0)
        assertEquals(12, s.lighter)
        // One stale frame a rep behind (the other link's, after a takeover), then the count again
        s.boardReps = 19
        s.frame(base = 100.0)
        s.boardReps = 20
        s.frame(base = 100.0)
        assertEquals(20, s.reps.setReps)
        assertEquals(12, s.lighter)
        assertEquals(840.0, s.volume, 1e-9)
        s.fullReps(1)
        assertEquals(21, s.reps.setReps)
        assertEquals(12, s.lighter)
    }

    @Test
    fun `a count that jumps by 2 in one frame counts both reps lighter`() {
        val s = Sim()
        s.engage()
        s.fullReps(5)
        // A dropped frame: the board counted 2 lighter reps between two frames
        repeat(8) { s.frame(base = 70.0) }
        s.boardReps += 2
        s.frame(base = 100.0)
        assertEquals(7, s.reps.setReps)
        assertEquals(2, s.lighter)
        assertEquals(140.0, s.volume, 1e-9)
    }

    @Test
    fun `a release after a mid-lift log that left the set counting weighs only the lighter reps after the log`() {
        val s = Sim()
        s.engage()
        s.fullReps(3)
        s.lighterReps(2, base = 70.0)
        // A log the set kept counting after: the repository records its reps and the set's lighter reps then
        val gen = s.reps.generation
        val loggedReps = s.reps.setReps
        val loggedLighter = s.assisted.lighterRepsFor(gen)
        assertEquals(5, loggedReps)
        assertEquals(2, loggedLighter)
        // 1 full and 2 lighter reps more in the same set, then released
        s.fullReps(1)
        s.lighterReps(2, base = 70.0)
        assertEquals(gen, s.reps.generation)
        assertEquals(8, s.reps.setReps)
        assertEquals(4, s.assisted.lighterRepsFor(gen))
        // The release's own 3 reps: the logged lighter reps are not counted against them again
        assertEquals(1, AssistedRepTracker.releasedFullReps(s.reps.setReps - loggedReps, s.assisted.lighterRepsFor(gen), loggedLighter))
        // Only full reps after the log: all of them full
        assertEquals(2, AssistedRepTracker.releasedFullReps(2, 2, 2))
        // Nothing logged before: every lighter rep in the set counts
        assertEquals(4, AssistedRepTracker.releasedFullReps(8, 4, 0))
        // 5 lighter reps, a stale frame showing 4 when a mid-lift log takes 4 of them, then the 5th: it stays lighter
        // (the log stores what it took, capped at its count; the 5 held would count the 5th as full)
        assertEquals(0, AssistedRepTracker.releasedFullReps(1, 5, AssistedRepTracker.shownLighter(4, 5)))
        assertEquals(1, AssistedRepTracker.releasedFullReps(1, 5, 5))
        // Never below 0 or above the release's own reps
        assertEquals(0, AssistedRepTracker.releasedFullReps(1, 4, 0))
        assertEquals(3, AssistedRepTracker.releasedFullReps(3, 2, 3))
    }

    @Test
    fun `split keeps every rep full with nothing lighter`() {
        assertEquals(AssistedRepTracker.Split(8, null, null), AssistedRepTracker.split(8, 0, 0.0))
    }

    @Test
    fun `split saves 8 full + 20 lighter and 10 full + 5 lighter`() {
        assertEquals(AssistedRepTracker.Split(8, 20, 1400.0), AssistedRepTracker.split(28, 20, 1400.0))
        assertEquals(AssistedRepTracker.Split(10, 5, 350.0), AssistedRepTracker.split(15, 5, 350.0))
    }

    @Test
    fun `a rep added by hand is full and one taken away is a full one first`() {
        // 8 counted (3 lighter), +1 by hand
        assertEquals(AssistedRepTracker.Split(6, 3, 210.0), AssistedRepTracker.split(9, 3, 210.0))
        // 8 counted (3 lighter), -1 by hand
        assertEquals(AssistedRepTracker.Split(4, 3, 210.0), AssistedRepTracker.split(7, 3, 210.0))
        // Down to fewer reps than lighter ones: all logged reps lighter, their volume in proportion
        assertEquals(AssistedRepTracker.Split(0, 2, 140.0), AssistedRepTracker.split(2, 3, 210.0))
        assertEquals(AssistedRepTracker.Split(0, null, null), AssistedRepTracker.split(0, 3, 210.0))
    }

    @Test
    fun `split rounds the lighter volume to a tenth of a pound`() {
        assertEquals(AssistedRepTracker.Split(0, 2, 66.7), AssistedRepTracker.split(2, 3, 100.0))
        assertEquals(AssistedRepTracker.Split(1, 2, 151.4), AssistedRepTracker.split(3, 2, 151.36))
        // Halves round up (0.25 lb to 0.3 lb), as the web app's Math.round does
        assertEquals(AssistedRepTracker.Split(0, 1, 0.3), AssistedRepTracker.split(1, 2, 0.5))
        // 200.2 x 3 / 4 is 150.14999999999998 in floating point: still a half, so 150.2
        assertEquals(AssistedRepTracker.Split(0, 3, 150.2), AssistedRepTracker.split(3, 4, 200.2))
    }

    @Test
    fun `a frame reading 0 mid-set starts a new count, so the lighter reps before it count as full, never the whole set lighter`() {
        val s = Sim()
        s.engage()
        s.fullReps(8)
        s.lighterReps(12, base = 70.0)
        // Rep 21 under way reads lighter, then a glitch frame at 0 and the count again: a new count (SetRepTracker's rule)
        repeat(4) { s.frame(base = 70.0) }
        val countId = s.reps.countId
        s.boardReps = 0
        s.frame(base = 70.0)
        s.boardReps = 20
        s.frame(base = 70.0)
        assertEquals(countId + 1, s.reps.countId)
        // The new count's first frame credits its rep under way only, not all 20 reps. A known limit: the 12 lighter reps
        // before the 0 count as full now (as on main, never above counting every rep); crediting rep 21's frames here errs lighter
        assertEquals(20, s.reps.setReps)
        assertEquals(1, s.lighter)
        assertEquals(70.0, s.volume, 1e-9)
        s.lighterReps(2, base = 70.0)
        assertEquals(22, s.reps.setReps)
        assertEquals(3, s.lighter)
        assertEquals(210.0, s.volume, 1e-9)
    }

    @Test
    fun `a -1 tapped while a stale frame shows a lower count takes one lighter rep at most`() {
        val s = Sim()
        s.engage()
        s.fullReps(8)
        s.lighterReps(12, base = 70.0)
        s.boardReps = 5
        s.frame(base = 100.0)
        // Not the 8 of 12 a trim to the count shown took. A known limit: full reps hidden above the dip mean the rep
        // taken away may have been a full one (one lighter rep at most counts as full; never above counting every rep)
        assertEquals(true, s.reps.adjust(-1))
        assertEquals(1, s.assisted.trimTo(s.reps.generation, s.reps.setReps))
        assertEquals(11, s.lighter)
    }

    @Test
    fun `a correction below the lighter reps trims them for good, their volume in proportion`() {
        val s = Sim()
        s.engage()
        s.rep(base = 80.0)
        s.rep(base = 70.0)
        // Down to 2: nothing above the lighter reps to trim
        assertEquals(0, s.assisted.trimTo(s.reps.generation, 2))
        // Another set's correction never trims this one's
        assertEquals(0, s.assisted.trimTo(s.reps.generation + 1, 0))
        assertEquals(2, s.lighter)
        assertEquals(true, s.reps.adjust(-1))
        assertEquals(1, s.assisted.trimTo(s.reps.generation, s.reps.setReps))
        assertEquals(1, s.lighter)
        assertEquals(75.0, s.volume, 1e-9)
        // A full rep lifted next counts as full: the trimmed rep doesn't come back
        s.fullReps(1)
        assertEquals(2, s.reps.setReps)
        assertEquals(1, s.lighter)
        assertEquals(1, s.assisted.trimTo(s.reps.generation, -3))
        assertEquals(0, s.lighter)
        assertEquals(0.0, s.volume, 1e-9)
    }

    @Test
    fun `a set of only lighter reps saves 0 full reps`() {
        assertEquals(AssistedRepTracker.Split(0, 12, 840.0), AssistedRepTracker.split(12, 12, 840.0))
    }

    @Test
    fun `the label shown beside COMPLETED REPS never shows more lighter reps than the count`() {
        assertEquals(3, AssistedRepTracker.shownLighter(8, 3))
        assertEquals(2, AssistedRepTracker.shownLighter(2, 3))
        assertEquals(0, AssistedRepTracker.shownLighter(0, 3))
        assertEquals("+3 Burnout", AssistedRepTracker.Shown(5, 3, "burnout", true).text())
        assertEquals("+1 Spotter", AssistedRepTracker.Shown(5, 1, "spotter", true).text())
        assertEquals("", AssistedRepTracker.Shown(5, 2, null, true).text())
        assertEquals("", AssistedRepTracker.Shown(5, 0, "burnout", true).text())
    }

    private companion object {
        const val KEY = "u-alex:0:ex-bench"
        const val FRAME_MS = 33L
        /** Frames that span one settle time and a bit (33 ms each). */
        const val SETTLE_FRAMES = 17
    }
}
