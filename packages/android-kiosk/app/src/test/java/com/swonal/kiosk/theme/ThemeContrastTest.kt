package com.swonal.kiosk.theme

import com.swonal.kiosk.model.ColorMath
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
                    ThemeColorKey.SURFACE_BOTTOM to 0x32FFFFFF,
                    // No grid: on this grey glow, textMuted directly on a line of Classic's grid reads
                    // 3.92:1, a failure of its own that this test isn't about.
                    ThemeColorKey.GRID_LINE to 0x00000000
                )
            )
        )
        assertTrue(failures.any { it.startsWith("dark: textMuted on surface top over the canvas center") }, failures.toString())
        assertTrue(failures.any { it.startsWith("dark: textMuted on surface bottom over the canvas center") }, failures.toString())
        // The fixed safety text is measured there too.
        assertTrue(failures.any { it.startsWith("dark: warning text on surface top over the canvas center") }, failures.toString())
        assertTrue(failures.any { it.startsWith("dark: critical text on surface bottom over the canvas center") }, failures.toString())
        // Of the checks that don't depend on the accent, only the cards over the glow fail, at its
        // center or where it fades into the canvas (each background alone passes). Accent ink and the
        // dial are measured per swatch, on the light see-through cards and over the glow too.
        assertTrue(
            failures.filter { it.startsWith("dark:") }
                .all { it.contains("over the canvas center") || it.contains("over the canvas between center and edge") },
            failures.toString()
        )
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
        // Control: the same text over Classic's own center glow passes that check, so the glow is what fails it.
        val control = ThemePackValidator.failures(
            ThemePack(id = "t", name = "T", dark = mapOf(ThemeColorKey.TEXT_PRIMARY to 0xFFF8F8F8.toInt()))
        )
        assertTrue(control.none { it.startsWith("dark, Volt Lime: dial unit label on the engaged disk center") }, control.toString())
    }

    @Test
    fun `the idle disk is measured over the idle accent spotlight, with every accent`() {
        // CodeRabbit on #367: LoadDialView draws the accent spotlight (accentGlow at paint alpha 0.25)
        // under the idle disk, so a see-through disk shows it. All three stops at #3FFFFFFF over the
        // canvas alone leave the amber motor-status pill just above 4.5:1; Volt Lime's spotlight under
        // the disk takes it below. The center glow is set to the canvas here, so only the spotlight counts.
        val canvas = ThemePacks.CLASSIC_DARK.getValue(ThemeColorKey.CANVAS)
        val pack = ThemePack(
            id = "t",
            name = "T",
            dark = mapOf(
                ThemeColorKey.CANVAS_CENTER to canvas,
                ThemeColorKey.DIAL_IDLE_CENTER to 0x3FFFFFFF,
                ThemeColorKey.DIAL_IDLE_MID to 0x3FFFFFFF,
                ThemeColorKey.DIAL_IDLE_EDGE to 0x3FFFFFFF
            )
        )
        val p = SwonalThemeTokens.resolveVariant(true, "#CCFF00", pack)
        val diskOnCanvas = ThemeContrast.composite(0x3FFFFFFF, canvas)
        val alone = ThemeContrast.textRatio(p.warningText, ThemeContrast.composite(p.warningBg, diskOnCanvas))
        assertTrue(alone >= ThemeContrast.MIN_TEXT, "without the spotlight: $alone")
        val failures = ThemePackValidator.failures(pack)
        for (stop in listOf("center", "mid", "edge")) {
            assertTrue(failures.any { it.startsWith("dark: motor status pill on the idle disk $stop is") }, failures.toString())
        }
        // Classic's idle disk is nearly opaque: it passes with every swatch's spotlight under it.
        assertTrue(ThemePackValidator.failures(ThemePacks.CLASSIC).isEmpty())
    }

    @Test
    fun `a custom accent's idle spotlight is part of its advice`() {
        // Neon review of the fix above: packs are checked with the swatches' spotlights, so a pack that
        // passes with all of them can still lose the motor-status pill under a brighter custom accent.
        val canvas = ThemePacks.CLASSIC_DARK.getValue(ThemeColorKey.CANVAS)
        val disk = 0x78000000
        val pack = ThemePack(
            id = "t",
            name = "T",
            dark = mapOf(
                ThemeColorKey.CANVAS_CENTER to canvas,
                ThemeColorKey.DIAL_IDLE_CENTER to disk,
                ThemeColorKey.DIAL_IDLE_MID to disk,
                ThemeColorKey.DIAL_IDLE_EDGE to disk
            )
        )
        assertEquals(emptyList<String>(), ThemePackValidator.failures(pack))
        val white = ThemePackValidator.accentFailures(pack, true, "#FFFFFF")
        assertTrue(white.any { it.startsWith("dark, #FFFFFF: motor status pill on the idle disk center is") }, white.toString())
        // Classic's nearly opaque disk doesn't mind it.
        assertEquals(emptyList<String>(), ThemePackValidator.accentFailures(ThemePacks.CLASSIC, true, "#FFFFFF").filter { "idle disk" in it })
    }

    @Test
    fun `the idle dial is measured over the center glow of the backdrop too`() {
        // Neon review 3 of #366: the dial sits between the canvas and the center glow. A see-through
        // idle disk passes over the dark canvas, but over a light center glow its text is too faint.
        val disk = ThemePackValidator.failures(
            ThemePack(
                id = "t",
                name = "T",
                dark = mapOf(
                    ThemeColorKey.CANVAS_CENTER to 0xFF8A8A8A.toInt(),
                    ThemeColorKey.DIAL_IDLE_CENTER to 0x00000000,
                    ThemeColorKey.DIAL_IDLE_MID to 0x00000000,
                    ThemeColorKey.DIAL_IDLE_EDGE to 0x00000000
                )
            )
        )
        assertTrue(disk.any { it.startsWith("dark: dial unit label on the idle disk center is") }, disk.toString())
        // The tick ring: fine on the canvas, lost on a mid-grey center glow.
        val ticks = ThemePackValidator.failures(
            ThemePack(id = "t", name = "T", dark = mapOf(ThemeColorKey.CANVAS_CENTER to 0xFF4A5260.toInt()))
        )
        assertTrue(ticks.any { it.startsWith("dark: idle tick ring on canvas center is") }, ticks.toString())
        assertTrue(ticks.none { it.startsWith("dark: idle tick ring on canvas is") }, ticks.toString())
    }

    @Test
    fun `gradients are mixed the way Android 6 draws them`() {
        // Unpremultiplied (Skia's software gradients, HWUI's gradient texture): a transparent white stop
        // still pulls the color toward white, so halfway to opaque black, over black, it is #404040.
        val mid = ThemeContrast.mixUnpremultiplied(0x00FFFFFF, black, 0.5)
        assertEquals(0x80808080.toInt(), mid)
        assertEquals(0xFF404040.toInt(), ThemeContrast.composite(mid, black))
        // Premultiplied (HWUI's two-stop gradient): a transparent stop adds no color.
        assertEquals(black, ThemeContrast.composite(ThemeContrast.mixPremultiplied(0x00FFFFFF, black, 0.5), black))
        // A quarter-opaque white halfway to black: alpha 160 either way, but premultiplied the white
        // counts only for its quarter (#333333), unpremultiplied in full (#808080).
        assertEquals(0xA0333333.toInt(), ThemeContrast.mixPremultiplied(0x40FFFFFF, black, 0.5))
        assertEquals(0xA0808080.toInt(), ThemeContrast.mixUnpremultiplied(0x40FFFFFF, black, 0.5))
        // Both give the stops themselves at the ends.
        val a = 0xF21C273C.toInt()
        val b = 0x80FFFFFF.toInt()
        for (mix in listOf(ThemeContrast::mixUnpremultiplied, ThemeContrast::mixPremultiplied)) {
            assertEquals(a, mix(a, b, 0.0))
            assertEquals(b, mix(a, b, 1.0))
        }
    }

    @Test
    fun `the idle disk is measured between its stops, where it can read worse than at any stop`() {
        // CodeRabbit on #367 (idleDiskChecks): the disk was measured only at its three stops. Two opaque
        // stops that each pass, green-cyan and amber: halfway between them the color is darker than
        // both (luminance is a curve), and the motor-status pill's brown text loses it there. Opaque
        // stops mix the same premultiplied or not, so this holds whichever way the disk is drawn.
        val failures = ThemePackValidator.failures(
            ThemePack(
                id = "t",
                name = "T",
                light = mapOf(
                    ThemeColorKey.DIAL_IDLE_CENTER to 0xFF0BE083.toInt(),
                    ThemeColorKey.DIAL_IDLE_MID to 0xFFFEA901.toInt(),
                    ThemeColorKey.DIAL_IDLE_EDGE to 0xFFFEA901.toInt()
                )
            )
        )
        assertEquals(1, failures.size, failures.toString())
        assertTrue(failures.single().startsWith("light: motor status pill on the idle disk between center and mid is"), failures.toString())
    }

    @Test
    fun `a translucent idle disk stop is mixed unpremultiplied, as Android 6 draws the disk`() {
        // A transparent white center and an opaque black mid both show as the dark backdrop, but HWUI's
        // gradient texture mixes them unpremultiplied, so between them the disk is a mid grey and the
        // motor-status pill's amber text on its amber tint loses contrast there.
        val failures = ThemePackValidator.failures(
            ThemePack(
                id = "t",
                name = "T",
                dark = mapOf(
                    ThemeColorKey.DIAL_IDLE_CENTER to 0x00FFFFFF,
                    ThemeColorKey.DIAL_IDLE_MID to black,
                    ThemeColorKey.DIAL_IDLE_EDGE to black
                )
            )
        )
        // The transparent center shows what is under the disk: the dark backdrop and idle spotlight,
        // where it passes, and the engaged glow as weight goes off, where it doesn't (see the fade test
        // below). Between center and mid, the grey of the unpremultiplied mix reads worse still.
        val positions = failures.map { it.substringAfter("on the idle disk ").substringBefore(" is ") }.toSet()
        assertEquals(setOf("center", "between center and mid"), positions, failures.toString())
        fun pill(position: String) = failures.single { it.startsWith("dark: motor status pill on the idle disk $position is") }
            .substringAfter(" is ").substringBefore(":1").toDouble()
        assertTrue(pill("between center and mid") < pill("center"), failures.toString())
        // Mixed premultiplied, the disk would stay dark there: the mixing space is what fails it.
        val canvas = ThemePacks.CLASSIC_DARK.getValue(ThemeColorKey.CANVAS)
        val unpremultiplied = ThemeContrast.composite(ThemeContrast.mixUnpremultiplied(0x00FFFFFF, black, 0.5), canvas)
        val premultiplied = ThemeContrast.composite(ThemeContrast.mixPremultiplied(0x00FFFFFF, black, 0.5), canvas)
        assertTrue(ThemeContrast.relativeLuminance(unpremultiplied) > 0.04, Integer.toHexString(unpremultiplied))
        assertTrue(ThemeContrast.relativeLuminance(premultiplied) < 0.01, Integer.toHexString(premultiplied))
    }

    @Test
    fun `the backdrop and the card gradient are measured between their ends too`() {
        // Magenta and green each give textPrimary about 4.8:1, but halfway between them the color is
        // darker than both, about 3:1: as the backdrop's two ends, and as the card gradient's.
        val magenta = 0xFFF300CD.toInt()
        val green = 0xFF2D9A19.toInt()
        val backdrop = ThemePackValidator.failures(
            ThemePack(id = "t", name = "T", light = mapOf(ThemeColorKey.CANVAS to magenta, ThemeColorKey.CANVAS_CENTER to green))
        )
        assertTrue(backdrop.any { it.startsWith("light: textPrimary on canvas between center and edge is") }, backdrop.toString())
        assertTrue(backdrop.none { it.startsWith("light: textPrimary on canvas is") }, backdrop.toString())
        assertTrue(backdrop.none { it.startsWith("light: textPrimary on canvas center is") }, backdrop.toString())
        val card = ThemePackValidator.failures(
            ThemePack(id = "t", name = "T", light = mapOf(ThemeColorKey.SURFACE_TOP to magenta, ThemeColorKey.SURFACE_BOTTOM to green))
        )
        assertTrue(card.any { it.startsWith("light: textPrimary on surface between top and bottom is") }, card.toString())
        assertTrue(card.none { it.startsWith("light: textPrimary on surface top is") }, card.toString())
        assertTrue(card.none { it.startsWith("light: textPrimary on surface bottom is") }, card.toString())
        // Each in the space it is drawn in. The backdrop (Skia, unpremultiplied): a transparent white
        // center glow shows as the canvas at both ends, but grey between them.
        val canvas = ThemePacks.CLASSIC_DARK.getValue(ThemeColorKey.CANVAS)
        val glow = ThemePackValidator.failures(ThemePack(id = "t", name = "T", dark = mapOf(ThemeColorKey.CANVAS_CENTER to 0x00FFFFFF)))
        assertTrue(glow.any { it.startsWith("dark: textMuted on canvas between center and edge is") }, glow.toString())
        assertTrue(glow.none { it.startsWith("dark: textMuted on canvas is") || it.startsWith("dark: textMuted on canvas center is") }, glow.toString())
        // The card (HWUI two-stop, premultiplied): a transparent white top over an opaque dark bottom
        // stays dark between them, so nothing fails there; blended unpremultiplied it would.
        val top = 0x00FFFFFF
        val bottom = ThemePacks.CLASSIC_DARK.getValue(ThemeColorKey.SURFACE_SOLID) or (0xFF shl 24)
        val seeThroughTop = ThemePackValidator.failures(
            ThemePack(id = "t", name = "T", dark = mapOf(ThemeColorKey.SURFACE_TOP to top, ThemeColorKey.SURFACE_BOTTOM to bottom))
        )
        assertTrue(seeThroughTop.none { "between top and bottom" in it }, seeThroughTop.toString())
        val textMuted = ThemePacks.CLASSIC_DARK.getValue(ThemeColorKey.TEXT_MUTED)
        val unpremultiplied = ThemeContrast.composite(ThemeContrast.mixUnpremultiplied(top, bottom, 0.5), canvas)
        assertTrue(ThemeContrast.textRatio(textMuted, unpremultiplied) < ThemeContrast.MIN_TEXT)
        // Vs Classic, a point between the ends is held to Classic's lowest ratio over the whole
        // gradient. Midnight's dark card with Dark Blue ink on a selected chip climbs steadily from top
        // to bottom, just more slowly than Classic's; compared point for point it would fail between.
        assertEquals(emptyList<String>(), ThemePackValidator.failures(ThemePacks.MIDNIGHT))
    }

    @Test
    fun `the engaged disk is measured between its center and edge`() {
        // The engaged disk runs from the accent tint (over an amber backdrop) to surface solid (green).
        // With Hyper Pink the unit label passes at both ends and fails between them.
        val amber = 0xFFFEA901.toInt()
        val failures = ThemePackValidator.failures(
            ThemePack(
                id = "t",
                name = "T",
                light = mapOf(
                    ThemeColorKey.CANVAS to amber,
                    ThemeColorKey.CANVAS_CENTER to amber,
                    ThemeColorKey.SURFACE_SOLID to 0xFF0BE083.toInt()
                )
            )
        )
        val pink = failures.filter { it.startsWith("light, Hyper Pink: dial unit label on the engaged disk") }
        assertEquals(1, pink.size, failures.toString())
        assertTrue(pink.single().startsWith("light, Hyper Pink: dial unit label on the engaged disk between center and edge is"), pink.toString())
    }

    @Test
    fun `award gold is measured on a dialog over all of the backdrop`() {
        // Neon review of the fix: award gold was the one dialog check left on the plain canvas. A
        // see-through dialog over a mid-grey center glow is too light for the gold ink there.
        val failures = ThemePackValidator.failures(
            ThemePack(id = "t", name = "T", dark = mapOf(ThemeColorKey.CANVAS_CENTER to 0xFF606060.toInt(), ThemeColorKey.DIALOG to 0x32FFFFFF))
        )
        assertTrue(failures.any { it.startsWith("dark: award gold on a dialog is") }, failures.toString())
        val canvas = ThemePacks.CLASSIC_DARK.getValue(ThemeColorKey.CANVAS)
        assertTrue(ThemeContrast.textRatio(AwardColors.goldInk(true), ThemeContrast.composite(0x32FFFFFF, canvas)) >= ThemeContrast.MIN_LARGE)
    }

    @Test
    fun `the weight on the bare engaged disk is measured across the disk, not only at its center`() {
        // Neon review of the fix: the 4.5:1 check before the glow comes up looked only at the accent
        // tint in the middle. Over a magenta backdrop, Volt Lime's tint and a green surface solid each
        // keep textPrimary above 4.5:1, but the disk blending from one to the other doesn't.
        val magenta = 0xFFF300CD.toInt()
        val green = 0xFF2D9A19.toInt()
        val pack = ThemePack(
            id = "t",
            name = "T",
            light = mapOf(ThemeColorKey.CANVAS to magenta, ThemeColorKey.CANVAS_CENTER to magenta, ThemeColorKey.SURFACE_SOLID to green)
        )
        val p = SwonalThemeTokens.resolveVariant(false, "#CCFF00", pack)
        assertTrue(ThemeContrast.textRatio(p.textPrimary, ThemeContrast.composite(p.accentMuted, magenta)) >= ThemeContrast.MIN_TEXT)
        assertTrue(ThemeContrast.textRatio(p.textPrimary, green) >= ThemeContrast.MIN_TEXT)
        val failures = ThemePackValidator.failures(pack)
        assertTrue(failures.any { it.startsWith("light, Volt Lime: dial weight on the engaged disk is") }, failures.toString())
    }

    @Test
    fun `the WEIGHT ON label is measured across its whole pulse, and its opaque frame is the same in every pack`() {
        // CodeRabbit on #366: the opaque frame of the pulse can read worse than its low point. That frame
        // is the accent and its text color alone, which no pack sets: with Emerald, white on #10B981 is
        // 2.54:1 in Classic and in every pack, so the check compares a pack with Classic there and never
        // fails it for that frame.
        val emerald = SwonalThemeTokens.resolveVariant(true, "#10B981", ThemePacks.CLASSIC)
        assertEquals(2.54, ThemeContrast.textRatio(emerald.accentTextColor, emerald.accentPrimary), 0.005)
        for (pack in ThemePacks.BUILT_IN) {
            assertTrue(ThemePackValidator.failures(pack).none { "across its pulse" in it }, pack.id)
        }
        // Where it counts is the advice for a custom accent: a pink just under the 0.42 luminance line
        // gets a white label, 2.27:1 on the opaque pill, under 90% of any swatch's lowest (Emerald,
        // 2.54:1), while at the low point of the pulse over the dark disk it passes.
        val custom = "#FF87A5"
        val q = SwonalThemeTokens.resolveVariant(true, custom, ThemePacks.CLASSIC)
        assertEquals(0xFFFFFFFF.toInt(), q.accentTextColor)
        assertEquals(2.27, ThemeContrast.textRatio(q.accentTextColor, q.accentPrimary), 0.005)
        val advice = ThemePackValidator.accentFailuresInEveryPack(true, custom)
        assertTrue(advice.any { it.startsWith("dark, $custom: WEIGHT ON pill label across its pulse on the engaged disk center is 2.27:1") }, advice.toString())
        assertTrue(advice.all { "across its pulse" in it }, advice.toString())
        // The frames between the ends are measured too (Neon review): no swatch or pack found reads
        // worse between them near the targets, so the frames themselves are pinned here.
        val frames = ThemePackValidator.PULSE_ALPHAS
        assertEquals(ThemeContrast.GRADIENT_STEPS + 1, frames.size)
        assertEquals(DialLook.PILL_PULSE_MIN_ALPHA, frames.first(), 0f)
        assertEquals(1f, frames.last(), 1e-6f)
        frames.zipWithNext().forEach { (a, b) -> assertEquals(0.045f, b - a, 1e-5f) }
    }

    @Test
    fun `the pack's grid is part of the backdrop text is measured on`() {
        // CodeRabbit on #366: the backdrop draws the pack's grid over the canvas, and text can sit on a
        // grid line. A copy of High Contrast with a white grid in the dark variant hides its white text.
        val whiteGrid = ThemePacks.HIGH_CONTRAST.copy(
            id = "t",
            name = "T",
            dark = ThemePacks.HIGH_CONTRAST.dark + (ThemeColorKey.GRID_LINE to 0xFFFFFFFF.toInt())
        )
        val failures = ThemePackValidator.failures(whiteGrid)
        assertTrue(failures.any { it.startsWith("dark: textPrimary on grid line on canvas is 1.00:1") }, failures.toString())
        assertTrue(failures.any { it.startsWith("dark: textPrimary on grid line on canvas center is") }, failures.toString())
        // Only text drawn directly on a grid line counts: the cards, dialogs and dial over it don't.
        assertTrue(failures.all { " on grid line on canvas" in it }, failures.toString())
        assertTrue(failures.none { it.startsWith("light:") }, failures.toString())
        assertEquals(emptyList<String>(), ThemePackValidator.failures(ThemePacks.HIGH_CONTRAST))
    }

    @Test
    fun `a see-through card isn't measured over a grid line under it`() {
        // Kevin's call on the grid check (CodeRabbit on #366): the grid counts only for text drawn
        // directly on a grid line. A 20% white card over Classic's dark canvas reads 4.51:1 for
        // textMuted, and 3.88:1 where a line of Classic's own faint grid runs under it. A 1 px line
        // under a see-through card isn't where its text is read, so that doesn't fail the pack.
        val canvas = ThemePacks.CLASSIC_DARK.getValue(ThemeColorKey.CANVAS)
        val card = 0x32FFFFFF
        val pack = ThemePack(
            id = "t",
            name = "T",
            dark = mapOf(
                ThemeColorKey.CANVAS_CENTER to canvas,
                ThemeColorKey.SURFACE_TOP to card,
                ThemeColorKey.SURFACE_BOTTOM to card
            )
        )
        val p = SwonalThemeTokens.resolveVariant(true, SwonalThemeTokens.ACCENT_SWATCHES.first().hex, pack)
        assertEquals(ThemePacks.CLASSIC_DARK.getValue(ThemeColorKey.GRID_LINE), p.gridLineColor)
        val onCard = ThemeContrast.textRatio(p.textMuted, ThemeContrast.composite(card, canvas))
        val gridLine = ThemeContrast.composite(p.gridLineColor, canvas)
        val onCardOverGrid = ThemeContrast.textRatio(p.textMuted, ThemeContrast.composite(card, gridLine))
        assertEquals(4.51, onCard, 0.005)
        assertEquals(3.88, onCardOverGrid, 0.005)
        // Every check that doesn't name an accent passes: text, safety text and the dial on the cards,
        // and text directly on the grid line. (Accent ink on so light a card fails with some swatches:
        // those are the accent checks, and none of them is on the grid.)
        val failures = ThemePackValidator.failures(pack)
        assertTrue(failures.none { it.startsWith("dark:") }, failures.toString())
        assertTrue(failures.none { "grid line" in it }, failures.toString())
    }

    @Test
    fun `the idle disk is measured over the engaged spotlight and glow as weight goes off`() {
        // CodeRabbit on #366: when weight goes off the idle disk is drawn at once, while the engaged
        // spotlight and disk glow fade out beneath it from full strength. A see-through idle disk that
        // reads fine over the settled idle spotlight can lose its text over the full glow.
        val canvas = ThemePacks.CLASSIC_DARK.getValue(ThemeColorKey.CANVAS)
        val disk = 0x2FFFFFFF
        val pack = ThemePack(
            id = "t",
            name = "T",
            dark = mapOf(
                ThemeColorKey.CANVAS_CENTER to canvas,
                ThemeColorKey.DIAL_IDLE_CENTER to disk,
                ThemeColorKey.DIAL_IDLE_MID to disk,
                ThemeColorKey.DIAL_IDLE_EDGE to disk
            )
        )
        val p = SwonalThemeTokens.resolveVariant(true, "#CCFF00", pack)
        val idleSpot = ThemeContrast.composite(ColorMath.withAlpha(p.accentPrimary, 0.35f * 0.25f), canvas)
        val settled = ThemeContrast.textRatio(p.textPrimary, ThemeContrast.composite(disk, idleSpot))
        assertTrue(settled >= ThemeContrast.MIN_TEXT, "over the idle spotlight: $settled")
        val failures = ThemePackValidator.failures(pack)
        assertTrue(failures.any { it.startsWith("dark: dial weight on the idle disk center is 2.78:1") }, failures.toString())
        // Classic's idle disk is nearly opaque: the glow doesn't show through it.
        assertEquals(emptyList<String>(), ThemePackValidator.failures(ThemePacks.CLASSIC))
    }

    @Test
    fun `accent ink is checked on every background, and selected chips on every card`() {
        // Neon review 3 of #366: a see-through card top over a grey center glow hides Dark Blue ink there
        // (about 1.4:1), and on the glow itself.
        val glow = ThemePackValidator.failures(
            ThemePack(
                id = "t",
                name = "T",
                dark = mapOf(ThemeColorKey.CANVAS_CENTER to 0xFF2E2E2E.toInt(), ThemeColorKey.SURFACE_TOP to 0x20FFFFFF)
            )
        )
        assertTrue(glow.any { it.startsWith("dark, Dark Blue: accent ink on surface top over the canvas center is") }, glow.toString())
        assertTrue(glow.any { it.startsWith("dark, Dark Blue: accent ink on canvas center is") }, glow.toString())
        // A selected chip (the accent tint) on a light see-through card top: Hyper Pink ink is too faint
        // there, while the chip on a solid card still passes.
        val chips = ThemePackValidator.failures(
            ThemePack(id = "t", name = "T", dark = mapOf(ThemeColorKey.SURFACE_TOP to 0x32FFFFFF))
        )
        assertTrue(chips.any { it.startsWith("dark, Hyper Pink: accent ink on a selected chip on surface top is") }, chips.toString())
        assertTrue(chips.none { it.startsWith("dark, Hyper Pink: accent ink on a selected chip is") }, chips.toString())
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
