package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class SetTimingTest {
    private val tracker = SetTimingTracker()
    private var generation = 1L
    private var count = 1L

    private fun at(sec: Double, on: Boolean, reps: Int = 0) =
        tracker.onFrame(on, reps, generation, count, 30.0, (sec * 1000).toLong())

    private fun take(sec: Double) = tracker.take(generation, count, (sec * 1000).toLong())

    private fun firstSet() {
        at(0.0, on = false)
        at(10.0, on = true)
        at(13.0, on = true, reps = 1)
        at(40.0, on = true, reps = 10)
        at(42.0, on = false, reps = 10)
    }

    @Test
    fun `a set's work, reps and the break before the next one`() {
        firstSet()
        assertEquals(SetTiming(workSec = 32.0, repsSec = 27.0), take(43.0))
        generation++
        at(43.0, on = false)
        // Trying the weight in the break is still the break
        at(60.0, on = true)
        at(62.0, on = false)
        at(90.0, on = true)
        at(93.0, on = true, reps = 1)
        at(100.0, on = false, reps = 1)
        assertEquals(48.0, take(100.0)?.breakSec)
    }

    /** The real rep counter gives each engagement's first rep a new count. */
    @Test
    fun `work starts as the weight comes on, not at the first rep`() {
        val reps = SetRepTracker()
        fun frame(sec: Int, on: Boolean, board: Int) {
            reps.onFrame(board, "set", on)
            tracker.onFrame(on, reps.countedReps, reps.generation, reps.countId, 30.0, sec * 1000L)
        }
        fun taken(sec: Int) = tracker.take(reps.generation, reps.countId, sec * 1000L)
        frame(0, false, 0)
        frame(10, true, 0)
        frame(13, true, 1)
        frame(40, true, 10)
        frame(42, false, 0)
        assertEquals(SetTiming(workSec = 32.0, repsSec = 27.0), taken(43))
        reps.reset()
        frame(43, false, 0)
        frame(90, true, 0)
        frame(94, true, 1)
        frame(100, false, 0)
        assertEquals(SetTiming(workSec = 10.0, repsSec = 0.0, breakSec = 48.0), taken(100))
    }

    /** 3 reps, a pause, 5 more: one set of 8, as [SetRepTracker] counts it. */
    @Test
    fun `a paused set that goes on is timed as one set`() {
        val reps = SetRepTracker()
        fun frame(sec: Int, on: Boolean, board: Int, lb: Double = 40.0) {
            reps.onFrame(board, "set", on, continueBelow = 12, targetLb = lb)
            tracker.onFrame(on, reps.countedReps, reps.generation, reps.countId, lb, sec * 1000L, reps.carriedReps)
        }
        fun taken(sec: Int) = tracker.take(reps.generation, reps.countId, sec * 1000L)
        frame(0, false, 0)
        frame(10, true, 0)
        frame(13, true, 1)
        frame(20, true, 3)
        frame(22, false, 0)
        val held = reps.countId
        // Trying the weight in the pause is still the pause
        frame(30, true, 0)
        frame(32, false, 0)
        frame(42, true, 0)
        frame(45, true, 1)
        frame(55, true, 5)
        frame(57, false, 0)
        assertEquals(8, reps.setReps)
        assertEquals(SetTiming(workSec = 27.0, pausedSec = 20.0, repsSec = 42.0), taken(58))
        // The held reps were being logged from the web all along: only the rest is this set's
        tracker.logged(held, 58_000L)
        val rest = SetTiming(workSec = 15.0, repsSec = 10.0, breakSec = 20.0)
        assertEquals(rest, taken(58))
        tracker.logged(held, 59_000L)
        assertEquals(rest, taken(59))
        reps.reset()
        frame(58, false, 0)
        frame(100, true, 0)
        frame(103, true, 1)
        assertEquals(43.0, taken(104)?.breakSec)
    }

    @Test
    fun `a paused set that goes on with a rep in the frame the weight comes on keeps only its own time`() {
        val reps = SetRepTracker()
        fun frame(sec: Int, on: Boolean, board: Int) {
            reps.onFrame(board, "set", on, continueBelow = 12, targetLb = 40.0)
            tracker.onFrame(on, reps.countedReps, reps.generation, reps.countId, 30.0, sec * 1000L, reps.carriedReps)
        }
        frame(0, false, 0)
        frame(10, true, 0)
        frame(20, true, 3)
        frame(22, false, 0)
        val held = reps.countId
        frame(42, true, 1)
        frame(55, true, 5)
        frame(57, false, 0)
        assertEquals(8, reps.setReps)
        tracker.logged(held, 58_000L)
        assertEquals(SetTiming(workSec = 15.0, repsSec = 13.0, breakSec = 20.0), tracker.take(reps.generation, reps.countId, 58_000L))
    }

    @Test
    fun `reps at another weight after a pause are a set of their own`() {
        val reps = SetRepTracker()
        fun frame(sec: Int, on: Boolean, board: Int, lb: Double) {
            reps.onFrame(board, "set", on, continueBelow = 12, targetLb = lb)
            tracker.onFrame(on, reps.countedReps, reps.generation, reps.countId, lb, sec * 1000L, reps.carriedReps)
        }
        frame(0, false, 0, 40.0)
        frame(10, true, 0, 40.0)
        frame(20, true, 3, 40.0)
        frame(22, false, 0, 40.0)
        frame(42, true, 0, 50.0)
        frame(45, true, 1, 50.0)
        frame(57, false, 0, 50.0)
        assertEquals(1, reps.setReps)
        assertEquals(SetTiming(workSec = 15.0, repsSec = 0.0), tracker.take(reps.generation, reps.countId, 58_000L))
    }

    @Test
    fun `reps are kept with the weight they were counted at, across a pause and with the weight on`() {
        val reps = SetRepTracker()
        fun frame(sec: Int, on: Boolean, board: Int, lb: Double) {
            reps.onFrame(board, "set", on, continueBelow = 12, targetLb = lb, anyWeight = true)
            tracker.onFrame(on, reps.countedReps, reps.generation, reps.countId, lb, sec * 1000L, reps.carriedReps)
        }
        frame(0, false, 0, 30.0)
        frame(10, true, 0, 30.0)
        for (r in 1..4) frame(10 + r, true, r, 30.0)
        frame(20, false, 0, 30.0)
        assertNull(tracker.take(reps.generation, reps.countId, 21_000L)?.parts, "one weight so far")
        frame(30, true, 0, 35.0)
        for (r in 1..3) frame(30 + r, true, r, 35.0)
        frame(34, true, 4, 40.0)
        frame(40, false, 0, 40.0)
        assertEquals(8, reps.setReps)
        val timing = tracker.take(reps.generation, reps.countId, 41_000L)
        assertEquals(listOf(SetTiming.Part(30.0, 4), SetTiming.Part(35.0, 3), SetTiming.Part(40.0, 1)), timing?.parts)
        assertEquals(10.0, timing?.pausedSec)
        assertEquals(timing, SetTiming.parse(timing?.toJson()))
        reps.reset()
        frame(50, true, 1, 40.0)
        assertNull(tracker.take(reps.generation, reps.countId, 51_000L)?.parts, "the next set starts over")
    }

    @Test
    fun `reps another client logged are not among the parts of the count that went on`() {
        val reps = SetRepTracker()
        fun frame(sec: Int, on: Boolean, board: Int, lb: Double) {
            reps.onFrame(board, "set", on, continueBelow = 12, targetLb = lb, anyWeight = true)
            tracker.onFrame(on, reps.countedReps, reps.generation, reps.countId, lb, sec * 1000L, reps.carriedReps)
        }
        frame(0, false, 0, 30.0)
        for (r in 0..4) frame(10 + r, true, r, 30.0)
        frame(20, false, 0, 30.0)
        val logged = reps.countId
        for (r in 0..2) frame(30 + r, true, r, 35.0)
        tracker.logged(logged, 33_000L)
        assertNull(tracker.take(reps.generation, reps.countId, 34_000L)?.parts, "only the reps at 35 are left")
    }

    @Test
    fun `a set at two weights is saved at the lightest, with the volume really lifted`() {
        val parts = listOf(SetTiming.Part(30.0, 4), SetTiming.Part(35.0, 8))
        MixedWeightSet.of(parts, 12)!!.let {
            assertEquals(listOf(30.0, 400.0, 4.0), listOf(it.weightLb, it.volumeLb, it.earlierReps.toDouble()))
        }
        // A rep taken away or added by hand: at the weight the set ended at
        assertEquals(365.0, MixedWeightSet.of(parts, 11)!!.volumeLb)
        assertEquals(435.0, MixedWeightSet.of(parts, 13)!!.volumeLb)
        MixedWeightSet.of(parts, 4)!!.let {
            assertEquals(listOf(30.0, 120.0), listOf(it.weightLb, it.volumeLb), "4 at 30, never 4 at 35")
            assertNull(it.storedParts)
        }
        assertEquals(parts, MixedWeightSet.of(parts, 12)!!.storedParts)
        assertNull(MixedWeightSet.of(parts, 0))
        assertNull(MixedWeightSet.of(null, 12))
        assertNull(MixedWeightSet.of(listOf(SetTiming.Part(30.0, 4)), 4))
        assertEquals(30.0, MixedWeightSet.of(listOf(SetTiming.Part(35.0, 8), SetTiming.Part(30.0, 4)), 12)!!.weightLb)
    }

    @Test
    fun `parts out of range make the timing unreadable`() {
        assertNull(SetTiming.parse("""{"workSec":3,"parts":[{"weightLb":-1.0,"reps":4}]}"""))
        assertNull(SetTiming.parse("""{"workSec":3,"parts":[{"weightLb":30.0,"reps":501}]}"""))
        assertEquals(2, SetTiming.parse("""{"parts":[{"weightLb":30.0,"reps":4},{"weightLb":35.0,"reps":8}]}""")?.parts?.size)
    }

    @Test
    fun `a log that runs after the next count started keeps its own time`() {
        firstSet()
        val logged = count++
        at(50.0, on = true, reps = 0)
        at(52.0, on = true, reps = 1)
        assertEquals(32.0, tracker.take(generation, logged, 53_000L)?.workSec)
        assertEquals(3.0, take(53.0)?.workSec)
        assertNull(tracker.take(generation, logged - 1, 53_000L))
    }

    @Test
    fun `a count started over with the weight on is timed from there`() {
        at(0.0, on = false)
        at(10.0, on = true)
        at(20.0, on = true, reps = 3)
        count++
        at(30.0, on = true)
        at(33.0, on = true, reps = 1)
        at(40.0, on = false, reps = 1)
        assertEquals(10.0, take(41.0)?.workSec)
    }

    @Test
    fun `only what reads as timing is kept`() {
        assertEquals(SetTiming(workSec = 90_000.0), SetTiming.parse("""{"workSec":90000}"""))
        assertNull(SetTiming.parse("""{"workSec":-1}"""))
        assertNull(SetTiming.parse("""{"plannedBreakSec":-1}"""))
        assertNull(SetTiming.parse("""{"workSec":3,"breakKind":"other"}"""))
    }

    @Test
    fun `the break after a set off the Tonal starts when that was logged`() {
        firstSet()
        generation++
        at(43.0, on = false)
        tracker.setDoneOffTonal(100_000)
        generation++
        at(101.0, on = false)
        at(120.0, on = true)
        at(123.0, on = true, reps = 1)
        at(130.0, on = false, reps = 1)
        assertEquals(20.0, take(130.0)?.breakSec)
    }

    @Test
    fun `a pause in the set is not work`() {
        at(0.0, on = true)
        at(3.0, on = true, reps = 1)
        at(12.0, on = true, reps = 4)
        at(14.0, on = false, reps = 4)
        at(24.0, on = true, reps = 4)
        at(27.0, on = true, reps = 5)
        at(48.0, on = true, reps = 12)
        at(50.0, on = false, reps = 12)
        val t = take(51.0)!!
        assertEquals(40.0, t.workSec)
        assertEquals(10.0, t.pausedSec)
    }

    @Test
    fun `a set logged with the weight on ends when it goes off`() {
        at(0.0, on = true)
        at(3.0, on = true, reps = 1)
        at(20.0, on = true, reps = 8)
        assertEquals(21.0, take(21.0)?.workSec)
        generation++
        at(21.0, on = true)
        at(25.0, on = false)
        at(55.0, on = true)
        at(58.0, on = true, reps = 1)
        assertEquals(30.0, take(60.0)?.breakSec)
    }

    @Test
    fun `a count started over with the weight on keeps the time of the one before`() {
        at(0.0, on = true)
        at(3.0, on = true, reps = 1)
        at(20.0, on = true, reps = 8)
        count++
        at(21.0, on = true, reps = 1)
        assertEquals(21.0, tracker.take(generation, count - 1, 22_000L)?.workSec)
    }

    @Test
    fun `nothing lifted, another set or a new workout is not measured`() {
        at(0.0, on = true)
        at(5.0, on = false)
        assertNull(take(6.0))
        firstSet()
        assertNull(tracker.take(generation + 1, count, 50_000L))
        generation++
        at(50.0, on = false)
        tracker.startWorkout()
        at(100.0, on = true)
        at(103.0, on = true, reps = 1)
        assertNull(take(104.0)?.breakSec)
    }

    @Test
    fun `a set logged elsewhere with its reps still held ends there`() {
        firstSet()
        tracker.logged(count, 43_000L)
        assertNull(take(44.0))
        at(60.0, on = true, reps = 10)
        count++
        at(63.0, on = true, reps = 1)
        tracker.logged(count, 65_000L) // with the weight still on
        at(70.0, on = false, reps = 1)
        at(90.0, on = true, reps = 1)
        count++
        at(92.0, on = true, reps = 1)
        at(93.0, on = true, reps = 2)
        at(99.0, on = false, reps = 2)
        val t = take(99.0)
        assertEquals(9.0, t?.workSec)
        assertEquals(20.0, t?.breakSec)
    }

    @Test
    fun `a set logged elsewhere after the next lift started is where that one's break starts`() {
        firstSet()
        val logged = count++
        at(60.0, on = true)
        at(63.0, on = true, reps = 1)
        tracker.logged(logged, 64_000L)
        at(70.0, on = false, reps = 1)
        assertEquals(SetTiming(workSec = 10.0, repsSec = 0.0, breakSec = 18.0), take(71.0))
    }

    @Test
    fun `a new workout while a set logged elsewhere saves has no break before it`() {
        firstSet()
        val logged = count++
        at(60.0, on = true)
        at(63.0, on = true, reps = 1)
        tracker.startWorkout()
        tracker.logged(logged, 64_000L)
        at(70.0, on = false, reps = 1)
        at(90.0, on = true, reps = 1)
        at(92.0, on = true, reps = 2)
        assertNull(take(93.0)?.breakSec)
    }

    @Test
    fun `another workout started while a set logged elsewhere saves has no break from it`() {
        firstSet()
        val logged = count
        tracker.forgetBreak()
        tracker.logged(logged, 50_000L, sameWorkout = false) // saved before the next lift
        count++
        at(60.0, on = true)
        at(63.0, on = true, reps = 1)
        assertNull(take(64.0)?.breakSec)
        at(70.0, on = false, reps = 1)
        val late = count++
        tracker.forgetBreak()
        at(90.0, on = true)
        at(92.0, on = true, reps = 1)
        tracker.logged(late, 93_000L, sameWorkout = false) // saved after it began
        assertNull(take(94.0)?.breakSec)
    }

    @Test
    fun `stored timing reads back, junk does not`() {
        val t = SetTiming(workSec = 32.0, breakSec = 48.5, plannedBreakSec = 45, breakKind = SetTiming.REST)
        assertEquals(t, SetTiming.parse(t.toJson()))
        assertNull(SetTiming.parse("nope"))
        assertNull(SetTiming.parse(null))
    }
}
