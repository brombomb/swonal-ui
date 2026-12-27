package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class SetTimingTest {
    private val tracker = SetTimingTracker()
    private var generation = 1L
    private var count = 1L

    private fun at(sec: Double, on: Boolean, reps: Int = 0) =
        tracker.onFrame(on, reps, generation, count, (sec * 1000).toLong())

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
    fun `stored timing reads back, junk does not`() {
        val t = SetTiming(workSec = 32.0, breakSec = 48.5, plannedBreakSec = 45, breakKind = SetTiming.REST)
        assertEquals(t, SetTiming.parse(t.toJson()))
        assertNull(SetTiming.parse("nope"))
        assertNull(SetTiming.parse(null))
    }
}
