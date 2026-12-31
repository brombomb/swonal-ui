package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.PI
import kotlin.math.cos

class RepMotionTest {
    private val tracker = SetTimingTracker()
    private var ms = 0L
    private var reps = 0
    private var left = 10.0
    private var right = 10.0
    private var countId = 1L
    private var generation = 1L

    private fun frame(on: Boolean = true) {
        // Positions come in tenths, 30 times a second
        tracker.onFrame(on, reps, generation, countId, ms, 0, 40.0, Math.round(left * 10) / 10.0, Math.round(right * 10) / 10.0)
        ms += 33
    }

    private fun hold(sec: Double) = repeat((sec * 30).toInt()) { frame() }

    private fun move(sec: Double, l: Double, r: Double) {
        val n = (sec * 30).toInt()
        val l0 = left
        val r0 = right
        for (i in 1..n) {
            val part = (1 - cos(PI * i / n)) / 2
            left = l0 + l * part
            right = r0 + r * part
            frame()
        }
    }

    private fun start() {
        frame(on = false)
        hold(0.5)
    }

    private fun rows() = tracker.take(1, 1, ms)?.reps.orEmpty()

    @Test
    fun `each rep has its own times, range and speed, and tiring shows in them`() {
        start()
        listOf(1.0 to 60.0, 1.2 to 60.0, 2.0 to 50.0).forEach { (sec, cm) ->
            move(sec, cm, cm - 5)
            hold(0.5)
            move(1.5, -cm, -(cm - 5))
            reps++
            hold(0.3)
        }
        frame(on = false)
        val r = rows()
        assertEquals(listOf(1, 2, 3), r.map { it.rep })
        assertEquals(listOf(60.0, 60.0, 50.0), r.map { it.leftRange })
        assertEquals(listOf(55.0, 55.0, 45.0), r.map { it.rightRange })
        assertEquals(1.0, r[0].lift, 0.25)
        assertEquals(2.0, r[2].lift, 0.35)
        r.forEach { assertEquals(1.5, it.lower!!, 0.35) }
        r.forEach { assertEquals(0.5, it.top!!, 0.35) }
        // Half as fast, seen in the peak: pi / 2 times the average of such a pull
        assertEquals(94.0, r[0].leftPeak, 6.0)
        assertEquals(39.0, r[2].leftPeak, 4.0)
        assertTrue(r[1].at > r[0].at + 2.5)
    }

    @Test
    fun `a pull fastest at its start has that speed`() {
        start()
        move(0.12, 20.0, 20.0)
        move(2.0, 20.0, 20.0)
        reps = 1
        move(1.0, -40.0, -40.0)
        frame(on = false)
        assertTrue(rows().single().leftPeak > 60, "${rows()}")
    }

    @Test
    fun `the count can come at the top, at the bottom, or two at once`() {
        start()
        move(1.0, 40.0, 40.0)
        move(1.0, -40.0, -40.0)
        move(1.0, 45.0, 45.0)
        reps = 2
        move(1.0, -45.0, -45.0)
        move(1.0, 50.0, 50.0)
        move(1.0, -50.0, -50.0)
        // The next pull has just begun as the board counts the one before
        move(0.3, 6.0, 6.0)
        reps = 3
        move(0.7, 44.0, 44.0)
        assertEquals(listOf(40.0, 45.0, 50.0), rows().map { it.leftRange })
        assertEquals(listOf(1, 2, 3), rows().map { it.rep })
    }

    @Test
    fun `a squat's way down belongs to the lift after it`() {
        left = 100.0
        right = 100.0
        start()
        repeat(3) { i ->
            move(2.0 + i, -60.0, -60.0)
            move(1.0, 60.0, 60.0)
            reps++
            hold(0.4)
        }
        val r = rows()
        assertEquals(3, r.size)
        r.forEachIndexed { i, row -> assertEquals(2.0 + i, row.lower!!, 0.5) }
    }

    @Test
    fun `small calf raises count after standing up with the weight, and swaying isn't a rep`() {
        start()
        move(1.5, 50.0, 50.0)
        hold(0.5)
        repeat(4) {
            move(0.6, -7.0, -7.0)
            move(0.6, 7.0, 7.0)
            move(0.3, -1.6, -1.6)
            move(0.3, 1.6, 1.6)
            reps++
        }
        frame()
        val r = rows()
        assertEquals(4, r.size)
        r.forEach { assertEquals(7.0, it.leftRange, 0.3) }
    }

    @Test
    fun `a rep that sticks halfway is one rep`() {
        start()
        repeat(2) {
            move(0.8, 30.0, 30.0)
            move(0.4, -2.0, -2.0)
            move(0.8, 32.0, 32.0)
            reps++
            move(1.0, -60.0, -60.0)
        }
        assertEquals(listOf(60.0, 60.0), rows().map { it.leftRange })
        assertEquals(2.0, rows()[1].lift, 0.4)
    }

    @Test
    fun `one arm at a time, and one arm alone`() {
        start()
        move(1.0, 50.0, 0.0)
        reps++
        move(1.0, -50.0, 0.0)
        move(1.0, 0.0, 48.0)
        reps++
        move(1.0, 0.0, -48.0)
        assertEquals(listOf(50.0 to 0.0, 0.0 to 48.0), rows().map { it.leftRange to it.rightRange })
    }

    @Test
    fun `a quick pull is one rep though the board reads the cables only every 0,12 s`() {
        frame(on = false)
        val at = { t: Double -> // up in 0.6 s, held 0.3 s, down in 0.9 s, 0.4 s at the bottom
            val s = t % 2.2
            if (s < 0.6) (1 - cos(PI * s / 0.6)) / 2 else if (s < 0.9) 1.0 else if (s < 1.8) (1 + cos(PI * (s - 0.9) / 0.9)) / 2 else 0.0
        }
        for (i in 1..330) {
            val t = i * 0.033 - 0.4
            val read = Math.floor(t / 0.12) * 0.12
            left = 10 + if (t < 0) 0.0 else 90 * at(read)
            right = 10 + if (t < 0) 0.0 else 85 * at(read)
            reps = if (t < 0) 0 else ((t + 0.4) / 2.2).toInt()
            frame()
        }
        val r = rows()
        assertEquals(listOf(1, 2, 3, 4), r.map { it.rep })
        r.forEach {
            assertEquals(90.0, it.leftRange, 4.0)
            assertEquals(85.0, it.rightRange, 4.0)
            assertEquals(0.6, it.lift, 0.2)
            assertEquals(0.9, it.lower!!, 0.25)
            assertEquals(220.0, it.leftPeak, 45.0) // 90 cm in 0.6 s is 236 at its fastest
        }
    }

    @Test
    fun `a set started with the weight still on has nothing of the one before`() {
        start()
        repeat(2) {
            move(1.0, 60.0, 60.0)
            move(1.0, -60.0, -60.0)
            reps++
            hold(0.3)
        }
        // A last one that didn't count, then the set is logged and the weight stays on
        move(1.0, 50.0, 50.0)
        move(1.0, -50.0, -50.0)
        reps = 0
        generation = 2
        hold(5.0)
        repeat(2) {
            move(1.0, 20.0, 20.0)
            move(1.0, -20.0, -20.0)
            hold(0.3)
        }
        reps = 2
        frame()
        frame(on = false)
        val r = tracker.take(2, 1, ms)!!.reps!!
        assertEquals(listOf(20.0, 20.0), r.map { it.leftRange })
        assertNull(r[0].bottom, "the wait since the last set is no hold")
        assertEquals(1.0, r[0].lower!!, 0.35)
        assertEquals(5.0, r[0].at, 0.4)
    }

    @Test
    fun `a count that starts anew before the first rep keeps the way up to it`() {
        start()
        hold(1.0)
        move(1.0, 60.0, 60.0)
        move(1.0, -60.0, -60.0)
        countId = 2
        reps = 1
        frame()
        move(1.0, 60.0, 60.0)
        move(1.0, -60.0, -60.0)
        reps = 2
        frame()
        frame(on = false)
        val set = tracker.take(1, 2, ms)!!
        val n = set.trace!!.removeSurrounding("[", "]").split(",").map { it.toInt() }.drop(1).chunked(3)
        fun sums(i: Int) = n.runningFold(0) { sum, r -> sum + r[i] }.drop(1)
        // Both reps are in it, each where its row says it began
        assertEquals(0, sums(0).first())
        set.reps!!.forEach { rep ->
            val from = sums(0).indexOfLast { it <= rep.at * 100 }
            val top = sums(0).indexOfLast { it <= (rep.at + rep.lift) * 100 }
            assertEquals(100.0, sums(1)[from].toDouble(), 25.0)
            assertEquals(700.0, sums(1)[top].toDouble(), 25.0)
        }
        assertEquals(2, set.reps.size)
    }

    @Test
    fun `the set keeps where both cables were, from its own start`() {
        start()
        move(0.5, 20.0, 20.0) // only trying the weight
        move(0.5, -20.0, -20.0)
        frame(on = false)
        hold(1.0)
        move(1.0, 60.0, 50.0)
        hold(1.0)
        move(1.0, -60.0, -50.0)
        reps++
        frame()
        frame(on = false)
        val n = tracker.take(1, 1, ms)!!.trace!!.removeSurrounding("[", "]").split(",").map { it.toInt() }
        assertEquals(1, n[0])
        val readings = n.drop(1).chunked(3)
        fun sums(i: Int) = readings.runningFold(0) { sum, r -> sum + r[i] }.drop(1)
        assertEquals(listOf(0, 100, 100), readings.first())
        assertEquals(700.0, sums(1).max().toDouble(), 3.0)
        assertEquals(600.0, sums(2).max().toDouble(), 3.0)
        assertEquals(400.0, sums(0).last().toDouble(), 15.0)
        assertTrue(readings.maxOf { it[0] } >= 95) // standing still takes no room
        assertTrue(readings.size < 70)
    }

    @Test
    fun `the board moving its zero point is no rep and no speed`() {
        start()
        move(1.0, 50.0, 50.0)
        move(1.0, -50.0, -50.0)
        reps++
        hold(1.0)
        left += 100
        right += 100
        frame()
        hold(0.5)
        move(1.0, 50.0, 50.0)
        move(1.0, -50.0, -50.0)
        reps++
        frame()
        val r = rows()
        assertEquals(listOf(50.0, 50.0), r.map { it.leftRange })
        assertTrue(r.all { it.leftPeak < 90 })
    }

    @Test
    fun `saved rows come back the same, and anything else as none`() {
        start()
        move(1.0, 50.0, 40.0)
        reps++
        frame()
        val r = rows()
        assertNull(r[0].lower)
        assertEquals(r, RepRow.parse(RepRow.toJson(r)))
        listOf(null, "", "[]", "[[1]]", "{}", "[[1,0,-1,0,0,0,5,5,5,5,5]]").forEach { assertNull(RepRow.parse(it), it) }
        // Not in the timing's own JSON, which every list of sets carries
        assertTrue("reps" !in SetTiming(workSec = 1.0, reps = r).toJson().replace("repsSec", ""))
    }
}
