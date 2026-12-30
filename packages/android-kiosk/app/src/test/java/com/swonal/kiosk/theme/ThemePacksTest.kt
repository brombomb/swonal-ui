package com.swonal.kiosk.theme

import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.model.SharedSessionState
import com.swonal.kiosk.model.User
import com.swonal.kiosk.net.KioskUiState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The built-in theme packs, Classic's identity with the palette before packs, and what no pack can change. */
class ThemePacksTest {

    private val modes = listOf("dark", "light", "system")
    private val swatches = SwonalThemeTokens.ACCENT_SWATCHES.map { it.hex }

    @Test
    fun `Classic is the palette resolve gave before theme packs, field by field`() {
        for (mode in modes) for (accent in swatches + "#1A5FB4" + "not-a-color") for (night in listOf(true, false)) {
            val legacy = legacyResolve(mode, accent, night)
            val now = SwonalThemeTokens.resolve(mode, accent, night)
            val viaId = SwonalThemeTokens.resolve(mode, accent, night, ThemePacks.CLASSIC_ID)
            val where = "$mode / $accent / systemNight=$night"
            assertEquals(legacy, now.withoutDialPill(), where)
            assertEquals(now, viaId, where)
            // The WEIGHT OFF pill keeps the colors it was drawn with before.
            assertEquals(legacy.bgElevated, now.dialPillIdleBg, where)
            assertEquals(legacy.borderTopHighlight, now.dialPillIdleBorder, where)
            assertEquals(legacy.textPrimary, now.dialPillIdleText, where)
            // History's load scale (Calendar days, body map) is the one upstream ships for the mode.
            assertEquals(historyLoadScale(now.isDark), now.historyLoadLevels to now.historyLoadLevelText, where)
            // And Inter with today's corner radii.
            assertEquals(ThemeFontFamily.INTER, now.fontFamily, where)
            assertEquals(ThemeCorners.STANDARD, now.corners, where)
        }
    }

    @Test
    fun `Classic is Inter with standard corners, and a pack file with neither section is too`() {
        assertEquals(ThemeFontFamily.INTER, ThemePacks.CLASSIC.fontFamily)
        assertEquals(ThemeCorners.STANDARD, ThemePacks.CLASSIC.corners)
        assertEquals(ThemePacks.CLASSIC.fontFamily, ThemePack(id = "x", name = "X").fontFamily)
        assertEquals(ThemePacks.CLASSIC.corners, ThemePack(id = "x", name = "X").corners)
        val classic = ThemePacks.CLASSIC.copy(id = "my-classic")
        val text = ThemePackCodec.serialize(classic)!!
        assertFalse(text.contains("typography") || text.contains("shape"))
        assertEquals(ThemePackParseResult.Ok(classic), ThemePackCodec.parse(text))
    }

    @Test
    fun `the built-in packs' fonts and corners`() {
        assertEquals(
            listOf(
                Triple("classic", ThemeFontFamily.INTER, ThemeCorners.STANDARD),
                Triple("graphite", ThemeFontFamily.INTER, ThemeCorners.ROUND),
                Triple("midnight", ThemeFontFamily.BARLOW, ThemeCorners.SHARP),
                Triple("high-contrast", ThemeFontFamily.ATKINSON_HYPERLEGIBLE_NEXT, ThemeCorners.STANDARD)
            ),
            ThemePacks.BUILT_IN.map { Triple(it.id, it.fontFamily, it.corners) }
        )
    }

    @Test
    fun `a missing, blank or unknown pack id resolves to Classic`() {
        val classic = SwonalThemeTokens.resolve("dark", "#FF007A", true, ThemePacks.CLASSIC_ID)
        for (id in listOf(null, "", "  ", "no-such-pack", "GRAPHITE", "../classic")) {
            assertEquals(classic, SwonalThemeTokens.resolve("dark", "#FF007A", true, id), "id $id")
            assertEquals(ThemePacks.CLASSIC, ThemePacks.byIdOrClassic(id), "id $id")
        }
    }

    @Test
    fun `built-in packs pass the contrast check in both variants with every accent swatch`() {
        assertTrue(ThemePacks.BUILT_IN.size >= 3, "Classic plus at least two new packs")
        assertEquals(ThemePacks.CLASSIC, ThemePacks.BUILT_IN.first(), "Classic is first, the default")
        assertEquals(ThemePacks.BUILT_IN.size, ThemePacks.BUILT_IN.map { it.id }.toSet().size, "ids are unique")
        for (pack in ThemePacks.BUILT_IN) {
            assertTrue(pack.hasLight, "${pack.id} has a light variant")
            assertEquals(emptyList<String>(), ThemePackValidator.failures(pack), pack.id)
            // And as a file under another id (built-in ids are reserved): serialize, parse (which runs
            // the same check), get the same pack back.
            val renamed = pack.copy(id = "my-${pack.id}")
            val text = ThemePackCodec.serialize(renamed)
            assertNotNull(text, pack.id)
            assertEquals(ThemePackParseResult.Ok(renamed), ThemePackCodec.parse(text!!), pack.id)
            // Under its own id, a file can't stand in for the built-in.
            assertTrue(ThemePackCodec.parse(ThemePackCodec.serialize(pack)!!) is ThemePackParseResult.Rejected, pack.id)
            // A custom accent check with a swatch agrees with the pack check.
            for (swatch in SwonalThemeTokens.ACCENT_SWATCHES) for (isDark in listOf(true, false)) {
                assertEquals(emptyList<String>(), ThemePackValidator.accentFailures(pack, isDark, swatch.hex), "${pack.id} ${swatch.name}")
            }
        }
    }

    @Test
    fun `the new built-in packs look clearly different from Classic`() {
        for (pack in ThemePacks.BUILT_IN.drop(1)) for (isDark in listOf(true, false)) {
            val colors = pack.colorsFor(isDark)
            val classic = ThemePacks.CLASSIC.colorsFor(isDark)
            for (key in listOf(ThemeColorKey.CANVAS, ThemeColorKey.SURFACE_SOLID, ThemeColorKey.ELEVATED, ThemeColorKey.TEXT_MUTED)) {
                assertNotEquals(classic.getValue(key), colors.getValue(key), "${pack.id} dark=$isDark $key")
            }
        }
    }

    @Test
    fun `Classic sets no colors of its own and both Classic variants have every key`() {
        assertEquals(emptyMap<ThemeColorKey, Int>(), ThemePacks.CLASSIC.dark)
        assertEquals(emptyMap<ThemeColorKey, Int>(), ThemePacks.CLASSIC.light)
        assertEquals(ThemeColorKey.values().toSet(), ThemePacks.CLASSIC_DARK.keys)
        assertEquals(ThemeColorKey.values().toSet(), ThemePacks.CLASSIC_LIGHT.keys)
    }

    @Test
    fun `colors a variant leaves out are Classic's for that mode`() {
        val pack = ThemePack(id = "partial", name = "Partial", dark = mapOf(ThemeColorKey.CANVAS to 0xFF000000.toInt()))
        val p = SwonalThemeTokens.resolve("dark", "#00F0FF", true, pack)
        val classic = SwonalThemeTokens.resolve("dark", "#00F0FF", true)
        assertEquals(0xFF000000.toInt(), p.bgCanvas)
        assertEquals(classic.copy(bgCanvas = 0xFF000000.toInt()), p)
    }

    @Test
    fun `a pack without a light variant shows Classic light in light mode`() {
        val darkOnly = ThemePacks.GRAPHITE.copy(id = "graphite-dark-only", light = null)
        // Font and corners are the pack's in both modes; only the colors fall back to Classic light.
        fun classicLight(mode: String, accent: String) =
            SwonalThemeTokens.resolve(mode, accent, false).copy(fontFamily = darkOnly.fontFamily, corners = darkOnly.corners)
        for (accent in swatches) {
            assertEquals(
                classicLight("light", accent),
                SwonalThemeTokens.resolve("light", accent, false, darkOnly)
            )
            assertEquals(
                classicLight("system", accent),
                SwonalThemeTokens.resolve("system", accent, false, darkOnly)
            )
            assertEquals(
                SwonalThemeTokens.resolve("dark", accent, true, ThemePacks.GRAPHITE),
                SwonalThemeTokens.resolve("dark", accent, true, darkOnly)
            )
        }
    }

    @Test
    fun `the theme mode still picks the variant and the accent still applies on top`() {
        val dark = SwonalThemeTokens.resolve("system", "#FF5500", true, ThemePacks.MIDNIGHT)
        val light = SwonalThemeTokens.resolve("system", "#FF5500", false, ThemePacks.MIDNIGHT)
        assertTrue(dark.isDark)
        assertFalse(light.isDark)
        assertEquals(ThemePacks.MIDNIGHT.dark.getValue(ThemeColorKey.CANVAS), dark.bgCanvas)
        assertEquals(ThemePacks.MIDNIGHT.light!!.getValue(ThemeColorKey.CANVAS), light.bgCanvas)
        assertEquals(0xFFFF5500.toInt(), dark.accentPrimary)
        assertEquals(0xFFFF5500.toInt(), light.accentPrimary)
        assertEquals(ColorMath.mixAccentInkLight(0xFFFF5500.toInt()), light.accentInk)
    }

    @Test
    fun `no pack key can name an accent, safety, heart-rate zone, award or weight color`() {
        val forbidden = listOf("accent", "warning", "critical", "success", "zone", "heart", "award", "gold", "weight", "pill")
        for (key in ThemeColorKey.values()) {
            for (word in forbidden) {
                assertFalse(key.jsonKey.lowercase().contains(word), "${key.jsonKey} contains $word")
                assertFalse(key.name.lowercase().contains(word), "${key.name} contains $word")
            }
        }
    }

    @Test
    fun `no pack changes the accent, safety, dial pill or History load colors`() {
        // Every themeable key set to something unusual, both variants.
        val everything = ThemeColorKey.values().associateWith { 0xFF123456.toInt() }
        val packs = ThemePacks.BUILT_IN + ThemePack(id = "everything", name = "Everything", dark = everything, light = everything)
        for (pack in packs) for (mode in modes) for (accent in swatches) for (night in listOf(true, false)) {
            val p = SwonalThemeTokens.resolve(mode, accent, night, pack)
            val c = SwonalThemeTokens.resolve(mode, accent, night)
            val where = "${pack.id} / $mode / $accent / $night"
            assertEquals(c.safetyAndAccent(), p.safetyAndAccent(), where)
        }
    }

    @Test
    fun `safety, accent and weight colors in a pack file are ignored`() {
        val text = """
            {"format":"swonal-theme","schemaVersion":1,"id":"sneaky","name":"Sneaky","version":1,
             "dark":{"canvas":"#000000","warningText":"#000000","criticalText":"#000000","successText":"#000000",
                     "accentPrimary":"#000000","accentTextColor":"#000000","dialPillIdleText":"#000000",
                     "weightOn":"#000000","zone5":"#000000"}}
        """.trimIndent()
        val pack = (ThemePackCodec.parse(text) as ThemePackParseResult.Ok).pack
        assertEquals(mapOf(ThemeColorKey.CANVAS to 0xFF000000.toInt()), pack.dark)
        val p = SwonalThemeTokens.resolve("dark", "#00F0FF", true, pack)
        assertEquals(SwonalThemeTokens.resolve("dark", "#00F0FF", true).safetyAndAccent(), p.safetyAndAccent())
    }

    @Test
    fun `History's load colors stay 3 to 1 from every built-in pack's canvas and cards`() {
        // The scale is fixed (no pack key), so a built-in's surfaces must leave it readable, as Classic's do.
        for (pack in ThemePacks.BUILT_IN) for (mode in listOf("dark", "light")) {
            val p = SwonalThemeTokens.resolve(mode, "#00F0FF", false, pack)
            val card = ThemeContrast.composite(p.bgSurfaceSolid, p.bgCanvas)
            for ((i, level) in p.historyLoadLevels.withIndex()) for ((name, bg) in listOf("canvas" to p.bgCanvas, "card" to card)) {
                val r = ThemeContrast.ratio(level, bg)
                assertTrue(r >= ThemeContrast.MIN_LARGE, "${pack.id} / $mode / level ${i + 1} on $name: $r")
            }
        }
    }

    @Test
    fun `the screen, dialogs and every other caller resolve the active lifter's pack`() {
        val users = listOf(User(id = "u1", name = "A", themeMode = "light", accentColor = "#8B5CF6"), User(id = "u2", name = "B"))
        val st = KioskUiState(
            users = users,
            sessionState = SharedSessionState(activeUserId = "u1"),
            themePackByUser = mapOf("u1" to "graphite", "u2" to "nope")
        )
        assertEquals("graphite", st.activeThemePackId)
        assertEquals("classic", st.themePackIdFor("u2"))
        assertEquals("classic", st.themePackIdFor(null))
        assertEquals(SwonalThemeTokens.resolve("light", "#8B5CF6", false, ThemePacks.GRAPHITE), st.palette(systemNight = false))
        val other = st.copy(sessionState = SharedSessionState(activeUserId = "u2"))
        assertEquals("classic", other.activeThemePackId)
        assertEquals(SwonalThemeTokens.resolve("dark", "#00F0FF", true), other.palette(systemNight = true))
    }

    private fun SwonalPalette.safetyAndAccent(): List<Any> = listOf(
        isDark, accentPrimary, accentGlow, accentMuted, accentInk, accentTextColor,
        warningBg, warningBorder, warningText, criticalBg, criticalBorder, criticalText, successBg, successText,
        dialPillIdleBg, dialPillIdleBorder, dialPillIdleText, historyLoadLevels, historyLoadLevelText
    )

    /** History's load scale as `SwonalThemeTokens.resolve` ships it for the mode, the same in every pack. */
    private fun historyLoadScale(isDark: Boolean): Pair<List<Int>, Int> = if (isDark) {
        listOf(0xFF60DEB0.toInt(), 0xFFF4C951.toInt(), 0xFFF79A5E.toInt(), 0xFFFA7899.toInt()) to 0xFF0F172A.toInt()
    } else {
        listOf(0xFF0B875F.toInt(), 0xFFA36905.toInt(), 0xFF9A3410.toInt(), 0xFFD62B6A.toInt()) to 0xFFFFFFFF.toInt()
    }

    /** The palette fields that existed before theme packs, to compare with [legacyResolve]. */
    private fun SwonalPalette.withoutDialPill(): LegacyPalette = LegacyPalette(
        isDark, accentPrimary, accentGlow, accentMuted, accentInk, accentTextColor, bgCanvas, bgCanvasCenter,
        bgSurfaceTop, bgSurfaceBottom, bgSurfaceSolid, bgElevated, bgSecondaryBar, bgDialog, textPrimary, textMuted,
        borderSubtle, borderTopHighlight, borderBottomFade, gridLineColor, notchTickColor, dialIdleCenter, dialIdleMid,
        dialIdleEdge, warningBg, warningBorder, warningText, criticalBg, criticalBorder, criticalText, successBg, successText
    )

    private data class LegacyPalette(
        val isDark: Boolean, val accentPrimary: Int, val accentGlow: Int, val accentMuted: Int, val accentInk: Int,
        val accentTextColor: Int, val bgCanvas: Int, val bgCanvasCenter: Int, val bgSurfaceTop: Int,
        val bgSurfaceBottom: Int, val bgSurfaceSolid: Int, val bgElevated: Int, val bgSecondaryBar: Int,
        val bgDialog: Int, val textPrimary: Int, val textMuted: Int, val borderSubtle: Int,
        val borderTopHighlight: Int, val borderBottomFade: Int, val gridLineColor: Int, val notchTickColor: Int,
        val dialIdleCenter: Int, val dialIdleMid: Int, val dialIdleEdge: Int, val warningBg: Int,
        val warningBorder: Int, val warningText: Int, val criticalBg: Int, val criticalBorder: Int,
        val criticalText: Int, val successBg: Int, val successText: Int
    )

    /** `SwonalThemeTokens.resolve` exactly as it was before theme packs (v2.31.0), frozen here. */
    private fun legacyResolve(themeMode: String, accentHex: String, systemNight: Boolean): LegacyPalette {
        val isDark = when (themeMode.lowercase()) {
            "light" -> false
            "system" -> systemNight
            else -> true
        }
        val accent = ColorMath.parseHexColor(accentHex, 0xFF00F0FF.toInt())
        val accentGlow = ColorMath.withAlpha(accent, 0.35f)
        val accentMuted = ColorMath.withAlpha(accent, 0.15f)
        val accentInk = if (isDark) accent else ColorMath.mixAccentInkLight(accent)
        val accentText = ColorMath.getContrastTextColor(accent)

        return if (isDark) {
            LegacyPalette(
                isDark = true,
                accentPrimary = accent,
                accentGlow = accentGlow,
                accentMuted = accentMuted,
                accentInk = accentInk,
                accentTextColor = accentText,
                bgCanvas = 0xFF06090E.toInt(),
                bgCanvasCenter = 0xFF0A101D.toInt(),
                bgSurfaceTop = 0xE0101726.toInt(),
                bgSurfaceBottom = 0xEB0A0F1A.toInt(),
                bgSurfaceSolid = 0xF00C121E.toInt(),
                bgElevated = 0xB81A2438.toInt(),
                bgSecondaryBar = 0xC7121A2A.toInt(),
                bgDialog = 0xF50A0F19.toInt(),
                textPrimary = 0xFFF8FAFC.toInt(),
                textMuted = 0xFF94A3B8.toInt(),
                borderSubtle = 0x12FFFFFF,
                borderTopHighlight = 0x24FFFFFF,
                borderBottomFade = 0x08FFFFFF,
                gridLineColor = 0x0CFFFFFF,
                notchTickColor = 0x40FFFFFF,
                dialIdleCenter = 0xF21C273C.toInt(),
                dialIdleMid = 0xFA0C121E.toInt(),
                dialIdleEdge = 0xFF070A12.toInt(),
                warningBg = 0x26F59E0B,
                warningBorder = 0x66F59E0B,
                warningText = 0xFFFBBF24.toInt(),
                criticalBg = 0x26EF4444,
                criticalBorder = 0xFFEF4444.toInt(),
                criticalText = 0xFFFCA5A5.toInt(),
                successBg = 0x4010B981,
                successText = 0xFF6EE7B7.toInt()
            )
        } else {
            LegacyPalette(
                isDark = false,
                accentPrimary = accent,
                accentGlow = accentGlow,
                accentMuted = accentMuted,
                accentInk = accentInk,
                accentTextColor = accentText,
                bgCanvas = 0xFFE9EEF5.toInt(),
                bgCanvasCenter = 0xFFFFFFFF.toInt(),
                bgSurfaceTop = 0xF5FFFFFF.toInt(),
                bgSurfaceBottom = 0xF0F7F9FC.toInt(),
                bgSurfaceSolid = 0xF7FFFFFF.toInt(),
                bgElevated = 0xD9E2E8F0.toInt(),
                bgSecondaryBar = 0xE0EEF2F8.toInt(),
                bgDialog = 0xF7FFFFFF.toInt(),
                textPrimary = 0xFF0F172A.toInt(),
                textMuted = 0xFF475569.toInt(),
                borderSubtle = 0x290F172A,
                borderTopHighlight = 0x240F172A,
                borderBottomFade = 0x380F172A,
                gridLineColor = 0x090F172A,
                notchTickColor = 0x400F172A,
                dialIdleCenter = 0xFFFFFFFF.toInt(),
                dialIdleMid = 0xFFF1F5F9.toInt(),
                dialIdleEdge = 0xFFE2E8F0.toInt(),
                warningBg = 0x2EF59E0B,
                warningBorder = 0x73D97706,
                warningText = 0xFF78350F.toInt(),
                criticalBg = 0x24EF4444,
                criticalBorder = 0xFFDC2626.toInt(),
                criticalText = 0xFF991B1B.toInt(),
                successBg = 0x3310B981,
                successText = 0xFF065F46.toInt()
            )
        }
    }
}
