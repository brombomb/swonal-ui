package com.swonal.kiosk.model

import com.swonal.kiosk.model.SetRepsPolicy.Decision
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SetRepTrackerTest {

    private data class Frame(val reps: Int, val enabled: Boolean)

    /** Recorded on a real Tonal V1 (daemon WebSocket, printed on change): the board zeroes reps with weight off. */
    private val v1FourReps = listOf(
        Frame(0, true),  // 08:26:39 weight on
        Frame(2, true),  // 08:26:44 (the board reports the first rep late)
        Frame(3, true),
        Frame(4, true),
        Frame(0, false), // 08:26:51 weight off: reps reset in the same frame
    )

    private fun SetRepTracker.replay(frames: List<Frame>, key: String = KEY): Int {
        var reps = 0
        frames.forEach { reps = onFrame(it.reps, key) }
        return reps
    }

    @Test
    fun `countId changes when an engagement's count starts or the set ends, not on a correction or a re-grip with no rep`() {
        val tracker = SetRepTracker()
        tracker.onFrame(0, KEY, weightOn = true)
        val start = tracker.countId
        tracker.onFrame(1, KEY, weightOn = true)
        val first = tracker.countId
        assertNotEquals(start, first, "the first counted rep starts this engagement's count")
        tracker.onFrame(4, KEY, weightOn = true)
        tracker.onFrame(0, KEY, weightOn = false)
        assertEquals(first, tracker.countId, "more reps and the release keep the same count")
        assertTrue(tracker.adjust(-1))
        tracker.onFrame(0, KEY, weightOn = true)
        tracker.onFrame(0, KEY, weightOn = false)
        assertEquals(first, tracker.countId, "a correction and a re-grip that counts nothing keep it")
        tracker.onFrame(0, KEY, weightOn = true)
        tracker.onFrame(1, KEY, weightOn = true)
        val replaced = tracker.countId
        assertNotEquals(first, replaced, "a later engagement's rep replaces the count")
        assertTrue(tracker.adjust(-1))
        assertEquals(replaced, tracker.countId, "taking that rep back doesn't give the count back")
        tracker.reset()
        assertNotEquals(replaced, tracker.countId)
        val afterReset = tracker.countId
        tracker.onSetKey("other")
        assertNotEquals(afterReset, tracker.countId, "a set change ends the count")
    }

    @Test
    fun `countId changes at the first rep counted past a mid-lift log's baseline, in the same engagement`() {
        val tracker = SetRepTracker()
        tracker.onFrame(0, KEY, weightOn = true)
        tracker.onFrame(3, KEY, weightOn = true)
        // Logged with the weight on: the board's 3 become the next set's baseline
        tracker.reset()
        val atLog = tracker.countId
        tracker.onFrame(3, KEY, weightOn = true)
        assertEquals(atLog, tracker.countId, "nothing counted past the baseline yet")
        tracker.onFrame(4, KEY, weightOn = true)
        assertEquals(1, tracker.setReps)
        assertNotEquals(atLog, tracker.countId, "the first rep of the new set starts its count")
    }

    @Test
    fun `V1 frames - Complete and Log Set after weight off logs 4, no dialog`() {
        val tracker = SetRepTracker()
        assertEquals(4, tracker.replay(v1FourReps))
        assertEquals(Decision.Log(4), SetRepsPolicy.decide(null, tracker.setReps, null))
        assertEquals(Decision.Log(4), SetRepsPolicy.decide(null, tracker.setReps, 10))
    }

    @Test
    fun `V1 frames - routine auto-log on disengage with target 4 logs 4`() {
        val tracker = SetRepTracker()
        var autoLogged: Int? = null
        var wasEnabled = false
        for (f in v1FourReps) {
            val setReps = tracker.onFrame(f.reps, KEY)
            if (wasEnabled && !f.enabled) autoLogged = SetRepTracker.autoLogReps(setReps, targetReps = 4)
            wasEnabled = f.enabled
        }
        assertEquals(4, autoLogged)
        // The raw disengage frame alone (the old check) would not have auto-logged.
        assertNull(SetRepTracker.autoLogReps(0, targetReps = 4))
    }

    @Test
    fun `auto-log needs the target and at least one rep`() {
        assertNull(SetRepTracker.autoLogReps(3, targetReps = 4))
        assertEquals(5, SetRepTracker.autoLogReps(5, targetReps = 4))
        assertNull(SetRepTracker.autoLogReps(0, targetReps = 0))
    }

    @Test
    fun `count shows while lifting and is kept after weight off`() {
        val tracker = SetRepTracker()
        assertEquals(listOf(0, 2, 3, 4, 4), v1FourReps.map { tracker.onFrame(it.reps, KEY) })
    }

    @Test
    fun `after logging the next set starts from 0`() {
        val tracker = SetRepTracker()
        tracker.replay(v1FourReps)
        tracker.reset() // set logged
        assertEquals(0, tracker.setReps)
        assertEquals(0, tracker.onFrame(0, KEY)) // weight on again
        assertEquals(Decision.Confirm(10), SetRepsPolicy.decide(null, tracker.setReps, null))
        assertEquals(1, tracker.onFrame(1, KEY))
        assertEquals(6, tracker.replay(listOf(Frame(6, true), Frame(0, false))))
    }

    @Test
    fun `logged with the weight still on - the board's leftover count is not counted again`() {
        val tracker = SetRepTracker()
        tracker.replay(listOf(Frame(0, true), Frame(4, true)))
        tracker.reset() // logged 4 while engaged; the board keeps showing 4
        assertEquals(0, tracker.onFrame(4, KEY))
        assertEquals(0, tracker.onFrame(0, KEY)) // weight off: board zeroes, nothing new to log
        assertEquals(Decision.Confirm(10), SetRepsPolicy.decide(null, tracker.setReps, null))
    }

    @Test
    fun `logged with the weight still on, then more reps - only the new reps count`() {
        val tracker = SetRepTracker()
        tracker.replay(listOf(Frame(0, true), Frame(4, true)))
        tracker.reset()
        assertEquals(2, tracker.replay(listOf(Frame(4, true), Frame(5, true), Frame(6, true), Frame(0, false))))
    }

    @Test
    fun `a new set key (user, step or exercise change) resets to 0`() {
        val tracker = SetRepTracker()
        tracker.replay(v1FourReps)
        assertEquals(0, tracker.onFrame(0, "session-1:1:ex-row"))
        assertEquals(Decision.Confirm(8), SetRepsPolicy.decide(null, tracker.setReps, 8))
    }

    @Test
    fun `the set key is the user, routine step and exercise`() {
        val key = SetRepTracker.setKeyOf("u-alex", 0, "ex-bench")
        assertEquals(key, SetRepTracker.setKeyOf("u-alex", 0, "ex-bench"))
        assertNotEquals(key, SetRepTracker.setKeyOf("u-taylor", 0, "ex-bench"))
        assertNotEquals(key, SetRepTracker.setKeyOf("u-alex", 1, "ex-bench"))
        assertNotEquals(key, SetRepTracker.setKeyOf("u-alex", 0, "ex-row"))
        assertNotEquals(key, SetRepTracker.setKeyOf(null, 0, "ex-bench"))
    }

    @Test
    fun `switching user starts a new set - one lifter's reps are never logged for another`() {
        val tracker = SetRepTracker()
        assertEquals(4, tracker.replay(v1FourReps, SetRepTracker.setKeyOf("u-alex", 0, "ex-bench")))
        assertEquals(0, tracker.onFrame(0, SetRepTracker.setKeyOf("u-taylor", 0, "ex-bench")))
    }

    @Test
    fun `switching user drops the count at once, before the next frame`() {
        val tracker = SetRepTracker()
        assertEquals(4, tracker.replay(v1FourReps, SetRepTracker.setKeyOf("u-alex", 0, "ex-bench")))
        val taylor = SetRepTracker.setKeyOf("u-taylor", 0, "ex-bench")
        assertEquals(0, tracker.onSetKey(taylor))
        assertEquals(0, tracker.setReps)
        // The next frame for the same set changes nothing; the same key again keeps the count.
        assertEquals(0, tracker.onFrame(0, taylor))
        assertEquals(2, tracker.onFrame(2, taylor))
        assertEquals(2, tracker.onSetKey(taylor))
    }

    @Test
    fun `a set logged by another client matches the current exercise and session`() {
        assertTrue(SetRepTracker.isLoggedForCurrentSet("session-1", "ex-bench", "session-1", "ex-bench"))
        // This kiosk has no session yet: the other client created it.
        assertTrue(SetRepTracker.isLoggedForCurrentSet("session-1", "ex-bench", null, "ex-bench"))
        // Unrelated sets leave the held count alone.
        assertFalse(SetRepTracker.isLoggedForCurrentSet("session-1", "ex-bench", "session-1", "ex-row"))
        assertFalse(SetRepTracker.isLoggedForCurrentSet("session-1", "ex-bench", "session-2", "ex-bench"))
        assertFalse(SetRepTracker.isLoggedForCurrentSet("session-1", "", "session-1", "ex-bench"))
    }

    @Test
    fun `rep prompt belongs to the workout it opened in`() {
        assertTrue(SetRepTracker.isSameWorkout("session-1", "session-1"))
        // Free Lift before its first set: logging creates the session.
        assertTrue(SetRepTracker.isSameWorkout(null, "session-1"))
        assertTrue(SetRepTracker.isSameWorkout(null, null))
        // The workout ended (e.g. finished from the companion) or another one started.
        assertFalse(SetRepTracker.isSameWorkout("session-1", null))
        assertFalse(SetRepTracker.isSameWorkout("session-1", "session-2"))
    }

    @Test
    fun `a new set gets a new generation, the same set keeps it`() {
        val tracker = SetRepTracker()
        val start = tracker.generation
        // Lifting, weight off, re-grip and the same key again: still the same set.
        tracker.replay(v1FourReps)
        tracker.replay(listOf(Frame(0, true), Frame(3, true), Frame(0, false)))
        tracker.onSetKey(KEY)
        assertEquals(start, tracker.generation)
        // Logged (here or elsewhere), reset or workout ended: a new set.
        tracker.reset()
        val afterReset = tracker.generation
        assertNotEquals(start, afterReset)
        // User, step or exercise changed: a new set, also when nothing was counted.
        tracker.onSetKey(SetRepTracker.setKeyOf("u-alex", 1, "ex-row"))
        assertNotEquals(afterReset, tracker.generation)
    }

    @Test
    fun `key change mid-set does not carry the board's count into the new set`() {
        val tracker = SetRepTracker()
        tracker.replay(listOf(Frame(0, true), Frame(5, true)))
        assertEquals(0, tracker.onFrame(5, "session-1:1:ex-row"))
        assertEquals(1, tracker.onFrame(6, "session-1:1:ex-row"))
    }

    @Test
    fun `re-grip within a set - the latest engagement's count wins`() {
        val tracker = SetRepTracker()
        tracker.replay(v1FourReps)
        assertEquals(4, tracker.onFrame(0, KEY)) // weight on again, nothing counted yet: keep 4
        assertEquals(4, tracker.onFrame(0, KEY)) // weight off again without reps: still 4
        assertEquals(3, tracker.replay(listOf(Frame(0, true), Frame(2, true), Frame(3, true), Frame(0, false))))
    }

    @Test
    fun `second set without logging is logged as itself, not the max or the sum`() {
        val tracker = SetRepTracker()
        tracker.replay(listOf(Frame(0, true), Frame(8, true), Frame(0, false)))
        assertEquals(5, tracker.replay(listOf(Frame(0, true), Frame(5, true), Frame(0, false))))
    }

    /** Weight on, [reps] counted one by one, weight off (the V1 board zeroes its counter in that frame). */
    private fun SetRepTracker.engagement(reps: Int, target: Int?, lb: Double = 40.0, mode: String = "standard", pct: Int = 0): Int {
        for (r in 0..reps) onFrame(r, KEY, true, target, lb, mode, pct)
        return onFrame(0, KEY, false, target, lb, mode, pct)
    }

    @Test
    fun `a routine set paused before its target goes on from its held count, also twice`() {
        val tracker = SetRepTracker()
        assertEquals(3, tracker.engagement(3, target = 8))
        assertNull(SetRepTracker.autoLogReps(tracker.setReps, 8))
        val firstCount = tracker.countId
        assertEquals(3, tracker.onFrame(0, KEY, true, 8, 40.0, "standard", 0), "nothing counted yet: still 3")
        assertEquals(4, tracker.onFrame(1, KEY, true, 8, 40.0, "standard", 0))
        assertEquals(3, tracker.carriedReps)
        assertNotEquals(firstCount, tracker.countId, "the count is this lift's now: a log takes its load, not the earlier lift's")
        assertEquals(5, tracker.onFrame(2, KEY, true, 8, 40.0, "standard", 0))
        assertEquals(5, tracker.onFrame(0, KEY, false, 8, 40.0, "standard", 0))
        assertEquals(8, tracker.engagement(3, target = 8))
        assertEquals(5, tracker.carriedReps)
        assertEquals(8, SetRepTracker.autoLogReps(tracker.setReps, 8))
        tracker.reset()
        assertEquals(0, tracker.carriedReps)
        assertEquals(2, tracker.engagement(2, target = 8), "the next set starts at 0")
    }

    @Test
    fun `a Free Lift set goes on until it is logged, one pause or two, its correction kept`() {
        val tracker = SetRepTracker()
        val free = Int.MAX_VALUE
        assertEquals(12, tracker.engagement(12, free))
        assertEquals(15, tracker.engagement(3, free))
        assertTrue(tracker.adjust(-1))
        assertEquals(16, tracker.engagement(2, free))
        assertEquals(14, tracker.pausedReps, "the reps held at the last pause, the correction included")
        assertEquals(2, tracker.engagement(2, free, lb = 45.0), "another weight: a set of its own")
        assertEquals(1, tracker.engagement(1, free, lb = 45.0, mode = "chains"), "another mode")
        tracker.reset()
        assertEquals(2, tracker.engagement(2, free, lb = 45.0, mode = "chains"), "logged: the next starts at 0")
    }

    @Test
    fun `a set at its target, or with no target, is replaced by the next engagement`() {
        for (target in listOf<Int?>(5, 4, null)) {
            val tracker = SetRepTracker()
            tracker.engagement(5, target)
            assertEquals(2, tracker.engagement(2, target), "target $target")
            assertEquals(0, tracker.carriedReps)
        }
    }

    @Test
    fun `a paused set does not go on at another weight, mode or modifier`() {
        val others = listOf(Triple(45.0, "eccentric", 20), Triple(40.0, "chains", 20), Triple(40.0, "eccentric", 25))
        for ((lb, mode, pct) in others) {
            val tracker = SetRepTracker()
            tracker.engagement(3, 8, 40.0, "eccentric", 20)
            assertEquals(2, tracker.engagement(2, 8, lb, mode, pct), "$lb $mode $pct")
        }
        // Dialled away and back before the weight goes on again: the same load, so it goes on.
        val tracker = SetRepTracker()
        tracker.engagement(3, 8)
        tracker.onFrame(0, KEY, false, 8, 50.0, "standard", 0)
        assertEquals(5, tracker.engagement(2, 8))
    }

    @Test
    fun `a board that restarts its count with the weight on replaces the held count`() {
        val tracker = SetRepTracker()
        for (r in listOf(0, 1, 2, 3, 0, 1)) tracker.onFrame(r, KEY, true, 8, 40.0, "standard", 0)
        assertEquals(1, tracker.setReps)
    }

    @Test
    fun `a board that keeps its count at weight off and shows no 0 between still starts a new engagement`() {
        val tracker = SetRepTracker()
        fun frame(reps: Int, on: Boolean, lb: Double = 40.0) = tracker.onFrame(reps, KEY, on, 8, lb, "standard", 0)
        frame(3, true)
        frame(3, false)
        assertEquals(4, frame(1, true), "the paused set goes on")
        frame(3, true)
        frame(3, false)
        assertEquals(1, frame(1, true, lb = 50.0), "another weight: a set of its own")
        assertEquals(0, tracker.carriedReps)
    }

    @Test
    fun `a late frame with the weight off never adds its reps to the held count`() {
        val tracker = SetRepTracker()
        tracker.engagement(5, 8)
        repeat(3) {
            assertEquals(5, tracker.onFrame(5, KEY, false, 8, 40.0, "standard", 0))
            assertEquals(5, tracker.onFrame(0, KEY, false, 8, 40.0, "standard", 0))
        }
        assertEquals(7, tracker.engagement(2, 8), "the set still goes on once the weight is on")
        // Nor does it drop the reps from before the pause.
        assertEquals(7, tracker.onFrame(2, KEY, false, 8, 40.0, "standard", 0))
        assertEquals(5, tracker.carriedReps)
        assertEquals(8, tracker.engagement(1, 8))
    }

    @Test
    fun `a correction goes on with the paused set, and a set taken back to 0 starts again`() {
        val tracker = SetRepTracker()
        tracker.engagement(3, 8)
        assertTrue(tracker.adjust(+1))
        assertEquals(6, tracker.engagement(2, 8))
        assertEquals(1, tracker.adjustment)
        assertEquals(3, tracker.carriedReps)
        assertEquals(4, tracker.pausedReps, "the reps held at the pause, the correction included")

        val byHand = SetRepTracker()
        byHand.engagement(0, 8)
        assertTrue(byHand.adjust(+2))
        byHand.onFrame(0, KEY, false, 8, 40.0, "standard", 0)
        assertEquals(5, byHand.engagement(3, 8), "a count made by hand goes on too")

        val emptied = SetRepTracker()
        emptied.engagement(2, 8)
        repeat(2) { assertTrue(emptied.adjust(-1)) }
        assertEquals(3, emptied.engagement(3, 8))
        assertEquals(0, emptied.adjustment)
    }

    @Test
    fun `a held count replaced at another load is reported once, with its correction`() {
        val tracker = SetRepTracker()
        fun frame(reps: Int, on: Boolean, lb: Double = 15.0, mode: String = "standard", pct: Int = 0, below: Int? = Int.MAX_VALUE) {
            tracker.onFrame(reps, KEY, on, below, lb, mode, pct)
        }
        frame(3, true)
        frame(0, false)
        assertTrue(tracker.adjust(+1))
        val countId = tracker.countId
        frame(0, true, lb = 16.0)
        assertNull(tracker.replaced, "no rep yet at the new load")
        frame(1, true, lb = 16.0)
        assertEquals(SetRepTracker.Replaced(4, countId, tracker.generation), tracker.replaced)
        assertEquals(1, tracker.setReps)
        frame(2, true, lb = 16.0)
        assertNull(tracker.replaced)

        for ((mode, pct) in listOf("eccentric" to 0, "standard" to 10)) {
            tracker.reset()
            frame(0, false)
            frame(3, true)
            frame(0, false)
            frame(1, true, mode = mode, pct = pct)
            assertEquals(3, tracker.replaced?.reps, "$mode $pct")
        }
        // A one-side move and a routine step past its target never go on: only another load is reported.
        for (below in listOf(null, 2)) {
            tracker.reset()
            frame(0, false)
            frame(3, true, below = below)
            frame(0, false, below = below)
            frame(1, true, below = below)
            assertNull(tracker.replaced, "same load, below $below")
            frame(0, false, below = below)
            frame(1, true, lb = 16.0, below = below)
            assertEquals(1, tracker.replaced?.reps, "other load, below $below")
        }
    }

    @Test
    fun `a count already logged, taken back to 0 or reset is not reported as replaced`() {
        val logged = SetRepTracker()
        logged.engagement(3, 8)
        logged.noteLogged()
        logged.onFrame(1, KEY, true, 8, 50.0, "standard", 0)
        assertNull(logged.replaced)

        val emptied = SetRepTracker()
        emptied.engagement(2, 8)
        repeat(2) { assertTrue(emptied.adjust(-1)) }
        emptied.onFrame(1, KEY, true, 8, 50.0, "standard", 0)
        assertNull(emptied.replaced)

        val other = SetRepTracker()
        other.engagement(3, 8)
        other.onFrame(1, "other", true, 8, 50.0, "standard", 0)
        assertNull(other.replaced)
    }

    @Test
    fun `a count logged while its set goes on is never added to`() {
        val tracker = SetRepTracker()
        tracker.engagement(3, 8)
        tracker.noteLogged()
        assertEquals(2, tracker.engagement(2, 8))
        assertEquals(4, tracker.engagement(2, 8), "the count that replaced it is a set of its own again")
    }

    @Test
    fun `a paused set never goes on for another lifter, step or exercise`() {
        val tracker = SetRepTracker()
        tracker.engagement(3, 8)
        tracker.onFrame(0, "other", true, 8, 40.0, "standard", 0)
        assertEquals(1, tracker.onFrame(1, "other", true, 8, 40.0, "standard", 0))
    }

    @Test
    fun `a board that keeps the count at weight off works the same`() {
        val tracker = SetRepTracker()
        assertEquals(4, tracker.replay(listOf(Frame(0, true), Frame(4, true), Frame(4, false))))
    }

    @Test
    fun `negative board counts are treated as 0`() {
        val tracker = SetRepTracker()
        assertEquals(0, tracker.onFrame(-1, KEY))
    }

    @Test
    fun `explicit rep counts are unaffected`() {
        val tracker = SetRepTracker()
        tracker.replay(v1FourReps)
        assertEquals(Decision.Log(12), SetRepsPolicy.decide(12, tracker.setReps, 10))
    }

    private companion object {
        const val KEY = "session-1:0:ex-bench"
    }

    @Test
    fun `a rep seen in the cables shows 1 until the board counts, which replaces it`() {
        val t = SetRepTracker()
        assertEquals(1, t.onFrame(0, "k", firstRep = true))
        assertEquals(1, t.onFrame(0, "k"))
        assertEquals(1, t.onFrame(1, "k"))
        assertTrue(t.boardConfirmedProvisional)
        assertEquals(2, t.onFrame(2, "k"))

        val jumped = SetRepTracker()
        jumped.onFrame(0, "k", firstRep = true)
        assertEquals(2, jumped.onFrame(2, "k"))
        assertFalse(jumped.boardConfirmedProvisional)
    }

    @Test
    fun `it is held at weight off and a paused set goes on from it`() {
        val t = SetRepTracker()
        t.onFrame(0, "k", true, Int.MAX_VALUE, 30.0, firstRep = true)
        assertEquals(1, t.onFrame(0, "k", false, Int.MAX_VALUE, 30.0))
        assertEquals(2, t.onFrame(0, "k", true, Int.MAX_VALUE, 30.0, firstRep = true))
        assertEquals(3, t.onFrame(2, "k", true, Int.MAX_VALUE, 30.0))
    }

    @Test
    fun `it never takes the place of a held count, the board's count does`() {
        val t = SetRepTracker()
        t.onFrame(5, "k", true, null, 30.0)
        t.onFrame(0, "k", false, null, 30.0)
        assertEquals(5, t.onFrame(0, "k", true, null, 45.0, firstRep = true))
        assertFalse(t.provisionalRep)
        assertEquals(2, t.onFrame(2, "k", true, null, 45.0))
    }

    private fun freeLift(t: SetRepTracker, board: Int, lb: Double, on: Boolean = true, firstRep: Boolean = false) =
        t.onFrame(board, "k", on, Int.MAX_VALUE, lb, firstRep = firstRep)

    @Test
    fun `in Free Lift it replaces a held count at another load, which is handed over to be saved`() {
        val t = SetRepTracker()
        freeLift(t, 3, 15.0)
        freeLift(t, 0, 15.0, on = false)
        val heldId = t.countId
        assertEquals(1, freeLift(t, 0, 16.0, firstRep = true))
        assertEquals(SetRepTracker.Replaced(3, heldId, t.generation), t.replaced)
        assertEquals(1, freeLift(t, 0, 16.0))
        assertNull(t.replaced, "handed over once")
        assertEquals(1, freeLift(t, 0, 16.0, on = false), "one rep at the new weight is kept")
        // The board's own count takes over without a second hand-over
        val b = SetRepTracker()
        freeLift(b, 3, 15.0)
        freeLift(b, 0, 15.0, on = false)
        freeLift(b, 0, 16.0, firstRep = true)
        assertEquals(2, freeLift(b, 2, 16.0))
        assertNull(b.replaced)
    }

    @Test
    fun `a minus one on it never brings back the reps that were handed over`() {
        val t = SetRepTracker()
        freeLift(t, 3, 15.0)
        freeLift(t, 0, 15.0, on = false)
        val heldId = t.countId
        freeLift(t, 0, 16.0, firstRep = true)
        assertTrue(t.adjust(-1))
        assertEquals(0, t.setReps)
        assertNotEquals(heldId, t.countId)
        assertEquals(0, freeLift(t, 0, 16.0))
        assertEquals(2, freeLift(t, 2, 16.0))
        assertNull(t.replaced)
    }

    @Test
    fun `reps held by hand alone, or already logged, aren't replaced by it`() {
        val byHand = SetRepTracker()
        freeLift(byHand, 0, 15.0)
        byHand.adjust(3)
        freeLift(byHand, 0, 15.0, on = false)
        assertEquals(3, freeLift(byHand, 0, 16.0, firstRep = true))
        val logged = SetRepTracker()
        freeLift(logged, 3, 15.0)
        freeLift(logged, 0, 15.0, on = false)
        logged.noteLogged()
        assertEquals(3, freeLift(logged, 0, 16.0, firstRep = true))
        assertNull(logged.replaced)
    }

    @Test
    fun `corrections apply to it and stay when the board takes over`() {
        val t = SetRepTracker()
        t.onFrame(0, "k", firstRep = true)
        assertTrue(t.adjust(1))
        assertEquals(2, t.setReps)
        assertEquals(3, t.onFrame(2, "k"))
    }

    @Test
    fun `after a log with the weight on the board's next count does not repeat it`() {
        for ((board, left) in listOf(2 to 1, 1 to 0)) {
            val t = SetRepTracker()
            t.onFrame(0, "k", firstRep = true)
            t.reset()
            assertEquals(0, t.onFrame(0, "k"))
            assertEquals(left, t.onFrame(board, "k"), "board $board")
            assertEquals(2, t.onFrame(3, "k"))
        }
        // Not once the weight has been off: the board starts again from nothing
        val t = SetRepTracker()
        t.onFrame(0, "k", firstRep = true)
        t.reset()
        t.onFrame(0, "k", false)
        assertEquals(2, t.onFrame(2, "k"))
    }

    @Test
    fun `a minus one on the rep seen in the cables takes that rep back, not one of the board's`() {
        val t = SetRepTracker()
        t.onFrame(0, "k", firstRep = true)
        assertTrue(t.adjust(-1))
        assertEquals(0, t.onFrame(0, "k"))
        assertEquals(0, t.adjustment)
        assertEquals(2, t.onFrame(2, "k"))
    }

    @Test
    fun `the buttons keep working after it is taken back`() {
        val t = SetRepTracker()
        t.onFrame(0, "k", firstRep = true)
        t.adjust(-1)
        assertFalse(t.adjust(-1))
        assertTrue(t.adjust(1))
        assertEquals(1, t.onFrame(0, "k"))
        assertTrue(t.adjust(-1))
        assertEquals(2, t.onFrame(2, "k"))
    }

    @Test
    fun `a plus one on top of it comes off first`() {
        val t = SetRepTracker()
        t.onFrame(0, "k", firstRep = true)
        t.adjust(1)
        t.adjust(-1)
        assertEquals(1, t.setReps)
        assertTrue(t.provisionalRep)
        t.adjust(-1)
        assertEquals(0, t.setReps)
        assertEquals(2, t.onFrame(2, "k"))
    }

    @Test
    fun `a paused set goes on from its held count after it is taken back`() {
        for (correction in listOf(0, -1, 1)) {
            val t = SetRepTracker()
            fun frame(board: Int, on: Boolean = true, firstRep: Boolean = false) =
                t.onFrame(board, "k", on, Int.MAX_VALUE, 30.0, firstRep = firstRep)
            frame(3)
            frame(0, on = false)
            if (correction != 0) t.adjust(correction)
            val held = 3 + correction
            assertEquals(held + 1, frame(0, firstRep = true))
            t.adjust(-1)
            assertEquals(held, frame(0))
            assertEquals(held + 2, frame(2), "correction $correction")
        }
    }

    @Test
    fun `a board count in the frame that reads off does not repeat a logged rep`() {
        for ((board, left) in listOf(2 to 1, 1 to 0)) {
            val t = SetRepTracker()
            t.onFrame(0, "k", firstRep = true)
            t.reset()
            t.onFrame(0, "k")
            assertEquals(left, t.onFrame(board, "k", false), "board $board")
        }
        val t = SetRepTracker()
        t.onFrame(0, "k", firstRep = true)
        assertEquals(1, t.onFrame(1, "k", false))
        assertTrue(t.boardConfirmedProvisional)
        assertFalse(t.provisionalRep)
    }

    @Test
    fun `a rep seen in the cables adds to reps added by hand, it never replaces them`() {
        val t = SetRepTracker()
        repeat(5) { t.adjust(1) }
        // Tapped with the weight off: held, so the board has to count first
        t.onFrame(0, "k", false)
        assertEquals(5, t.onFrame(0, "k", firstRep = true))
        // Tapped under load
        val loaded = SetRepTracker()
        loaded.onFrame(0, "k")
        repeat(5) { loaded.adjust(1) }
        assertEquals(6, loaded.onFrame(0, "k", firstRep = true))
        assertEquals(5, loaded.adjustment)
    }

    @Test
    fun `taking back the rep seen in the cables keeps the held lighter reps`() {
        val t = SetRepTracker()
        val lighter = AssistedRepTracker()
        var ms = 0L
        fun frame(board: Int, on: Boolean = true, assisted: Boolean = false, firstRep: Boolean = false) {
            ms += 1_000
            t.onFrame(board, "k", on, Int.MAX_VALUE, 30.0, "burnout", 0, firstRep)
            lighter.onFrame(
                on, false, 30.0, "burnout", if (assisted) 20.0 else 30.0, 0.0,
                t.countedReps, t.generation, t.countId, ms, t.carriedReps
            )
        }
        // Three reps, the last two lighter, then a pause
        for (board in listOf(0, 0, 1)) frame(board)
        repeat(3) { frame(1, assisted = true) }
        frame(2, assisted = true)
        repeat(3) { frame(2, assisted = true) }
        frame(3, assisted = true)
        frame(0, on = false)
        assertEquals(2, lighter.lighterRepsFor(t.generation))
        frame(0)
        frame(0, firstRep = true)
        assertTrue(t.adjust(-1))
        frame(0)
        assertEquals(3, t.setReps)
        assertEquals(2, lighter.lighterRepsFor(t.generation))
        // The board's count goes on from the held one
        frame(2)
        assertEquals(5, t.setReps)
        assertEquals(2, lighter.lighterRepsFor(t.generation))
    }

    @Test
    fun `taking back a lighter rep seen in the cables takes its lightness back too`() {
        for (heldLighter in listOf(0, 2)) {
            val t = SetRepTracker()
            val lighter = AssistedRepTracker()
            var ms = 0L
            fun frame(board: Int, on: Boolean = true, assisted: Boolean = false, firstRep: Boolean = false) {
                ms += 1_000
                t.onFrame(board, "k", on, Int.MAX_VALUE, 30.0, "burnout", 0, firstRep)
                lighter.onFrame(
                    on, false, 30.0, "burnout", if (assisted) 20.0 else 30.0, 0.0,
                    t.countedReps, t.generation, t.countId, ms, t.carriedReps
                )
            }
            // Three reps, the last [heldLighter] lighter, then a pause
            for (rep in 1..3) {
                val assisted = rep > 3 - heldLighter
                repeat(3) { frame(rep - 1, assisted = assisted) }
                frame(rep, assisted = assisted)
            }
            frame(0, on = false)
            val volume = lighter.lighterVolumeLbFor(t.generation)
            val assist = lighter.lighterAssist
            assertEquals(heldLighter, lighter.lighterRepsFor(t.generation))
            // The weight drops during the rep the cables show, and that rep is taken back
            frame(0)
            repeat(3) { frame(0, assisted = true) }
            frame(0, assisted = true, firstRep = true)
            assertEquals(heldLighter + 1, lighter.lighterRepsFor(t.generation))
            assertTrue(t.adjust(-1))
            lighter.trimTo(t.generation, t.setReps)
            frame(0)
            assertEquals(3, t.setReps)
            assertEquals(heldLighter, lighter.lighterRepsFor(t.generation))
            assertEquals(volume, lighter.lighterVolumeLbFor(t.generation), 1e-9)
            assertEquals(assist, lighter.lighterAssist)
        }
    }
}
