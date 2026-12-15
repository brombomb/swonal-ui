package com.swonal.kiosk.ui.dialogs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't show a dialog, so these guard the source: where the Strength Score tile sits in the
 * summary, that it loads the owner's score off the main thread in the view's scope without the dialog
 * waiting, and that it only reads (no weight or motor call).
 */
class StrengthSummaryLineSourceTest {

    private fun source(name: String) =
        File("src/main/java/com/swonal/kiosk/ui/dialogs/$name").readText().replace("\r\n", "\n")

    private val dialog = source("PostWorkoutSummaryDialog.kt")
    private val line = source("StrengthSummaryLine.kt")

    private fun indexOf(src: String, needle: String): Int =
        src.indexOf(needle).also { assertTrue(it >= 0, "missing: $needle") }

    @Test
    fun `the tile goes first in the tiles row, before the heart-rate tile`() {
        val placement = Regex(
            """val tiles = v\.tileRow\(\)\n[ \t]*content\.addView\(tiles\)\n[ \t]*StrengthSummaryLine\.attach\(this, tiles, session, repo, v\)\n[ \t]*session\.heartRateSummary\?\.let \{ hr ->\n[ \t]*tiles\.addView\(v\.heartRateTile\("""
        )
        assertTrue(placement.containsMatchIn(dialog), "StrengthSummaryLine.attach must put its tile in the row before the heart-rate tile")
        assertEquals(1, Regex("""StrengthSummaryLine\.attach\(""").findAll(dialog).count(), "the dialog attaches the tile once")
        assertTrue(indexOf(dialog, "StrengthSummaryLine.attach(") < indexOf(dialog, "AwardsSummaryCard.attach("))
    }

    @Test
    fun `the placeholder is added hidden`() {
        assertTrue(Regex("""val tile = views\.tile\(\)\.apply \{\s*visibility = View\.GONE\s*\}\s*row\.addView\(tile\)""")
            .containsMatchIn(line), "the placeholder must be GONE when it is added")
    }

    @Test
    fun `the owner's score is read on IO, time-limited, in the dialog's view scope`() {
        assertTrue(line.contains("fragment.viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {"),
            "the load must be posted to Main in the view's scope, never inline in onCreateView")
        assertEquals(1, Regex("""lifecycleScope\.launch\b""").findAll(line).count(), "the line launches one load")
        assertFalse(line.contains("Main.immediate)"), "Main.immediate would run the load inline")
        assertTrue(Regex("""loadStrengthSummary\(\s*LOAD_TIMEOUT_MS,\s*session\.id,""").containsMatchIn(line))
        assertTrue(Regex("""withContext\(Dispatchers\.IO\)\s*\{\s*db\.strengthReportFor\(session\.userId\)\s*\}""").containsMatchIn(line),
            "the owner's report must be read inside withContext(Dispatchers.IO)")
        assertEquals(1, Regex("""strengthReportFor\(""").findAll(line).count(), "only the owner's score is read")
        assertFalse(line.contains("GlobalScope"))
        assertFalse(line.contains("runBlocking"), "the dialog never waits for the score")
    }

    @Test
    fun `the tile is shown once, only when there is a score and the view is still there`() {
        assertTrue(Regex("""stillWanted = \{[^}]*fragment\.isAdded[^}]*fragment\.view != null""").containsMatchIn(line),
            "the view must be re-checked once the read is done")
        val visible = Regex("""View\.VISIBLE""").findAll(line).map { it.range.first }.toList()
        assertEquals(1, visible.size, "the line is made visible in one place")
        assertTrue(indexOf(line, ") ?: return@launch") < visible.single())
        assertTrue(line.contains("tile.contentDescription = if (trend.size < 2) {\n            text.spoken"), "TalkBack reads the words, not the arrows")
    }

    @Test
    fun `the tile only reads, using the repository for its database alone`() {
        val repoUses = Regex("""\brepo\.(\w+)""").findAll(line).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("localDb"), repoUses)
        listOf("Weight(", "daemon", "Resistance", "Attachment").forEach {
            assertFalse(line.contains(it, ignoreCase = true), "no weight or motor call: $it")
        }
    }
}
