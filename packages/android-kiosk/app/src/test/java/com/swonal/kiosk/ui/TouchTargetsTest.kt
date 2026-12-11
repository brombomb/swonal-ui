package com.swonal.kiosk.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TouchTargetsTest {

    @Test
    fun `a short control grows evenly to the minimum height`() {
        // 50 x 34 control in a 1000 x 80 dock, 48 minimum: 7 more above and below, width kept.
        assertEquals(
            HitBounds(left = 10, top = 13, right = 60, bottom = 61),
            TouchTargets.expandToMinimum(10, 20, 60, 54, minSizePx = 48, containerWidth = 1000, containerHeight = 80)
        )
    }

    @Test
    fun `a narrow control grows to the minimum width, the odd pixel on the far side`() {
        assertEquals(
            HitBounds(left = 85, top = 0, right = 133, bottom = 60),
            TouchTargets.expandToMinimum(100, 0, 117, 60, minSizePx = 48, containerWidth = 1000, containerHeight = 60)
        )
    }

    @Test
    fun `near the bottom edge the area slides back inside the container`() {
        assertEquals(
            HitBounds(left = 10, top = 10, right = 60, bottom = 58),
            TouchTargets.expandToMinimum(10, 20, 60, 54, minSizePx = 48, containerWidth = 1000, containerHeight = 58)
        )
    }

    @Test
    fun `near the top edge the area slides back inside the container`() {
        assertEquals(
            HitBounds(left = 10, top = 0, right = 60, bottom = 48),
            TouchTargets.expandToMinimum(10, 2, 60, 36, minSizePx = 48, containerWidth = 1000, containerHeight = 80)
        )
    }

    @Test
    fun `a container smaller than the minimum caps the area at its own size`() {
        assertEquals(
            HitBounds(left = 10, top = 0, right = 60, bottom = 40),
            TouchTargets.expandToMinimum(10, 3, 60, 37, minSizePx = 48, containerWidth = 1000, containerHeight = 40)
        )
    }

    @Test
    fun `a control already large enough is left as it is`() {
        assertEquals(
            HitBounds(left = 10, top = 10, right = 70, bottom = 70),
            TouchTargets.expandToMinimum(10, 10, 70, 70, minSizePx = 48, containerWidth = 1000, containerHeight = 80)
        )
    }
}
