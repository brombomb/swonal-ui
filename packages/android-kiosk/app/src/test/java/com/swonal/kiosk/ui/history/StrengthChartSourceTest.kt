package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't run History's views, so this guards the chart's wiring in the source: it sits right under
 * the score card, it reuses the exercise chart's view (with its quiet selection) rather than a copy, and it
 * writes its dates in the zone it built the days in.
 */
class StrengthChartSourceTest {
    private fun source(name: String): String =
        File("src/main/java/com/swonal/kiosk/ui/history/$name").readText().replace("\r\n", "\n")

    @Test
    fun `the chart is added once, on the line right after the score card`() {
        val render = source("StrengthTab.kt").substringAfter("private fun render(").substringBefore("\n    }\n")
        val lines = render.lines().map { it.trim() }
        val score = lines.indexOf("addScoreCard(card)")
        assertEquals("StrengthChartSection.addTo(body, host, report)", lines[score + 1])
        assertEquals(1, lines.count { it.startsWith("StrengthChartSection.") })
    }

    @Test
    fun `the section draws with ExerciseChartView and declares no chart view of its own`() {
        val section = source("StrengthChartSection.kt")
        assertEquals(1, Regex("""ExerciseChartView\(""").findAll(section).count())
        assertEquals(1, Regex("""ExerciseChartView\(ctx, p, quietSelection = true\)""").findAll(section).count())
        // A class declaration line ("class X", "private class X", "inner class X", ...), not the word in a comment.
        val classDecl = Regex("""^\s*(\w+\s+)*class\s+\w""", RegexOption.MULTILINE)
        assertFalse(classDecl.containsMatchIn(section), "no class of its own, so no View subclass")
    }

    @Test
    fun `the section writes its dates in the zone it built the days in`() {
        val section = source("StrengthChartSection.kt")
        assertFalse(section.contains("ExerciseUi.date("), "ExerciseUi.date reads the device's zone when it draws")
        assertEquals(2, Regex("""StrengthChartModel\.date\([^)]*, tz\)""").findAll(section).count())
    }
}
