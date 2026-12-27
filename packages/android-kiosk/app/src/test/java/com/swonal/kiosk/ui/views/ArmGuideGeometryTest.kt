package com.swonal.kiosk.ui.views

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The left arm's dots; the right arm's are their mirror image. */
class ArmGuideGeometryTest {

    @Test
    fun `rotation starts along the wall and swings out, away from it`() {
        val y = (2..6).map { ArmGuideView.arcY(0f, 1f, ArmGuideView.rotationAngle(it)) }
        val x = (2..6).map { ArmGuideView.arcX(0f, 1f, ArmGuideView.rotationAngle(it)) }
        assertEquals(x.sorted(), x, "each latch is further round from the outside")
        assertEquals(y.sorted(), y, "and further out from the wall")
        // The daemon can report 7; it stays on the arc
        assertEquals(ArmGuideView.rotationAngle(6), ArmGuideView.rotationAngle(7))
    }

    @Test
    fun `angle reads up at the top, down at the bottom, folded below it`() {
        val y = (0..5).map { ArmGuideView.arcY(0f, 1f, ArmGuideView.tiltAngle(it)) }
        assertEquals(y.sortedDescending(), y)
        assertTrue(y[1] > 0f && y[5] < 0f)
    }

    @Test
    fun `a short dial still leaves a gap above the guide and never cuts off its foot`() {
        val density = 1.5f
        val gap = ArmGuideView.TOP_GAP * density
        for (height in 300..900 step 10) {
            val scale = ArmGuideView.fitScale(200f, height.toFloat(), density)
            val top = ArmGuideView.topOffset(height.toFloat(), scale, density)
            assertTrue(top >= gap, "gap at $height")
            assertTrue(top + ArmGuideView.DESIGN_H * scale <= height + 0.01f, "foot at $height")
        }
    }

    @Test
    fun `with room to spare the guide is full size and centered`() {
        val scale = ArmGuideView.fitScale(200f, 800f, 1.5f)
        assertEquals(1.5f, scale)
        assertEquals((800f - ArmGuideView.DESIGN_H * 1.5f) / 2, ArmGuideView.topOffset(800f, scale, 1.5f), 0.01f)
    }
}
