package com.swonal.kiosk.model

import com.swonal.kiosk.model.StepMark.CURRENT
import com.swonal.kiosk.model.StepMark.DONE
import com.swonal.kiosk.model.StepMark.PASSED
import com.swonal.kiosk.model.StepMark.SKIPPED
import com.swonal.kiosk.model.StepMark.UPCOMING
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RoutineProgressTest {

    private fun item(id: String, sets: Int, reps: Int = 10) =
        WorkoutBlockItem(exerciseId = id, sets = sets, targetReps = reps)

    /** Warm-up (1 move × 1) · circuit A,B,C × 3 · superset D(3),E(2) · straight sets F × 3. */
    private val blocks = listOf(
        WorkoutBlock("WARMUP", 30, listOf(item("w", 1, 12))),
        WorkoutBlock("CIRCUIT", 60, listOf(item("a", 3), item("b", 3), item("c", 3))),
        WorkoutBlock("SUPERSET", 45, listOf(item("d", 3), item("e", 2))),
        WorkoutBlock("STRAIGHT_SET", 90, listOf(item("f", 3, 8)))
    )
    private val steps = Units.flattenTemplateBlocks(blocks)

    private fun at(i: Int, logged: Set<Int> = (0 until i).toSet()) = RoutineProgress.from(steps, i, logged)!!

    @Test
    fun `flattened test routine has the expected order`() {
        // w | a b c a b c a b c | d e d e d | f f f
        assertEquals(1 + 9 + 5 + 3, steps.size)
        assertEquals(listOf("d", "e", "d", "e", "d"), steps.subList(10, 15).map { it.exerciseId })
    }

    @Test
    fun `no routine gives no progress`() {
        assertNull(RoutineProgress.from(emptyList(), 0))
    }

    @Test
    fun `first step is the warm-up, block 1 of 4, nothing done`() {
        val p = at(0)
        assertEquals(1, p.blockNumber)
        assertEquals(4, p.blockCount)
        assertEquals("WARMUP", p.blockType)
        assertTrue(p.roundIsSet)
        assertEquals(1, p.roundNumber)
        assertEquals(1, p.roundCount)
        assertEquals(1, p.stepNumber)
        assertEquals(18, p.stepCount)
        assertEquals(0f, p.fractionBefore)
        assertFalse(p.isLastStep)
        assertEquals(1, p.moves.size)
        assertEquals(listOf(CURRENT), p.moves[0].marks)
        assertEquals(12, p.moves[0].targetReps)
        assertEquals(listOf(1, 9, 5, 3), p.blocks.map { it.stepCount })
        assertEquals(listOf(true, false, false, false), p.blocks.map { it.isCurrent })
    }

    @Test
    fun `circuit round 1 move 1`() {
        val p = at(1)
        assertEquals(2, p.blockNumber)
        assertEquals("CIRCUIT", p.blockType)
        assertFalse(p.roundIsSet)
        assertEquals(1, p.roundNumber)
        assertEquals(3, p.roundCount)
        assertEquals(listOf("a", "b", "c"), p.moves.map { it.exerciseId })
        assertEquals(listOf(CURRENT, UPCOMING, UPCOMING), p.moves[0].marks)
        assertEquals(listOf(UPCOMING, UPCOMING, UPCOMING), p.moves[1].marks)
        assertEquals(listOf(1, 0, 0, 0), p.blocks.map { it.stepsBefore })
    }

    @Test
    fun `circuit round 2 move 3 marks the earlier rounds done`() {
        // Block 2 steps start at index 1: round 2 move 3 = 1 + 3 + 2 = 6.
        val p = at(6)
        assertEquals("c", steps[6].exerciseId)
        assertEquals(2, p.roundNumber)
        assertEquals(3, p.roundCount)
        assertEquals(listOf(DONE, DONE, UPCOMING), p.moves[0].marks)
        assertEquals(listOf(DONE, DONE, UPCOMING), p.moves[1].marks)
        assertEquals(listOf(DONE, CURRENT, UPCOMING), p.moves[2].marks)
        assertTrue(p.moves[2].isCurrent)
        assertFalse(p.moves[0].isFinished)
        assertEquals(7, p.stepNumber)
        assertEquals(6f / 18f, p.fractionBefore)
        assertEquals(listOf(1, 5, 0, 0), p.blocks.map { it.stepsBefore })
    }

    @Test
    fun `superset with uneven sets keeps each move's own set count`() {
        // d e d e d: index 10..14. Round 3 has only d.
        val r2e = at(13)
        assertEquals(3, r2e.blockNumber)
        assertEquals(2, r2e.roundNumber)
        assertEquals(3, r2e.roundCount)
        assertEquals(3, r2e.moves[0].sets)
        assertEquals(2, r2e.moves[1].sets)
        assertEquals(listOf(DONE, DONE, UPCOMING), r2e.moves[0].marks)
        assertEquals(listOf(DONE, CURRENT), r2e.moves[1].marks)

        val r3d = at(14)
        assertEquals(3, r3d.roundNumber)
        assertEquals(listOf(DONE, DONE, CURRENT), r3d.moves[0].marks)
        assertEquals(listOf(DONE, DONE), r3d.moves[1].marks)
        assertTrue(r3d.moves[1].isFinished)
    }

    @Test
    fun `straight sets count sets of the move and last step is flagged`() {
        val p = at(17)
        assertEquals(4, p.blockNumber)
        assertTrue(p.roundIsSet)
        assertEquals(3, p.roundNumber)
        assertEquals(3, p.roundCount)
        assertEquals(listOf(DONE, DONE, CURRENT), p.moves.single().marks)
        assertEquals(8, p.moves.single().targetReps)
        assertTrue(p.isLastStep)
        assertEquals(18, p.stepNumber)
        assertEquals(listOf(1, 9, 5, 2), p.blocks.map { it.stepsBefore })
    }

    @Test
    fun `straight-set block with two moves runs one move's sets then the next`() {
        val s = Units.flattenTemplateBlocks(
            listOf(WorkoutBlock("STRAIGHT_SET", 60, listOf(item("x", 2), item("y", 3))))
        )
        val p = RoutineProgress.from(s, 3, setOf(0, 1, 2))!! // x x y [y] y
        assertEquals(2, p.roundNumber)
        assertEquals(3, p.roundCount)
        assertEquals(listOf(DONE, DONE), p.moves[0].marks)
        assertEquals(listOf(DONE, CURRENT, UPCOMING), p.moves[1].marks)
        assertEquals(1, p.blockCount)
    }

    @Test
    fun `out of range index is clamped`() {
        assertEquals(18, RoutineProgress.from(steps, 99)!!.stepNumber)
        assertEquals(1, RoutineProgress.from(steps, -3)!!.stepNumber)
    }

    @Test
    fun `with set logs a stepped-past set shows as skipped and a logged later set as done`() {
        // Logged warm-up and circuit a1, skipped b1 with Next, now on c1; went back once and logged a2.
        val p = at(3, logged = setOf(0, 1, 4))
        assertEquals(listOf(DONE, DONE, UPCOMING), p.moves[0].marks)
        assertEquals(listOf(SKIPPED, UPCOMING, UPCOMING), p.moves[1].marks)
        assertEquals(listOf(CURRENT, UPCOMING, UPCOMING), p.moves[2].marks)
    }

    @Test
    fun `while the set logs are unknown a passed step is neither done nor skipped`() {
        val p = RoutineProgress.from(steps, 6)!!
        assertEquals(listOf(PASSED, PASSED, UPCOMING), p.moves[0].marks)
        assertEquals(listOf(PASSED, CURRENT, UPCOMING), p.moves[2].marks)
        assertFalse(p.moves[0].marks.contains(DONE))
        assertTrue(RoutineProgress.from(steps, 17)!!.moves.single().marks.none { it == DONE || it == SKIPPED })
    }

    @Test
    fun `with no set logged every passed step is skipped`() {
        assertEquals(listOf(SKIPPED, SKIPPED, UPCOMING), at(6, emptySet()).moves[0].marks)
    }

    @Test
    fun `block numbering skips empty blocks`() {
        val s = Units.flattenTemplateBlocks(
            listOf(
                WorkoutBlock("SUPERSET", 60, emptyList()),
                WorkoutBlock("CIRCUIT", 60, listOf(item("a", 0))),
                WorkoutBlock("STRAIGHT_SET", 60, listOf(item("z", 2)))
            )
        )
        val p = RoutineProgress.from(s, 0)!!
        assertEquals(1, p.blockNumber)
        assertEquals(1, p.blockCount)
        assertEquals(2, p.blocks.single().blockIndex)
    }

    /** w1 x1 (warm-up), then x1 x2 x3: the same move and set number twice. */
    private val repeated = Units.flattenTemplateBlocks(
        listOf(
            WorkoutBlock("WARMUP", 30, listOf(item("w", 1), item("x", 1))),
            WorkoutBlock("STRAIGHT_SET", 60, listOf(item("x", 3)))
        )
    )

    private fun log(id: String, n: Int, step: Int? = null) = SetLog(exerciseId = id, setNumber = n, stepIndex = step)

    @Test
    fun `a set saved with its step counts for that step`() {
        // The warm-up x was stepped past: x set 1 was logged on the work block
        assertEquals(setOf(2), RoutineProgress.loggedStepIndices(repeated, listOf(log("x", 1, step = 2))))
        // Twice on one step (both Work-In lifters) is still that one step
        assertEquals(setOf(2), RoutineProgress.loggedStepIndices(repeated, listOf(log("x", 1, 2), log("x", 1, 2))))
    }

    @Test
    fun `a set without a usable step is matched by exercise and set number, in order`() {
        assertEquals(setOf(0, 1), RoutineProgress.loggedStepIndices(repeated, listOf(log("w", 1), log("x", 1))))
        assertEquals(
            setOf(1, 2, 3),
            RoutineProgress.loggedStepIndices(repeated, listOf(log("x", 1), log("x", 1), log("x", 2), log("q", 1)))
        )
        // A step that isn't this exercise's (or doesn't exist) is not believed
        assertEquals(setOf(0), RoutineProgress.loggedStepIndices(repeated, listOf(log("w", 1, step = 3))))
        assertEquals(setOf(0), RoutineProgress.loggedStepIndices(repeated, listOf(log("w", 1, step = 99))))
        // One without a step never takes a step another set already names
        assertEquals(setOf(1, 2), RoutineProgress.loggedStepIndices(repeated, listOf(log("x", 1), log("x", 1, step = 1))))
        // A set number the routine doesn't have claims nothing.
        assertEquals(emptySet<Int>(), RoutineProgress.loggedStepIndices(repeated, listOf(log("w", 2))))
    }

    @Test
    fun `the move window shows everything that fits, else stays around the current move`() {
        assertEquals(0 until 5, RoutineProgress.moveWindow(5, current = 4, fit = 5, fitWithMore = 4))
        assertEquals(0 until 4, RoutineProgress.moveWindow(12, current = 0, fit = 5, fitWithMore = 4))
        assertEquals(5 until 9, RoutineProgress.moveWindow(12, current = 6, fit = 5, fitWithMore = 4))
        assertEquals(8 until 12, RoutineProgress.moveWindow(12, current = 11, fit = 5, fitWithMore = 4))
        // No current move in the block, and a card too narrow for even one chip
        assertEquals(0 until 4, RoutineProgress.moveWindow(12, current = -1, fit = 5, fitWithMore = 4))
        assertEquals(6 until 7, RoutineProgress.moveWindow(12, current = 6, fit = 0, fitWithMore = -1))
    }

    @Test
    fun `the compact line names block, round or set, and step`() {
        assertEquals("Block 2/4 · Round 2/3 · Step 7/18", at(6).compactLabel)
        assertEquals("Block 4/4 · Set 3/3 · Step 18/18", at(17).compactLabel)
        assertEquals("ROUND 2 OF 3", at(6).roundLabel)
        assertEquals("SET 3 OF 3", at(17).roundLabel)
    }

    @Test
    fun `a screen reader hears the position and, on the full card, each move's sets`() {
        val p = at(6, setOf(0, 1, 2, 3, 4))
        val head = "Routine progress: block 2 of 4, circuit, round 2 of 3, step 7 of 18, now Curl"
        val names = listOf("Press", "Row", "Curl")
        assertEquals(head, p.description(names, withMoves = false))
        assertEquals(
            "$head. Sets in this block. Press: 2 done, 1 to go. Row: 1 done, 1 skipped, 1 to go. " +
                "Curl: 1 done, 1 current, 1 to go",
            p.description(names, withMoves = true)
        )
        val unknown = RoutineProgress.from(steps, 6)!!.description(names, withMoves = true)
        assertTrue("Press: 2 passed, 1 to go" in unknown && "done" !in unknown, unknown)
    }

    @Test
    fun `the current block's fill stays inside its segment`() {
        assertEquals(50f, RoutineProgress.fillWidth(100f, 9f, 0.5f))
        assertEquals(9f, RoutineProgress.fillWidth(100f, 9f, 0.01f))
        // Many blocks: the segment is narrower than the round dot
        assertEquals(5f, RoutineProgress.fillWidth(5f, 9f, 1f))
    }

    @Test
    fun `block type labels`() {
        assertEquals("WARM-UP", RoutineProgress.blockTypeLabel("WARMUP"))
        assertEquals("STRAIGHT SETS", RoutineProgress.blockTypeLabel("STRAIGHT_SET"))
        assertEquals("SUPERSET", RoutineProgress.blockTypeLabel("SUPERSET"))
        assertEquals("CIRCUIT", RoutineProgress.blockTypeLabel("CIRCUIT"))
        assertEquals("DROP SET", RoutineProgress.blockTypeLabel("DROP_SET"))
    }

    /** Bench (2 sets) then a one-side move run per side (2 sets: 4 steps). */
    private val perSideSteps = Units.flattenTemplateBlocks(
        listOf(WorkoutBlock("STRAIGHT_SET", 60, listOf(item("bench", 2), item("pallof", 2)))),
        isOneSide = { it == "pallof" }
    )

    @Test
    fun `a per-side set shows as one set, current on either side, done once both sides are`() {
        // bench 1, bench 2, pallof 1 side 1, pallof 1 side 2, pallof 2 side 1, pallof 2 side 2
        assertEquals(listOf(null, null, 1, 2, 1, 2), perSideSteps.map { it.side })
        val pallof = { p: RoutineProgress -> p.moves.single { it.exerciseId == "pallof" } }
        val side1 = RoutineProgress.from(perSideSteps, 2, setOf(0, 1))!!
        assertEquals(2, pallof(side1).sets)
        assertEquals(listOf(CURRENT, UPCOMING), pallof(side1).marks)
        val side2 = RoutineProgress.from(perSideSteps, 3, setOf(0, 1, 2))!!
        assertEquals(listOf(CURRENT, UPCOMING), pallof(side2).marks)
        val nextSet = RoutineProgress.from(perSideSteps, 4, setOf(0, 1, 2, 3))!!
        assertEquals(listOf(DONE, CURRENT), pallof(nextSet).marks)
        // Side 2 of set 1 stepped past with Next: the set reads skipped, not done.
        val skipped = RoutineProgress.from(perSideSteps, 4, setOf(0, 1, 2))!!
        assertEquals(listOf(SKIPPED, CURRENT), pallof(skipped).marks)
        // Without set logs, a set behind the current step is only passed.
        assertEquals(listOf(PASSED, CURRENT), pallof(RoutineProgress.from(perSideSteps, 5)!!).marks)
    }

    private fun sideAt(i: Int, logged: Set<Int>?, own: Set<Int>? = logged) =
        RoutineProgress.from(perSideSteps, i, logged, own)!!.side

    @Test
    fun `a per-side step names its side and which sides are logged`() {
        // Not a per-side step: nothing
        assertNull(sideAt(0, emptySet()))
        val fresh = sideAt(2, setOf(0, 1))!!
        assertEquals("SIDE 1 OF 2", fresh.label)
        assertEquals("SIDE 1 OF 2", fresh.tag)
        assertEquals(listOf(false, false, false), listOf(fresh.side1Done, fresh.side2Done, fresh.awaitingSwitch))
        val second = sideAt(3, setOf(0, 1, 2))!!
        assertEquals("SIDE 2 OF 2", second.label)
        assertEquals(listOf(true, false, false), listOf(second.side1Done, second.side2Done, second.awaitingSwitch))
        // The other set's sides don't count for this one
        assertFalse(sideAt(4, setOf(0, 1, 2, 3))!!.side1Done)
        // Logs not read yet: nothing claimed
        assertFalse(sideAt(3, null)!!.side1Done)
    }

    @Test
    fun `a logged Side 1 still on screen awaits the switch until the lifter moves on`() {
        val held = sideAt(2, setOf(0, 1, 2))!!
        assertTrue(held.awaitingSwitch)
        assertTrue(held.side1Done)
        assertEquals("SIDE 1 OF 2 ✓", held.tag)
        assertTrue(PerSide.SIDE_1_DONE in held.description)
        // Not an order to press the button: with the weight already off, that would turn it on
        listOf(PerSide.SIDE_1_DONE, PerSide.SIDE_1_DONE_SHORT).forEach { assertTrue(Regex("With (the )?weight off, switch").containsMatchIn(it), it) }
        // Another lifter's Side 1 marks it done but asks them nothing
        val others = sideAt(2, setOf(2), own = emptySet())!!
        assertTrue(others.side1Done)
        assertFalse(others.awaitingSwitch)
        // Another lifter did both sides; this one has only done Side 1 and still has to switch
        val switching = sideAt(2, setOf(2, 3), own = setOf(2))!!
        assertTrue(switching.awaitingSwitch)
        // Their Side 2 is still to do: never shown or read out as done beside "switch sides"
        assertFalse(switching.side2Done)
        assertTrue("side 2 not done" in switching.description, switching.description)
    }

    @Test
    fun `going back to a logged side shows it done`() {
        val back = sideAt(2, setOf(2, 3))!!
        assertEquals(listOf(true, true, false), listOf(back.side1Done, back.side2Done, back.awaitingSwitch))
        val two = sideAt(3, setOf(2, 3))!!
        assertTrue(two.currentDone)
        assertEquals("SIDE 2 OF 2 ✓", two.tag)
    }

    @Test
    fun `the card's description carries the side facts`() {
        val names = listOf("Bench Press", "Pallof Press")
        val held = RoutineProgress.from(perSideSteps, 2, setOf(0, 1, 2))!!.description(names, withMoves = false)
        assertTrue(held.endsWith("now Pallof Press. Side 1 of 2, side 1 done, side 2 not done. " + PerSide.SIDE_1_DONE.removeSuffix(".")), held)
    }

    @Test
    fun `the current per-side chip is widened only when equal chips are too narrow`() {
        assertEquals(listOf(300f, 300f), RoutineProgress.chipWidths(610f, 10f, 2, 1, 210f))
        assertEquals(listOf(160f, 210f, 160f, 160f), RoutineProgress.chipWidths(720f, 10f, 4, 1, 210f))
        assertEquals(listOf(170f, 170f), RoutineProgress.chipWidths(350f, 10f, 2, -1, 210f))
        // Never more than half the row
        assertEquals(listOf(170f, 170f), RoutineProgress.chipWidths(350f, 10f, 2, 0, 210f))
        assertEquals(listOf(100f), RoutineProgress.chipWidths(100f, 10f, 1, 0, 210f))
    }
}
