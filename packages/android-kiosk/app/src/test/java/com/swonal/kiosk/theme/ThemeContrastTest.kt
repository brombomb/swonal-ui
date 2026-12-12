package com.swonal.kiosk.theme

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The WCAG math behind the theme pack contrast check, and the check itself on packs built to fail it. */
class ThemeContrastTest {

    private val white = 0xFFFFFFFF.toInt()
    private val black = 0xFF000000.toInt()

    @Test
    fun `luminance and ratios match known WCAG values`() {
        assertEquals(0.0, ThemeContrast.relativeLuminance(black), 1e-9)
        assertEquals(1.0, ThemeContrast.relativeLuminance(white), 1e-9)
        assertEquals(21.0, ThemeContrast.ratio(black, white), 1e-9)
        assertEquals(1.0, ThemeContrast.ratio(0xFF777777.toInt(), 0xFF777777.toInt()), 1e-9)
        // #777777 on white is the classic "just under AA" grey: 4.48:1.
        assertEquals(4.48, ThemeContrast.ratio(0xFF777777.toInt(), white), 0.005)
        // #767676 is the lightest grey that passes on white: 4.54:1.
        assertEquals(4.54, ThemeContrast.ratio(0xFF767676.toInt(), white), 0.005)
        // Order doesn't matter.
        assertEquals(ThemeContrast.ratio(white, 0xFF0000FF.toInt()), ThemeContrast.ratio(0xFF0000FF.toInt(), white), 1e-12)
        // Pure blue on white: 8.59:1.
        assertEquals(8.59, ThemeContrast.ratio(0xFF0000FF.toInt(), white), 0.005)
    }

    @Test
    fun `ratio ignores alpha and composite blends a translucent color over what is under it`() {
        assertEquals(21.0, ThemeContrast.ratio(0x00000000, white), 1e-9)
        assertEquals(white, ThemeContrast.composite(0x00000000, white))
        assertEquals(black, ThemeContrast.composite(black, white))
        // Black at alpha 0x80 (128/255) over white: 255 x 127/255 = 127 per channel.
        assertEquals(0xFF7F7F7F.toInt(), ThemeContrast.composite(0x80000000.toInt(), white))
        // Translucent text is measured as drawn: white at 25% on black is #404040, about 2:1.
        assertEquals(0xFF404040.toInt(), ThemeContrast.composite(0x40FFFFFF, black))
        assertTrue(ThemeContrast.textRatio(0x40FFFFFF, black) < 2.5)
        assertEquals(21.0, ThemeContrast.textRatio(white, black), 1e-9)
    }

    @Test
    fun `Classic passes its own contrast check`() {
        assertEquals(emptyList<String>(), ThemePackValidator.failures(ThemePacks.CLASSIC))
    }

    @Test
    fun `low-contrast text fails, on each surface the brief names`() {
        // A dark variant's canvas is dark, so on it the text itself is made too dark.
        val dimText = ThemePackValidator.failures(
            ThemePack(id = "t", name = "T", dark = mapOf(ThemeColorKey.TEXT_PRIMARY to 0xFF5A5A5A.toInt()))
        )
        assertTrue(dimText.any { it.contains("textPrimary on canvas") }, dimText.toString())
        val surfaces = listOf(
            ThemeColorKey.SURFACE_SOLID to "textPrimary on surface solid",
            ThemeColorKey.ELEVATED to "textPrimary on elevated",
            ThemeColorKey.SECONDARY_BAR to "textPrimary on secondary bar",
            ThemeColorKey.DIALOG to "textPrimary on dialog"
        )
        for ((key, expected) in surfaces) {
            // A mid grey surface under Classic's near-white text: about 3.3:1.
            val failures = ThemePackValidator.failures(ThemePack(id = "t", name = "T", dark = mapOf(key to 0xFF8A8A8A.toInt())))
            assertTrue(failures.any { it.contains(expected) }, "$key: $failures")
        }
    }

    @Test
    fun `muted text below 4_5 to 1 on the canvas or surface solid fails`() {
        // Classic dark's muted grey is 7.8:1; #5B6577 on the dark canvas is about 3.3:1.
        val failures = ThemePackValidator.failures(
            ThemePack(id = "t", name = "T", dark = mapOf(ThemeColorKey.TEXT_MUTED to 0xFF5B6577.toInt()))
        )
        assertTrue(failures.any { it.contains("textMuted on canvas") }, failures.toString())
        assertTrue(failures.any { it.contains("textMuted on surface solid") }, failures.toString())
    }

    @Test
    fun `translucent text is composited before it is measured`() {
        // Opaque white passes everywhere on Classic dark; the same white at 40% does not.
        val opaque = ThemePack(id = "t", name = "T", dark = mapOf(ThemeColorKey.TEXT_PRIMARY to white))
        val faint = ThemePack(id = "t", name = "T", dark = mapOf(ThemeColorKey.TEXT_PRIMARY to 0x66FFFFFF))
        assertEquals(emptyList<String>(), ThemePackValidator.failures(opaque))
        assertTrue(ThemePackValidator.failures(faint).any { it.contains("textPrimary on canvas") })
    }

    @Test
    fun `a dial disk the weight number can't be read on fails`() {
        val failures = ThemePackValidator.failures(
            ThemePack(id = "t", name = "T", dark = mapOf(ThemeColorKey.DIAL_IDLE_CENTER to 0xFFC8C8C8.toInt()))
        )
        assertTrue(failures.any { it.contains("dial weight on the idle disk center") }, failures.toString())
        assertTrue(failures.any { it.contains("dial unit label on the idle disk center") }, failures.toString())
    }

    @Test
    fun `a surface that hides the fixed safety colors fails`() {
        // Amber-ish cards: Classic's warning text (amber) nearly vanishes on them.
        val failures = ThemePackValidator.failures(
            ThemePack(
                id = "t",
                name = "T",
                dark = mapOf(
                    ThemeColorKey.SURFACE_TOP to 0xFF7A5200.toInt(),
                    ThemeColorKey.TEXT_PRIMARY to white
                )
            )
        )
        assertTrue(failures.any { it.contains("warning text on surface top") }, failures.toString())
    }

    @Test
    fun `a surface that hides an accent swatch fails, with the swatch named`() {
        // A blue canvas: Dark Blue accent ink (icons, accent text) disappears on it.
        val failures = ThemePackValidator.failures(
            ThemePack(
                id = "t",
                name = "T",
                dark = mapOf(ThemeColorKey.CANVAS to 0xFF0A1A60.toInt(), ThemeColorKey.CANVAS_CENTER to 0xFF0A1A60.toInt())
            )
        )
        assertTrue(failures.any { it.startsWith("dark, Dark Blue: accent ink on canvas") }, failures.toString())
    }

    @Test
    fun `the canvas must be opaque and match the variant's lightness`() {
        val translucent = ThemePack(id = "t", name = "T", dark = mapOf(ThemeColorKey.CANVAS to 0xCC06090E.toInt()))
        assertEquals(listOf("dark: canvas must be opaque"), ThemePackValidator.failures(translucent))

        val lightDark = ThemePack(
            id = "t",
            name = "T",
            dark = ThemePacks.CLASSIC_LIGHT,
            light = null
        )
        assertTrue(ThemePackValidator.failures(lightDark).contains("dark: canvas is too light for a dark variant"))

        val darkLight = ThemePack(id = "t", name = "T", dark = emptyMap(), light = ThemePacks.CLASSIC_DARK)
        assertTrue(ThemePackValidator.failures(darkLight).contains("light: canvas is too dark for a light variant"))
    }

    @Test
    fun `a missing light variant is not checked, a present one is`() {
        val badLight = mapOf(ThemeColorKey.TEXT_PRIMARY to 0xFFB0B0B0.toInt())
        assertEquals(emptyList<String>(), ThemePackValidator.failures(ThemePack(id = "t", name = "T")))
        val failures = ThemePackValidator.failures(ThemePack(id = "t", name = "T", light = badLight))
        assertTrue(failures.isNotEmpty() && failures.all { it.startsWith("light") }, failures.toString())
    }
}
