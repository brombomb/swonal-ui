package com.swonal.kiosk.ui.history

import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.theme.SwonalThemeTokens
import com.swonal.kiosk.ui.history.ContrastMath.contrast
import com.swonal.kiosk.ui.history.ContrastMath.over
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BodyMapShadingTest {

    @Test
    fun `levels are quarters of the period's heaviest muscle`() {
        assertEquals(0, BodyMapShading.level(0.0, 4.0))
        assertEquals(0, BodyMapShading.level(1.0, 0.0))
        assertEquals(
            listOf(1, 1, 2, 2, 3, 3, 4, 4),
            listOf(0.5, 1.0, 1.5, 2.0, 2.5, 3.0, 3.5, 4.0).map { BodyMapShading.level(it, 4.0) }
        )
        // A single secondary set next to a heavy muscle is still shaded, at the lightest level.
        assertEquals(1, BodyMapShading.level(0.5, 40.0))
    }

    @Test
    fun `only muscles the map draws are shaded, against the heaviest of them`() {
        // "Chest" is a broad tag (an exercise without a profile): left out, and not the maximum.
        val levels = BodyMapShading.levels(mapOf("Pecs" to 2.0, "Chest" to 10.0, "Triceps" to 1.0, "Quads" to 0.0))
        assertEquals(mapOf("Pecs" to 4, "Triceps" to 2), levels)
        assertTrue(BodyMapShading.levels(mapOf("Chest" to 3.0)).isEmpty())
        assertTrue(BodyMapShading.levels(emptyMap()).isEmpty())
    }

    @Test
    fun `the description names the heaviest muscles and counts the rest`() {
        assertEquals("No sets yet", BodyMapShading.description(emptyMap(), hasSets = false))
        assertEquals("Muscles trained: none shown on the map", BodyMapShading.description(mapOf("Chest" to 2.0), hasSets = true))
        // Sets whose exercise has no muscle at all (a missing exercise row): still sets, just none drawn.
        assertEquals("Muscles trained: none shown on the map", BodyMapShading.description(emptyMap(), hasSets = true))
        assertEquals(
            "Muscles trained: Quads, Glutes",
            BodyMapShading.description(mapOf("Glutes" to 2.0, "Quads" to 3.0, "Legs" to 9.0), hasSets = true)
        )
        val seven = mapOf(
            "Abs" to 0.5, "Pecs" to 4.0, "Triceps" to 2.0, "Front delts" to 2.0,
            "Quads" to 3.0, "Glutes" to 3.0, "Calves" to 1.0
        )
        // Ties go by name: Glutes before Quads, Front delts before Triceps.
        assertEquals("Muscles trained: Pecs, Glutes, Quads, Front delts, Triceps, and 2 more", BodyMapShading.description(seven, hasSets = true))
    }

    @Test
    fun `an untrained muscle has no shade, a trained one History's load color for its level`() {
        for (p in palettes()) {
            assertEquals(0, BodyMapShading.shade(p, 0))
            for (level in 1..BodyMapShading.LEVELS) assertEquals(p.historyLoadLevel(level), BodyMapShading.shade(p, level))
        }
    }

    @Test
    fun `silhouette colors come from the palette`() {
        for (p in palettes()) {
            val c = BodyMapShading.colors(p)
            assertEquals(p.bgElevated, c.body)
            assertEquals(p.bgSurfaceSolid, c.separator)
            assertEquals(ColorMath.withAlpha(p.textMuted, BodyMapShading.MUSCLE_TONE_ALPHA), c.muscleTone)
            assertEquals(ColorMath.withAlpha(p.textMuted, BodyMapShading.OUTLINE_ALPHA), c.outline)
        }
    }

    @Test
    fun `every level stands out from the silhouette and the muscle tone in both themes`() {
        for (p in palettes()) {
            val s = Shown(p)
            assertTrue(contrast(s.tone, s.body) >= 1.5, "tone on body: ${contrast(s.tone, s.body)}")
            for (level in 1..BodyMapShading.LEVELS) {
                // Graphics need 3:1 against what is next to them (WCAG 1.4.11): the silhouette around a muscle.
                assertTrue(contrast(s.level(level), s.body) >= 3.0, "isDark=${p.isDark} level $level on body: ${contrast(s.level(level), s.body)}")
                assertTrue(contrast(s.level(level), s.tone) >= 2.0, "isDark=${p.isDark} level $level on tone: ${contrast(s.level(level), s.tone)}")
            }
        }
    }

    private fun palettes(): List<SwonalPalette> = SwonalThemeTokens.ACCENT_SWATCHES.flatMap { sw ->
        listOf(
            SwonalThemeTokens.resolve("dark", sw.hex, systemNight = true),
            SwonalThemeTokens.resolve("light", sw.hex, systemNight = false)
        )
    }

    /** The map's colors as they show: each layer drawn over the one below, on the Summary card. */
    private class Shown(private val p: SwonalPalette) {
        private val c = BodyMapShading.colors(p)
        // The card: its top fill over the canvas.
        private val card = over(p.bgSurfaceTop, 0xFF000000.toInt() or p.bgCanvas)
        val body = over(c.body, card)
        val tone = over(c.muscleTone, body)
        fun level(level: Int): Int = over(BodyMapShading.shade(p, level), tone)
    }
}
