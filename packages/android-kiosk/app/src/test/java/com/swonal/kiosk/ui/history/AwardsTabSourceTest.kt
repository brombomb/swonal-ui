package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't run History's views, so this guards the Awards tab's wiring in the source: where
 * it is registered, that it reads on IO through one loader with a generation check, and that its
 * reloads follow the page's lifecycle like [PeriodSummaryPanel]'s week-start watch.
 */
class AwardsTabSourceTest {

    private fun source(name: String): String = File("src/main/java/com/swonal/kiosk/ui/history/$name").readText()

    private val tab by lazy { source("AwardsTab.kt") }

    @Test
    fun `the Awards tab is registered last in History`() {
        val screen = source("HistoryScreen.kt")
        val line = screen.lines().singleOrNull { it.contains("private val tabs: List<HistoryPage> = listOf(") }
        assertTrue(line != null, "HistoryScreen's tab list not found")
        val names = Regex("""(\w+Tab)\(\)""").findAll(line!!).map { it.groupValues[1] }.toList()
        assertEquals(listOf("CalendarTab", "SummaryTab", "ExercisesTab", "PrsTab", "LifetimeTab", "AwardsTab"), names)
        assertEquals("Awards", AwardsTab().title)
    }

    @Test
    fun `one loader reads awards on IO and drops stale results`() {
        assertEquals(1, Regex("""\.awardsFor\(""").findAll(tab).count(), "the tab reads awards in exactly one place")
        assertTrue(Regex("""withContext\(Dispatchers\.IO\)\s*\{\s*db\.awardsFor\(lifterId, now, tz\)""").containsMatchIn(tab))
        assertTrue(Regex("""val gen = \+\+generation""").containsMatchIn(tab))
        assertTrue(Regex("""if \(gen != generation\) return@launch""").containsMatchIn(tab))
        assertTrue(Regex("""catch \(e: CancellationException\)\s*\{\s*throw e\s*}""").containsMatchIn(tab))
        assertFalse(tab.contains("GlobalScope"))
    }

    @Test
    fun `a failed read shows the error row, never zeros`() {
        assertTrue(tab.contains("val shown = state != null && show(state, key)"))
        assertTrue(tab.contains("if (!shown) showMessage(\"Couldn't load awards.\", retry = true)"))
        // Building the views is guarded too, so a render failure shows the error row instead of crashing.
        assertTrue(Regex("""private fun show\(state: AwardState, key: AwardsTabModel\.LoadKey\): Boolean = try \{\s*render\(state, key\)""").containsMatchIn(tab))
    }

    @Test
    fun `reloads follow the page's lifecycle and every input of the load`() {
        assertTrue(tab.contains("addOnAttachStateChangeListener"))
        assertTrue(tab.contains("findViewTreeLifecycleOwner()"))
        assertTrue(tab.contains("repeatOnLifecycle(Lifecycle.State.STARTED)"))
        assertTrue(tab.contains("onViewDetachedFromWindow"))
        // Sets logged/edited/undone, week start and unit, and the day/zone loop.
        assertTrue(tab.contains(".combine(host.repo.setsLoggedFlow)"))
        assertTrue(Regex("""\?\.weekStart to unitOf\(ui\)""").containsMatchIn(tab))
        assertTrue(tab.contains("AwardsTabModel.reloadWaitMs("))
        // A value equal to the one loaded doesn't reload again (deduplicated with the page re-render).
        assertTrue(tab.contains("if (sets != loadedSetsVersion || isStale()) load()"))
    }

    @Test
    fun `coming back to the tab reuses the last result only while nothing it read has changed`() {
        assertTrue(Regex("""it\.key == currentKey\([^)]*\)[^&]*&&\s*it\.setsVersion == host\.repo\.setsLoggedFlow\.value""").containsMatchIn(tab))
        assertTrue(tab.contains("onLoaded(if (shown && state != null) AwardsLoaded(key, setsVersion, state) else null)"))
    }

    @Test
    fun `next up rows are one accessible stop with ellipsized text`() {
        assertTrue(tab.contains("contentDescription = r.description"))
        assertTrue(tab.contains("IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS"))
        assertTrue(tab.contains("ellipsize = TextUtils.TruncateAt.END"))
        // Only the clickable Try again takes D-pad focus; cards without a focused state don't.
        assertEquals(1, Regex("""isFocusable = true""").findAll(tab).count())
    }

    @Test
    fun `the tab keeps its scroll in its own field, not the ScrollView's`() {
        assertFalse(Regex("""setOnScrollChangeListener\s*\{[^}]*->\s*scrollY\s*=""").containsMatchIn(tab))
        assertTrue(tab.contains("setOnScrollChangeListener { _, _, y, _, _ -> memory.onScrolled(y) }"))
    }

    @Test
    fun `delete and edit confirmations say awards are recalculated too`() {
        val line = "Totals, PRs and awards are recalculated. You can undo for a few seconds."
        for (file in listOf("HistoryDeleteDialog.kt", "SetEditDialog.kt")) {
            val src = source(file)
            assertTrue(src.contains(line), "$file lacks the line that says awards are recalculated")
            assertFalse(src.contains("Totals and PRs are recalculated"), "$file still has the old line")
        }
    }
}
