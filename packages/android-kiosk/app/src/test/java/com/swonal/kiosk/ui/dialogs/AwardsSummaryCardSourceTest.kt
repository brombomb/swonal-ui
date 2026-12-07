package com.swonal.kiosk.ui.dialogs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't show a dialog, so these guard the source: where the awards card sits in the summary,
 * that it does nothing with awards off, loads off the main thread in the view's scope, and only shows
 * once there is something to show.
 */
class AwardsSummaryCardSourceTest {

    private fun source(name: String) =
        File("src/main/java/com/swonal/kiosk/ui/dialogs/$name").readText().replace("\r\n", "\n")

    private val dialog = source("PostWorkoutSummaryDialog.kt")
    private val card = source("AwardsSummaryCard.kt")

    private fun indexOf(src: String, needle: String): Int =
        src.indexOf(needle).also { assertTrue(it >= 0, "missing: $needle") }

    @Test
    fun `the card goes right after the PR card block, before the blank line above the muscle groups`() {
        // Keeps the heart-rate card PR's insertion (after that blank line) merging cleanly: PR, Awards, HR.
        val placement = Regex(
            """content\.addView\(prCard\)\n {8}\}\n {8}AwardsSummaryCard\.attach\(this, content, session, repo, p\)\n\n {8}val muscleVols = ownSets"""
        )
        assertTrue(placement.containsMatchIn(dialog), "AwardsSummaryCard.attach must follow the PR card block directly")
        assertEquals(1, Regex("""AwardsSummaryCard""").findAll(dialog).count(), "the dialog calls the card once")
    }

    @Test
    fun `awards off adds nothing and reads nothing`() {
        val gate = indexOf(card, "if (!AwardsGate.enabled(repo.prefs)) return\n")
        assertTrue(gate < indexOf(card, "content.addView(card)"), "the gate must come before the placeholder")
        assertTrue(gate < indexOf(card, "awardsEarnedInWorkout(session.id"), "the gate must come before the read")
    }

    @Test
    fun `the placeholder is added hidden`() {
        assertTrue(indexOf(card, "visibility = View.GONE") < indexOf(card, "content.addView(card)"))
    }

    @Test
    fun `the read runs on IO, time-limited, in the dialog's view scope`() {
        assertTrue(card.contains("fragment.viewLifecycleOwner.lifecycleScope.launch {"))
        assertTrue(Regex("""loadAwards\(LOAD_TIMEOUT_MS\)\s*\{\s*withContext\(Dispatchers\.IO\)\s*\{\s*db\.awardsEarnedInWorkout\(""")
            .containsMatchIn(card), "the read must run inside withContext(Dispatchers.IO) under the load limit")
        assertFalse(card.contains("GlobalScope"))
    }

    @Test
    fun `the card shows only after a live view and something to show, and hides on failure`() {
        val visible = Regex("""View\.VISIBLE""").findAll(card).map { it.range.first }.toList()
        assertEquals(1, visible.size, "the card is made visible in one place")
        assertTrue(indexOf(card, "if (!fragment.isAdded || fragment.view == null || !AwardsGate.enabled(repo.prefs)) return@launch") < visible.single())
        assertTrue(indexOf(card, "if (sections.isEmpty()) return@launch") < visible.single())
        // Failures: cancellation rethrown, anything else leaves the card hidden (attach and loadAwards).
        assertEquals(2, Regex("""catch \(e: CancellationException\) \{\s*throw e\s*\}""").findAll(card).count())
        assertTrue(indexOf(card, "} catch (e: Exception) {") > visible.single(), "a failure must not reach the visible line")
    }
}
