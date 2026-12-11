package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't run History's views, so this guards the Strength tab's wiring in the source: where it
 * sits in the tab bar, that tab labels are limited to one line with an 8 dp gap, the body builder's section
 * order (other sections hook in after each call), and that it loads like the Awards tab.
 */
class StrengthTabSourceTest {

    private fun source(name: String): String =
        File("src/main/java/com/swonal/kiosk/ui/history/$name").readText().replace("\r\n", "\n")

    private val tab by lazy { source("StrengthTab.kt") }
    private val screen by lazy { source("HistoryScreen.kt") }

    @Test
    fun `the Strength tab sits between PRs and Lifetime`() {
        // HistoryEntryTest pins the full title list.
        val tabs = historyTabs()
        assertTrue(tabs[3] is PrsTab)
        assertTrue(tabs[4] is StrengthTab)
        assertTrue(tabs[5] is LifetimeTab)
        assertEquals("Strength", tabs[4].title)
        assertEquals(1, tabs.count { it is StrengthTab })
    }

    @Test
    fun `tab pills stay on one line with an 8 dp gap`() {
        val bar = screen.substringAfter("private fun renderTabBar()").substringBefore("private fun renderBackBar(")
        assertTrue(bar.contains("maxLines = 1"), "tab labels never wrap")
        assertTrue(bar.contains("if (idx < tabs.lastIndex) marginEnd = dp(8)"))
        assertFalse(bar.contains("dp(10)"))
    }

    @Test
    fun `the body builder adds the score card before the region cards`() {
        // Order only: other sections hook in with one call after each of these without editing this test.
        val builder = tab.substringAfter("private fun render(").substringBefore("\n    }\n")
        val score = builder.indexOf("addScoreCard(card)")
        val regions = builder.indexOf("addRegionCards(report.current)")
        assertTrue(score >= 0, "render() adds the score card")
        assertTrue(regions > score, "render() adds the region cards after the score card")
        assertEquals(1, Regex("""addScoreCard\(""").findAll(tab).count() - 1, "one call besides the definition")
        assertEquals(1, Regex("""addRegionCards\(""").findAll(tab).count() - 1, "one call besides the definition")
    }

    @Test
    fun `one loader reads on IO, one read at a time, and a failure shows the error row`() {
        assertEquals(1, Regex("""\.strengthReportFor\(""").findAll(tab).count(), "the tab reads in exactly one place")
        assertTrue(Regex("""withContext\(Dispatchers\.IO\)\s*\{\s*db\.strengthReportFor\(lifterId\)""").containsMatchIn(tab))
        assertTrue(Regex("""if \(loadJob\?\.isActive == true\)\s*\{\s*reloadPending = true\s*return\s*}""").containsMatchIn(tab))
        assertTrue(Regex("""loadJob = null\s*if \(reloadPending\)\s*\{[^}]*if \(watchers > 0\) load\(\)\s*return@launch\s*}""").containsMatchIn(tab))
        assertTrue(Regex("""watchers\+\+\s*launch\s*\{\s*try\s*\{\s*awaitCancellation\(\)\s*}\s*finally\s*\{\s*watchers--""").containsMatchIn(tab))
        // A reread held back while stopped runs before the replayed flows are collected.
        assertTrue(Regex("""if \(reloadPending\) load\(\)\s*launch\s*\{\s*host\.repo\.uiStateFlow""").containsMatchIn(tab))
        assertTrue(Regex("""catch \(e: CancellationException\)\s*\{\s*throw e\s*}""").containsMatchIn(tab))
        assertTrue(tab.contains("val ok = report != null && show(report, key)"))
        assertTrue(tab.contains("if (!ok) showMessage(StrengthTabModel.ERROR, retry = true)"))
        assertFalse(tab.contains("GlobalScope"))
    }

    @Test
    fun `reloads follow the page's lifecycle and every input of the load key`() {
        assertTrue(tab.contains("addOnAttachStateChangeListener"))
        assertTrue(tab.contains("repeatOnLifecycle(Lifecycle.State.STARTED)"))
        assertTrue(tab.contains("onViewDetachedFromWindow"))
        assertTrue(tab.contains(".map { ui -> unitOf(ui) to ui.exercises }"))
        assertTrue(tab.contains(".combine(host.repo.setsLoggedFlow)"))
        assertTrue(tab.contains(".collect { key -> if (key != loadedKey) load() }"))
        assertTrue(tab.contains("StrengthTabModel.LoadKey(lifterId, host.repo.setsLoggedFlow.value, unitOf(ui), ui.exercises)"))
    }

    @Test
    fun `the tab never touches weight or the motor and is not gated by the lock`() {
        listOf("disableWeight", "setWeight", "localDaemon", "authRequired", "sendCommand").forEach {
            assertFalse(tab.contains(it), "StrengthTab must not reference $it")
        }
    }
}
