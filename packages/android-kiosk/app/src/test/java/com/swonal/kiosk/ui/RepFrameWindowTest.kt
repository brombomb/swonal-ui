package com.swonal.kiosk.ui

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RepFrameWindowTest {
    @Test fun replaysOnlyContinuousFramesFromTheLastCompleteRep() {
        val window = RepFrameWindow<Int>()
        window.begin(1000, 0)
        for (time in listOf(1050L, 1200L, 1400L)) window.frame(time, time.toInt())
        window.mark(1500, 1)
        assertEquals(listOf(1050, 1200, 1400), window.clip.map { it.second })
        window.frame(2300, 2)
        window.mark(2500, 2)
        assertTrue(window.clip.isEmpty())
        window.begin(3000, 0)
        window.frame(3020, 3)
        window.frame(3200, 4)
        window.mark(3300, 2)
        assertTrue(window.clip.isEmpty())
    }
}
