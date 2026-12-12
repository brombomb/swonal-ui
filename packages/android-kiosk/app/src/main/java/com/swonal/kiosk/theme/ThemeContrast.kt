package com.swonal.kiosk.theme

import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.theme.ThemeContrast.textRatio
import kotlin.math.pow
import kotlin.math.roundToInt

/** WCAG 2.x relative luminance and contrast ratio, with translucent colors composited first. */
object ThemeContrast {
    /** Body text (WCAG AA). */
    const val MIN_TEXT = 4.5

    /** Large or bold text, and icons (WCAG AA). */
    const val MIN_LARGE = 3.0

    /** Relative luminance (0 black to 1 white) of [color]'s RGB; alpha is ignored. */
    fun relativeLuminance(color: Int): Double {
        fun lin(channel: Int): Double {
            val s = channel / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * lin((color shr 16) and 0xFF) + 0.7152 * lin((color shr 8) and 0xFF) + 0.0722 * lin(color and 0xFF)
    }

    /** Contrast ratio (1 to 21) of two colors' RGB; alpha is ignored, so composite translucent ones first. */
    fun ratio(a: Int, b: Int): Double {
        val la = relativeLuminance(a)
        val lb = relativeLuminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    /** [top] drawn at its own alpha over [under] (taken as opaque): the opaque color on screen. */
    fun composite(top: Int, under: Int): Int {
        val a = ((top ushr 24) and 0xFF) / 255.0
        fun ch(shift: Int): Int {
            val t = (top shr shift) and 0xFF
            val u = (under shr shift) and 0xFF
            return (t * a + u * (1 - a)).roundToInt().coerceIn(0, 255)
        }
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /** Contrast of [text] (composited over [background], as drawn) against the opaque [background]. */
    fun textRatio(text: Int, background: Int): Double = ratio(composite(text, background), background)
}

/**
 * The contrast check a theme pack must pass, on what the kiosk actually draws: every variant the pack
 * has, with every accent swatch. All backgrounds are composited onto the pack's canvas first.
 *
 * - textPrimary and textMuted: 4.5:1 on the canvas (and its center glow), the card gradient, surface
 *   solid, elevated pills (on the canvas and on a card), the secondary bar and dialogs.
 * - The dial, at each idle disk color: the weight number (textPrimary) and unit label (textPrimary at
 *   80%), the WEIGHT OFF pill label on its pill, and the motor-status-unknown warning pill: 4.5:1.
 *   Engaged, the weight number on the accent-tinted disk and its surface-solid edge: 4.5:1.
 * - The fixed warning / critical / success text on its own tint over the pack's canvas, cards,
 *   elevated pills and dialogs: 4.5:1. Award gold ink on a dialog: 3:1 (large text).
 * - Accent ink (icons and accent text) on the canvas, surface solid and elevated pills: 3:1, or within
 *   90% of Classic's ratio for that swatch where Classic itself is below 3:1 (Dark Blue on dark, Volt
 *   Lime on light), so a pack never makes an accent much harder to see than Classic does.
 *
 * Not measured, because no pack can change them: the accent text on an accent fill (it depends on the
 * accent alone) and the WEIGHT ON pill (accent fill, accent text).
 */
object ThemePackValidator {
    /** A dark variant's canvas must be at most this light, a light variant's at least (mid grey). */
    const val CANVAS_LUMINANCE_SPLIT = 0.18

    private const val ACCENT_INK_CLASSIC_SHARE = 0.9

    /** Why [pack] fails, one line per failed check; empty when it passes. */
    fun failures(pack: ThemePack): List<String> {
        val out = mutableListOf<String>()
        out += variantFailures(pack, isDark = true)
        if (pack.hasLight) out += variantFailures(pack, isDark = false)
        return out
    }

    private fun variantFailures(pack: ThemePack, isDark: Boolean): List<String> {
        val variant = if (isDark) "dark" else "light"
        val out = mutableListOf<String>()
        val canvas = pack.colorsFor(isDark).getValue(ThemeColorKey.CANVAS)
        if ((canvas ushr 24) != 0xFF) return listOf("$variant: canvas must be opaque")
        val lum = ThemeContrast.relativeLuminance(canvas)
        if (isDark && lum > CANVAS_LUMINANCE_SPLIT) out += "$variant: canvas is too light for a dark variant"
        if (!isDark && lum < CANVAS_LUMINANCE_SPLIT) out += "$variant: canvas is too dark for a light variant"

        val swatches = SwonalThemeTokens.ACCENT_SWATCHES
        out += surfaceFailures(variant, SwonalThemeTokens.resolveVariant(isDark, swatches.first().hex, pack))
        swatches.forEach { swatch ->
            val p = SwonalThemeTokens.resolveVariant(isDark, swatch.hex, pack)
            val classic = SwonalThemeTokens.resolveVariant(isDark, swatch.hex, ThemePacks.CLASSIC)
            out += accentFailures("$variant, ${swatch.name}", p, classic)
        }
        return out
    }

    /** The checks that don't depend on the accent. */
    private fun surfaceFailures(variant: String, p: SwonalPalette): List<String> {
        val out = mutableListOf<String>()
        fun need(what: String, ratio: Double, min: Double) {
            if (ratio < min) out += "$variant: $what is ${fmt(ratio)}:1, needs ${fmt(min)}:1"
        }
        val bg = Backgrounds(p)
        listOf(
            "canvas" to bg.canvas,
            "canvas center" to bg.canvasCenter,
            "surface top" to bg.surfaceTop,
            "surface bottom" to bg.surfaceBottom,
            "surface solid" to bg.surfaceSolid,
            "elevated" to bg.elevated,
            "elevated on a card" to bg.elevatedOnCard,
            "secondary bar" to bg.secondaryBar,
            "dialog" to bg.dialog
        ).forEach { (name, color) ->
            need("textPrimary on $name", textRatio(p.textPrimary, color), ThemeContrast.MIN_TEXT)
            need("textMuted on $name", textRatio(p.textMuted, color), ThemeContrast.MIN_TEXT)
        }

        listOf(
            "center" to p.dialIdleCenter,
            "mid" to p.dialIdleMid,
            "edge" to p.dialIdleEdge
        ).forEach { (name, stop) ->
            val disk = ThemeContrast.composite(stop, bg.canvas)
            need("dial weight on the idle disk $name", textRatio(p.textPrimary, disk), ThemeContrast.MIN_TEXT)
            val unitLabel = ColorMath.withAlpha(p.textPrimary, 0.80f) // as LoadDialView draws it
            need("dial unit label on the idle disk $name", textRatio(unitLabel, disk), ThemeContrast.MIN_TEXT)
            need(
                "WEIGHT OFF pill label on the idle disk $name",
                textRatio(p.dialPillIdleText, ThemeContrast.composite(p.dialPillIdleBg, disk)),
                ThemeContrast.MIN_TEXT
            )
            need(
                "motor status pill on the idle disk $name",
                textRatio(p.warningText, ThemeContrast.composite(p.warningBg, disk)),
                ThemeContrast.MIN_TEXT
            )
        }

        listOf(
            "canvas" to bg.canvas,
            "surface top" to bg.surfaceTop,
            "surface solid" to bg.surfaceSolid,
            "elevated on a card" to bg.elevatedOnCard,
            "dialog" to bg.dialog
        ).forEach { (name, color) ->
            need("warning text on $name", textRatio(p.warningText, ThemeContrast.composite(p.warningBg, color)), ThemeContrast.MIN_TEXT)
            need("critical text on $name", textRatio(p.criticalText, ThemeContrast.composite(p.criticalBg, color)), ThemeContrast.MIN_TEXT)
            need("success text on $name", textRatio(p.successText, ThemeContrast.composite(p.successBg, color)), ThemeContrast.MIN_TEXT)
        }
        need("award gold on a dialog", textRatio(AwardColors.goldInk(p.isDark), bg.dialog), ThemeContrast.MIN_LARGE)
        return out
    }

    /** The checks that depend on the accent swatch. */
    private fun accentFailures(label: String, p: SwonalPalette, classic: SwonalPalette): List<String> {
        val out = mutableListOf<String>()
        fun need(what: String, ratio: Double, min: Double) {
            if (ratio < min) out += "$label: $what is ${fmt(ratio)}:1, needs ${fmt(min)}:1"
        }
        val bg = Backgrounds(p)
        need(
            "dial weight on the engaged disk",
            textRatio(p.textPrimary, ThemeContrast.composite(p.accentMuted, bg.canvas)),
            ThemeContrast.MIN_TEXT
        )
        val classicBg = Backgrounds(classic)
        listOf(
            Triple("canvas", bg.canvas, classicBg.canvas),
            Triple("surface solid", bg.surfaceSolid, classicBg.surfaceSolid),
            Triple("elevated on a card", bg.elevatedOnCard, classicBg.elevatedOnCard)
        ).forEach { (name, color, classicColor) ->
            val classicRatio = textRatio(classic.accentInk, classicColor)
            val min = minOf(ThemeContrast.MIN_LARGE, classicRatio * ACCENT_INK_CLASSIC_SHARE)
            need("accent ink on $name", textRatio(p.accentInk, color), min)
        }
        return out
    }

    /** The palette's backgrounds as drawn: each composited onto the (opaque) canvas. */
    private class Backgrounds(p: SwonalPalette) {
        val canvas = p.bgCanvas
        val canvasCenter = ThemeContrast.composite(p.bgCanvasCenter, canvas)
        val surfaceTop = ThemeContrast.composite(p.bgSurfaceTop, canvas)
        val surfaceBottom = ThemeContrast.composite(p.bgSurfaceBottom, canvas)
        val surfaceSolid = ThemeContrast.composite(p.bgSurfaceSolid, canvas)
        val elevated = ThemeContrast.composite(p.bgElevated, canvas)
        val elevatedOnCard = ThemeContrast.composite(p.bgElevated, surfaceSolid)
        val secondaryBar = ThemeContrast.composite(p.bgSecondaryBar, canvas)
        val dialog = ThemeContrast.composite(p.bgDialog, canvas)
    }

    private fun fmt(v: Double): String = String.format(java.util.Locale.US, "%.2f", v)
}
