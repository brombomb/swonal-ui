package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't run History's views, so this guards in the source that the native Muscle
 * Recovery & Readiness pane follows the theme pack like the rest of History: its text uses the
 * gated `sans*` faces and its rounded shapes take the palette's corner style. The pane is rebuilt
 * whenever History redraws on [com.swonal.kiosk.theme.ThemeStyleGate.shownFlow], so it shows a
 * pack's style only after the weight-off gate releases it.
 */
class MuscleReadinessPaneSourceTest {

    // Line endings normalized: Windows checkouts use CRLF.
    private fun source(name: String): String =
        File("src/main/java/com/swonal/kiosk/ui/history/$name").readText().replace("\r\n", "\n")

    private val files = listOf("MuscleReadinessPane.kt", "MuscleRecoveryFigures.kt")

    @Test
    fun `the readiness pane's text uses the pack font`() {
        for (name in files) {
            val text = source(name)
            assertFalse(Regex("""SwonalFonts\.(inter|mono)\w*\(""").containsMatchIn(text), "$name uses a fixed font")
            assertFalse(Regex("""Typeface\.(create|DEFAULT)""").containsMatchIn(text), "$name uses a system font")
        }
        assertEquals(4, Regex("""SwonalFonts\.sans\w+\(context\)""").findAll(source("MuscleReadinessPane.kt")).count())
        assertEquals(1, Regex("""SwonalFonts\.sans\w+\(context\)""").findAll(source("MuscleRecoveryFigures.kt")).count())
    }

    @Test
    fun `the readiness pane's rounded shapes follow the corner style`() {
        for (name in files) {
            val text = source(name)
            // Per-corner radii and canvas-drawn round rects would bypass the palette's corner style.
            assertFalse(Regex("""cornerRadii|RoundRect\(""").containsMatchIn(text), "$name draws rounded shapes outside cornerRadius")
            for (m in Regex("""cornerRadius\s*=\s*([^;\n}]+)""").findAll(text)) {
                val value = m.groupValues[1].trim()
                assertTrue(value.startsWith("palette.cornerRadiusPx("), "$name: fixed corner radius `$value`")
            }
        }
        assertEquals(3, Regex("""cornerRadius = palette\.cornerRadiusPx\(""").findAll(source("MuscleReadinessPane.kt")).count())
    }
}
