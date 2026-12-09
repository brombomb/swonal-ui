package com.swonal.kiosk.ui.history

import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.theme.SwonalThemeTokens
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.pow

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
    fun `the shade strengthens with each level`() {
        assertEquals(0f, BodyMapShading.alpha(0))
        val alphas = (1..BodyMapShading.LEVELS).map { BodyMapShading.alpha(it) }
        assertEquals(alphas.sorted(), alphas)
        assertEquals(alphas.size, alphas.toSet().size)
        assertEquals(1f, BodyMapShading.alpha(BodyMapShading.LEVELS))
    }

    @Test
    fun `colors come from the palette`() {
        for (p in palettes()) {
            val c = BodyMapShading.colors(p)
            assertEquals(p.bgElevated, c.body)
            assertEquals(p.accentInk, c.accent)
            assertEquals(p.bgSurfaceSolid, c.separator)
            assertEquals(ColorMath.withAlpha(p.textMuted, BodyMapShading.MUSCLE_TONE_ALPHA), c.muscleTone)
            assertEquals(ColorMath.withAlpha(p.textMuted, BodyMapShading.OUTLINE_ALPHA), c.outline)
        }
    }

    @Test
    fun `the default accent's heaviest shade stands out in both themes`() {
        for (dark in listOf(true, false)) {
            val p = SwonalThemeTokens.resolve(if (dark) "dark" else "light", "#00F0FF", systemNight = dark)
            val s = Shown(p)
            // Graphics need 3:1 against what is next to them (WCAG 1.4.11): the silhouette around a muscle.
            assertTrue(contrast(s.level(4), s.body) >= 3.0, "dark=$dark: ${contrast(s.level(4), s.body)}")
            assertTrue(contrast(s.level(4), s.tone) >= 2.0, "dark=$dark: ${contrast(s.level(4), s.tone)}")
        }
    }

    @Test
    fun `with every accent each level moves further from the muscle tone, and the tone shows on the body`() {
        for (p in palettes()) {
            val s = Shown(p)
            assertTrue(contrast(s.tone, s.body) >= 1.5, "tone on body: ${contrast(s.tone, s.body)}")
            val steps = (1..BodyMapShading.LEVELS).map { contrast(s.level(it), s.tone) }
            for (i in 1 until steps.size) assertTrue(steps[i] > steps[i - 1], "isDark=${p.isDark} accent=${p.accentPrimary}: $steps")
        }
    }

    private fun palettes(): List<SwonalPalette> = SwonalThemeTokens.ACCENT_SWATCHES.flatMap { sw ->
        listOf(
            SwonalThemeTokens.resolve("dark", sw.hex, systemNight = true),
            SwonalThemeTokens.resolve("light", sw.hex, systemNight = false)
        )
    }

    /** The map's colors as they show: each layer drawn over the one below, on the Summary card. */
    private class Shown(p: SwonalPalette) {
        private val c = BodyMapShading.colors(p)
        // The card: its top fill over the canvas.
        private val card = over(p.bgSurfaceTop, 0xFF000000.toInt() or p.bgCanvas)
        val body = over(c.body, card)
        val tone = over(c.muscleTone, body)
        fun level(level: Int): Int = over(ColorMath.withAlpha(c.accent, BodyMapShading.alpha(level)), tone)
    }

    private companion object {
        fun over(top: Int, under: Int): Int {
            val a = ((top ushr 24) and 0xFF) / 255.0
            fun ch(shift: Int) = Math.round(((top shr shift) and 0xFF) * a + ((under shr shift) and 0xFF) * (1 - a)).toInt()
            return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
        }

        fun luminance(c: Int): Double {
            fun lin(v: Int): Double {
                val s = v / 255.0
                return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
            }
            return 0.2126 * lin((c shr 16) and 0xFF) + 0.7152 * lin((c shr 8) and 0xFF) + 0.0722 * lin(c and 0xFF)
        }

        fun contrast(a: Int, b: Int): Double {
            val la = luminance(a)
            val lb = luminance(b)
            return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
        }
    }
}
