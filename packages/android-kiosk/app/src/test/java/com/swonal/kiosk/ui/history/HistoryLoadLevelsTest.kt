package com.swonal.kiosk.ui.history

import com.swonal.kiosk.db.history.CalendarShading
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.theme.SwonalThemeTokens
import com.swonal.kiosk.ui.history.ContrastMath.Cvd
import com.swonal.kiosk.ui.history.ContrastMath.contrast
import com.swonal.kiosk.ui.history.ContrastMath.deltaE
import com.swonal.kiosk.ui.history.ContrastMath.over
import com.swonal.kiosk.ui.history.ContrastMath.simulate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** History's load scale ([SwonalPalette.historyLoadLevels]): the Calendar's days and the Summary body map's muscles. */
class HistoryLoadLevelsTest {

    private val palettes: List<SwonalPalette> = SwonalThemeTokens.ACCENT_SWATCHES.flatMap { sw ->
        listOf(
            SwonalThemeTokens.resolve("dark", sw.hex, systemNight = true),
            SwonalThemeTokens.resolve("light", sw.hex, systemNight = false)
        )
    }

    @Test
    fun `the Calendar and the body map grade on the scale's levels`() {
        assertEquals(SwonalPalette.HISTORY_LOAD_LEVELS, CalendarShading.LEVELS)
        assertEquals(SwonalPalette.HISTORY_LOAD_LEVELS, BodyMapShading.LEVELS)
    }

    @Test
    fun `the scale depends on the theme only, never the accent, and is opaque`() {
        for (dark in listOf(true, false)) {
            val scales = palettes.filter { it.isDark == dark }.map { it.historyLoadLevels }.toSet()
            assertEquals(1, scales.size, "dark=$dark: $scales")
            for (c in scales.single()) assertEquals(0xFF, c ushr 24, "dark=$dark: level colors are drawn opaque")
        }
    }

    @Test
    fun `levels are read by number and clamped to the scale`() {
        val p = palettes.first()
        for (level in 1..SwonalPalette.HISTORY_LOAD_LEVELS) assertEquals(p.historyLoadLevels[level - 1], p.historyLoadLevel(level))
        assertEquals(p.historyLoadLevels.first(), p.historyLoadLevel(0))
        assertEquals(p.historyLoadLevels.last(), p.historyLoadLevel(SwonalPalette.HISTORY_LOAD_LEVELS + 1))
    }

    @Test
    fun `neighboring levels stay apart, also with red-green color blindness`() {
        for (dark in listOf(true, false)) {
            val levels = palettes.first { it.isDark == dark }.historyLoadLevels
            for (i in 0 until levels.size - 1) {
                val a = levels[i]
                val b = levels[i + 1]
                assertTrue(deltaE(a, b) >= MIN_NEIGHBOR_DELTA_E, "dark=$dark levels ${i + 1}-${i + 2}: ${deltaE(a, b)}")
                for (cvd in Cvd.values()) {
                    val seen = deltaE(simulate(a, cvd), simulate(b, cvd))
                    assertTrue(seen >= MIN_NEIGHBOR_DELTA_E_CVD, "dark=$dark $cvd levels ${i + 1}-${i + 2}: $seen")
                }
            }
        }
    }

    @Test
    fun `a Calendar day's number reads on every level`() {
        for (p in palettes) {
            val card = over(p.bgSurfaceTop, 0xFF000000.toInt() or p.bgCanvas)
            for (level in 1..SwonalPalette.HISTORY_LOAD_LEVELS) {
                val fill = over(p.historyLoadLevel(level), card)
                val ratio = contrast(p.historyLoadLevelText, fill)
                // WCAG 1.4.3 normal-text minimum: 18sp bold is just under the large-text threshold.
                assertTrue(ratio >= 4.5, "isDark=${p.isDark} level $level: $ratio")
            }
        }
    }

    private companion object {
        /** Clearly different hues side by side (CIE76; about 2.3 is just noticeable). */
        const val MIN_NEIGHBOR_DELTA_E = 20.0

        /** Still clearly apart for full deuteranopia and protanopia. */
        const val MIN_NEIGHBOR_DELTA_E_CVD = 12.0
    }
}
