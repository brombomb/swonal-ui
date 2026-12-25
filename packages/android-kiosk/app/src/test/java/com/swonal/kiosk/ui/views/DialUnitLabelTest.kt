package com.swonal.kiosk.ui.views

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The dial says the weight is per side, and the LEFT/RIGHT panels show no weight: the board's weight is what each
 * cable pulls, and it reports no force per cable (the panels showed half of it as each side's "load").
 */
class DialUnitLabelTest {

    @Test
    fun `the dial's unit line says per side, for the target and the applied weight`() {
        assertEquals("TARGET LB PER SIDE", dialUnitLabel(enabled = false, unit = "LB"))
        assertEquals("APPLIED LB PER SIDE", dialUnitLabel(enabled = true, unit = "LB"))
        assertEquals("TARGET KG PER SIDE", dialUnitLabel(enabled = false, unit = "kg"))
        assertEquals("APPLIED KG PER SIDE", dialUnitLabel(enabled = true, unit = "KG"))
    }

    @Test
    fun `on a Smart Bar move the dial's unit line says total, not per side`() {
        // The dial shows the bar's total on a bar move (twice the per-cable weight, BarWeight), so its line is TOTAL.
        assertEquals("TARGET LB TOTAL", dialUnitLabel(enabled = false, unit = "LB", bar = true))
        assertEquals("APPLIED LB TOTAL", dialUnitLabel(enabled = true, unit = "LB", bar = true))
        assertEquals("TARGET KG TOTAL", dialUnitLabel(enabled = false, unit = "kg", bar = true))
        assertEquals("APPLIED KG TOTAL", dialUnitLabel(enabled = true, unit = "KG", bar = true))
        assertEquals("TARGET LB PER SIDE", dialUnitLabel(enabled = false, unit = "LB", bar = false))
    }

    private fun source(name: String) =
        File("src/main/java/com/swonal/kiosk/ui/views/$name").readText().replace("\r\n", "\n")

    @Test
    fun `the dial uses that line whenever the motor status is known`() {
        val dial = source("LoadDialView.kt")
        // The motor's look takes it; an off-Tonal step's look (#339) shows the move's own target line there instead.
        assertTrue(
            Regex("""cachedUnitLabel = when \{\s*statusUnknown -> UNKNOWN_STATUS_LABEL\s*offTonal != null -> offTonal\.label\s*else -> dialUnitLabel\(enabled, activeUnit, barTotal\)\s*\}""")
                .containsMatchIn(dial),
            "LoadDialView must take its unit line from dialUnitLabel"
        )
        assertTrue(dial.contains("private var cachedUnitLabel: String = \"TARGET LB PER SIDE\""), "the first draw says per side too")
        assertEquals(1, Regex("""\bcachedUnitLabel = """).findAll(dial).count(), "no other path sets the dial's line")
    }

    @Test
    fun `the LEFT and RIGHT panels show no weight, and keep velocity and ROM`() {
        val panel = source("CableTravelView.kt")
        assertFalse(panel.contains(".loadLb"), "CableTravelView must not read the cable's load_lb")
        assertFalse(panel.contains("formatExactWeight"), "CableTravelView must not draw a weight")
        assertTrue(panel.contains("canvas.drawText(cachedVelStr, cx, cachedY1, velocityPaint)"), "velocity stays, on the first row")
        assertTrue(panel.contains("canvas.drawText(cachedRomStr, cx, cachedY2, romPaint)"), "ROM stays, on the second row")
    }
}
