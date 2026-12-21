package com.swonal.kiosk.ui.dialogs.summary

import com.swonal.kiosk.ui.dialogs.AwardsSummaryCard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The summary's "vs last time" chip: its time-limited load ([loadVsLastTime]) and, since unit tests can't
 * show the dialog, the source that places it and feeds it.
 */
class VsLastTimeChipTest {

    private val limit = VsLastTimeChip.LOAD_TIMEOUT_MS

    private fun source(path: String) = File("src/main/java/com/swonal/kiosk/ui/dialogs/$path").readText().replace("\r\n", "\n")

    @Test
    fun `the load compares this workout with the earlier volume within the limit`() = runTest {
        val got = loadVsLastTime(limit, 1060.0, stillWanted = { true }) {
            delay(limit - 1)
            1000.0
        }
        assertEquals(VsLastTime(VolumeTrend.UP, 6, "▲ 6% vs last time", "Up 6 percent compared with last time"), got)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a read past the limit gives nothing, at the limit`() = runTest {
        assertNull(loadVsLastTime(limit, 1060.0, stillWanted = { true }) { awaitCancellation() })
        assertEquals(limit, currentTime)
    }

    @Test
    fun `a failed read, or no earlier workout, gives nothing`() = runTest {
        assertNull(loadVsLastTime(limit, 1060.0, stillWanted = { true }) { throw IllegalStateException("db closed") })
        assertNull(loadVsLastTime(limit, 1060.0, stillWanted = { true }) { null })
    }

    @Test
    fun `no volume of the owner's own this time gives nothing`() = runTest {
        assertNull(loadVsLastTime(limit, 0.0, stillWanted = { true }) { 1000.0 })
    }

    @Test
    fun `the view gone during the load shows nothing`() = runTest {
        var wanted = true
        assertNull(loadVsLastTime(limit, 1060.0, stillWanted = { wanted }) { wanted = false; 1000.0 })
    }

    @Test
    fun `cancellation is not swallowed`() = runTest {
        val thrown = try {
            loadVsLastTime(limit, 1060.0, stillWanted = { true }) { throw CancellationException("view destroyed") }
            null
        } catch (e: CancellationException) {
            e
        }
        assertEquals("view destroyed", thrown?.message)
    }

    @Test
    fun `the chip waits as long as the awards card`() {
        assertEquals(AwardsSummaryCard.LOAD_TIMEOUT_MS, VsLastTimeChip.LOAD_TIMEOUT_MS)
    }

    @Test
    fun `the dialog puts the chip under the hero and compares the owner's own sets`() {
        val dialog = source("PostWorkoutSummaryDialog.kt")
        assertTrue(Regex("""val hero = v\.hero\([^\n]*\)\n[ \t]*content\.addView\(hero\)\n(?:[ \t]*//[^\n]*\n)?[ \t]*VsLastTimeChip\.attach\(this, hero, session, ownSets\.sumOf \{ setVolumeLb\(it\) \}, repo, v\)""")
            .containsMatchIn(dialog), "the chip goes under the hero, fed the owner's own sets, not the server's total")
        assertEquals(1, Regex("""VsLastTimeChip\.attach\(""").findAll(dialog).count(), "the dialog attaches the chip once")
    }

    @Test
    fun `the chip reads the owner's last time in the view's scope and only reads`() {
        val chip = source("summary/VsLastTimeChip.kt")
        assertTrue(chip.contains("fragment.viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {"),
            "the load must be posted to Main in the view's scope, never inline in onCreateView")
        assertEquals(1, Regex("""lifecycleScope\.launch\b""").findAll(chip).count())
        assertTrue(Regex("""stillWanted = \{[^}]*fragment\.isAdded[^}]*fragment\.view != null""").containsMatchIn(chip))
        assertTrue(Regex("""loadVsLastTime\(\s*LOAD_TIMEOUT_MS,\s*ownVolumeLb,""").containsMatchIn(chip), "the load is time-limited")
        assertTrue(chip.contains("withContext(Dispatchers.IO) { db.previousRoutineVolume(session.userId, session.templateId, session.id) }"),
            "the owner's volume, this routine, before this workout, read on IO")
        assertEquals(1, Regex("""hero\.addView\(""").findAll(chip).count(), "the chip is added in one place, once loaded")
        listOf("GlobalScope", "runBlocking", "Main.immediate)", "Weight(", "disableWeight", "daemon", "Resistance", "Attachment").forEach {
            assertFalse(chip.contains(it, ignoreCase = true), "no blocking, inline or motor call: $it")
        }
    }

    @Test
    fun `only a rise is in the success colors, and TalkBack reads the change in words with the total`() {
        val chip = source("summary/VsLastTimeChip.kt")
        assertTrue(chip.contains("views.chip(change.text, positive = change.trend == VolumeTrend.UP)"), "a drop or no change is muted, never green")
        assertTrue(Regex("""views\.chip\([^\n]*\)\.apply \{\s*importantForAccessibility = View\.IMPORTANT_FOR_ACCESSIBILITY_NO\s*\}""").containsMatchIn(chip),
            "the arrow is never read aloud")
        assertTrue(chip.contains("hero.contentDescription = \"\${hero.contentDescription}. \${change.spokenText}\""), "the total's spoken text says the change")
    }
}
