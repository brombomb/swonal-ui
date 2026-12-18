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
        // The idle tick ring is drawn in faint muted grey: it fades too.
        assertTrue(failures.any { it.contains("idle tick ring on canvas") }, failures.toString())
    }

    @Test
    fun `the WEIGHT ON pill is measured at the low point of its pulse, over the pack's engaged disk`() {
        assertEquals(0.64f, DialLook.PILL_PULSE_MIN_ALPHA, 1e-6f)
        // A light surface solid shows through the pill's translucent accent fill and washes out the
        // white label of the darker swatches (the engaged disk's edge is surface solid).
        val failures = ThemePackValidator.failures(
            ThemePack(id = "t", name = "T", dark = mapOf(ThemeColorKey.SURFACE_SOLID to 0xFFC0C0C0.toInt()))
        )
        assertTrue(failures.any { it.startsWith("dark, Ultra Violet: WEIGHT ON pill label on the engaged disk edge") }, failures.toString())
        // Classic's own pill passes (where Classic is under 4.5:1, a pack is held to 90% of it).
        assertTrue(ThemePackValidator.failures(ThemePacks.CLASSIC).none { it.contains("WEIGHT ON") })
    }

    @Test
    fun `a custom accent is checked per pack and never fails with Classic`() {
        val blueCanvas = ThemePack(
            id = "t",
            name = "T",
            dark = mapOf(ThemeColorKey.CANVAS to 0xFF0A1A60.toInt(), ThemeColorKey.CANVAS_CENTER to 0xFF0A1A60.toInt())
        )
        val custom = "#2040C0" // not a swatch
        assertTrue(SwonalThemeTokens.ACCENT_SWATCHES.none { it.hex.equals(custom, ignoreCase = true) })
        assertEquals(emptyList<String>(), ThemePackValidator.accentFailures(ThemePacks.CLASSIC, true, custom))
        assertEquals(emptyList<String>(), ThemePackValidator.accentFailures(ThemePacks.CLASSIC, false, custom))
        val failures = ThemePackValidator.accentFailures(blueCanvas, true, custom)
        assertTrue(failures.any { it.startsWith("dark, #2040C0: accent ink on canvas") }, failures.toString())
        // The light variant the lifter would see is Classic light (the pack has none): fine.
        assertEquals(emptyList<String>(), ThemePackValidator.accentFailures(blueCanvas, false, custom))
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
    fun `the safety colors are checked on every surface body text is, the card bottom and secondary bar too`() {
        // Amber only at the bottom of the card gradient (Neon review of #366, finding 2).
        val bottom = ThemePackValidator.failures(
            ThemePack(id = "t", name = "T", dark = mapOf(ThemeColorKey.SURFACE_BOTTOM to 0xFF7A5200.toInt(), ThemeColorKey.TEXT_PRIMARY to white))
        )
        assertTrue(bottom.any { it.contains("warning text on surface bottom") }, bottom.toString())
        val bar = ThemePackValidator.failures(
            ThemePack(id = "t", name = "T", dark = mapOf(ThemeColorKey.SECONDARY_BAR to 0xFF7A5200.toInt(), ThemeColorKey.TEXT_PRIMARY to white))
        )
        assertTrue(bar.any { it.contains("warning text on secondary bar") }, bar.toString())
    }

    @Test
    fun `body and safety text are checked on translucent cards over the canvas glow`() {
        // CodeRabbit on #367: a bright center glow under see-through cards. Over the plain canvas the
        // cards are dark and every check passes; over the glow they are mid grey, and textMuted
        // measures about 2.5:1 there.
        val failures = ThemePackValidator.failures(
            ThemePack(
                id = "t",
                name = "T",
                dark = mapOf(
                    ThemeColorKey.CANVAS_CENTER to 0xFF393939.toInt(),
                    ThemeColorKey.SURFACE_TOP to 0x32FFFFFF,
                    ThemeColorKey.SURFACE_BOTTOM to 0x32FFFFFF
                )
            )
        )
        assertTrue(failures.any { it.startsWith("dark: textMuted on surface top over the canvas center") }, failures.toString())
        assertTrue(failures.any { it.startsWith("dark: textMuted on surface bottom over the canvas center") }, failures.toString())
        // The fixed safety text is measured there too.
        assertTrue(failures.any { it.startsWith("dark: warning text on surface top over the canvas center") }, failures.toString())
        assertTrue(failures.any { it.startsWith("dark: critical text on surface bottom over the canvas center") }, failures.toString())
        // Only the cards over the glow fail (each background alone passes), and the dial, which sits
        // over the glow too and is measured there.
        assertTrue(failures.all { it.contains("over the canvas center") || it.contains("on the engaged disk center") }, failures.toString())
        // Classic (and every built-in, ThemePacksTest) still passes with these backgrounds.
        assertTrue(ThemePackValidator.failures(ThemePacks.CLASSIC).isEmpty())
    }

    @Test
    fun `the engaged weight and unit label are checked over the spotlight and disk glow, with every accent`() {
        assertEquals(0.95f, DialLook.SPOTLIGHT_IDLE_ALPHA + DialLook.SPOTLIGHT_ENGAGED_GAIN, 1e-6f)
        assertEquals(220f, DialLook.DISK_GLOW_MAX_ALPHA)
        // CodeRabbit on #367: grey text passes the engaged weight check on the accent tint alone (about
        // 5.9:1 with Volt Lime), but over the lime spotlight and glow the weight and its unit label at
        // 80% are unreadable (Neon review of the fix: the weight sits on the same glow).
        val failures = ThemePackValidator.failures(
            ThemePack(id = "t", name = "T", dark = mapOf(ThemeColorKey.TEXT_PRIMARY to 0xFFA6A6A6.toInt()))
        )
        assertTrue(failures.none { it.contains("dial weight on the engaged disk is") }, failures.toString())
        assertTrue(failures.any { it.startsWith("dark, Volt Lime: dial weight on the engaged disk center") }, failures.toString())
        assertTrue(failures.any { it.startsWith("dark, Volt Lime: dial unit label on the engaged disk center") }, failures.toString())
        // Classic is the reference (vs Classic), so it passes with every swatch in both modes.
        assertTrue(ThemePackValidator.failures(ThemePacks.CLASSIC).none { it.contains("on the engaged disk") })
    }

    @Test
    fun `the WEIGHT ON pill is measured over the spotlight and disk glow too`() {
        // Neon review of #366's glow fix: with a see-through surface solid (the engaged disk's edge), the
        // emerald glow shows through the pill's translucent fill and its white label drops to about
        // 3.5:1; over the plain canvas it reads at about 5.3:1 (Classic's lowest is about 5.0:1).
        val failures = ThemePackValidator.failures(
            ThemePack(id = "t", name = "T", dark = mapOf(ThemeColorKey.SURFACE_SOLID to 0x00000000))
        )
        assertTrue(failures.any { it.startsWith("dark, Emerald Green: WEIGHT ON pill label on the engaged disk edge") }, failures.toString())
    }

    @Test
    fun `the engaged disk is measured over the center glow of the backdrop too`() {
        // Neon review of #366's glow fix: the dial sits between the canvas and the center glow. Near-white
        // text passes the engaged unit label check with Volt Lime over the dark canvas (about 2.4:1, vs
        // Classic's 2.45:1), but over a grey center glow it drops to about 2.1:1.
        val failures = ThemePackValidator.failures(
            ThemePack(
                id = "t",
                name = "T",
                dark = mapOf(ThemeColorKey.CANVAS_CENTER to 0xFF303030.toInt(), ThemeColorKey.TEXT_PRIMARY to 0xFFF8F8F8.toInt())
            )
        )
        assertTrue(failures.any { it.startsWith("dark, Volt Lime: dial unit label on the engaged disk center") }, failures.toString())
    }

    @Test
    fun `dialogs and pills on the card gradient are checked too, over the canvas and its glow`() {
        // Neon review of #366's glow fix. A see-through dialog over a bright center glow: textMuted about
        // 2.5:1 there, 4.5:1 over the plain canvas.
        val dialog = ThemePackValidator.failures(
            ThemePack(
                id = "t",
                name = "T",
                dark = mapOf(ThemeColorKey.CANVAS_CENTER to 0xFF393939.toInt(), ThemeColorKey.DIALOG to 0x32FFFFFF)
            )
        )
        assertTrue(dialog.any { it.startsWith("dark: textMuted on dialog over the canvas center") }, dialog.toString())
        // See-through pills on the see-through top of a card (the profile pills on the top bar): fine on
        // the canvas and on a solid card, too light on the card's top.
        val pills = ThemePackValidator.failures(
            ThemePack(
                id = "t",
                name = "T",
                dark = mapOf(ThemeColorKey.SURFACE_TOP to 0x32FFFFFF, ThemeColorKey.ELEVATED to 0x20FFFFFF)
            )
        )
        assertTrue(pills.any { it.startsWith("dark: textMuted on elevated on a card top is") }, pills.toString())
        assertTrue(pills.none { it.startsWith("dark: textMuted on elevated is") || it.startsWith("dark: textMuted on elevated on a card is") }, pills.toString())
    }

    @Test
    fun `a custom accent unreadable even with Classic is flagged for every pack, and no swatch is`() {
        // Near Classic dark's canvas: invisible with any pack (Neon review of #366, finding 1). Per pack
        // it compares with Classic, which is just as bad, so only the every-pack check can catch it.
        val nearCanvas = "#06090E"
        assertEquals(emptyList<String>(), ThemePackValidator.accentFailures(ThemePacks.GRAPHITE, true, nearCanvas))
        val everywhere = ThemePackValidator.accentFailuresInEveryPack(true, nearCanvas)
        assertTrue(everywhere.any { it.contains("accent ink on canvas") }, everywhere.toString())
        // Every swatch passes in both modes: an accent that reads like one is fine.
        for (dark in listOf(true, false)) {
            for (swatch in SwonalThemeTokens.ACCENT_SWATCHES) {
                assertEquals(emptyList<String>(), ThemePackValidator.accentFailuresInEveryPack(dark, swatch.hex), "${swatch.name} dark=$dark")
            }
        }
        // A bright custom accent reads fine in the dark variant.
        assertEquals(emptyList<String>(), ThemePackValidator.accentFailuresInEveryPack(true, "#33E0A0"))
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
