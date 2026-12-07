package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't build History's views, so these guard the source: the awards card and line hook into
 * workout detail and the Lifetime tab with one line each, after the page is built, and read off the main
 * thread in the page's scope (cancelled with the page).
 */
class HistoryAwardsSourceTest {

    private fun source(name: String) =
        File("src/main/java/com/swonal/kiosk/ui/history/$name").readText().replace("\r\n", "\n")

    private val detail = source("WorkoutDetailScreen.kt")
    private val lifetime = source("LifetimeTab.kt")
    private val card = source("WorkoutAwardsCard.kt")
    private val line = source("LifetimeAwardsLine.kt")

    private fun indexOf(src: String, needle: String): Int =
        src.indexOf(needle).also { assertTrue(it >= 0, "missing: $needle") }

    /** Every mention of awards in [src]: the hook line is the only one. */
    private fun awardMentions(src: String) = Regex("(?i)award").findAll(src).count()

    @Test
    fun `workout detail gains one hook line, after the page is built`() {
        val hook = Regex(
            """detail\.exercises\.forEach \{ body\.addView\(exerciseCard\(host, it, unit, editable\)\) \}\n""" +
                """[ \t]*WorkoutAwardsCard\.attach\(host, body, sessionId, lifterId, active\)\n"""
        )
        assertTrue(hook.containsMatchIn(detail), "the card is attached right after the exercise cards are added")
        assertEquals(1, awardMentions(detail), "workout detail mentions awards only in its hook line")
    }

    @Test
    fun `the Lifetime tab gains one hook line, after the totals are shown`() {
        val hook = Regex(
            """renderLifetime\(stats\)\n""" +
                """[ \t]*LifetimeAwardsLine\.attach\(host, lifetimeBody, lifterId, tz\) \{ label, value -> infoRow\(label, value\) \}\n"""
        )
        assertTrue(hook.containsMatchIn(lifetime), "the line is attached right after the totals render")
        assertEquals(1, awardMentions(lifetime), "the Lifetime tab mentions awards only in its hook line")
        assertFalse(Regex("""LifetimeAwardsLine\.attach\([^\n]*onClick""").containsMatchIn(lifetime), "the line isn't tappable")
    }

    @Test
    fun `the card reads nothing for the workout in progress and adds its placeholder hidden`() {
        val skip = indexOf(card, "if (active) return\n")
        assertTrue(skip < indexOf(card, "body.addView(card, UNDER_HEADER)"))
        assertTrue(skip < indexOf(card, "db.awardsEarnedInWorkout("))
        assertTrue(Regex("""val card = LinearLayout\([^)]*\)\.apply \{[^}]*visibility = View\.GONE[^}]*\}\s*body\.addView\(card, UNDER_HEADER\)""")
            .containsMatchIn(card), "the placeholder must be GONE when it is added")
    }

    @Test
    fun `the card reads on IO in the page's scope, time-limited, re-checked before showing`() {
        assertTrue(card.contains("host.scope.launch {"))
        assertTrue(Regex("""awardsCardContent\(\s*AwardsSummaryCard\.LOAD_TIMEOUT_MS,""").containsMatchIn(card))
        assertTrue(Regex("""withContext\(Dispatchers\.IO\)\s*\{\s*db\.awardsEarnedInWorkout\(sessionId,""").containsMatchIn(card),
            "the read must run inside withContext(Dispatchers.IO)")
        assertTrue(Regex("""stillWanted = \{ showsWorkoutAwards\(sessionId, host\.repo\.uiStateFlow\.value\.sessionState\.activeSessionId\) \}""")
            .containsMatchIn(card), "the active workout must be re-checked once the read is done")
        val visible = Regex("""View\.VISIBLE""").findAll(card).map { it.range.first }.toList()
        assertEquals(1, visible.size, "the card is made visible in one place")
        assertTrue(indexOf(card, "val section = sections.singleOrNull() ?: return@launch") < visible.single())
    }

    @Test
    fun `the line reads on IO in the page's scope and adds nothing on a failed read`() {
        assertTrue(line.contains("host.scope.launch {"))
        assertTrue(Regex("""withContext\(Dispatchers\.IO\)\s*\{\s*db\.awardsFor\(lifterId,""").containsMatchIn(line),
            "the read must run inside withContext(Dispatchers.IO)")
        assertTrue(indexOf(line, "val text = lifetimeAwardsText(state) ?: return@launch") < indexOf(line, "into.addView(line)"))
    }

    @Test
    fun `both rethrow cancellation, catch the rest and never use GlobalScope`() {
        listOf(card, line).forEach { src ->
            assertTrue(Regex("""catch \(e: CancellationException\) \{\s*throw e\s*\}\s*catch \(e: Exception\)""").containsMatchIn(src))
            assertFalse(src.contains("GlobalScope"))
            assertFalse(src.contains("runBlocking"))
        }
    }

    @Test
    fun `colors come only from the palette`() {
        val hardcoded = Regex("""0x[0-9A-Fa-f]{6,8}|Color\.(parseColor|rgb|argb|[A-Z]+\b)|"#[0-9A-Fa-f]{3,8}"""")
        listOf("WorkoutAwardsCard.kt" to card, "LifetimeAwardsLine.kt" to line).forEach { (name, src) ->
            assertFalse(hardcoded.containsMatchIn(src), "$name must take its colors from the palette")
        }
        assertTrue(card.contains("setTextColor(color)") && card.contains("p.accentInk") && card.contains("p.textMuted"))
    }
}
