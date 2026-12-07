package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't build History's views, so these guard the source: the awards card and line hook into
 * workout detail and the Lifetime tab with hook lines only, after the page is built, and read off the main
 * thread in the page's scope (cancelled with the page).
 */
class HistoryAwardsSourceTest {

    private fun source(name: String) =
        File("src/main/java/com/swonal/kiosk/ui/history/$name").readText().replace("\r\n", "\n")

    private val detail = source("WorkoutDetailScreen.kt")
    private val lifetime = source("LifetimeTab.kt")
    private val card = source("WorkoutAwardsCard.kt")
    private val line = source("LifetimeAwardsLine.kt")
    private val views = source("HistoryAwardsViews.kt")

    private fun indexOf(src: String, needle: String): Int =
        src.indexOf(needle).also { assertTrue(it >= 0, "missing: $needle") }

    /** The lines of [src] that mention awards: only the hook lines may. */
    private fun awardLines(src: String) = src.lines().filter { Regex("(?i)award").containsMatchIn(it) }.map { it.trim() }

    @Test
    fun `workout detail gains only hook lines, the card attached after the page is built`() {
        assertEquals(
            listOf("private val awards = WorkoutAwardsCard()", "awards.attach(host, body, sessionId, lifterId, active)"),
            awardLines(detail)
        )
        val hook = Regex(
            """detail\.exercises\.forEach \{ body\.addView\(exerciseCard\(host, it, unit, editable\)\) \}\n""" +
                """[ \t]*awards\.attach\(host, body, sessionId, lifterId, active\)\n"""
        )
        assertTrue(hook.containsMatchIn(detail), "the card is attached right after the exercise cards are added")
        assertTrue(indexOf(detail, "awards.attach(") < indexOf(detail, "scroller.post { scroller.scrollTo(0, scroll.restoreTarget())"),
            "a kept card is shown before the scroll position is restored")
    }

    @Test
    fun `the Lifetime tab gains one hook line, after the totals are shown, with their now and zone`() {
        assertEquals(
            listOf("LifetimeAwardsLine.attach(host, lifetimeBody, lifterId, now, tz) { label, value -> infoRow(label, value) }"),
            awardLines(lifetime)
        )
        assertTrue(Regex("""renderLifetime\(stats\)\n[ \t]*LifetimeAwardsLine\.attach\(""").containsMatchIn(lifetime),
            "the line is attached right after the totals render")
    }

    @Test
    fun `the card reads nothing for the workout in progress and adds its placeholder hidden`() {
        val skip = indexOf(card, "if (active) {\n            lastShown = null\n            return\n        }")
        assertTrue(skip < indexOf(card, "body.addView(card, UNDER_HEADER)"))
        assertTrue(skip < indexOf(card, "db.awardsEarnedInWorkout("))
        assertTrue(Regex("""val card = LinearLayout\([^)]*\)\.apply \{[^}]*visibility = View\.GONE[^}]*\}\s*body\.addView\(card, UNDER_HEADER\)""")
            .containsMatchIn(card), "the placeholder must be GONE when it is added")
    }

    @Test
    fun `a kept card is shown only for the same lifter, and goes when the fresh read finds nothing or fails`() {
        assertTrue(card.contains("lastShown?.takeIf { it.lifterId == lifterId }?.let { show(host, card, it.section) }"))
        val result = indexOf(card, "lastShown = section?.let { Shown(lifterId, it) }")
        val hidden = indexOf(card, "if (section == null) {")
        assertTrue(result < hidden && hidden < indexOf(card, "card.visibility = View.GONE\n                    return@launch"))
        val hide = card.substring(indexOf(card, "private fun hide("))
        assertTrue(hide.contains("lastShown = null") && hide.contains("card.visibility = View.GONE"))
        assertEquals(1, Regex("""visibility = View\.VISIBLE""").findAll(card).count(), "the card is made visible in one place")
    }

    @Test
    fun `the card reads on IO in the page's scope, time-limited, re-checked, and keeps the content in place when it appears`() {
        assertTrue(card.contains("host.scope.launch {"))
        assertTrue(Regex("""awardsCardContent\(\s*AwardsSummaryCard\.LOAD_TIMEOUT_MS,""").containsMatchIn(card))
        assertTrue(Regex("""withContext\(Dispatchers\.IO\)\s*\{\s*db\.awardsEarnedInWorkout\(sessionId,""").containsMatchIn(card),
            "the read must run inside withContext(Dispatchers.IO)")
        assertTrue(Regex("""stillWanted = \{ showsWorkoutAwards\(sessionId, host\.repo\.uiStateFlow\.value\.sessionState\.activeSessionId\) \}""")
            .containsMatchIn(card), "the active workout must be re-checked once the read is done")
        assertTrue(card.contains("val appearing = card.visibility != View.VISIBLE\n                if (show(host, card, section) && appearing) keepContentInPlace(card)"))
    }

    @Test
    fun `the line reads on IO in the page's scope, time-limited, and adds nothing on a failed read`() {
        assertTrue(line.contains("host.scope.launch {"))
        assertTrue(Regex("""withTimeoutOrNull\(AwardsSummaryCard\.LOAD_TIMEOUT_MS\) \{\s*withContext\(Dispatchers\.IO\) \{ db\.awardsFor\(lifterId, nowMs, tz\) \}""")
            .containsMatchIn(line), "the read must run time-limited inside withContext(Dispatchers.IO), with the totals' now and zone")
        val text = indexOf(line, "val text = lifetimeAwardsText(state) ?: return@launch")
        assertTrue(text < indexOf(line, "into.addView(line)"))
        assertTrue(indexOf(line, "into.addView(line)") < indexOf(line, "keepContentInPlace(line)"))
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
    fun `the scroll is kept only when the new view starts above the viewport, after layout`() {
        assertTrue(views.contains("added.post {"))
        assertTrue(views.contains("if (added.height > 0 && top < parent.scrollY) parent.scrollBy(0, height)"))
    }

    @Test
    fun `colors come only from the palette`() {
        val hardcoded = Regex("""0x[0-9A-Fa-f]{6,8}|Color\.(parseColor|rgb|argb|[A-Z]+\b)|"#[0-9A-Fa-f]{3,8}"""")
        listOf("WorkoutAwardsCard.kt" to card, "LifetimeAwardsLine.kt" to line, "HistoryAwardsViews.kt" to views).forEach { (name, src) ->
            assertFalse(hardcoded.containsMatchIn(src), "$name must take its colors from the palette")
        }
        assertTrue(card.contains("setTextColor(color)") && card.contains("p.accentInk") && card.contains("p.textMuted"))
    }
}
