package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't run History's views, so this guards the "what counts" section's wiring in the source:
 * the Strength tab adds it once, right after the region cards, in the lifter's unit; and the section has
 * nothing tappable.
 */
class StrengthMovesSectionSourceTest {

    private fun source(name: String): String =
        File("src/main/java/com/swonal/kiosk/ui/history/$name").readText().replace("\r\n", "\n")

    @Test
    fun `the Strength tab adds the section once, right after the region cards`() {
        val tab = source("StrengthTab.kt")
        val builder = tab.substringAfter("private fun render(").substringBefore("\n    }\n")
        assertTrue(
            builder.contains("\n        addRegionCards(report.current)\n        StrengthMovesSection.addTo(body, host, report, key.unit, key.exercises)\n"),
            "the list goes right below the region cards, in the unit and with the library the tab was read with"
        )
        assertEquals(1, Regex("""StrengthMovesSection\.""").findAll(tab).count())
    }

    @Test
    fun `the section is read-only`() {
        val section = source("StrengthMovesSection.kt")
        listOf("setOnClickListener", "setOnTouchListener", "isClickable = true", "isFocusable = true").forEach {
            assertFalse(section.contains(it), "nothing in the section is tappable ($it)")
        }
        // It shows the report it is given: it reads nothing and never touches weight, the motor or the lock.
        listOf("repo.", "disableWeight", "setWeight", "localDaemon", "authRequired", "sendCommand").forEach {
            assertFalse(section.contains(it), "StrengthMovesSection must not reference $it")
        }
    }
}
