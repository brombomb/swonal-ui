package com.swonal.kiosk.theme

import com.swonal.kiosk.model.ColorMath
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.pow

class AwardColorsTest {

    private fun luminance(c: Int): Double {
        fun lin(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * lin((c shr 16) and 0xFF) + 0.7152 * lin((c shr 8) and 0xFF) + 0.0722 * lin(c and 0xFF)
    }

    private fun contrast(a: Int, b: Int): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    /**
     * The card as it shows: the dialog color at its own alpha times the overlay's card fill alpha
     * (0.94), over the canvas.
     */
    private fun card(p: SwonalPalette): Int {
        val a = ((p.bgDialog ushr 24) and 0xFF) / 255.0 * 0.94
        fun ch(shift: Int): Int {
            val top = (p.bgDialog shr shift) and 0xFF
            val under = (p.bgCanvas shr shift) and 0xFF
            return Math.round(top * a + under * (1 - a)).toInt()
        }
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    @Test
    fun `gold is the celebration gold the PR confetti always used`() {
        assertEquals(0xFFFFC94D.toInt(), AwardColors.GOLD)
    }

    @Test
    fun `gold ink is plain gold on dark and the accent-ink mix on light`() {
        assertEquals(AwardColors.GOLD, AwardColors.goldInk(isDark = true))
        assertEquals(ColorMath.mixAccentInkLight(AwardColors.GOLD), AwardColors.goldInk(isDark = false))
    }

    @Test
    fun `gold ink reads on the award card in both themes`() {
        // The gold text is bold and at least 20 dp: WCAG large text, 3:1.
        val light = SwonalThemeTokens.resolve("light", "#00F0FF", systemNight = false)
        val dark = SwonalThemeTokens.resolve("dark", "#00F0FF", systemNight = true)
        val onLight = contrast(AwardColors.goldInk(light.isDark), card(light))
        val onDark = contrast(AwardColors.goldInk(dark.isDark), card(dark))
        assertTrue(onLight >= 3.0, "light contrast $onLight")
        assertTrue(onDark >= 3.0, "dark contrast $onDark")
        // Plain gold on the light card would not.
        assertTrue(contrast(AwardColors.GOLD, card(light)) < 3.0)
    }

    /** [top] (any alpha) drawn over the opaque [under]. */
    private fun over(top: Int, under: Int): Int {
        val a = ((top ushr 24) and 0xFF) / 255.0
        fun ch(shift: Int): Int = Math.round(((top shr shift) and 0xFF) * a + ((under shr shift) and 0xFF) * (1 - a)).toInt()
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    @Test
    fun `the three metals are defined once, distinct, with gold the celebration gold`() {
        val metals = listOf(AwardColors.BRONZE, AwardColors.SILVER, AwardColors.GOLD)
        assertEquals(3, metals.toSet().size)
        assertTrue(metals.all { (it ushr 24) == 0xFF }, "metals are opaque")
        assertEquals(AwardColors.goldInk(isDark = true), AwardColors.metalInk(AwardColors.GOLD, isDark = true))
        assertEquals(AwardColors.goldInk(isDark = false), AwardColors.metalInk(AwardColors.GOLD, isDark = false))
        for (m in metals) {
            assertEquals(m, AwardColors.metalInk(m, isDark = true))
            assertEquals(ColorMath.mixAccentInkLight(m), AwardColors.metalInk(m, isDark = false))
        }
    }

    @Test
    fun `every metal ring reads against the cards it sits on in both themes`() {
        // A badge ring is a graphic: WCAG 1.4.11, 3:1 against what is next to it. Its cards are the
        // surface card (Next up, ladders, trophy case), the elevated pill (locked badge tiles) and the
        // dialog (the award panel), each over the canvas; inside the ring is the 15% accent tint.
        for ((isDark, p) in listOf(
            false to SwonalThemeTokens.resolve("light", "#00F0FF", systemNight = false),
            true to SwonalThemeTokens.resolve("dark", "#00F0FF", systemNight = true)
        )) {
            val cards = listOf(p.bgSurfaceTop, p.bgSurfaceBottom, p.bgElevated, p.bgDialog).map { over(it, p.bgCanvas) }
            val insides = cards.map { over(p.accentMuted, it) }
            for (metal in listOf(AwardColors.BRONZE, AwardColors.SILVER, AwardColors.GOLD)) {
                val ring = AwardColors.metalInk(metal, isDark)
                for (bg in cards + insides) {
                    val c = contrast(ring, bg)
                    assertTrue(c >= 3.0, "dark=$isDark ring ${ColorMath.toHexString(ring)} on ${ColorMath.toHexString(bg)}: $c")
                }
            }
        }
    }

    @Test
    fun `the shine is translucent white`() {
        assertEquals(0xFFFFFF, AwardColors.SHINE and 0xFFFFFF)
        val a = (AwardColors.SHINE ushr 24) and 0xFF
        assertTrue(a in 1..254, "alpha $a")
    }
}
