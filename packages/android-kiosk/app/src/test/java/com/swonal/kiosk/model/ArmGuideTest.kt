package com.swonal.kiosk.model

import com.swonal.kiosk.model.ArmGuideVisibility.Phase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ArmGuideTest {

    private fun frame(
        h: Pair<Int, Int>,
        r: Pair<Int, Int>,
        a: Pair<Int, Int>,
        leftUnlocked: Boolean = false,
        rightUnlocked: Boolean = false,
        accessory: String = "HANDLES"
    ) = TelemetryFrame(
        accessory = accessory,
        armPositions = ArmPositions(
            height = ArmAxis(h.first, h.second),
            rotation = ArmAxis(r.first, r.second, leftUnlocked = leftUnlocked, rightUnlocked = rightUnlocked),
            angle = ArmAxis(a.first, a.second)
        )
    )

    private val row = Exercise(
        id = "ex-row",
        name = "Seated Row",
        muscleGroup = "Back",
        accessory = "HANDLES",
        recommendedHeight = 4,
        recommendedRotation = 4,
        recommendedAngle = 2,
        allowedHeights = listOf(3, 4, 5, 6),
        allowedRotations = listOf(4, 5)
    )

    private fun ArmGuideArm.statuses() = listOf(heightStatus, rotationStatus, angleStatus)

    @Test
    fun `every allowed value is a target`() {
        val s = ArmGuide.build(frame(4 to 4, 4 to 4, 2 to 2), row)
        assertEquals(listOf(3, 4, 5, 6), s.heights)
        assertEquals(listOf(4, 5), s.rotations)
        assertEquals(listOf(2), s.angles)
    }

    @Test
    fun `both arms inside the allowed sets are matched, whatever the attachment`() {
        val s = ArmGuide.build(frame(5 to 3, 5 to 4, 2 to 2, accessory = "BAR"), row)
        assertTrue((s.left.statuses() + s.right.statuses()).all { it == ArmPartStatus.IN_SET })
        assertTrue(s.left.matched && s.right.matched && s.allMatched)
    }

    @Test
    fun `each setting is judged on its own`() {
        val s = ArmGuide.build(frame(4 to 8, 6 to 4, 2 to 3), row)
        assertEquals(listOf(ArmPartStatus.IN_SET, ArmPartStatus.ADJUST, ArmPartStatus.IN_SET), s.left.statuses())
        assertEquals(listOf(ArmPartStatus.ADJUST, ArmPartStatus.IN_SET, ArmPartStatus.ADJUST), s.right.statuses())
        assertFalse(s.left.matched || s.right.matched || s.allMatched)
        assertEquals("Left arm: move rotation to 4–5", ArmGuide.describe(s, isLeft = true))
        assertEquals("Right arm: move height to 3–6, angle to 2", ArmGuide.describe(s, isLeft = false))
    }

    @Test
    fun `an unlocked arm in position still has to be locked`() {
        val s = ArmGuide.build(frame(4 to 4, 4 to 4, 2 to 2, rightUnlocked = true), row)
        assertTrue(s.right.needsLock)
        assertFalse(s.right.matched || s.allMatched)
        assertTrue(s.left.matched)
        assertEquals("Right arm: lock it", ArmGuide.describe(s, isLeft = false))
        // Unlocked and still on its way: moving comes first
        assertFalse(ArmGuide.build(frame(4 to 8, 4 to 4, 2 to 2, rightUnlocked = true), row).right.needsLock)
    }

    @Test
    fun `a one-arm move guides the arm that is set or closer, both on a tie`() {
        val ex = row.copy(unilateral = true)
        val left = ArmGuide.build(frame(4 to 9, 4 to 1, 2 to 0), ex)
        assertTrue(left.left.used && left.left.matched && left.allMatched)
        assertFalse(left.right.used || left.right.matched)
        assertTrue(left.right.statuses().all { it == ArmPartStatus.IDLE })

        // An idle arm that is unlocked and moving doesn't matter
        assertTrue(ArmGuide.build(frame(2 to 5, 0 to 5, 1 to 2, leftUnlocked = true), ex).allMatched)

        val closer = ArmGuide.build(frame(4 to 9, 4 to 1, 4 to 0), ex)
        assertTrue(closer.left.used && !closer.right.used && !closer.allMatched)

        val tie = ArmGuide.build(frame(9 to 9, 1 to 1, 0 to 0), ex)
        assertTrue(tie.left.used && tie.right.used && !tie.allMatched)

        val both = ArmGuide.build(frame(4 to 4, 4 to 4, 2 to 2), ex)
        assertTrue(both.left.matched && both.right.matched && both.allMatched)
    }

    @Test
    fun `an alternating move guides both arms until both are set`() {
        val ex = row.copy(unilateral = true, sides = ExerciseFields.SIDES_ALTERNATING)
        val left = ArmGuide.build(frame(4 to 9, 4 to 1, 2 to 0), ex)
        assertTrue(left.left.matched && left.right.used && !left.right.matched && !left.allMatched)
        val both = ArmGuide.build(frame(4 to 4, 4 to 4, 2 to 2), ex)
        assertTrue(both.left.used && both.right.used && both.allMatched)
    }

    @Test
    fun `between notches the pointer stays at the last notch and is never in the set`() {
        val set = ArmGuide.build(frame(5 to 5, 5 to 5, 2 to 2), row)
        val moving = ArmGuide.build(frame(0 to 5, 0 to 5, 2 to 2, leftUnlocked = true), row, set)
        assertEquals(5 to 5, moving.left.height to moving.left.rotation)
        assertEquals(ArmPartStatus.ADJUST, moving.left.heightStatus)
        assertEquals(ArmPartStatus.ADJUST, moving.left.rotationStatus)
        val still = ArmGuide.build(frame(0 to 5, 0 to 5, 2 to 2, leftUnlocked = true), row, moving)
        assertEquals(5 to 5, still.left.height to still.left.rotation)
        val fresh = ArmGuide.build(frame(0 to 5, 0 to 5, 2 to 2), row)
        assertEquals(1 to 2, fresh.left.height to fresh.left.rotation)
    }

    @Test
    fun `SAFETY a stored arm (rotation 1) is never set, even if the exercise asks for it`() {
        val ex = row.copy(recommendedRotation = 1, allowedRotations = emptyList())
        val stored = ArmGuide.build(frame(4 to 4, 1 to 2, 2 to 2), ex)
        assertEquals(listOf(2), stored.rotations, "the nearest position that locks")
        assertTrue(stored.left.stored && !stored.left.matched && !stored.allMatched)
        assertEquals(ArmPartStatus.ADJUST, stored.left.rotationStatus)
        assertEquals("Left arm: not latched, move rotation to 2", ArmGuide.describe(stored, isLeft = true))
        assertTrue(stored.right.matched && !stored.right.stored)

        val either = ArmGuide.build(frame(4 to 4, 1 to 1, 2 to 2), row.copy(recommendedRotation = 3, allowedRotations = listOf(1, 2, 3)))
        assertEquals(listOf(2, 3), either.rotations)
        assertFalse(either.left.matched || either.right.matched || either.allMatched)

        // Dropping the 1 must not let in a 2 nobody asked for
        assertEquals(listOf(4, 5), ArmPositionSets.rotationSet(row.copy(allowedRotations = listOf(1, 4, 5))))
    }

    @Test
    fun `simulated arms go to a rotation that counts as in position`() {
        assertEquals(4, ArmPositionSets.rotationTarget(row))
        assertEquals(2, ArmPositionSets.rotationTarget(row.copy(recommendedRotation = 1, allowedRotations = emptyList())))
        assertEquals(4, ArmPositionSets.rotationTarget(row.copy(recommendedRotation = 1, allowedRotations = listOf(1, 4, 5))))
    }

    @Test
    fun `a rotation reading past 6 is out of place, not stored`() {
        // The daemon passes detents 1 to 7 through
        val s = ArmGuide.build(frame(4 to 4, 7 to 4, 2 to 2), row)
        assertFalse(s.left.stored || s.left.matched)
        assertEquals("Left arm: move rotation to 4–5", ArmGuide.describe(s, isLeft = true))
    }

    @Test
    fun `an arm the move does not use is read out while it is being moved`() {
        val s = ArmGuide.build(frame(4 to 4, 4 to 4, 2 to 2), row).let { it.copy(left = it.left.copy(used = false)) }
        assertEquals("Left arm not used", ArmGuide.describe(s, isLeft = true))
        assertEquals("Left arm: height 4, rotation 4, angle 2", ArmGuide.describe(s, isLeft = true, moving = true))
    }

    @Test
    fun `the rail grows past 9 only when a reading or target needs it`() {
        assertEquals(9, ArmGuide.build(frame(4 to 4, 4 to 4, 2 to 2), row).railTop)
        val high = ArmGuide.build(frame(10 to 4, 4 to 4, 2 to 2), row)
        assertEquals(10, high.railTop)
        assertEquals(10, ArmGuide.build(frame(0 to 4, 4 to 4, 2 to 2), row, high).railTop, "between notches")
        assertEquals(12, ArmGuide.build(frame(4 to 4, 4 to 4, 2 to 2), row.copy(recommendedHeight = 12, allowedHeights = emptyList())).railTop)
    }

    // --- When the guides are up ---

    @Test
    fun `the guides come up when an arm has to move and go once it is set`() {
        val v = ArmGuideVisibility()
        assertEquals(Phase.SHOWN, v.update("a", allMatched = false, live = true))
        assertEquals(Phase.SET, v.update("a", allMatched = true, live = true))
        // Later frames don't cut the fade short
        assertEquals(Phase.SET, v.update("a", allMatched = true, live = true))
        // An arm knocked out of place brings them back
        assertEquals(Phase.SHOWN, v.update("a", allMatched = false, live = true))
    }

    @Test
    fun `arms already in position show nothing`() {
        val v = ArmGuideVisibility()
        assertEquals(Phase.HIDDEN, v.update("a", allMatched = true, live = true))
        assertEquals(Phase.HIDDEN, v.update(null, allMatched = false, live = true))
        // The next exercise needs a move, the one after it doesn't
        assertEquals(Phase.SHOWN, v.update("b", allMatched = false, live = true))
        assertEquals(Phase.HIDDEN, v.update("c", allMatched = true, live = true))
    }

    @Test
    fun `SAFETY weight on or stale readings hide the guides in every state`() {
        listOf(false, true).forEach { matched ->
            listOf(0, 1, 2).forEach { taps ->
                val v = ArmGuideVisibility()
                v.update("a", matched, live = true)
                repeat(taps) {
                    v.toggle()
                    v.update("a", matched, live = true)
                }
                assertEquals(Phase.HIDDEN, v.update("a", matched, live = false), "matched=$matched taps=$taps")
                // A tap while the weight is on does nothing, now or later
                v.toggle()
                assertEquals(Phase.HIDDEN, v.update("a", matched, live = false))
            }
        }
        val fading = ArmGuideVisibility()
        fading.update("a", allMatched = false, live = true)
        fading.update("a", allMatched = true, live = true)
        assertEquals(Phase.HIDDEN, fading.update("a", allMatched = true, live = false))
        assertEquals(Phase.HIDDEN, fading.update("a", allMatched = true, live = true))
    }

    @Test
    fun `hiding the guides lasts for the exercise`() {
        val v = ArmGuideVisibility()
        v.update("a", allMatched = false, live = true)
        v.toggle()
        assertEquals(Phase.HIDDEN, v.update("a", allMatched = false, live = true))
        v.update("a", allMatched = false, live = false)
        assertEquals(Phase.HIDDEN, v.update("a", allMatched = false, live = true))
        assertEquals(Phase.SHOWN, v.update("b", allMatched = false, live = true))
    }

    private val hold = ArmGuideVisibility.MOVE_HOLD_MS

    private fun arms(height: Int = 4, unlocked: Boolean = false, rotation: Int = 4, rightHeight: Int = 4) =
        frame(height to rightHeight, rotation to 4, 2 to 2, leftUnlocked = unlocked).armPositions

    @Test
    fun `moving an arm brings the guides up even when it stays in position`() {
        val v = ArmGuideVisibility()
        assertEquals(Phase.HIDDEN, v.update("a", true, true, arms(), 0))
        assertEquals(Phase.SHOWN, v.update("a", true, true, arms(height = 5), 100))
        assertEquals(Phase.SHOWN, v.update("a", true, true, arms(height = 5), 100 + hold - 1))
        assertEquals(Phase.SET, v.update("a", true, true, arms(height = 5), 100 + hold))
        // Moved again while they fade
        assertEquals(Phase.SHOWN, v.update("a", true, true, arms(height = 6), 200 + hold))
    }

    @Test
    fun `an unlocked arm keeps the guides up until it locks, a stored one does not`() {
        val v = ArmGuideVisibility()
        v.update(null, true, true, arms(), 0)
        assertEquals(Phase.SHOWN, v.update(null, true, true, arms(unlocked = true), 10))
        assertEquals(Phase.SHOWN, v.update(null, true, true, arms(unlocked = true), 10 * hold))
        assertEquals(Phase.SHOWN, v.update(null, true, true, arms(), 10 * hold + 1))
        assertEquals(Phase.SET, v.update(null, true, true, arms(), 11 * hold + 1))

        val stored = ArmGuideVisibility()
        assertEquals(Phase.HIDDEN, stored.update(null, true, true, arms(unlocked = true, rotation = 1), 0))
        assertEquals(Phase.HIDDEN, stored.update(null, true, true, arms(unlocked = true, rotation = 1), 100))
    }

    @Test
    fun `moving an arm brings hidden guides back, and they can be hidden during the move`() {
        val v = ArmGuideVisibility()
        v.update("a", false, true, arms(), 0)
        v.toggle()
        assertEquals(Phase.HIDDEN, v.update("a", false, true, arms(), 10))
        assertEquals(Phase.SHOWN, v.update("a", false, true, arms(height = 5), 20))
        v.toggle()
        assertEquals(Phase.HIDDEN, v.update("a", false, true, arms(height = 5), 30))
        assertEquals(Phase.HIDDEN, v.update("a", false, true, arms(height = 6), 40))
    }

    @Test
    fun `guides hidden during one arm's move come back when the other arm starts to move`() {
        val v = ArmGuideVisibility()
        v.update("a", true, true, arms(), 0)
        assertEquals(Phase.SHOWN, v.update("a", true, true, arms(height = 5), 10))
        v.toggle()
        assertEquals(Phase.HIDDEN, v.update("a", true, true, arms(height = 5), 20))
        assertEquals(Phase.SHOWN, v.update("a", true, true, arms(height = 5, rightHeight = 5), 30))
    }

    @Test
    fun `guides hidden while an arm is unlocked stay hidden over a gap in the readings`() {
        val v = ArmGuideVisibility()
        val loose = arms(unlocked = true)
        assertEquals(Phase.SHOWN, v.update("a", false, true, loose, 0))
        v.toggle()
        assertEquals(Phase.HIDDEN, v.update("a", false, true, loose, 10))
        assertEquals(Phase.HIDDEN, v.update("a", false, false, loose, 20))
        assertEquals(Phase.HIDDEN, v.update("a", false, true, loose, 30))
        // Locked, then moved again: a new move
        v.update("a", false, true, arms(), 40)
        assertEquals(Phase.HIDDEN, v.update("a", false, true, arms(), 50 + hold))
        assertEquals(Phase.SHOWN, v.update("a", false, true, arms(height = 5), 60 + hold))
    }

    @Test
    fun `an arm unlocked during a gap in the readings brings hidden guides back`() {
        val v = ArmGuideVisibility()
        v.update("a", true, true, arms(), 0)
        v.update("a", true, true, arms(height = 5), 10)
        v.toggle()
        assertEquals(Phase.HIDDEN, v.update("a", true, true, arms(height = 5), 20))
        assertEquals(Phase.HIDDEN, v.update("a", true, false, arms(height = 5), 30))
        assertEquals(Phase.SHOWN, v.update("a", true, true, arms(height = 5, unlocked = true), 40))
    }

    @Test
    fun `guides hidden during a move still count as moving, so its end is noticed`() {
        val v = ArmGuideVisibility()
        v.update("a", true, true, arms(), 0)
        v.update("a", true, true, arms(height = 5), 10)
        v.toggle()
        assertEquals(Phase.HIDDEN, v.update("a", true, true, arms(height = 5), 20))
        assertTrue(v.leftMoving)
        v.update("a", true, true, arms(height = 5), 10 + hold)
        assertFalse(v.leftMoving)
        assertEquals(Phase.SHOWN, v.update("a", true, true, arms(height = 6), 20 + hold))
    }

    @Test
    fun `with no exercise a tap hides the guides of a move, and shows none without one`() {
        val v = ArmGuideVisibility()
        v.update(null, true, true, arms(), 0)
        v.toggle()
        assertEquals(Phase.HIDDEN, v.update(null, true, true, arms(), 10))
        assertEquals(Phase.SHOWN, v.update(null, true, true, arms(height = 5), 20))
        v.toggle()
        assertEquals(Phase.HIDDEN, v.update(null, true, true, arms(height = 5), 30))
        // The move is over: still hidden, until the next one
        assertEquals(Phase.HIDDEN, v.update(null, true, true, arms(height = 5), 30 + 2 * hold))
        assertEquals(Phase.SHOWN, v.update(null, true, true, arms(height = 6), 40 + 2 * hold))
    }

    @Test
    fun `SAFETY a moved or unlocked arm never brings the guides up with the weight on`() {
        val v = ArmGuideVisibility()
        v.update("a", true, true, arms(), 0)
        assertEquals(Phase.SHOWN, v.update("a", true, true, arms(height = 5, unlocked = true), 10))
        assertEquals(Phase.HIDDEN, v.update("a", true, false, arms(height = 6, unlocked = true), 20))
        // What changed under load is not a move once the weight is off
        assertEquals(Phase.HIDDEN, v.update("a", true, true, arms(height = 7), 30))
    }

    @Test
    fun `the idle arm of a one-arm move is guided only while it is moved`() {
        val v = ArmGuideVisibility()
        v.update("a", true, true, arms(), 0)
        v.update("a", true, true, arms(rightHeight = 5), 10)
        assertEquals(false to true, v.leftMoving to v.rightMoving)
        v.update("a", true, true, arms(rightHeight = 5), 10 + hold)
        assertEquals(Phase.SET to true, v.phase to v.rightMoving)
        v.update("a", true, false, arms(rightHeight = 5), 20 + hold)
        assertEquals(false, v.rightMoving)
    }

    @Test
    fun `with no exercise the guides show where the arms are, with no targets`() {
        val s = ArmGuide.build(frame(5 to 0, 3 to 4, 0 to 2, leftUnlocked = true), null)
        assertEquals(emptyList<Int>(), s.heights + s.rotations + s.angles)
        assertEquals(List(3) { ArmPartStatus.IDLE }, s.left.statuses())
        assertEquals(listOf(true, false, true, true), listOf(s.allMatched, s.left.matched, s.left.needsLock, s.right.used))
        assertEquals("Left arm: height 5, rotation 3, angle 0, lock it", ArmGuide.describe(s, isLeft = true))
        // Between notches the pointer stays where it was
        assertEquals(5, ArmGuide.build(frame(0 to 0, 3 to 4, 0 to 2), null, s).left.height)
    }

    @Test
    fun `guides brought back by hand still fade once the arms are set, and not over the next set`() {
        val v = ArmGuideVisibility()
        v.update("a", allMatched = false, live = true)
        repeat(2) {
            v.toggle()
            v.update("a", allMatched = false, live = true)
        }
        assertEquals(Phase.SHOWN, v.phase)
        assertEquals(Phase.SET, v.update("a", allMatched = true, live = true))

        // Shown with the arms already set: up until the weight goes on
        v.toggle()
        assertEquals(Phase.SHOWN, v.update("a", allMatched = true, live = true))
        assertEquals(Phase.SHOWN, v.update("a", allMatched = true, live = true))
        assertEquals(Phase.HIDDEN, v.update("a", allMatched = true, live = false))
        assertEquals(Phase.HIDDEN, v.update("a", allMatched = true, live = true))
    }
}
