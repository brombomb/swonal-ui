package com.swonal.kiosk.layout

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** A built screen's gaps and folding, and when the rest timer shows. */
class LayoutBoxMathTest {

    @Test
    fun `there is a gap only between children that show`() {
        assertEquals(listOf(0, 8, 8), LayoutBoxMath.gapsBefore(listOf(true, true, true), 8))
        // Up next is gone: navigate starts at the left edge.
        assertEquals(listOf(0, 0, 8), LayoutBoxMath.gapsBefore(listOf(false, true, true), 8))
        assertEquals(listOf(0, 0, 8), LayoutBoxMath.gapsBefore(listOf(true, false, true), 8))
        assertEquals(listOf(0, 0, 0), LayoutBoxMath.gapsBefore(listOf(false, false, true), 8))
    }

    @Test
    fun `no column of any row is narrower than its widget can be`() {
        val width = ScreenLayoutChecker.ROW_WIDTH_DP
        val gap = ScreenLayoutChecker.COLUMN_GAP_DP
        val widgets = LayoutWidget.values().filter { LayoutArea.UPPER in it.defaultVersion.areas }
        val pairs = widgets.flatMap { a -> widgets.map { listOf(a, it) } }
        val rows = (pairs + pairs.flatMap { pair -> widgets.map { pair + it } })
            .filter { row -> row.sumOf { it.defaultVersion.minWidthDp } + (row.size - 1) * gap <= width }
        assertTrue(rows.any { it.size == 3 })
        for (widgetsInRow in rows) {
            val row = LayoutRow(widgetsInRow.map { listOf(LayoutItem.Widget(it)) })
            val shares = ScreenPlan.columnShares(row)
            // With every column there, and with any one of them gone.
            for (gone in -1 until shares.size) {
                val shows = shares.indices.map { it != gone }
                val widths = LayoutBoxMath.columnWidths(width, shares, shows, gap)
                shares.indices.filter { shows[it] }.forEach {
                    assertTrue(widths[it] >= widgetsInRow[it].defaultVersion.minWidthDp - 0.01f, "$widgetsInRow without $gone: $widths")
                }
                assertEquals(width.toFloat(), widths.sum() + LayoutBoxMath.gapsBefore(shows, gap).sum(), 0.01f)
            }
        }
    }

    /**
     * A column where the dial gets what the unfolded rows leave of 400, never less than 40. The rows in [above] share
     * a space that is never less than [floor], as the rows the warnings float over do.
     */
    private fun fold(
        heights: Map<String, Int>, keep: Set<String> = emptySet(), min: Int = 220, above: Set<String> = emptySet(), floor: Int = 0
    ): Set<String> {
        var asked = emptySet<String>()
        val folded = LayoutBoxMath.fold(
            heights.keys.toList(), keep,
            fits = {
                asked = it
                val shown = heights.filterKeys { row -> row !in asked }
                val used = shown.filterKeys { row -> row !in above }.values.sum() + maxOf(floor, shown.filterKeys { row -> row in above }.values.sum())
                maxOf(40, 400 - used) >= min
            },
            takesRoom = { heights.getValue(it) > 0 }
        )
        // What was measured last is what stays on screen.
        assertEquals(folded, asked)
        return folded
    }

    @Test
    fun `a row that gives the dial nothing stays`() {
        val rows = mapOf("heart-rate" to 50, "demo" to 100)
        // Above the dial is as low as it gets already: only the row below helps.
        assertEquals(setOf("demo"), fold(rows, min = 230, above = setOf("heart-rate"), floor = 160))
        // What was folded stays folded while the weight may be on, whatever it gives.
        assertEquals(setOf("heart-rate", "demo"), fold(rows, keep = setOf("heart-rate"), min = 230, above = setOf("heart-rate"), floor = 160))
        // With the dial at its smallest a first row seems to give nothing, and is folded all the same.
        assertEquals(setOf("footer", "dock"), fold(mapOf("footer" to 100, "dock" to 300, "strip" to 100), min = 290))
    }

    @Test
    fun `rows fold in order, only as far as the dial needs`() {
        val rows = mapOf("footer" to 50, "empty" to 0, "telemetry" to 80, "dock" to 70)
        assertEquals(emptySet<String>(), fold(rows, min = 200))
        assertEquals(setOf("footer"), fold(rows, min = 250))
        assertEquals(setOf("footer", "telemetry"), fold(rows, min = 300))
        assertEquals(setOf("footer", "telemetry", "dock"), fold(rows, min = 1000))
    }

    @Test
    fun `while the weight may be on folded rows stay folded, and more fold only when the dial needs it`() {
        val rows = mapOf("footer" to 50, "telemetry" to 80, "dock" to 30)
        // Room again, but nothing comes back.
        assertEquals(setOf("footer", "telemetry"), fold(rows, keep = setOf("footer", "telemetry"), min = 100))
        // Something grew: one more row folds.
        assertEquals(setOf("telemetry", "footer"), fold(rows, keep = setOf("telemetry"), min = 340))
        // With the weight off the same screen unfolds.
        assertEquals(emptySet<String>(), fold(rows, min = 100))
    }

    @Test
    fun `a row no taller than it would be folded takes no room to give`() {
        val folded = LayoutBoxMath.foldedRowHeight(holdsTimer = true, gap = 10, timer = 56)
        // The telemetry slot with nothing showing is only its margin, and folding it would make it taller.
        assertEquals(false, LayoutBoxMath.takesRoom(10, folded))
        assertEquals(false, LayoutBoxMath.takesRoom(folded, folded))
        assertEquals(true, LayoutBoxMath.takesRoom(folded + 1, folded))
        assertEquals(false, LayoutBoxMath.takesRoom(0, 0))
        val column = File("src/main/java/com/swonal/kiosk/ui/views/WorkoutColumnLayout.kt").readText()
        assertTrue("takesRoom = { LayoutBoxMath.takesRoom(it.measuredHeight, it.foldedHeight) }" in column)
    }

    @Test
    fun `a folded row keeps the rest timer's spot`() {
        assertEquals(66, LayoutBoxMath.foldedRowHeight(holdsTimer = true, gap = 10, timer = 56))
        assertEquals(0, LayoutBoxMath.foldedRowHeight(holdsTimer = false, gap = 10, timer = 56))
    }

    @Test
    fun `when the rest timer shows`() {
        fun shows(rule: RestRule, weight: Boolean, strip: Boolean) = rule.showsTimer(true, weight, strip)
        for (weight in listOf(false, true)) for (strip in listOf(false, true)) {
            RestRule.values().forEach { assertEquals(false, it.showsTimer(false, weight, strip)) }
            assertEquals(!(weight && strip), shows(RestRule.AS_TODAY, weight, strip))
            assertEquals(!weight, shows(RestRule.WHILE_WEIGHT_OFF, weight, strip))
            assertEquals(true, shows(RestRule.ALWAYS, weight, strip))
        }
        assertEquals(listOf(true, false, false), RestRule.values().map { it.stripMakesWay(true) })
        assertEquals(listOf(false, false, false), RestRule.values().map { it.stripMakesWay(false) })
    }
}
