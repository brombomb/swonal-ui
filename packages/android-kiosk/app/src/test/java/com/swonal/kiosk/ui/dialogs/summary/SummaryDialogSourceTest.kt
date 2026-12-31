package com.swonal.kiosk.ui.dialogs.summary

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't show the dialog, so these guard the source: the summary only reads and dismisses,
 * its animations stop with its view, and the breakdown's open state survives recreation.
 */
class SummaryDialogSourceTest {

    private fun source(path: String) = File("src/main/java/com/swonal/kiosk/ui/dialogs/$path").readText().replace("\r\n", "\n")

    private val dialog = source("PostWorkoutSummaryDialog.kt")
    private val motion = source("summary/SummaryMotion.kt")
    private val views = source("summary/SummaryViews.kt")

    @Test
    fun `the dialog uses the repository only for its state, the exports, the last set's rating and the three reads it hands on`() {
        val repoUses = Regex("""\brepo\.(\w+)""").findAll(dialog).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("uiStateFlow", "localEngine", "rateSet"), repoUses)
        assertEquals(setOf("exportSessionsCsv", "exportSessionsJson"),
            Regex("""repo\.localEngine\.(\w+)""").findAll(dialog).map { it.groupValues[1] }.toSet())
        listOf(dialog, views, motion).forEach { src ->
            listOf("Weight(", "disableWeight", "daemon", "Resistance", "Attachment", "showNow", "showDialogOnce").forEach {
                assertFalse(src.contains(it, ignoreCase = true), "no weight, motor or show call: $it")
            }
        }
    }

    @Test
    fun `Done and the close button only dismiss`() {
        assertTrue(Regex("""makeAccentButton\("Done"\) \{\s*dismiss\(\)\s*\}""").containsMatchIn(dialog))
        assertTrue(Regex("""onClose = \{ dismiss\(\) \}""").containsMatchIn(dialog))
    }

    @Test
    fun `every animation is cancelled when the view goes away`() {
        assertTrue(Regex("""override fun onDestroyView\(\) \{\s*motion\?\.cancelAll\(\)\s*motion = null\s*super\.onDestroyView\(\)""")
            .containsMatchIn(dialog))
        // Each animator is tracked from its start; none outlives the view through a handler.
        assertEquals(1, Regex("""\.start\(\)""").findAll(motion).count(), "animators start only through start()")
        assertTrue(motion.contains("running.add(animator)"))
        listOf("postDelayed", "Handler", "animate()").forEach { assertFalse(motion.contains(it), "no untracked motion: $it") }
    }

    @Test
    fun `the count-up reads the fraction and reuses one buffer, so a frame allocates nothing`() {
        assertTrue(motion.contains("animator.animatedFraction"), "animatedValue would box a Float every frame")
        assertFalse(motion.contains("animatedValue"))
        assertTrue(motion.contains("text.setText(buffer, 0, writeGrouped(value, buffer))"))
    }

    @Test
    fun `recreation keeps the breakdown's open state and doesn't replay the motion`() {
        assertTrue(dialog.contains("outState.putBoolean(STATE_BREAKDOWN_EXPANDED, breakdownExpanded)"))
        assertTrue(dialog.contains("breakdownExpanded = savedInstanceState?.getBoolean(STATE_BREAKDOWN_EXPANDED, false) ?: false"))
        assertTrue(dialog.contains("SummaryMotion(enabled = savedInstanceState == null)"))
    }

    @Test
    fun `the footer and toggles are at least 48 dp tall`() {
        val footer = Regex("""FOOTER_HEIGHT_DP = (\d+)""").find(dialog)!!.groupValues[1].toInt()
        val toggle = Regex("""TOGGLE_MIN_HEIGHT_DP = (\d+)""").find(views)!!.groupValues[1].toInt()
        val close = Regex("""CLOSE_SIZE_DP = (\d+)""").find(views)!!.groupValues[1].toInt()
        listOf(footer, toggle, close).forEach { assertTrue(it >= 48, "touch target $it dp") }
    }
}
