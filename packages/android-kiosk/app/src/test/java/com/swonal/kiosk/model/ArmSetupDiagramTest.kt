package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ArmSetupDiagramTest {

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

    private fun ArmDiagramArm.statuses() = listOf(heightStatus, rotationStatus, angleStatus)

    @Test
    fun `no active exercise gives a neutral diagram with no target`() {
        val s = ArmSetupDiagram.build(frame(9 to 9, 1 to 5, 0 to 3), ex = null)
        assertNull(s.target)
        assertNull(s.status)
        assertFalse(s.allMatched)
        assertTrue(s.left.statuses().all { it == ArmPartStatus.NEUTRAL })
        assertTrue(s.right.statuses().all { it == ArmPartStatus.NEUTRAL })
        assertTrue(s.left.used && s.right.used)
        // The live arms are still drawn where they are.
        assertEquals(1f, s.left.heightFraction)
        assertEquals("H9 R5 A3", s.right.label)
    }

    @Test
    fun `switching to no exercise drops the previous target`() {
        val before = ArmSetupDiagram.build(frame(4 to 4, 4 to 4, 2 to 2), row)
        assertEquals("H3–6 R4–5 A2", before.target?.text)
        val after = ArmSetupDiagram.build(frame(4 to 4, 4 to 4, 2 to 2), ex = null, previous = before)
        assertNull(after.target)
        assertFalse(after.allMatched)
    }

    @Test
    fun `both arms inside the allowed sets are all green and the diagram is matched`() {
        val s = ArmSetupDiagram.build(frame(5 to 3, 5 to 4, 2 to 2), row)
        assertTrue(s.left.statuses().all { it == ArmPartStatus.IN_SET })
        assertTrue(s.right.statuses().all { it == ArmPartStatus.IN_SET })
        assertTrue(s.left.matched && s.right.matched)
        assertTrue(s.allMatched)
        assertEquals(ArmAlignmentStatus.ALIGNED, s.status)
    }

    @Test
    fun `each part colours on its own`() {
        val s = ArmSetupDiagram.build(frame(4 to 8, 6 to 4, 2 to 3), row)
        assertEquals(
            listOf(ArmPartStatus.IN_SET, ArmPartStatus.ADJUST, ArmPartStatus.IN_SET),
            s.left.statuses()
        )
        assertEquals(
            listOf(ArmPartStatus.ADJUST, ArmPartStatus.IN_SET, ArmPartStatus.ADJUST),
            s.right.statuses()
        )
        assertFalse(s.left.matched || s.right.matched)
        assertFalse(s.allMatched)
    }

    @Test
    fun `the whole diagram follows the existing alignment rule, accessory aside`() {
        // Arms right, wrong attachment: diagram green (as the old box), status not ALIGNED (no chime yet).
        val s = ArmSetupDiagram.build(frame(4 to 4, 4 to 4, 2 to 2, accessory = "BAR"), row)
        assertTrue(s.allMatched)
        assertEquals(ArmAlignmentStatus.ADJUST, s.status)
    }

    @Test
    fun `an unlocked arm keeps per-part colours but is not matched`() {
        val s = ArmSetupDiagram.build(frame(4 to 4, 4 to 4, 2 to 2, rightUnlocked = true), row)
        assertTrue(s.right.unlocked)
        assertTrue(s.right.statuses().all { it == ArmPartStatus.IN_SET })
        assertFalse(s.right.matched)
        assertTrue(s.left.matched)
        assertFalse(s.allMatched)
        assertEquals(ArmAlignmentStatus.UNLOCKED, s.status)
    }

    @Test
    fun `one-arm move dims the idle arm`() {
        val ex = row.copy(unilateral = true)
        val leftWorking = ArmSetupDiagram.build(frame(4 to 9, 4 to 1, 2 to 0), ex)
        assertTrue(leftWorking.unilateral)
        assertTrue(leftWorking.left.used)
        assertFalse(leftWorking.right.used)
        assertTrue(leftWorking.right.statuses().all { it == ArmPartStatus.NEUTRAL })
        assertTrue(leftWorking.allMatched)

        val rightWorking = ArmSetupDiagram.build(frame(9 to 5, 1 to 5, 0 to 2), ex)
        assertFalse(rightWorking.left.used)
        assertTrue(rightWorking.right.used)
        assertTrue(rightWorking.allMatched)

        // Idle arm unlocked and moving doesn't matter.
        val idleUnlocked = ArmSetupDiagram.build(frame(4 to 2, 4 to 0, 2 to 1, rightUnlocked = true), ex)
        assertFalse(idleUnlocked.right.used)
        assertTrue(idleUnlocked.allMatched)
    }

    @Test
    fun `one-arm move with neither arm set shows the closer arm, both on a tie`() {
        val ex = row.copy(unilateral = true)
        // Left has height + rotation in set, right has nothing.
        val closer = ArmSetupDiagram.build(frame(4 to 9, 4 to 1, 4 to 0), ex)
        assertTrue(closer.left.used)
        assertFalse(closer.right.used)
        assertEquals(ArmPartStatus.ADJUST, closer.left.angleStatus)
        assertFalse(closer.allMatched)

        val tie = ArmSetupDiagram.build(frame(9 to 9, 1 to 1, 0 to 0), ex)
        assertTrue(tie.left.used && tie.right.used)
        assertTrue(tie.left.statuses().all { it == ArmPartStatus.ADJUST })
    }

    @Test
    fun `both arms set on a one-arm move keeps both lit`() {
        val s = ArmSetupDiagram.build(frame(4 to 4, 4 to 4, 2 to 2), row.copy(unilateral = true))
        assertTrue(s.left.used && s.right.used)
        assertTrue(s.allMatched)
    }

    @Test
    fun `height maps bottom notch to 0 and the V1 top notch to 1`() {
        assertEquals(0f, ArmSetupDiagram.heightFraction(1))
        assertEquals(0.5f, ArmSetupDiagram.heightFraction(5))
        assertEquals(1f, ArmSetupDiagram.heightFraction(9))
        assertEquals(0f, ArmSetupDiagram.heightFraction(0))
        assertEquals(1f, ArmSetupDiagram.heightFraction(12))
        assertEquals(9, ArmSetupDiagram.build(frame(4 to 4, 4 to 4, 2 to 2), row).railTop)
    }

    @Test
    fun `rail grows past 9 only when a reading or target needs it`() {
        val tall = ArmSetupDiagram.build(frame(4 to 4, 4 to 4, 2 to 2), row.copy(recommendedHeight = 12, allowedHeights = emptyList()))
        assertEquals(12, tall.railTop)
        assertEquals(listOf(1f), tall.target?.heightFractions)
        assertEquals(10, ArmSetupDiagram.build(frame(10 to 4, 4 to 4, 2 to 2), ex = null).railTop)
    }

    @Test
    fun `angle uses the measured V1 tilt and folded is straight down`() {
        assertEquals(0f, ArmSetupDiagram.angleDegrees(0))
        assertEquals(36f, ArmSetupDiagram.angleDegrees(1))
        assertEquals(135f, ArmSetupDiagram.angleDegrees(5))
        val degrees = (0..5).map { ArmSetupDiagram.angleDegrees(it) }
        assertEquals(degrees.sorted(), degrees)
        val s = ArmSetupDiagram.build(frame(4 to 4, 4 to 4, 0 to 2), row)
        assertTrue(s.left.folded)
        assertFalse(s.right.folded)
        assertEquals(ArmPartStatus.ADJUST, s.left.angleStatus)
    }

    @Test
    fun `rotation fan goes from stowed along the wall to straight out at R5`() {
        assertEquals(0f, ArmSetupDiagram.rotationDegrees(1))
        assertEquals(90f, ArmSetupDiagram.rotationDegrees(5))
        val degrees = (1..6).map { ArmSetupDiagram.rotationDegrees(it) }
        assertEquals(degrees.sorted(), degrees)
        assertEquals(degrees.distinct(), degrees)
        // Out-of-scale readings clamp instead of crashing (the daemon cache allows up to 7).
        assertEquals(ArmSetupDiagram.rotationDegrees(6), ArmSetupDiagram.rotationDegrees(7))
    }

    @Test
    fun `rotation fans face outward on each arm's side`() {
        // Canvas angles: 0 = right (+x), 90 = down, 180 = left.
        // Stowed (R1) runs along the wall toward the outside: left arm to the left, right arm to the right.
        assertEquals(180f, ArmSetupDiagram.fanCanvasAngle(ArmSetupDiagram.rotationDegrees(1), isLeft = true))
        assertEquals(0f, ArmSetupDiagram.fanCanvasAngle(ArmSetupDiagram.rotationDegrees(1), isLeft = false))
        // Straight out from the wall (R5) points down for both, and the two sides mirror each other.
        assertEquals(90f, ArmSetupDiagram.fanCanvasAngle(ArmSetupDiagram.rotationDegrees(5), isLeft = true))
        assertEquals(90f, ArmSetupDiagram.fanCanvasAngle(ArmSetupDiagram.rotationDegrees(5), isLeft = false))
        for (r in 1..6) {
            val d = ArmSetupDiagram.rotationDegrees(r)
            assertEquals(180f, ArmSetupDiagram.fanCanvasAngle(d, isLeft = true) + ArmSetupDiagram.fanCanvasAngle(d, isLeft = false))
        }
    }

    @Test
    fun `between notches (defensive, the daemon holds the last notch) keeps the last notch and is never in the set`() {
        val set = ArmSetupDiagram.build(frame(5 to 5, 5 to 5, 2 to 2), row)
        val moving = ArmSetupDiagram.build(frame(0 to 5, 0 to 5, 2 to 2, leftUnlocked = true), row, previous = set)
        assertTrue(moving.left.heightBetween && moving.left.rotationBetween)
        assertEquals(set.left.heightFraction, moving.left.heightFraction)
        assertEquals(set.left.rotationDeg, moving.left.rotationDeg)
        assertEquals(ArmPartStatus.ADJUST, moving.left.heightStatus)
        assertEquals(ArmPartStatus.ADJUST, moving.left.rotationStatus)
        assertEquals("H0 R0 A2", moving.left.label)

        // Still between on the next frame: the remembered notch survives.
        val stillMoving = ArmSetupDiagram.build(frame(0 to 5, 0 to 5, 2 to 2, leftUnlocked = true), row, previous = moving)
        assertEquals(set.left.heightFraction, stillMoving.left.heightFraction)
        assertEquals(set.left.rotationDeg, stillMoving.left.rotationDeg)

        // No history: bottom of the rail, stowed.
        val fresh = ArmSetupDiagram.build(frame(0 to 5, 0 to 5, 2 to 2), row)
        assertEquals(0f, fresh.left.heightFraction)
        assertEquals(ArmSetupDiagram.rotationDegrees(1), fresh.left.rotationDeg)
    }

    @Test
    fun `target lists every allowed value and the recommended one`() {
        val t = ArmSetupDiagram.build(frame(4 to 4, 4 to 4, 2 to 2), row).target!!
        assertEquals(listOf(3, 4, 5, 6).map { ArmSetupDiagram.heightFraction(it) }, t.heightFractions)
        assertEquals(ArmSetupDiagram.heightFraction(4), t.recommendedHeightFraction)
        assertEquals(listOf(70f, 90f), t.rotationDegs)
        assertEquals(70f, t.recommendedRotationDeg)
        assertEquals(listOf(56f), t.angleDegs)
        assertEquals(56f, t.recommendedAngleDeg)
        assertEquals("H3–6 R4–5 A2", t.text)
    }

    @Test
    fun `target key changes with the recommended values even when the allowed sets stay`() {
        val base = ArmSetupDiagram.targetKey(row)
        assertEquals(base, ArmSetupDiagram.targetKey(row.copy(notes = "new notes")))
        // H3–6 still allowed, recommended moves from 4 to 5: the ghost arm moves, so must the key.
        assertFalse(base == ArmSetupDiagram.targetKey(row.copy(recommendedHeight = 5)))
        assertFalse(base == ArmSetupDiagram.targetKey(row.copy(recommendedRotation = 5)))
        assertFalse(base == ArmSetupDiagram.targetKey(row.copy(allowedAngles = listOf(2, 3))))
        assertFalse(base == ArmSetupDiagram.targetKey(row.copy(unilateral = true)))
        assertEquals("H3–6 R4–5 A2", ArmSetupDiagram.build(frame(4 to 4, 4 to 4, 2 to 2), row).target?.text)
        assertEquals(
            ArmSetupDiagram.heightFraction(5),
            ArmSetupDiagram.build(frame(4 to 4, 4 to 4, 2 to 2), row.copy(recommendedHeight = 5)).target?.recommendedHeightFraction
        )
    }

    @Test
    fun `H R A numeric labels are hidden when the arm diagram is shown and shown only as text fallback`() {
        assertFalse(ArmSetupDiagram.shouldShowNumericLabels(diagramShown = true))
        assertTrue(ArmSetupDiagram.shouldShowNumericLabels(diagramShown = false))

        val aligned = ArmSetupDiagram.build(frame(4 to 4, 4 to 4, 2 to 2), row)
        assertEquals("ARMS SET", ArmSetupDiagram.headerText(aligned, diagramShown = true))
        assertEquals("ARMS SET  H3–6 R4–5 A2", ArmSetupDiagram.headerText(aligned, diagramShown = false))

        val adjust = ArmSetupDiagram.build(frame(9 to 4, 4 to 4, 2 to 2), row)
        assertEquals("ADJUST ARMS", ArmSetupDiagram.headerText(adjust, diagramShown = true))
        assertEquals("TARGET  H3–6 R4–5 A2", ArmSetupDiagram.headerText(adjust, diagramShown = false))

        val none = ArmSetupDiagram.build(frame(4 to 4, 4 to 4, 2 to 2), ex = null)
        assertEquals("NO MOVEMENT SELECTED", ArmSetupDiagram.headerText(none, diagramShown = true))
    }
}
