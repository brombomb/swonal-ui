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
        ArmWaveBackgroundView.syncSideTargets(leftAnim, bothOff.left, bothOff, 9)
        ArmWaveBackgroundView.syncSideTargets(rightAnim, bothOff.right, bothOff, 9)
        repeat(40) {
            ArmWaveBackgroundView.stepSideAnim(leftAnim, 0.033f)
            ArmWaveBackgroundView.stepSideAnim(rightAnim, 0.033f)
        }
        assertTrue(leftAnim.isVisuallyPresent && rightAnim.isVisuallyPresent)

        // Now only left arm matches; right arm is still misaligned
        val leftOnly = bothOff.copy(left = makeArm(5, matched = true))
        ArmWaveBackgroundView.syncSideTargets(leftAnim, leftOnly.left, leftOnly, 9)
        ArmWaveBackgroundView.syncSideTargets(rightAnim, leftOnly.right, leftOnly, 9)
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
        ArmWaveBackgroundView.syncSideTargets(rightAnim, stateBoth.right, stateBoth, 9)
        repeat(40) { ArmWaveBackgroundView.stepSideAnim(rightAnim, 0.033f) }
        assertTrue(rightAnim.isVisuallyPresent)

        // Left arm became the working arm; right arm becomes unused (matched == false)
        val unusedRight = initialArm.copy(used = false, matched = false)
        val stateUnused = stateBoth.copy(right = unusedRight)
        ArmWaveBackgroundView.syncSideTargets(rightAnim, stateUnused.right, stateUnused, 9)
        repeat(80) { ArmWaveBackgroundView.stepSideAnim(rightAnim, 0.033f) }

        assertTrue(!rightAnim.aligned, "Unused arm must not be marked aligned")
        assertEquals(0f, rightAnim.mergeT, "Unused arm must exit without green merge")
        assertTrue(!rightAnim.isVisuallyPresent, "Unused arm should have exited off screen")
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
