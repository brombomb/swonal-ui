package com.swonal.kiosk.layout

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PanelPlacementTest {

    private val dial = PanelBox(0, 600, 1000, 1200)

    private fun place(button: PanelBox, height: Int, keepClear: List<PanelBox> = listOf(dial)) = PanelPlacement.place(
        screenWidth = 1000, screenHeight = 1800, button = button, width = 700, height = height,
        keepClear = keepClear, margin = 20, gap = 10, minHeight = 200
    )

    private fun PanelBox.overlaps(other: PanelBox) = left < other.right && right > other.left && top < other.bottom && bottom > other.top

    @Test
    fun `it opens under its button, and above it when that is where the room is`() {
        assertEquals(PanelBox(150, 160, 850, 460), place(PanelBox(400, 100, 600, 150), 300))
        assertEquals(PanelBox(150, 240, 850, 540), place(PanelBox(400, 550, 600, 590), 300))
    }

    @Test
    fun `it stays on the screen beside a button at the edge`() {
        assertEquals(20, place(PanelBox(0, 100, 100, 150), 300)!!.left)
        assertEquals(980, place(PanelBox(900, 100, 1000, 150), 300)!!.right)
    }

    @Test
    fun `a warning moves it to the other side of the dial`() {
        val button = PanelBox(400, 100, 600, 150)
        val warning = PanelBox(20, 200, 980, 560)
        val spot = place(button, 300, listOf(dial, warning))!!
        assertEquals(1210, spot.top)
        assertEquals(300, spot.height)
    }

    @Test
    fun `with no room for all of it, it takes the largest free space and scrolls`() {
        val spot = place(PanelBox(400, 100, 600, 150), 900)!!
        assertEquals(PanelBox(150, 1210, 850, 1780), spot)
    }

    @Test
    fun `it doesn't open without room clear of the dial and the warnings`() {
        val button = PanelBox(400, 100, 600, 150)
        val above = PanelBox(0, 170, 1000, 590)
        val below = PanelBox(0, 1220, 1000, 1700)
        assertNull(place(button, 300, listOf(dial, above, below)))
        // A small panel still fits where it is all there is.
        assertNotNull(place(button, 60, listOf(dial, above, below)))
    }

    @Test
    fun `it never covers the dial, a warning or its button, wherever those are`() {
        for (buttonTop in 0..1750 step 70) {
            for (warningTop in 0..1500 step 110) {
                for (height in listOf(100, 320, 700, 1500)) {
                    val button = PanelBox(300, buttonTop, 500, buttonTop + 50)
                    val warning = PanelBox(20, warningTop, 980, warningTop + 250)
                    val spot = place(button, height, listOf(dial, warning)) ?: continue
                    listOf(dial, warning, button).forEach { assertTrue(!spot.overlaps(it), "$spot covers $it") }
                    assertTrue(spot.top >= 20 && spot.bottom <= 1780 && spot.height > 0, "$spot is off the screen")
                }
            }
        }
    }
}
