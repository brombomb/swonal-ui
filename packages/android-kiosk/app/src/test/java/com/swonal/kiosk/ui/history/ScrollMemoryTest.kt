package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ScrollMemoryTest {

    @Test
    fun `back to a page returns to where it was scrolled`() {
        val m = ScrollMemory()
        m.beginView()
        m.restored()
        m.onScrolled(240)
        m.onScrolled(900)

        // Opening an exercise and pressing Back rebuilds the view; while it loads it reports 0.
        m.beginView()
        m.onScrolled(0)
        assertEquals(900, m.restoreTarget())
        m.restored()
        m.onScrolled(900)
        m.onScrolled(300)
        assertEquals(300, m.y)
    }

    @Test
    fun `a new page starts at the top`() {
        val m = ScrollMemory()
        m.beginView()
        assertEquals(0, m.restoreTarget())
    }
}
