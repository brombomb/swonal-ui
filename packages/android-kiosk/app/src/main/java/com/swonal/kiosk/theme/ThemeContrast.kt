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
 *   solid, elevated pills (on the canvas, on a solid card and on each end of the card gradient), the
 *   secondary bar and dialogs. The translucent cards, pills, bar and dialogs are measured over both
 *   ends of the backdrop's radial gradient: the plain canvas and the center glow.
 * - The dial, at each idle disk color: the weight number (textPrimary) and unit label, the WEIGHT OFF
 *   pill label on its pill, and the motor-status-unknown warning pill: 4.5:1. The disk is measured
 *   over what LoadDialView draws beneath it: the backdrop (the canvas and the center glow) alone and
 *   with the idle accent spotlight of each accent swatch, the lowest ratio counting. The idle tick ring
 *   against the canvas and against the center glow: at least 90% of Classic's ratio there (it isn't text).
 * - The fixed warning / critical / success text on its own tint over every background textPrimary
 *   is checked on: 4.5:1. Award gold ink on a dialog: 3:1 (large text).
 *
 * With each accent ("vs Classic" = at least the target, or 90% of Classic's ratio with the same
 * accent when Classic itself is below the target, so a pack is never much worse than Classic):
 * - The weight number on the engaged disk's accent-tinted center over the backdrop alone (the start of
 *   engagement, before the glow comes up; the canvas and the center glow): 4.5:1.
 * - On the engaged disk (center and edge), over what LoadDialView draws beneath it: the backdrop
 *   alone and with the accent spotlight and disk glow at full engagement, the backdrop taken at both
 *   ends of its gradient (the dial sits between the canvas and the center glow), the lowest ratio
 *   counting: the weight number, the unit label, and the WEIGHT ON pill label at the low point of its
 *   pulse, when the pill's fill is most translucent and the disk under it shows through most: 4.5:1
 *   vs Classic. The pill's colors are the accent's, but what shows through is the pack's.
 * - Accent ink (icons and accent text) on every background textPrimary is checked on: 3:1 vs Classic.
 * - Accent ink on a selected chip (the accent tint on a card: surface top, bottom and solid, over the
 *   canvas and over the center glow): 4.5:1 vs Classic.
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
     * Besides the accent checks, the idle dial is measured over this accent's idle spotlight (the pack
     * passed it with each swatch's).
     */
    fun accentFailures(pack: ThemePack, isDark: Boolean, accentHex: String): List<String> {
        val p = SwonalThemeTokens.resolveVariant(isDark, accentHex, pack)
        val classic = SwonalThemeTokens.resolveVariant(isDark, accentHex, ThemePacks.CLASSIC)
        val label = if (isDark) "dark, $accentHex" else "light, $accentHex"
        return accentFailures(label, p, classic) +
            idleDiskChecks(p, listOf(p.accentGlow)).filter { it.second < ThemeContrast.MIN_TEXT }
                .map { (what, ratio) -> "$label: $what is ${fmt(ratio)}:1, needs ${fmt(ThemeContrast.MIN_TEXT)}:1" }
    }

    /**
     * Why the accent [accentHex] is hard to read whatever the pack: measured with Classic in the dark
     * ([isDark]) or light variant, where each check needs its target, or [CLASSIC_SHARE] of the lowest
     * ratio any swatch reaches there when that is lower (so an accent that reads like a swatch passes).
     * [accentFailures] compares a pack with Classic, so it can't flag an accent that Classic reads
     * poorly too; this does. Empty when the accent reads well enough. Advice, never a rejection.
     */
    fun accentFailuresInEveryPack(isDark: Boolean, accentHex: String): List<String> {
        val classic = SwonalThemeTokens.resolveVariant(isDark, accentHex, ThemePacks.CLASSIC)
        val lows = swatchLows.getValue(isDark)
        val label = if (isDark) "dark, $accentHex" else "light, $accentHex"
        return accentChecks(classic, classic).mapNotNull { c ->
            val floor = minOf(c.target, (lows[c.what] ?: c.target) * CLASSIC_SHARE)
            if (c.ratio < floor) "$label: ${c.what} is ${fmt(c.ratio)}:1, needs ${fmt(floor)}:1" else null
        }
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
            SwonalThemeTokens.resolveVariant(isDark, swatches.first().hex, ThemePacks.CLASSIC),
            swatches.map { SwonalThemeTokens.resolveVariant(isDark, it.hex, pack).accentGlow }
        )
        swatches.forEach { swatch ->
            val p = SwonalThemeTokens.resolveVariant(isDark, swatch.hex, pack)
            val classic = SwonalThemeTokens.resolveVariant(isDark, swatch.hex, ThemePacks.CLASSIC)
            out += accentFailures("$variant, ${swatch.name}", p, classic)
        }
        return out
    }

    /**
     * The checks that don't name an accent. [spotlights] is each swatch's accentGlow: the idle disk is
     * measured over each one's idle spotlight, and the lowest ratio counts.
     */
    private fun surfaceFailures(variant: String, p: SwonalPalette, classic: SwonalPalette, spotlights: List<Int>): List<String> {
        val out = mutableListOf<String>()
        fun need(what: String, ratio: Double, min: Double) {
            if (ratio < min) out += "$variant: $what is ${fmt(ratio)}:1, needs ${fmt(min)}:1"
        }
        val bg = Backgrounds(p)
        bg.all().forEach { (name, color) ->
            need("textPrimary on $name", textRatio(p.textPrimary, color), ThemeContrast.MIN_TEXT)
            need("textMuted on $name", textRatio(p.textMuted, color), ThemeContrast.MIN_TEXT)
        }

        idleDiskChecks(p, spotlights).forEach { (what, ratio) -> need(what, ratio, ThemeContrast.MIN_TEXT) }
        // The tick ring sits outside the spotlight's colored part, on the backdrop: both ends of it.
        fun tickRing(q: SwonalPalette, backdrop: Int) =
            textRatio(ColorMath.withAlpha(q.textMuted, DialLook.IDLE_MAJOR_TICK_ALPHA), backdrop)
        val classicBg = Backgrounds(classic)
        need("idle tick ring on canvas", tickRing(p, bg.canvas), tickRing(classic, classicBg.canvas) * CLASSIC_SHARE)
        need(
            "idle tick ring on canvas center",
            tickRing(p, bg.canvasCenter),
            tickRing(classic, classicBg.canvasCenter) * CLASSIC_SHARE
        )

        bg.all().forEach { (name, color) ->
            need("warning text on $name", textRatio(p.warningText, ThemeContrast.composite(p.warningBg, color)), ThemeContrast.MIN_TEXT)
            need("critical text on $name", textRatio(p.criticalText, ThemeContrast.composite(p.criticalBg, color)), ThemeContrast.MIN_TEXT)
            need("success text on $name", textRatio(p.successText, ThemeContrast.composite(p.successBg, color)), ThemeContrast.MIN_TEXT)
        }
        need("award gold on a dialog", textRatio(AwardColors.goldInk(p.isDark), bg.dialog), ThemeContrast.MIN_LARGE)
        return out
    }

    /**
     * The idle dial's text and pills at each idle disk stop, each by its lowest ratio over what
     * LoadDialView draws beneath the disk: the backdrop (anywhere between the canvas and the center
     * glow) alone and with the idle spotlight of each of [spotlights] (accentGlow colors). A translucent
     * disk shows them through. All need [ThemeContrast.MIN_TEXT].
     */
    private fun idleDiskChecks(p: SwonalPalette, spotlights: List<Int>): List<Pair<String, Double>> {
        val bg = Backgrounds(p)
        val unitLabel = ColorMath.withAlpha(p.textPrimary, DialLook.UNIT_LABEL_ALPHA)
        val weightOffFill = DialLook.pillFill(p, engaged = false, statusUnknown = false, pulseAlpha = 1f)
        val weightOffText = DialLook.pillText(p, engaged = false, statusUnknown = false)
        val unknownFill = DialLook.pillFill(p, engaged = false, statusUnknown = true, pulseAlpha = 1f)
        val unknownText = DialLook.pillText(p, engaged = false, statusUnknown = true)
        val spotlightAlpha = (DialLook.SPOTLIGHT_IDLE_ALPHA * 255f).toInt()
        val underIdleDisk = listOf(bg.canvas, bg.canvasCenter).flatMap { backdrop ->
            listOf(backdrop) + spotlights.map { ThemeContrast.composite(withPaintAlpha(it, spotlightAlpha), backdrop) }
        }
        return listOf("center", "mid", "edge").zip(DialLook.idleDiskColors(p).toList()).flatMap { (name, stop) ->
            fun lowest(measure: (disk: Int) -> Double) = underIdleDisk.minOf { measure(ThemeContrast.composite(stop, it)) }
            listOf(
                "dial weight on the idle disk $name" to lowest { textRatio(p.textPrimary, it) },
                "dial unit label on the idle disk $name" to lowest { textRatio(unitLabel, it) },
                "WEIGHT OFF pill label on the idle disk $name" to
                    lowest { textRatio(weightOffText, ThemeContrast.composite(weightOffFill, it)) },
                "motor status pill on the idle disk $name" to
                    lowest { textRatio(unknownText, ThemeContrast.composite(unknownFill, it)) }
            )
        }
    }

    /**
     * One accent check: [ratio] with the pack, [classicRatio] with Classic (same accent and mode), the
     * [target], and whether the target may drop to [CLASSIC_SHARE] of Classic's ratio ([vsClassic]).
     */
    private class AccentCheck(
        val what: String,
        val ratio: Double,
        val classicRatio: Double,
        val target: Double,
        val vsClassic: Boolean
    ) {
        val floor: Double get() = if (vsClassic) minOf(target, classicRatio * CLASSIC_SHARE) else target
    }

    /** The checks that depend on the accent. [classic] is Classic's palette with the same accent and mode. */
    private fun accentFailures(label: String, p: SwonalPalette, classic: SwonalPalette): List<String> =
        accentChecks(p, classic).filter { it.ratio < it.floor }
            .map { "$label: ${it.what} is ${fmt(it.ratio)}:1, needs ${fmt(it.floor)}:1" }

    private fun accentChecks(p: SwonalPalette, classic: SwonalPalette): List<AccentCheck> {
        val out = mutableListOf<AccentCheck>()
        val bg = Backgrounds(p)
        val classicBg = Backgrounds(classic)
        // The weight number on the bare accent tint (before the glow comes up), over both ends of the
        // backdrop's gradient: 4.5:1 whatever Classic does (Classic is far above it).
        fun engagedWeight(q: SwonalPalette) = Backgrounds(q).let { qBg ->
            listOf(qBg.canvas, qBg.canvasCenter).minOf { textRatio(q.textPrimary, ThemeContrast.composite(q.accentMuted, it)) }
        }
        out += AccentCheck("dial weight on the engaged disk", engagedWeight(p), engagedWeight(classic), ThemeContrast.MIN_TEXT, vsClassic = false)

        // What sits on the engaged disk, measured at the disk's center and edge stops over what
        // LoadDialView draws beneath the disk: the backdrop alone (as engagement starts) and with the
        // accent spotlight and disk glow at full engagement. The backdrop under the dial lies between
        // the canvas and the center glow, so both ends count. The lowest ratio is the one checked.
        fun onEngagedDisk(q: SwonalPalette, stop: Int, measure: (disk: Int) -> Double): Double {
            val qBg = Backgrounds(q)
            return listOf(qBg.canvas, qBg.canvasCenter)
                .flatMap { backdrop -> listOf(backdrop, engagedUnderDisk(q, backdrop)) }
                .minOf { under -> measure(ThemeContrast.composite(stop, under)) }
        }
        fun weightOnDisk(q: SwonalPalette, stop: Int) = onEngagedDisk(q, stop) { disk -> textRatio(q.textPrimary, disk) }
        fun weightOnPill(q: SwonalPalette, stop: Int) = onEngagedDisk(q, stop) { disk ->
            val fill = DialLook.pillFill(q, engaged = true, statusUnknown = false, pulseAlpha = DialLook.PILL_PULSE_MIN_ALPHA)
            textRatio(DialLook.pillText(q, engaged = true, statusUnknown = false), ThemeContrast.composite(fill, disk))
        }
        fun engagedUnitLabel(q: SwonalPalette, stop: Int) = onEngagedDisk(q, stop) { disk ->
            textRatio(ColorMath.withAlpha(q.textPrimary, DialLook.UNIT_LABEL_ALPHA), disk)
        }
        val stops = DialLook.engagedDiskColors(p)
        val classicStops = DialLook.engagedDiskColors(classic)
        listOf(
            "dial weight on the engaged disk" to ::weightOnDisk,
            "WEIGHT ON pill label on the engaged disk" to ::weightOnPill,
            "dial unit label on the engaged disk" to ::engagedUnitLabel
        ).forEach { (what, measure) ->
            listOf("center", "edge").forEachIndexed { i, name ->
                out += AccentCheck(
                    "$what $name",
                    measure(p, stops[i]),
                    measure(classic, classicStops[i]),
                    ThemeContrast.MIN_TEXT,
                    vsClassic = true
                )
            }
        }

        // Accent ink goes wherever text does: every background, over the canvas and the center glow.
        bg.all().zip(classicBg.all()).forEach { (mine, theirs) ->
            out += AccentCheck(
                "accent ink on ${mine.first}",
                textRatio(p.accentInk, mine.second),
                textRatio(classic.accentInk, theirs.second),
                ThemeContrast.MIN_LARGE,
                vsClassic = true
            )
        }
        // A selected chip is the accent tint on a card, so on each card background.
        bg.cards().zip(classicBg.cards()).forEach { (mine, theirs) ->
            out += AccentCheck(
                if (mine.first == "surface solid") "accent ink on a selected chip" else "accent ink on a selected chip on ${mine.first}",
                textRatio(p.accentInk, ThemeContrast.composite(p.accentMuted, mine.second)),
                textRatio(classic.accentInk, ThemeContrast.composite(classic.accentMuted, theirs.second)),
                ThemeContrast.MIN_TEXT,
                vsClassic = true
            )
        }
        return out
    }

    /**
     * What shows under the engaged disk's center at full engagement, as LoadDialView draws it: the
     * [backdrop] (opaque), then the spotlight and the disk glow (both accentGlow, solid there) at their
     * paint alphas.
     */
    private fun engagedUnderDisk(q: SwonalPalette, backdrop: Int): Int {
        val spotlightAlpha = ((DialLook.SPOTLIGHT_IDLE_ALPHA + DialLook.SPOTLIGHT_ENGAGED_GAIN).coerceIn(0f, 1f) * 255f).toInt()
        val glowAlpha = DialLook.DISK_GLOW_MAX_ALPHA.toInt()
        val spotlight = ThemeContrast.composite(withPaintAlpha(q.accentGlow, spotlightAlpha), backdrop)
        return ThemeContrast.composite(withPaintAlpha(q.accentGlow, glowAlpha), spotlight)
    }

    /** [color] drawn by a paint at [paintAlpha] (0 to 255): the two alphas multiply. */
    private fun withPaintAlpha(color: Int, paintAlpha: Int): Int {
        val a = (((color ushr 24) and 0xFF) * paintAlpha / 255.0).roundToInt().coerceIn(0, 255)
        return (a shl 24) or (color and 0x00FFFFFF)
    }

    /** Per mode (dark = true), each accent check's lowest ratio over the swatches, with Classic. */
    private val swatchLows: Map<Boolean, Map<String, Double>> by lazy {
        listOf(true, false).associateWith { isDark ->
            SwonalThemeTokens.ACCENT_SWATCHES
                .flatMap { s ->
                    val q = SwonalThemeTokens.resolveVariant(isDark, s.hex, ThemePacks.CLASSIC)
                    accentChecks(q, q)
                }
                .groupBy { it.what }
                .mapValues { (_, checks) -> checks.minOf { it.ratio } }
        }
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
        private val elevatedOnCardTop = ThemeContrast.composite(p.bgElevated, surfaceTop)
        private val elevatedOnCardBottom = ThemeContrast.composite(p.bgElevated, surfaceBottom)
        val secondaryBar = ThemeContrast.composite(p.bgSecondaryBar, canvas)
        val dialog = ThemeContrast.composite(p.bgDialog, canvas)

        // The backdrop is a radial gradient from the canvas center glow to the canvas, so the
        // translucent cards, pills, bar and dialogs on it are also measured over the glow.
        private val topOnCenter = ThemeContrast.composite(p.bgSurfaceTop, canvasCenter)
        private val bottomOnCenter = ThemeContrast.composite(p.bgSurfaceBottom, canvasCenter)
        private val solidOnCenter = ThemeContrast.composite(p.bgSurfaceSolid, canvasCenter)
        private val onCanvasCenter = listOf(
            "surface top over the canvas center" to topOnCenter,
            "surface bottom over the canvas center" to bottomOnCenter,
            "surface solid over the canvas center" to solidOnCenter,
            "elevated over the canvas center" to ThemeContrast.composite(p.bgElevated, canvasCenter),
            "elevated on a card over the canvas center" to ThemeContrast.composite(p.bgElevated, solidOnCenter),
            "elevated on a card top over the canvas center" to ThemeContrast.composite(p.bgElevated, topOnCenter),
            "elevated on a card bottom over the canvas center" to ThemeContrast.composite(p.bgElevated, bottomOnCenter),
            "secondary bar over the canvas center" to ThemeContrast.composite(p.bgSecondaryBar, canvasCenter),
            "dialog over the canvas center" to ThemeContrast.composite(p.bgDialog, canvasCenter)
        )

        /** The card backgrounds (a selected chip sits on one), by name, over the canvas and the center glow. */
        fun cards(): List<Pair<String, Int>> = listOf(
            "surface solid" to surfaceSolid,
            "surface top" to surfaceTop,
            "surface bottom" to surfaceBottom,
            "surface top over the canvas center" to topOnCenter,
            "surface bottom over the canvas center" to bottomOnCenter,
            "surface solid over the canvas center" to solidOnCenter
        )

        /** Every background text can sit on, by name. */
        fun all(): List<Pair<String, Int>> = listOf(
            "canvas" to canvas,
            "canvas center" to canvasCenter,
            "surface top" to surfaceTop,
            "surface bottom" to surfaceBottom,
            "surface solid" to surfaceSolid,
            "elevated" to elevated,
            "elevated on a card" to elevatedOnCard,
            "elevated on a card top" to elevatedOnCardTop,
            "elevated on a card bottom" to elevatedOnCardBottom,
            "secondary bar" to secondaryBar,
            "dialog" to dialog
        ) + onCanvasCenter
    }

    private fun fmt(v: Double): String = String.format(java.util.Locale.US, "%.2f", v)
}
