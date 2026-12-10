package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't construct a View (no Robolectric; android.jar's stubs throw), so this guards the
 * source instead. A horizontal LinearLayout lines its children up by their first text baseline unless
 * told not to. In the Summary's period toggle that first baseline is the small "LAST" line of the
 * two-line pills, so they were pushed down until "LAST" sat level with "Week" and hung lower than the
 * one-line pills. The toggle row must turn baseline alignment off so all four pills share one top.
 */
class SummaryToggleRowSourceTest {

    private val file = File("src/main/java/com/swonal/kiosk/ui/history/PeriodSummaryScreen.kt")

    /** The body of every `val toggle = LinearLayout(ctx).apply { ... }` block, up to its closing brace. */
    private fun toggleRowBlocks(): List<String> {
        val lines = file.readLines()
        return lines.indices.filter { lines[it].contains("val toggle = LinearLayout(ctx).apply {") }.map { start ->
            val indent = lines[start].takeWhile { it == ' ' }
            val end = (start + 1 until lines.size).firstOrNull { lines[it] == "$indent}" }
                ?: error("no closing brace for the toggle row's apply block at line ${start + 1}")
            lines.subList(start + 1, end).joinToString("\n")
        }
    }

    @Test
    fun `the Summary period toggle row does not align its pills by baseline`() {
        val blocks = toggleRowBlocks()
        assertEquals(1, blocks.size, "expected exactly one toggle row in PeriodSummaryScreen.kt")
        val block = blocks.single()
        assertTrue(block.contains("isBaselineAligned = false"), "the toggle row must set isBaselineAligned = false:\n$block")
        assertFalse(block.contains("isBaselineAligned = true"), "the toggle row must not turn baseline alignment back on:\n$block")
    }
}
