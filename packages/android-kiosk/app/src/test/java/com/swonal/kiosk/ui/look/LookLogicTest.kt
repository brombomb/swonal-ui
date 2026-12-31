package com.swonal.kiosk.ui.look

import com.swonal.kiosk.model.Exercise
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LookLogicTest {

    @Test
    fun `balance shows for every bar lift and both arms together, not for one arm or alternating`() {
        fun lift(accessory: String, sides: String) =
            Exercise(id = "x", name = "X", muscleGroup = "Chest", accessory = accessory, sides = sides, unilateral = sides != "together")
        assertTrue(showsBalance(null))
        assertTrue(showsBalance(lift("BAR", "together")))
        assertTrue(showsBalance(lift("BAR", "alternating")))
        assertTrue(showsBalance(lift("HANDLES", "together")))
        assertFalse(showsBalance(lift("HANDLES", "alternating")))
        assertFalse(showsBalance(lift("HANDLES", "one-side")))
    }

    // --- Which screen shows

    @Test
    fun `a refused handle press, on for a moment, moves no screen`() {
        LookScreen.values().forEach { from ->
            val place = LookPlace()
            place.onConfirmedOff()
            place.go(from)
            place.onWeight(true)
            assertEquals(from, place.shown, "from $from")
            place.onWeight(false)
            assertEquals(from, place.shown, "from $from")
            assertEquals(from, place.chosen, "from $from")
        }
    }

    @Test
    fun `Weight off doesn't flash for a refused handle press, and shows for a weight that isn't off after a second`() {
        val place = LookPlace()
        assertFalse(place.offButton(true, 0))
        assertFalse(place.offButton(false, 100))
        assertFalse(place.offButton(false, 1_099))
        assertFalse(place.offButton(true, 1_100), "off in time")
        assertFalse(place.offButton(false, 5_000), "a new press starts over")
        assertTrue(place.offButton(false, 6_000))
        place.go(LookScreen.LIFT)
        assertFalse(place.offButton(false, 6_100), "the dial is there")
        place.go(LookScreen.HOME)
        assertTrue(place.offButton(false, 6_200), "leaving the dial doesn't start the wait again")
        assertFalse(place.offButton(true, 6_300))
    }

    @Test
    fun `a weight that stays on brings the dial up from every screen until it is off`() {
        LookScreen.values().forEach { from ->
            val place = LookPlace()
            place.onConfirmedOff()
            place.go(from)
            place.onWeight(true)
            assertEquals(from != LookScreen.LIFT, place.waiting, "from $from")
            place.onWeightStays()
            assertEquals(LookScreen.LIFT, place.shown, "from $from")
            assertEquals(from, place.chosen, "from $from")
            place.onWeight(false)
            assertEquals(from, place.shown, "from $from")
        }
    }

    @Test
    fun `a weight already on as the look opens shows the dial at once`() {
        val place = LookPlace()
        place.onWeight(true)
        assertEquals(LookScreen.LIFT, place.shown)
    }

    @Test
    fun `a workout ended with the weight on leaves the dial once it is off`() {
        val place = LookPlace()
        place.logIn()
        place.onWorkout(true)
        place.onWeight(true)
        place.onWorkout(false)
        assertEquals(LookScreen.LIFT, place.shown)
        place.onWeight(false)
        assertEquals(LookScreen.HOME, place.shown)
    }

    @Test
    fun `logging out with the weight on does nothing`() {
        val place = LookPlace()
        place.go(LookScreen.LIFT)
        place.onWeight(true)
        place.logOut()
        assertEquals(LookScreen.LIFT, place.shown)
        place.onWeight(false)
        assertEquals(LookScreen.LIFT, place.shown)
    }

    @Test
    fun `a workout opening shows the dial and ending goes Home`() {
        val place = LookPlace()
        place.logIn()
        assertEquals(LookScreen.HOME, place.shown)
        place.onWorkout(true)
        assertEquals(LookScreen.LIFT, place.shown)
        place.onWorkout(true)
        place.onWorkout(false)
        assertEquals(LookScreen.HOME, place.shown)
    }

    @Test
    fun `logged out, a workout opening waits for someone to log in`() {
        val place = LookPlace()
        place.onWorkout(true)
        assertEquals(LookScreen.WHO, place.shown)
        place.logIn()
        assertEquals(LookScreen.LIFT, place.shown)
    }

    @Test
    fun `stepping away keeps the workout to come back to`() {
        val place = LookPlace()
        place.logIn()
        place.onWorkout(true)
        place.logOut()
        assertEquals(LookScreen.WHO, place.shown)
        place.logIn()
        assertEquals(LookScreen.LIFT, place.shown)
    }

    // --- The dial

    @Test
    fun `weight on, a touch anywhere on the dial turns it off at once`() {
        listOf(0f, 60f, 84f, 108f, 129f).forEach { assertTrue(DialTouch.offOnTouch(it, weightOn = true, statusUnknown = false), "at $it") }
        assertFalse(DialTouch.offOnTouch(140f, weightOn = true, statusUnknown = false))
    }

    @Test
    fun `status unknown, a touch only ever turns the weight off`() {
        listOf(0f, 84f, 108f).forEach { r ->
            assertTrue(DialTouch.offOnTouch(r, weightOn = false, statusUnknown = true))
            assertFalse(DialTouch.engages(beganOnCenter = true, endDist = r, statusUnknown = true, msSinceOff = 10_000L))
        }
    }

    @Test
    fun `weight off, touching down never does anything by itself`() {
        assertFalse(DialTouch.offOnTouch(0f, weightOn = false, statusUnknown = false))
    }

    @Test
    fun `only a tap that starts and ends on the centre turns the weight on`() {
        assertTrue(DialTouch.engages(true, 10f, false, 10_000L))
        assertFalse(DialTouch.engages(false, 10f, false, 10_000L), "began on the ring")
        assertFalse(DialTouch.engages(true, 108f, false, 10_000L), "slid off to the ring")
    }

    @Test
    fun `the second tap of a double tap can't turn the weight back on`() {
        assertFalse(DialTouch.engages(true, 0f, false, 300L))
        assertTrue(DialTouch.engages(true, 0f, false, DialTouch.REENGAGE_WAIT_MS + 1))
    }

    @Test
    fun `touching the ring keeps the weight until the finger turns`() {
        val drag = RingDrag(startShown = 45.0, min = 5.0, max = 100.0, step = 1.0, startAngle = 170f)
        assertFalse(drag.moveTo(171f))
        assertFalse(drag.moved)
        assertEquals(45.0, drag.value)
        assertTrue(drag.moveTo(190f))
        assertTrue(drag.value > 45.0)
    }

    @Test
    fun `turning past the top never wraps from the most to the least`() {
        val up = RingDrag(95.0, 5.0, 100.0, 1.0, -100f)
        listOf(-60f, -20f, 20f, 60f).forEach { up.moveTo(it) }
        assertEquals(100.0, up.value)
        val down = RingDrag(10.0, 5.0, 100.0, 1.0, -60f)
        listOf(-100f, -140f, 170f).forEach { down.moveTo(it) }
        assertEquals(5.0, down.value)
    }

    @Test
    fun `crossing from 179 to minus 179 degrees is a small turn`() {
        val drag = RingDrag(50.0, 5.0, 100.0, 1.0, 175f)
        drag.moveTo(-175f)
        assertEquals(53.0, drag.value)
    }

    @Test
    fun `the ring stops on the unit's own steps`() {
        val kg = RingDrag(20.0, 2.5, 45.0, 0.5, 0f)
        kg.moveTo(17f)
        assertEquals(0.0, kg.value % 0.5)
        assertEquals(22.0, kg.value)
    }

    // --- The graphs

    @Test
    fun `a slow pull has a speed, and its way back has none`() {
        val t = SetTrace()
        for (i in 0..60) t.add(i * 0.07, 0.0, 2.0, 0.0, 0)
        assertEquals(2f, t.peakSpeed)
        for (i in 59 downTo 0) t.add(i * 0.07, 0.0, 5.0, 0.0, 0)
        assertTrue(t.leftSpeed[t.size - 1] == 0f)
        assertEquals(2f, t.peakSpeed, "the way back is no pull, from its first frame")
        t.add(0.0, 0.0, 0.0, 0.0, 1)
        assertEquals(2f, t.lastRepLeft)
    }

    private fun rep(t: SetTrace, n: Int, right: Double = 30.0) {
        for (i in 0..20) t.add(10 + i * 1.5, 10 + i * right / 20, 25.0, 20.0, n)
        for (i in 20 downTo 0) t.add(10 + i * 1.5, 10 + i * right / 20, -25.0, -20.0, n)
    }

    @Test
    fun `range is measured from where the arm rests, for both arms on one scale`() {
        val t = SetTrace()
        rep(t, 0, right = 24.0)
        assertEquals(30f, t.peakRange, 1.6f)
        assertTrue((0 until t.size).all { t.leftRange[it] >= 0f && t.rightRange[it] >= 0f })
        assertEquals(24f, (0 until t.size).maxOf { t.rightRange[it] }, 1.3f)
    }

    @Test
    fun `speed counts the pull, not the way back`() {
        val t = SetTrace()
        rep(t, 0)
        assertEquals(25f, t.peakSpeed)
        assertEquals(0f, t.leftSpeed[t.size - 1])
    }

    @Test
    fun `a long set keeps its shape in a fixed size`() {
        val t = SetTrace()
        repeat(100) { rep(t, it) }
        assertTrue(t.size in SetTrace.CAP / 2..SetTrace.CAP)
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
        val curve = LookCurve()
        val top = curve.draw(v, v.size, 1, speed = true)
        assertEquals(4, turns(curve.line, v.size))
        assertEquals(30f, top, 4f)
        for (rest in listOf(40, 90, 140)) assertEquals(0f, curve.line[rest], 0.3f)
    }

    @Test
    fun `smoothing the picture leaves the readings as they were`() {
        val t = SetTrace()
        repeat(6) { rep(t, it) }
        val range = t.leftRange.copyOf()
        val speed = t.leftSpeed.copyOf()
        val peaks = listOf(t.peakRange, t.peakSpeed, t.lastRepLeft, t.lastRepRight)
        val curve = LookCurve()
        assertEquals(t.peakRange, curve.draw(t.leftRange, t.size, t.perPoint, speed = false), 3f)
        curve.draw(t.leftSpeed, t.size, t.perPoint, speed = true)
        assertTrue(range.contentEquals(t.leftRange) && speed.contentEquals(t.leftSpeed))
        assertEquals(peaks, listOf(t.peakRange, t.peakSpeed, t.lastRepLeft, t.lastRepRight))
    }

    @Test
    fun `a line is drawn from the first two points to a full trace`() {
        val curve = LookCurve()
        assertEquals(0f, curve.draw(FloatArray(SetTrace.CAP), 2, 1, speed = true))
        assertEquals(5f, curve.draw(FloatArray(SetTrace.CAP) { 5f }, SetTrace.CAP, 64, speed = true), 0.01f)
    }

    // --- Free Lift

    private fun ex(name: String, group: String, groups: List<String> = listOf(group)) =
        Exercise(id = name, name = name, muscleGroup = group, muscleGroups = groups)

    private val all = listOf(
        ex("Bench Press", "Chest", listOf("Chest", "Arms")), ex("Seated Row", "Back"), ex("Biceps Curl", "Arms"),
        ex("Triceps Pushdown", "Arms"), ex("Goblet Squat", "Legs"), ex("Romanian Deadlift", "Legs / Posterior"), ex("Pallof Press", "Core"), ex("Face Pull", "Shoulders")
    )

    @Test
    fun `movements split push from pull, arms by what they train`() {
        fun names(m: String) = LiftFilter.pick(all, m, null, "").map { it.name }
        assertEquals(listOf("Bench Press", "Triceps Pushdown"), names("Push"))
        assertEquals(listOf("Biceps Curl", "Face Pull", "Seated Row"), names("Pull"))
        assertEquals(listOf("Goblet Squat", "Romanian Deadlift"), names("Legs"))
        assertEquals(listOf("Pallof Press"), names("Core"))
    }

    @Test
    fun `a body part finds moves that also work it, and search narrows further`() {
        assertEquals(listOf("Bench Press", "Biceps Curl", "Triceps Pushdown"), LiftFilter.pick(all, null, "Arms", "").map { it.name })
        assertEquals(listOf("Bench Press"), LiftFilter.pick(all, null, "Arms", " press BEN ").map { it.name })
        assertEquals(all.size, LiftFilter.pick(all, null, null, " ").size)
    }

    @Test
    fun `a rest that runs out counts up until the next lift`() {
        val rest = RestOver()
        assertEquals(-1, rest.see(0, 0L))
        assertEquals(-1, rest.see(2, 1_000L))
        assertEquals(-1, rest.see(1, 2_000L))
        assertEquals(0, rest.see(0, 3_000L))
        assertEquals(75, rest.see(0, 78_400L))
        rest.end()
        assertEquals(-1, rest.see(0, 80_000L))
    }

    @Test
    fun `a skipped rest doesn't count up, and a new rest starts over`() {
        val rest = RestOver()
        rest.see(40, 0L)
        assertEquals(-1, rest.see(0, 1_000L))
        rest.see(1, 2_000L)
        assertEquals(0, rest.see(0, 3_000L))
        assertEquals(-1, rest.see(60, 9_000L))
    }

    @Test
    fun `the progress line names the block, its type and the round, or the set of a straight block`() {
        fun step(block: Int, type: String, ex: String, set: Int) = com.swonal.kiosk.model.RoutineStep(block, type, if (ex == "b") 1 else 0, ex, set, 2, 8, 40.0, "standard", 0, 60)
        val steps = listOf(
            step(0, "WARMUP", "w", 1), step(0, "WARMUP", "w", 2),
            step(1, "SUPERSET", "a", 1), step(1, "SUPERSET", "b", 1), step(1, "SUPERSET", "a", 2), step(1, "SUPERSET", "b", 2)
        )
        fun line(at: Int) = com.swonal.kiosk.model.RoutineProgress.from(steps, at)?.lookLine
        assertEquals("Block 1 of 2 · Warm-up · Set 2 of 2", line(1))
        assertEquals("Block 2 of 2 · Superset · Round 1 of 2", line(3))
        assertEquals("Block 2 of 2 · Superset · Round 2 of 2", line(4))
    }
}
