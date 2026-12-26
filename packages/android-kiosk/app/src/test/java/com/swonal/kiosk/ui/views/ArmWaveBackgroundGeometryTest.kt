package com.swonal.kiosk.ui.views

import com.swonal.kiosk.net.ArmGuideStyle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ArmWaveBackgroundGeometryTest {

    @Test
    fun `nearestTarget picks closest allowed notch`() {
        assertEquals(4, ArmWaveBackgroundView.nearestTarget(3, listOf(4, 6), fallback = 5))
        assertEquals(6, ArmWaveBackgroundView.nearestTarget(6, listOf(4, 6), fallback = 5))
        assertEquals(5, ArmWaveBackgroundView.nearestTarget(3, emptyList(), fallback = 5))
    }

    @Test
    fun `heightToY maps bottom notch low and top notch high`() {
        val bottom = ArmWaveBackgroundView.heightToY(1f, railTop = 9, viewHeight = 1920f)
        val mid = ArmWaveBackgroundView.heightToY(5f, railTop = 9, viewHeight = 1920f)
        val top = ArmWaveBackgroundView.heightToY(9f, railTop = 9, viewHeight = 1920f)
        assertTrue(bottom > mid && mid > top, "Expected bottom($bottom) > mid($mid) > top($top)")
    }

    @Test
    fun `computeCrestPoint sweeps tip upward for A5 and downward for A1 while staying shallow`() {
        val w = 1080f
        val h = 1920f
        val centerY = ArmWaveBackgroundView.heightToY(5f, railTop = 9, viewHeight = h)
        val outUp = FloatArray(2)
        val outLevel = FloatArray(2)
        val outDown = FloatArray(2)

        ArmWaveBackgroundView.computeCrestPoint(
            s = centerY, centerY = centerY, viewWidth = w, viewHeight = h,
            rotation = 5f, angle = 5f, maxDepthFrac = ArmWaveBackgroundView.MAX_DEPTH_FRAC,
            timeSec = 0f, phaseOffset = 0f, depthScale = 1f, outXY = outUp
        )
        ArmWaveBackgroundView.computeCrestPoint(
            s = centerY, centerY = centerY, viewWidth = w, viewHeight = h,
            rotation = 5f, angle = 3f, maxDepthFrac = ArmWaveBackgroundView.MAX_DEPTH_FRAC,
            timeSec = 0f, phaseOffset = 0f, depthScale = 1f, outXY = outLevel
        )
        ArmWaveBackgroundView.computeCrestPoint(
            s = centerY, centerY = centerY, viewWidth = w, viewHeight = h,
            rotation = 5f, angle = 1f, maxDepthFrac = ArmWaveBackgroundView.MAX_DEPTH_FRAC,
            timeSec = 0f, phaseOffset = 0f, depthScale = 1f, outXY = outDown
        )

        // Tip Y sweeps noticeably upward (smaller Y) for A5 and downward (larger Y) for A1
        assertTrue(outUp[1] < outLevel[1] - 40f, "A5 tip should sweep sharply upward: ${outUp[1]} vs ${outLevel[1]}")
        assertTrue(outDown[1] > outLevel[1] + 40f, "A1 tip should sweep sharply downward: ${outDown[1]} vs ${outLevel[1]}")
        // Depth remains sleek and edge-hugging (< 25% of width)
        assertTrue(outLevel[0] < w * 0.25f, "Crest depth should stay shallow: ${outLevel[0]}")
    }

    @Test
    fun `computeCrestPoint keeps y strictly monotonic at 1px resolution across all angles and rotations`() {
        val w = 1080f
        val h = 1920f
        val centerY = ArmWaveBackgroundView.heightToY(5f, railTop = 9, viewHeight = h)
        val out = FloatArray(2)
        for (rot in 2..6) {
            for (ang in 1..5) {
                var prevY = -1f
                for (sInt in 0..1920) {
                    ArmWaveBackgroundView.computeCrestPoint(
                        s = sInt.toFloat(), centerY = centerY, viewWidth = w, viewHeight = h,
                        rotation = rot.toFloat(), angle = ang.toFloat(),
                        maxDepthFrac = ArmWaveBackgroundView.MAX_DEPTH_FRAC,
                        timeSec = 1.2f, phaseOffset = 0f, depthScale = 1f, outXY = out
                    )
                    assertTrue(out[1] >= prevY, "Non-monotonic Y at rot=$rot ang=$ang s=$sInt: ${out[1]} < $prevY")
                    prevY = out[1]
                }
            }
        }
    }

    @Test
    fun `bilateral alignment exits only the matched arm while keeping the other arm visible`() {
        val leftAnim = ArmWaveBackgroundView.SideAnim()
        val rightAnim = ArmWaveBackgroundView.SideAnim()

        fun makeArm(h: Int, matched: Boolean) = com.swonal.kiosk.model.ArmGuideArm(
            height = h,
            rotation = 4,
            angle = 3,
            heightStatus = if (matched) com.swonal.kiosk.model.ArmPartStatus.IN_SET else com.swonal.kiosk.model.ArmPartStatus.ADJUST,
            rotationStatus = com.swonal.kiosk.model.ArmPartStatus.IN_SET,
            angleStatus = com.swonal.kiosk.model.ArmPartStatus.IN_SET,
            unlocked = false,
            used = true,
            matched = matched
        )

        val bothOff = com.swonal.kiosk.model.ArmGuideState(
            heights = listOf(5), rotations = listOf(4), angles = listOf(3),
            left = makeArm(8, matched = false),
            right = makeArm(2, matched = false),
            railTop = 9,
            allMatched = false
        )
        ArmWaveBackgroundView.syncSideTargets(leftAnim, bothOff.left, bothOff, railTop = 9)
        ArmWaveBackgroundView.syncSideTargets(rightAnim, bothOff.right, bothOff, railTop = 9)
        repeat(40) {
            ArmWaveBackgroundView.stepSideAnim(leftAnim, 0.033f)
            ArmWaveBackgroundView.stepSideAnim(rightAnim, 0.033f)
        }
        assertTrue(leftAnim.isVisuallyPresent && rightAnim.isVisuallyPresent)

        // Now only left arm matches; right arm is still misaligned
        val leftOnly = bothOff.copy(left = makeArm(5, matched = true))
        ArmWaveBackgroundView.syncSideTargets(leftAnim, leftOnly.left, leftOnly, railTop = 9)
        ArmWaveBackgroundView.syncSideTargets(rightAnim, leftOnly.right, leftOnly, railTop = 9)
        repeat(80) {
            ArmWaveBackgroundView.stepSideAnim(leftAnim, 0.033f)
            ArmWaveBackgroundView.stepSideAnim(rightAnim, 0.033f)
        }

        assertTrue(!leftAnim.isVisuallyPresent, "Matched left arm should have merged and exited")
        assertTrue(rightAnim.isVisuallyPresent, "Unmatched right arm must stay visible")
        assertTrue(rightAnim.visibility > 0.95f && rightAnim.slideProgress > 0.95f)
    }

    @Test
    fun `unused arm on unilateral exercise exits without merging green`() {
        val rightAnim = ArmWaveBackgroundView.SideAnim()
        val initialArm = com.swonal.kiosk.model.ArmGuideArm(
            height = 2, rotation = 4, angle = 3,
            heightStatus = com.swonal.kiosk.model.ArmPartStatus.ADJUST,
            rotationStatus = com.swonal.kiosk.model.ArmPartStatus.IN_SET,
            angleStatus = com.swonal.kiosk.model.ArmPartStatus.IN_SET,
            unlocked = false, used = true, matched = false
        )
        val stateBoth = com.swonal.kiosk.model.ArmGuideState(
            heights = listOf(5), rotations = listOf(4), angles = listOf(3),
            left = initialArm, right = initialArm, railTop = 9, allMatched = false
        )
        ArmWaveBackgroundView.syncSideTargets(rightAnim, stateBoth.right, stateBoth, railTop = 9)
        repeat(40) { ArmWaveBackgroundView.stepSideAnim(rightAnim, 0.033f) }
        assertTrue(rightAnim.isVisuallyPresent)

        // Left arm became the working arm; right arm becomes unused (matched == false)
        val unusedRight = initialArm.copy(used = false, matched = false)
        val stateUnused = stateBoth.copy(right = unusedRight)
        ArmWaveBackgroundView.syncSideTargets(rightAnim, stateUnused.right, stateUnused, railTop = 9)
        repeat(80) { ArmWaveBackgroundView.stepSideAnim(rightAnim, 0.033f) }

        assertTrue(!rightAnim.aligned, "Unused arm must not be marked aligned")
        assertEquals(0f, rightAnim.mergeT, "Unused arm must exit without green merge")
        assertTrue(!rightAnim.isVisuallyPresent, "Unused arm should have exited off screen")
    }

    @Test
    fun `height range plateau holds full crest depth across H3-6 and stays 1px monotonic`() {
        val w = 1080f
        val h = 1920f
        val topY = ArmWaveBackgroundView.heightToY(6f, railTop = 9, viewHeight = h)
        val bottomY = ArmWaveBackgroundView.heightToY(3f, railTop = 9, viewHeight = h)
        val out = FloatArray(2)

        // Every point inside the H3..H6 plateau gets full crest amplitude
        val atH4 = FloatArray(2)
        val atH5 = FloatArray(2)
        ArmWaveBackgroundView.computeRangeCrestPoint(
            s = ArmWaveBackgroundView.heightToY(4f, 9, h), topY = topY, bottomY = bottomY,
            viewWidth = w, viewHeight = h, rotation = 5f, angle = 3f,
            maxDepthFrac = ArmWaveBackgroundView.MAX_DEPTH_FRAC,
            timeSec = 0f, phaseOffset = 0f, depthScale = 1f, outXY = atH4
        )
        ArmWaveBackgroundView.computeRangeCrestPoint(
            s = ArmWaveBackgroundView.heightToY(5f, 9, h), topY = topY, bottomY = bottomY,
            viewWidth = w, viewHeight = h, rotation = 5f, angle = 3f,
            maxDepthFrac = ArmWaveBackgroundView.MAX_DEPTH_FRAC,
            timeSec = 0f, phaseOffset = 0f, depthScale = 1f, outXY = atH5
        )
        assertTrue(atH4[0] > w * 0.14f && atH5[0] > w * 0.14f, "Plateau should hold full crest depth across H4..H5")

        // 1px monotonicity across the entire height for steep A1 & A5 angles on a plateau
        for (ang in listOf(1f, 5f)) {
            var prevY = -1f
            for (sInt in 0..1920) {
                ArmWaveBackgroundView.computeRangeCrestPoint(
                    s = sInt.toFloat(), topY = topY, bottomY = bottomY,
                    viewWidth = w, viewHeight = h, rotation = 6f, angle = ang,
                    maxDepthFrac = ArmWaveBackgroundView.MAX_DEPTH_FRAC,
                    timeSec = 0.5f, phaseOffset = 0f, depthScale = 1f, outXY = out
                )
                assertTrue(out[1] >= prevY, "Plateau non-monotonic at ang=$ang s=$sInt: ${out[1]} < $prevY")
                prevY = out[1]
            }
        }
    }

    @Test
    fun `alternating breath oscillates out of phase when active and returns 1 when inactive`() {
        assertEquals(1f, ArmWaveBackgroundView.alternatingBreathMultiplier(isLeft = true, active = false, timeSec = 0.6f))
        assertEquals(1f, ArmWaveBackgroundView.alternatingBreathMultiplier(isLeft = false, active = false, timeSec = 0.6f))
        val l = ArmWaveBackgroundView.alternatingBreathMultiplier(isLeft = true, active = true, timeSec = 0.65f)
        val r = ArmWaveBackgroundView.alternatingBreathMultiplier(isLeft = false, active = true, timeSec = 0.65f)
        assertTrue(l > 0.9f && r < 0.6f, "Expected opposite breathing phases: l=$l r=$r")
    }

    @Test
    fun `nextOtherUnilateralInBlock picks next distinct one-side move in same block only`() {
        val pallof = com.swonal.kiosk.model.Exercise(
            id = "pallof", name = "Half Kneeling Pallof Press", muscleGroup = "Core",
            recommendedHeight = 4, recommendedRotation = 4, recommendedAngle = 3,
            unilateral = true, sides = com.swonal.kiosk.model.ExerciseFields.SIDES_ONE_SIDE
        )
        val deadBug = com.swonal.kiosk.model.Exercise(
            id = "deadbug", name = "Resisted Dead Bug", muscleGroup = "Core",
            recommendedHeight = 1, recommendedRotation = 4, recommendedAngle = 1,
            unilateral = true, sides = com.swonal.kiosk.model.ExerciseFields.SIDES_ALTERNATING
        )
        val singleArmRow = com.swonal.kiosk.model.Exercise(
            id = "row1", name = "Single-Arm Row", muscleGroup = "Back",
            recommendedHeight = 1, recommendedRotation = 2, recommendedAngle = 1,
            unilateral = true, sides = com.swonal.kiosk.model.ExerciseFields.SIDES_ONE_SIDE
        )
        fun step(block: Int, exId: String) = com.swonal.kiosk.model.RoutineStep(
            blockIndex = block, blockType = "CIRCUIT", itemIndex = 0, exerciseId = exId,
            setNumber = 1, totalSetsInItem = 3, targetReps = 10, targetWeightLb = 20.0,
            mode = "standard", modifierPct = 0, restSeconds = 30
        )
        val steps = listOf(step(0, "pallof"), step(0, "deadbug"), step(0, "row1"))
        val next = ArmWaveBackgroundView.nextOtherUnilateralInBlock(
            activeExercise = pallof,
            routineSteps = steps,
            currentStepIdx = 0,
            exercises = listOf(pallof, deadBug, singleArmRow)
        )
        assertEquals("row1", next?.id, "Should skip alternating deadBug and pick one-side row1 in same block")
    }

    @Test
    fun `alternating exercises require both arms even though unilateral flag is true`() {
        val deadBug = com.swonal.kiosk.model.Exercise(
            id = "deadbug", name = "Resisted Dead Bug", muscleGroup = "Core",
            recommendedHeight = 1, recommendedRotation = 4, recommendedAngle = 1,
            unilateral = true, sides = com.swonal.kiosk.model.ExerciseFields.SIDES_ALTERNATING
        )
        val frame = com.swonal.kiosk.model.TelemetryFrame(
            armPositions = com.swonal.kiosk.model.ArmPositions(
                height = com.swonal.kiosk.model.ArmAxis(left = 5, right = 1),
                rotation = com.swonal.kiosk.model.ArmAxis(left = 4, right = 4),
                angle = com.swonal.kiosk.model.ArmAxis(left = 3, right = 1)
            )
        )
        val alignment = com.swonal.kiosk.model.ArmAlignmentHelper.evaluate(frame, deadBug)
        assertTrue(alignment.rightMatched && !alignment.leftMatched)
        assertTrue(!alignment.armsMatched, "Alternating move must not be aligned with only one arm matched")

        val guide = com.swonal.kiosk.model.ArmGuide.build(frame, deadBug)
        assertTrue(guide.left.used && !guide.left.matched, "Unmatched left arm must remain guided on alternating move")
        assertTrue(guide.right.used && guide.right.matched)
    }

    @Test
    fun `contiguousRunBounds does not bridge gaps in accepted heights`() {
        assertEquals(3 to 6, ArmWaveBackgroundView.contiguousRunBounds(4, listOf(3, 4, 5, 6)))
        assertEquals(4 to 4, ArmWaveBackgroundView.contiguousRunBounds(4, listOf(4, 6)))
        assertEquals(6 to 6, ArmWaveBackgroundView.contiguousRunBounds(6, listOf(4, 6)))
    }

    @Test
    fun `nextOtherUnilateralInBlock does not wrap back into completed steps`() {
        val pallof = com.swonal.kiosk.model.Exercise(
            id = "pallof", name = "Half Kneeling Pallof Press", muscleGroup = "Core",
            recommendedHeight = 4, recommendedRotation = 4, recommendedAngle = 3,
            unilateral = true, sides = com.swonal.kiosk.model.ExerciseFields.SIDES_ONE_SIDE
        )
        val row1 = com.swonal.kiosk.model.Exercise(
            id = "row1", name = "Single-Arm Row", muscleGroup = "Back",
            recommendedHeight = 1, recommendedRotation = 2, recommendedAngle = 1,
            unilateral = true, sides = com.swonal.kiosk.model.ExerciseFields.SIDES_ONE_SIDE
        )
        fun step(block: Int, exId: String) = com.swonal.kiosk.model.RoutineStep(
            blockIndex = block, blockType = "CIRCUIT", itemIndex = 0, exerciseId = exId,
            setNumber = 1, totalSetsInItem = 3, targetReps = 10, targetWeightLb = 20.0,
            mode = "standard", modifierPct = 0, restSeconds = 30
        )
        val steps = listOf(step(0, "pallof"), step(0, "row1"))
        val next = ArmWaveBackgroundView.nextOtherUnilateralInBlock(
            activeExercise = row1,
            routineSteps = steps,
            currentStepIdx = 1,
            exercises = listOf(pallof, row1)
        )
        assertEquals(null, next, "Last step in block must not wrap back to completed step 0")
    }

    @Test
    fun `forceShow reveals already-aligned arms in green and R1-A0 stay distinct from R2-A3`() {
        val anim = ArmWaveBackgroundView.SideAnim()
        val matchedArm = com.swonal.kiosk.model.ArmGuideArm(
            height = 5, rotation = 4, angle = 3,
            heightStatus = com.swonal.kiosk.model.ArmPartStatus.IN_SET,
            rotationStatus = com.swonal.kiosk.model.ArmPartStatus.IN_SET,
            angleStatus = com.swonal.kiosk.model.ArmPartStatus.IN_SET,
            unlocked = false, used = true, matched = true
        )
        val state = com.swonal.kiosk.model.ArmGuideState(
            heights = listOf(5), rotations = listOf(4), angles = listOf(3),
            left = matchedArm, right = matchedArm, railTop = 9, allMatched = true
        )
        ArmWaveBackgroundView.syncSideTargets(anim, state.left, state, railTop = 9, forceShow = true)
        repeat(30) { ArmWaveBackgroundView.stepSideAnim(anim, 0.033f) }
        assertTrue(anim.wantsVisible && anim.isVisuallyPresent, "forceShow should reveal aligned wave")
        assertTrue(anim.mergeT > 0.9f, "Manually shown aligned wave should render green")

        // Stored R1 is shallower than R2, and folded A0 angles differently from level A3
        val w = 1080f
        val h = 1920f
        val cy = ArmWaveBackgroundView.heightToY(5f, 9, h)
        val r1a0 = FloatArray(2)
        val r2a3 = FloatArray(2)
        ArmWaveBackgroundView.computeCrestPoint(cy, cy, w, h, 1f, 0f, ArmWaveBackgroundView.MAX_DEPTH_FRAC, 0f, 0f, 1f, r1a0)
        ArmWaveBackgroundView.computeCrestPoint(cy, cy, w, h, 2f, 3f, ArmWaveBackgroundView.MAX_DEPTH_FRAC, 0f, 0f, 1f, r2a3)
        assertTrue(r1a0[0] < r2a3[0] * 0.6f, "Stored R1 (${r1a0[0]}) should be visibly shallower than R2 (${r2a3[0]})")
        assertTrue(r1a0[1] > r2a3[1] + 25f, "Folded A0 (${r1a0[1]}) should deflect downward vs level A3 (${r2a3[1]})")
    }

    @Test
    fun `higher rotation yields deeper crest`() {
        val w = 1080f
        val h = 1920f
        val centerY = ArmWaveBackgroundView.heightToY(5f, railTop = 9, viewHeight = h)
        val r2 = FloatArray(2)
        val r6 = FloatArray(2)
        ArmWaveBackgroundView.computeCrestPoint(
            s = centerY, centerY = centerY, viewWidth = w, viewHeight = h,
            rotation = 2f, angle = 3f, maxDepthFrac = ArmWaveBackgroundView.MAX_DEPTH_FRAC,
            timeSec = 0f, phaseOffset = 0f, depthScale = 1f, outXY = r2
        )
        ArmWaveBackgroundView.computeCrestPoint(
            s = centerY, centerY = centerY, viewWidth = w, viewHeight = h,
            rotation = 6f, angle = 3f, maxDepthFrac = ArmWaveBackgroundView.MAX_DEPTH_FRAC,
            timeSec = 0f, phaseOffset = 0f, depthScale = 1f, outXY = r6
        )
        assertTrue(r6[0] > r2[0] * 1.5f, "R6 depth (${r6[0]}) should be noticeably deeper than R2 (${r2[0]})")
    }

    @Test
    fun `ArmGuideStyle wire round-trip defaults to WAVE`() {
        assertEquals(ArmGuideStyle.WAVE, ArmGuideStyle.fromWire(null))
        assertEquals(ArmGuideStyle.WAVE, ArmGuideStyle.fromWire("wave"))
        assertEquals(ArmGuideStyle.DOTS, ArmGuideStyle.fromWire("dots"))
        assertEquals(ArmGuideStyle.DOTS, ArmGuideStyle.WAVE.next())
        assertEquals(ArmGuideStyle.WAVE, ArmGuideStyle.DOTS.next())
    }
}
