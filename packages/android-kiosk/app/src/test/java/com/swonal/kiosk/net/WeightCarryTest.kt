package com.swonal.kiosk.net

import com.swonal.kiosk.model.RoutineStep
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class WeightCarryTest {

    private val carry = WeightCarry()

    private fun step(
        set: Int, lb: Double = 50.0, exercise: String = "bench", mode: String = "standard", pct: Int = 0,
        block: String = "STRAIGHT_SET", item: Int = 0
    ) = RoutineStep(
        blockIndex = 0, blockType = block, itemIndex = item, exerciseId = exercise, setNumber = set,
        totalSetsInItem = 3, targetReps = 10, targetWeightLb = lb, mode = mode, modifierPct = pct, restSeconds = 60
    )

    private fun note(run: List<RoutineStep>, lifter: String, step: RoutineStep, lb: Double, seq: Long? = null) =
        carry.note(run, lifter, step, lb, seq)

    @Test
    fun `a change reaches every step planned the same, the other side's item included`() {
        val run = listOf(step(1), step(2), step(1, item = 1), step(2, item = 1))
        note(run, "a", run[0], 60.0)
        assertEquals(listOf(60.0, 60.0, 60.0, 60.0), run.map { carry.weightFor("a", it) })
    }

    @Test
    fun `steps planned otherwise keep their own weight`() {
        val run = listOf(
            step(1), step(2, lb = 40.0), step(3, exercise = "row"), step(4, mode = "chains", pct = 20),
            step(5, block = "WARMUP")
        )
        note(run, "a", run[0], 60.0)
        assertEquals(listOf(60.0, null, null, null, null), run.map { carry.weightFor("a", it) })
    }

    @Test
    fun `each lifter has their own`() {
        val run = listOf(step(1), step(2))
        note(run, "a", run[0], 60.0)
        assertNull(carry.weightFor("b", run[1]))
        note(run, "b", run[0], 30.0)
        assertEquals(60.0, carry.weightFor("a", run[1]))
        assertEquals(30.0, carry.weightFor("b", run[1]))
    }

    @Test
    fun `the latest change wins, and the planned weight set again ends it`() {
        val run = listOf(step(1), step(2), step(3))
        note(run, "a", run[0], 60.0)
        note(run, "a", run[1], 55.0)
        assertEquals(55.0, carry.weightFor("a", run[2]))
        note(run, "a", run[1], 50.0)
        assertNull(carry.weightFor("a", run[2]))
    }

    @Test
    fun `the same routine started again starts at its planned weights`() {
        val run = listOf(step(1), step(2))
        val again = listOf(step(1), step(2))
        note(run, "a", run[0], 60.0)
        assertEquals(run, again)
        assertNull(carry.weightFor("a", again[0]))
        note(again, "a", again[0], 45.0)
        assertNull(carry.weightFor("a", run[1]))
        assertEquals(45.0, carry.weightFor("a", again[1]))
    }

    @Test
    fun `a refused change gives back the weight carried before it`() {
        val run = listOf(step(1), step(2))
        note(run, "a", run[0], 60.0, seq = 1)
        carry.refused(1)
        assertNull(carry.weightFor("a", run[1]))

        note(run, "a", run[0], 45.0, seq = 2)
        note(run, "a", run[0], 55.0, seq = 3)
        carry.refused(3)
        assertEquals(45.0, carry.weightFor("a", run[1]))

        // The planned weight set again, refused: the change before it still stands
        note(run, "a", run[0], 50.0, seq = 4)
        assertNull(carry.weightFor("a", run[1]))
        carry.refused(4)
        assertEquals(45.0, carry.weightFor("a", run[1]))
    }

    @Test
    fun `a refusal of another send leaves the latest change alone`() {
        val run = listOf(step(1), step(2))
        note(run, "a", run[0], 60.0, seq = 1)
        note(run, "a", run[0], 65.0, seq = 2)
        carry.refused(1)
        carry.refused(3)
        assertEquals(65.0, carry.weightFor("a", run[1]))
    }
}
