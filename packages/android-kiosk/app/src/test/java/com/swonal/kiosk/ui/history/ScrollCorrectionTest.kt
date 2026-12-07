package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** How far History's awards views scroll a page when they appear ([scrollCorrection]). */
class ScrollCorrectionTest {

    private val height = 100
    private val topMargin = 14
    private val bottomMargin = 6
    private val scrollY = 1_200

    @Test
    fun `a view appearing above the viewport scrolls the page by its height and margins`() {
        assertEquals(height + topMargin + bottomMargin, scrollCorrection(scrollY - 100, height, topMargin, bottomMargin, scrollY))
        assertEquals(height + topMargin + bottomMargin, scrollCorrection(0, height, topMargin, bottomMargin, scrollY))
    }

    @Test
    fun `a view appearing in or below the viewport leaves the page where it is`() {
        assertEquals(0, scrollCorrection(scrollY, height, topMargin, bottomMargin, scrollY))
        assertEquals(0, scrollCorrection(scrollY + 2_000, height, topMargin, bottomMargin, scrollY))
    }

    @Test
    fun `nothing scrolled, or a view not laid out yet, moves nothing`() {
        assertEquals(0, scrollCorrection(0, height, topMargin, bottomMargin, scrollY = 0))
        assertEquals(0, scrollCorrection(scrollY - 100, 0, topMargin, bottomMargin, scrollY))
    }
}
