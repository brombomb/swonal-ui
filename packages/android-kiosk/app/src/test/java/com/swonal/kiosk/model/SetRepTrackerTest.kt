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
}
