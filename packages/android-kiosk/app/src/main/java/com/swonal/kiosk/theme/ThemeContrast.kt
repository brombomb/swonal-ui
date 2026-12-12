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
 * has, with every accent swatch. All backgrounds are composited onto the pack's canvas first, and the
 * dial is measured with [DialLook], the colors and alphas `LoadDialView` draws with.
 *
 * - textPrimary and textMuted: 4.5:1 on the canvas (and its center glow), the card gradient, surface
 *   solid, elevated pills (on the canvas and on a card), the secondary bar and dialogs.
 * - The dial, at each idle disk color: the weight number (textPrimary) and unit label, the WEIGHT OFF
 *   pill label on its pill, and the motor-status-unknown warning pill: 4.5:1. The idle tick ring
 *   against the canvas: at least 90% of Classic's ratio (it isn't text).
 * - The fixed warning / critical / success text on its own tint over the pack's canvas, cards,
 *   elevated pills and dialogs: 4.5:1. Award gold ink on a dialog: 3:1 (large text).
 *
 * With each accent ("vs Classic" = at least the target, or 90% of Classic's ratio with the same
 * accent when Classic itself is below the target, so a pack is never much worse than Classic):
 * - The weight number on the engaged disk's accent-tinted center: 4.5:1.
 * - The WEIGHT ON pill label at the low point of its pulse, when the pill's fill is most translucent
 *   and the engaged disk under it (accent-tinted center to the pack's surface solid edge) shows through
 *   most: 4.5:1 vs Classic. The pill's colors are the accent's, but what shows through is the pack's.
 * - Accent ink (icons and accent text) on the canvas, surface solid and elevated pills: 3:1 vs Classic.
 * - Accent ink on a selected chip (the accent tint on a card): 4.5:1 vs Classic.
 */
object ThemePackValidator {
    /** A dark variant's canvas must be at most this light, a light variant's at least (mid grey). */
    const val CANVAS_LUMINANCE_SPLIT = 0.18

    private const val CLASSIC_SHARE = 0.9

    /** Why [pack] fails, one line per failed check; empty when it passes. */
    fun failures(pack: ThemePack): List<String> {
        val out = mutableListOf<String>()
        out += variantFailures(pack, isDark = true)
        if (pack.hasLight) out += variantFailures(pack, isDark = false)
        return out
    }

    /**
     * Why the accent [accentHex] (for example a custom hex that isn't a swatch) is hard to read with
     * [pack] in the dark ([isDark]) or light variant the profile sees; empty when it reads as well as
     * this check asks. Packs are only validated with the swatches, so this is advice, not a rejection.
     */
    fun accentFailures(pack: ThemePack, isDark: Boolean, accentHex: String): List<String> {
        val p = SwonalThemeTokens.resolveVariant(isDark, accentHex, pack)
        val classic = SwonalThemeTokens.resolveVariant(isDark, accentHex, ThemePacks.CLASSIC)
        return accentFailures(if (isDark) "dark, $accentHex" else "light, $accentHex", p, classic)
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
        out += surfaceFailures(
            variant,
            SwonalThemeTokens.resolveVariant(isDark, swatches.first().hex, pack),
            SwonalThemeTokens.resolveVariant(isDark, swatches.first().hex, ThemePacks.CLASSIC)
        )
        swatches.forEach { swatch ->
            val p = SwonalThemeTokens.resolveVariant(isDark, swatch.hex, pack)
            val classic = SwonalThemeTokens.resolveVariant(isDark, swatch.hex, ThemePacks.CLASSIC)
            out += accentFailures("$variant, ${swatch.name}", p, classic)
        }
        return out
    }

    /** The checks that don't depend on the accent. */
    private fun surfaceFailures(variant: String, p: SwonalPalette, classic: SwonalPalette): List<String> {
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

        val unitLabel = ColorMath.withAlpha(p.textPrimary, DialLook.UNIT_LABEL_ALPHA)
        val weightOffFill = DialLook.pillFill(p, engaged = false, statusUnknown = false, pulseAlpha = 1f)
        val weightOffText = DialLook.pillText(p, engaged = false, statusUnknown = false)
        val unknownFill = DialLook.pillFill(p, engaged = false, statusUnknown = true, pulseAlpha = 1f)
        val unknownText = DialLook.pillText(p, engaged = false, statusUnknown = true)
        listOf("center", "mid", "edge").zip(DialLook.idleDiskColors(p).toList()).forEach { (name, stop) ->
            val disk = ThemeContrast.composite(stop, bg.canvas)
            need("dial weight on the idle disk $name", textRatio(p.textPrimary, disk), ThemeContrast.MIN_TEXT)
            need("dial unit label on the idle disk $name", textRatio(unitLabel, disk), ThemeContrast.MIN_TEXT)
            need(
                "WEIGHT OFF pill label on the idle disk $name",
                textRatio(weightOffText, ThemeContrast.composite(weightOffFill, disk)),
                ThemeContrast.MIN_TEXT
            )
            need(
                "motor status pill on the idle disk $name",
                textRatio(unknownText, ThemeContrast.composite(unknownFill, disk)),
                ThemeContrast.MIN_TEXT
            )
        }
        fun tickRing(q: SwonalPalette) = textRatio(ColorMath.withAlpha(q.textMuted, DialLook.IDLE_MAJOR_TICK_ALPHA), q.bgCanvas)
        need("idle tick ring on canvas", tickRing(p), tickRing(classic) * CLASSIC_SHARE)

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

    /** The checks that depend on the accent. [classic] is Classic's palette with the same accent and mode. */
    private fun accentFailures(label: String, p: SwonalPalette, classic: SwonalPalette): List<String> {
        val out = mutableListOf<String>()
        fun need(what: String, ratio: Double, min: Double) {
            if (ratio < min) out += "$label: $what is ${fmt(ratio)}:1, needs ${fmt(min)}:1"
        }
        /** At least [target], or [CLASSIC_SHARE] of Classic's ratio where that is lower. */
        fun needVsClassic(what: String, ratio: Double, classicRatio: Double, target: Double) =
            need(what, ratio, minOf(target, classicRatio * CLASSIC_SHARE))

        val bg = Backgrounds(p)
        val classicBg = Backgrounds(classic)
        need(
            "dial weight on the engaged disk",
            textRatio(p.textPrimary, ThemeContrast.composite(p.accentMuted, bg.canvas)),
            ThemeContrast.MIN_TEXT
        )

        fun weightOnPill(q: SwonalPalette, stop: Int): Double {
            val disk = ThemeContrast.composite(stop, q.bgCanvas)
            val fill = DialLook.pillFill(q, engaged = true, statusUnknown = false, pulseAlpha = DialLook.PILL_PULSE_MIN_ALPHA)
            return textRatio(DialLook.pillText(q, engaged = true, statusUnknown = false), ThemeContrast.composite(fill, disk))
        }
        val stops = DialLook.engagedDiskColors(p)
        val classicStops = DialLook.engagedDiskColors(classic)
        listOf("center", "edge").forEachIndexed { i, name ->
            needVsClassic(
                "WEIGHT ON pill label on the engaged disk $name",
                weightOnPill(p, stops[i]),
                weightOnPill(classic, classicStops[i]),
                ThemeContrast.MIN_TEXT
            )
        }

        listOf(
            Triple("canvas", bg.canvas, classicBg.canvas),
            Triple("surface solid", bg.surfaceSolid, classicBg.surfaceSolid),
            Triple("elevated on a card", bg.elevatedOnCard, classicBg.elevatedOnCard)
        ).forEach { (name, color, classicColor) ->
            needVsClassic(
                "accent ink on $name",
                textRatio(p.accentInk, color),
                textRatio(classic.accentInk, classicColor),
                ThemeContrast.MIN_LARGE
            )
        }
        needVsClassic(
            "accent ink on a selected chip",
            textRatio(p.accentInk, ThemeContrast.composite(p.accentMuted, bg.surfaceSolid)),
            textRatio(classic.accentInk, ThemeContrast.composite(classic.accentMuted, classicBg.surfaceSolid)),
            ThemeContrast.MIN_TEXT
        )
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
