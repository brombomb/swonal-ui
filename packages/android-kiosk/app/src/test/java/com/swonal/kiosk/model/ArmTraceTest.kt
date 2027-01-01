package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ArmTraceTest {

    @Test
    fun `the arms should match on every bar lift and both arms together, not for one arm or alternating`() {
        fun lift(accessory: String, sides: String) =
            Exercise(id = "x", name = "X", muscleGroup = "Chest", accessory = accessory, sides = sides, unilateral = sides != "together")
        assertTrue(armsShouldMatch(null))
        assertTrue(armsShouldMatch(lift("BAR", "together")))
        assertTrue(armsShouldMatch(lift("BAR", "alternating")))
        assertTrue(armsShouldMatch(lift("HANDLES", "together")))
        assertFalse(armsShouldMatch(lift("HANDLES", "alternating")))
        assertFalse(armsShouldMatch(lift("HANDLES", "one-side")))
    }

    @Test
    fun `a slow pull has a speed, and its way back has none`() {
        val t = ArmTrace()
        for (i in 0..60) t.add(i * 0.07, 0.0, 2.0, 0.0, 0)
        assertEquals(2f, t.peakSpeed)
        for (i in 59 downTo 0) t.add(i * 0.07, 0.0, 5.0, 0.0, 0)
        assertTrue(t.leftSpeed[t.size - 1] == 0f)
        assertEquals(2f, t.peakSpeed, "the way back is no pull, from its first frame")
        t.add(0.0, 0.0, 0.0, 0.0, 1)
        assertEquals(2f, t.lastRepLeft)
    }

    private fun rep(t: ArmTrace, n: Int, right: Double = 30.0) {
        for (i in 0..20) t.add(10 + i * 1.5, 10 + i * right / 20, 25.0, 20.0, n)
        for (i in 20 downTo 0) t.add(10 + i * 1.5, 10 + i * right / 20, -25.0, -20.0, n)
    }

    @Test
    fun `range is measured from where the arm rests, for both arms on one scale`() {
        val t = ArmTrace()
        rep(t, 0, right = 24.0)
        assertEquals(30f, t.peakRange, 1.6f)
        assertTrue((0 until t.size).all { t.leftRange[it] >= 0f && t.rightRange[it] >= 0f })
        assertEquals(24f, (0 until t.size).maxOf { t.rightRange[it] }, 1.3f)
    }

    @Test
    fun `speed counts the pull, not the way back`() {
        val t = ArmTrace()
        rep(t, 0)
        assertEquals(25f, t.peakSpeed)
        assertEquals(0f, t.leftSpeed[t.size - 1])
    }

    @Test
    fun `a long set keeps its shape in a fixed size`() {
        val t = ArmTrace()
        repeat(100) { rep(t, it) }
        assertTrue(t.size in ArmTrace.CAP / 2..ArmTrace.CAP)
        assertEquals(30f, t.peakRange, 0.01f)
        assertTrue(t.span >= t.size)
        t.reset()
        assertEquals(0, t.size)
        assertEquals(0f, t.peakSpeed)
    }

    /** Pulls with the gaps and lone blips small cable steps leave in the speed. */
    private fun roughSpeed() = FloatArray(200) { i ->
        val at = i % 50
        if (at == 40) 6f else if (at >= 25 || at % 6 == 3) 0f else 30f * kotlin.math.sin(Math.PI * at / 25).toFloat()
    }

    private fun turns(v: FloatArray, n: Int): Int =
        (1 until n - 1).count { (v[it] - v[it - 1] > 0.01f && v[it + 1] - v[it] < -0.01f) }

    @Test
    fun `the drawn speed is one smooth hump for each pull, still down to zero between them`() {
        val v = roughSpeed()
        assertTrue(turns(v, v.size) > 12)
        val curve = ArmCurve()
        val top = curve.draw(v, v.size, 1, speed = true)
        assertEquals(4, turns(curve.line, v.size))
        assertEquals(30f, top, 4f)
        for (rest in listOf(40, 90, 140)) assertEquals(0f, curve.line[rest], 0.3f)
    }

    @Test
    fun `smoothing the picture leaves the readings as they were`() {
        val t = ArmTrace()
        repeat(6) { rep(t, it) }
        val range = t.leftRange.copyOf()
        val speed = t.leftSpeed.copyOf()
        val peaks = listOf(t.peakRange, t.peakSpeed, t.lastRepLeft, t.lastRepRight)
        val curve = ArmCurve()
        assertEquals(t.peakRange, curve.draw(t.leftRange, t.size, t.perPoint, speed = false), 3f)
        curve.draw(t.leftSpeed, t.size, t.perPoint, speed = true)
        assertTrue(range.contentEquals(t.leftRange) && speed.contentEquals(t.leftSpeed))
        assertEquals(peaks, listOf(t.peakRange, t.peakSpeed, t.lastRepLeft, t.lastRepRight))
    }

    @Test
    fun `a line is drawn from the first two points to a full trace`() {
        val curve = ArmCurve()
        assertEquals(0f, curve.draw(FloatArray(ArmTrace.CAP), 2, 1, speed = true))
        assertEquals(5f, curve.draw(FloatArray(ArmTrace.CAP) { 5f }, ArmTrace.CAP, 64, speed = true), 0.01f)
    }

    /** Three pulls to 100, the right arm [lag] frames behind, and in the second one only [low] of the left's. */
    private fun pulls(low: Float = 1f, lag: Int = 0): Pair<FloatArray, FloatArray> {
        fun at(i: Int) = if (i < 0) 0f else 100f * kotlin.math.abs(kotlin.math.sin(Math.PI * i / 50)).toFloat()
        return FloatArray(150) { at(it) } to FloatArray(150) { at(it - lag) * if (it - lag in 50..99) low else 1f }
    }

    private fun joined(l: FloatArray, r: FloatArray, perPoint: Int = 1) =
        BooleanArray(l.size).also { ArmsTogether.join(l, r, l.size, perPoint, 100f, it) }

    @Test
    fun `arms that match are one line, on their middle`() {
        val (l, r) = pulls(low = 0.96f)
        assertTrue(joined(l, r).all { it })
        assertTrue(l.contentEquals(r))
        assertEquals(98f, l[75], 0.1f)
    }

    @Test
    fun `an arm that falls short splits the line there and nowhere else`() {
        val (l, r) = pulls(low = 0.7f)
        val both = joined(l, r)
        assertFalse(both[75])
        assertEquals(100f, l[75], 0.1f)
        assertEquals(70f, r[75], 0.1f)
        assertTrue((0..50).all { both[it] } && (100..149).all { both[it] })
        assertEquals(2, (1 until 150).count { both[it] != both[it - 1] }, "apart once, together again once")
    }

    @Test
    fun `a gap around the limit doesn't flicker`() {
        val l = FloatArray(100) { 50f }
        val r = FloatArray(100) { if (it < 20) 50f else if (it % 2 == 0) 59f else 56f }
        assertEquals(1, joined(l, r).let { b -> (1 until 100).count { b[it] != b[it - 1] } })
    }

    @Test
    fun `two frames behind is still together, half a second is not`() {
        pulls(lag = 2).let { (l, r) -> assertTrue(joined(l, r).all { it }) }
        pulls(lag = 15).let { (l, r) -> assertTrue(joined(l, r).count { !it } > 60) }
        // Points of many frames each allow no lag of their own
        pulls(lag = 2).let { (l, r) -> assertFalse(joined(l, r, perPoint = 8).all { it }) }
    }

    @Test
    fun `one cable is told from an arm that lags`() {
        val t = ArmTrace()
        for (i in 0..60) t.add(i.toDouble(), i * 0.6, 20.0, 12.0, 0)
        assertFalse(t.oneCable)
        t.reset()
        assertFalse(t.moved)
        for (i in 0..60) t.add(i.toDouble(), 0.2, 20.0, 0.0, 0)
        assertTrue(t.moved && t.oneCable)
    }

    @Test
    fun `a new lift starts over, a paused set goes on`() {
        val t = ArmTrace()
        var now = 0L
        fun at() = now.also { now += 33 }
        assertFalse(t.onFrame(frame(5.0), weightOn = false, setReps = 0, exercise = null, nowMs = at()))
        repeat(20) { assertTrue(t.onFrame(frame(it.toDouble()), weightOn = true, setReps = 0, exercise = null, nowMs = at())) }
        assertEquals(20, t.size)
        t.onFrame(frame(0.0), weightOn = false, setReps = 4, exercise = null, nowMs = at())
        assertEquals(20, t.size, "the set stays to look at")
        t.onFrame(frame(0.0), weightOn = true, setReps = 4, exercise = null, nowMs = at())
        assertEquals(21, t.size)
        t.onFrame(frame(0.0), weightOn = false, setReps = 0, exercise = null, nowMs = at())
        t.onFrame(frame(0.0), weightOn = true, setReps = 0, exercise = null, nowMs = at())
        assertEquals(1, t.size)
    }

    private fun frame(left: Double, right: Double = left, accessory: String = "HANDLES") =
        TelemetryFrame(accessory = accessory, leftCable = CableData(position = left), rightCable = CableData(position = right))

    @Test
    fun `a set logged with the weight still on doesn't run into the next one`() {
        val t = ArmTrace()
        repeat(30) { t.onFrame(frame(it.toDouble()), weightOn = true, setReps = it / 10, exercise = null, nowMs = it * 33L) }
        t.onFrame(frame(1.0), weightOn = true, setReps = 0, exercise = null, nowMs = 990)
        assertEquals(1, t.size)
    }

    @Test
    fun `a count corrected to zero keeps the lift, and its log still starts over`() {
        val t = ArmTrace()
        repeat(30) { t.onFrame(frame(it.toDouble()), weightOn = true, setReps = it / 20, exercise = null, nowMs = it * 33L) }
        t.onFrame(frame(1.0), weightOn = true, setReps = 0, exercise = null, nowMs = 990, corrected = true)
        assertEquals(31, t.size)
        t.onFrame(frame(1.0), weightOn = true, setReps = 0, exercise = null, nowMs = 1_023)
        assertEquals(1, t.size)
    }

    @Test
    fun `a hold of a minute is a minute long`() {
        val t = ArmTrace()
        t.onFrame(frame(0.0), weightOn = true, setReps = 0, exercise = null, nowMs = 0)
        t.onFrame(frame(50.0), weightOn = true, setReps = 0, exercise = null, nowMs = 60_000)
        val frames = t.size * t.perPoint
        assertTrue(frames in 1_780..1_840, "$frames")
    }

    @Test
    fun `a hold keeps its length though still frames never arrive, a pause with the weight off doesn't count`() {
        val t = ArmTrace()
        t.onFrame(frame(0.0), weightOn = true, setReps = 0, exercise = null, nowMs = 0)
        t.onFrame(frame(50.0), weightOn = true, setReps = 0, exercise = null, nowMs = 33)
        t.onFrame(frame(40.0), weightOn = true, setReps = 0, exercise = null, nowMs = 1_033)
        assertTrue(t.size in 29..33, "${t.size}")
        assertEquals(50f, t.leftRange[t.size - 2])
        val before = t.size
        t.onFrame(frame(0.0), weightOn = false, setReps = 1, exercise = null, nowMs = 1_066)
        t.onFrame(frame(1.0), weightOn = true, setReps = 1, exercise = null, nowMs = 60_000)
        assertEquals(before + 1, t.size)
    }

    @Test
    fun `a hold right up to the weight going off keeps its length, a lost link adds none`() {
        fun afterHold(last: TelemetryFrame): Pair<Int, Boolean> {
            val t = ArmTrace()
            t.onFrame(frame(0.0), true, 0, null, 0L)
            t.onFrame(frame(20.0), true, 0, null, 33L)
            val changed = t.onFrame(last, false, 0, null, 10_033L)
            assertFalse(t.onFrame(last, false, 0, null, 20_000L), "only once")
            return t.size * t.perPoint to changed
        }
        val (frames, changed) = afterHold(frame(0.0))
        assertTrue(changed)
        assertEquals(302f, frames.toFloat(), 8f)
        assertEquals(2 to false, afterHold(frame(0.0).copy(snapshot = true)))
        assertEquals(2 to false, afterHold(frame(0.0).copy(linkLost = true)))
    }

    @Test
    fun `the attachment in use decides, not the exercise's usual one`() {
        val curl = Exercise(id = "x", name = "X", muscleGroup = "Arms", accessory = "HANDLES", sides = "alternating", unilateral = true)
        val t = ArmTrace()
        t.onFrame(frame(0.0), weightOn = true, setReps = 0, exercise = curl, nowMs = 0)
        assertFalse(t.even)
        t.onFrame(frame(1.0, accessory = "BAR"), weightOn = true, setReps = 0, exercise = curl, nowMs = 33)
        assertTrue(t.even)
    }

    @Test
    fun `a set begun with the cable out is measured from where it comes to rest`() {
        val t = ArmTrace()
        for (cm in listOf(20.0, 30.0, 10.0, 0.0, 30.0)) t.add(cm, 5.0, 0.0, 0.0, 0)
        assertEquals(listOf(20f, 30f, 10f, 0f, 30f), t.leftRange.take(5))
        assertEquals(listOf(0f, 0f, 0f, 0f, 0f), t.rightRange.take(5))
        assertEquals(30f, t.peakRange)
    }
}
