package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CableRangeModelTest {
    private val model = CableRangeModel()
    private var now = 0L
    private var left = 0.0
    private var right = 0.0
    private var generation = 0L

    private fun frame(on: Boolean = true) {
        now += FRAME_MS
        model.onFrame(on, left, right, generation, now)
    }

    /** Move both cables at 8 tenths a frame. */
    private fun move(toLeft: Double, toRight: Double = toLeft, on: Boolean = true) {
        while (left != toLeft || right != toRight) {
            left += (toLeft - left).coerceIn(-8.0, 8.0)
            right += (toRight - right).coerceIn(-8.0, 8.0)
            frame(on)
        }
    }

    private fun hold(on: Boolean = true) = repeat(30) { frame(on) }

    private fun fillLeft() = Units.cableTravelPercent(left, model.scale.leftZero, model.scale.span)
    private fun fillRight() = Units.cableTravelPercent(right, model.scale.rightZero, model.scale.span)

    @Test
    fun `with the weight off the bar shows how far out the handle is`() {
        move(190.0, on = false)
        hold(on = false)
        assertEquals(CableScale.ARM, model.scale)
    }

    @Test
    fun `the weight turning on with the handle out is the start at once`() {
        move(190.0, on = false)
        frame()
        assertEquals(CableScale(190.0, 190.0, 200.0), model.scale)
    }

    @Test
    fun `lying still at the arm with the weight on is not a start`() {
        hold()
        assertEquals(CableScale.ARM, model.scale)
    }

    @Test
    fun `the resting place becomes the bottom and the span stays`() {
        move(190.0)
        hold()
        assertEquals(CableScale(190.0, 190.0, 200.0), model.scale)
    }

    @Test
    fun `a pause at the top of the first rep does not move the start`() {
        move(190.0)
        hold()
        move(390.0)
        hold()
        assertEquals(190.0, model.scale.leftZero, 0.001)
    }

    @Test
    fun `the scale does not move during the first rep and takes the rep once it is there and back`() {
        move(190.0)
        hold()
        val start = model.scale
        move(350.0)
        move(190.0)
        assertEquals(start, model.scale)
        move(230.0)
        assertEquals(CableScale(190.0, 190.0, 160.0), model.scale)
        move(350.0)
        assertEquals(100f, fillLeft(), 0.001f)
    }

    @Test
    fun `a pull from the arm to the start is not a rep`() {
        hold()
        move(400.0)
        move(250.0)
        move(400.0)
        assertEquals(CableScale(250.0, 250.0, 150.0), model.scale)
    }

    @Test
    fun `a move that goes in first stands up to a full bar`() {
        move(400.0)
        hold()
        move(160.0)
        assertEquals(0f, fillLeft(), 0.001f)
        hold()
        move(400.0)
        assertEquals(100f, fillLeft(), 0.001f)
        move(160.0)
        move(400.0)
        assertEquals(CableScale(160.0, 160.0, 240.0), model.scale)
    }

    @Test
    fun `one side working gives both the same span and leaves the other empty`() {
        move(200.0, 190.0)
        hold()
        repeat(2) {
            move(420.0, 190.0)
            move(200.0, 190.0)
        }
        move(240.0, 190.0)
        assertEquals(CableScale(200.0, 190.0, 220.0), model.scale)
        assertEquals(0f, fillRight(), 0.001f)
    }

    @Test
    fun `a short move such as a calf raise gets its own range`() {
        move(190.0)
        hold()
        repeat(2) {
            move(217.0)
            move(190.0)
        }
        assertEquals(CableScale(190.0, 190.0, 27.0), model.scale)
    }

    @Test
    fun `weight off and on in the same set keeps the range`() {
        move(190.0)
        hold()
        repeat(2) {
            move(350.0)
            move(190.0)
        }
        move(230.0)
        val learned = CableScale(190.0, 190.0, 160.0)
        assertEquals(learned, model.scale)
        frame(on = false)
        move(0.0, on = false)
        hold(on = false)
        assertEquals(learned, model.scale)
        move(210.0, on = false)
        hold()
        assertEquals(learned, model.scale)
    }

    @Test
    fun `a start given up before the first rep is forgotten`() {
        // Further out: the new place is the start at once
        move(190.0, on = false)
        hold()
        move(350.0, on = false)
        assertEquals(CableScale.ARM, model.scale)
        frame()
        assertEquals(350.0, model.scale.leftZero, 0.001)
        // Further in: not a squat begun from the old place
        move(250.0, on = false)
        frame()
        assertEquals(250.0, model.scale.leftZero, 0.001)
    }

    @Test
    fun `with one side's rep known the resting side stays empty and takes its new place`() {
        move(200.0, 190.0)
        hold()
        repeat(2) {
            move(420.0, 190.0)
            move(200.0, 190.0)
        }
        move(240.0, 190.0)
        frame(on = false)
        assertEquals(0f, fillRight(), 0.001f)
        move(200.0, 250.0, on = false)
        frame()
        assertEquals(CableScale(200.0, 250.0, 220.0), model.scale)
    }

    @Test
    fun `lowering past the start in the first rep does not turn the bar around`() {
        move(300.0, on = false)
        hold()
        move(480.0)
        move(250.0)
        assertEquals(0f, fillLeft(), 0.001f)
        move(480.0)
        move(250.0)
        move(300.0)
        assertEquals(CableScale(250.0, 250.0, 230.0), model.scale)
    }

    @Test
    fun `letting the handles back to the arm with the weight on keeps the range`() {
        move(190.0)
        hold()
        repeat(2) {
            move(350.0)
            move(190.0)
        }
        move(350.0)
        move(0.0)
        move(40.0)
        move(0.0)
        assertEquals(CableScale(190.0, 190.0, 160.0), model.scale)
    }

    @Test
    fun `a new set starts from the arm again`() {
        move(190.0)
        hold()
        generation++
        frame(on = false)
        assertEquals(CableScale.ARM, model.scale)
    }

    @Test
    fun `the scale is the same object until it changes`() {
        move(190.0)
        hold()
        val scale = model.scale
        hold()
        assertTrue(scale === model.scale)
    }

    // Recorded on a V1, reduced to time, the two positions, weight on and the board's count

    private data class Sample(val ms: Long, val left: Double, val right: Double, val on: Boolean)

    private fun recording(name: String): List<Sample> =
        javaClass.getResourceAsStream("/cable-range/$name.csv")!!.bufferedReader().readLines().drop(1).map {
            val f = it.split(",")
            Sample(f[0].toLong(), f[1].toDouble(), f[2].toDouble(), f[3] == "1")
        }

    /** A turnaround of one side with the weight on, and what the bar read there. */
    private data class Turn(val side: Int, val kind: String, val position: Double, val before: Float, val after: Float)

    /** Each side's start and every turnaround (4 in back), read with the scale as it was then. */
    private fun replay(name: String): List<Turn> {
        val turns = mutableListOf<Turn>()
        val rows = recording(name)
        for (side in 0..1) {
            val model = CableRangeModel()
            var direction = 0
            var extreme = Double.NaN
            var zero = 0.0
            var span = 0.0
            fun turn(kind: String) = turns.add(
                Turn(side, kind, extreme, Units.cableTravelPercent(extreme), Units.cableTravelPercent(extreme, zero, span))
            )
            for (s in rows) {
                model.onFrame(s.on, s.left, s.right, 0L, s.ms)
                if (!s.on) continue
                val p = if (side == 0) s.left else s.right
                if (extreme.isNaN()) extreme = p
                if (direction == 0 && p - extreme >= 40) {
                    turn("start")
                    direction = 1
                    extreme = p
                } else if (direction != 0 && (extreme - p) * direction >= 40) {
                    turn(if (direction > 0) "top" else "low")
                    direction = -direction
                    extreme = p
                }
                if (if (direction > 0) p >= extreme else p <= extreme) {
                    extreme = p
                    zero = if (side == 0) model.scale.leftZero else model.scale.rightZero
                    span = model.scale.span
                }
            }
        }
        return turns
    }

    private fun scaleAfter(name: String): CableScale {
        val model = CableRangeModel()
        recording(name).forEach { model.onFrame(it.on, it.left, it.right, 0L, it.ms) }
        return model.scale
    }

    /**
     * From the second turnaround of each working side (the first rep is in) every bottom reads nearly
     * empty and every top nearly full.
     */
    private fun assertRepsFillTheBar(name: String, sides: List<Int> = listOf(0, 1), span: ClosedFloatingPointRange<Double>) {
        assertTrue(scaleAfter(name).span in span, "$name ${scaleAfter(name)}")
        val turns = replay(name)
        for (side in sides) {
            val reps = turns.filter { it.side == side && it.kind != "start" }.drop(2)
            assertTrue(reps.isNotEmpty(), "$name side $side")
            for (turn in reps) {
                if (turn.kind == "top") assertTrue(turn.after >= 90f, "$name $turn")
                else assertTrue(turn.after <= 15f, "$name $turn")
            }
        }
    }

    @Test
    fun `recorded seated curls`() = assertRepsFillTheBar("seated-curl", span = 180.0..240.0)

    @Test
    fun `recorded standing curls`() = assertRepsFillTheBar("standing-curl", span = 180.0..235.0)

    @Test
    fun `recorded alternating curls`() = assertRepsFillTheBar("alternating-curl", span = 225.0..255.0)

    @Test
    fun `recorded burnout`() = assertRepsFillTheBar("burnout", span = 150.0..260.0)

    @Test
    fun `recorded curls after a pull from the arm`() = assertRepsFillTheBar("pull-from-arm", span = 175.0..250.0)

    @Test
    fun `recorded one arm curls leave the other bar empty`() {
        for ((name, working) in listOf("one-arm-left" to 0, "one-arm-right" to 1)) {
            assertRepsFillTheBar(name, listOf(working), 180.0..245.0)
            val scale = scaleAfter(name)
            val last = recording(name).last { it.on }
            val quiet = if (working == 1) Units.cableTravelPercent(last.left, scale.leftZero, scale.span)
            else Units.cableTravelPercent(last.right, scale.rightZero, scale.span)
            assertTrue(quiet < 5f, "$name $quiet $scale")
        }
    }

    private companion object {
        const val FRAME_MS = 33L
    }
}
