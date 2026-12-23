package com.swonal.kiosk.ui.views

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The left arm's dots; the right arm's are their mirror image. */
class ArmGuideGeometryTest {

    @Test
    fun `rotation starts along the wall and swings out, away from it`() {
        val y = (1..6).map { ArmGuideView.arcY(0f, 1f, ArmGuideView.rotationAngle(it)) }
        val x = (1..6).map { ArmGuideView.arcX(0f, 1f, ArmGuideView.rotationAngle(it)) }
        assertEquals(x.sorted(), x, "each latch is further round from the outside")
        assertEquals(y.take(5).sorted(), y.take(5), "and further out from the wall")
        assertEquals(6, x.distinct().size)
        // The daemon can report 7; it stays on the arc
        assertEquals(ArmGuideView.rotationAngle(6), ArmGuideView.rotationAngle(7))
    }

    @Test
    fun `angle reads up at the top, down at the bottom, folded below it`() {
        val y = (0..5).map { ArmGuideView.arcY(0f, 1f, ArmGuideView.tiltAngle(it)) }
        assertEquals(y.sortedDescending(), y)
        assertTrue(y[1] > 0f && y[5] < 0f)
    }
}
