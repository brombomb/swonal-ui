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

    /**
     * Steps per gradient segment the check measures at: a color between two stops can read worse
     * than both stops (a gradient is a curve in luminance, and mixed unpremultiplied, a translucent
     * stop's own color shows between it and its neighbour), so each segment is measured at
     * `k / GRADIENT_STEPS`.
     */
    const val GRADIENT_STEPS = 8

    /**
     * The color [t] (0 to 1) of the way from [from] to [to] as Android 6 draws most gradients: each
     * channel and the alpha interpolated on their own (unpremultiplied). Skia's software gradients do
     * this (the backdrop, drawn into a bitmap), and so does HWUI's gradient texture, used for three or
     * more stops or stops not at 0 and 1 (the idle disk).
     */
    fun mixUnpremultiplied(from: Int, to: Int, t: Double): Int {
        fun ch(shift: Int): Int {
            val f = (from ushr shift) and 0xFF
            val g = (to ushr shift) and 0xFF
            return (f + (g - f) * t).roundToInt().coerceIn(0, 255)
        }
        return (ch(24) shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /**
     * The color [t] (0 to 1) of the way from [from] to [to] as HWUI draws a two-color gradient with
     * stops at 0 and 1 (the engaged disk, the card gradient): its shader mixes the premultiplied
     * colors. Returned unpremultiplied, like every color here.
     */
    fun mixPremultiplied(from: Int, to: Int, t: Double): Int {
        val fa = ((from ushr 24) and 0xFF) / 255.0
        val ta = ((to ushr 24) and 0xFF) / 255.0
        val a = fa + (ta - fa) * t
        fun ch(shift: Int): Int {
            if (a <= 0.0) return 0
            val f = fa * ((from shr shift) and 0xFF)
            val g = ta * ((to shr shift) and 0xFF)
            return ((f + (g - f) * t) / a).roundToInt().coerceIn(0, 255)
        }
        return ((a * 255).roundToInt().coerceIn(0, 255) shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /** The points strictly between two stops the check measures at: `k / GRADIENT_STEPS` for k = 1 until GRADIENT_STEPS. */
    val BETWEEN_STOPS: List<Double> = (1 until GRADIENT_STEPS).map { it.toDouble() / GRADIENT_STEPS }

    /** [BETWEEN_STOPS] and the two stops: a whole gradient segment. */
    val WHOLE_SEGMENT: List<Double> = listOf(0.0) + BETWEEN_STOPS + 1.0
}

/**
 * The contrast check a theme pack must pass, on what the kiosk actually draws: every variant the pack
 * has, with every accent swatch. All backgrounds are composited onto the pack's canvas first, and the
 * dial is measured with [DialLook], the colors and alphas `LoadDialView` draws with. Every gradient
 * is measured at its stops and between them, mixed as Android 6 draws it, since a point between two
 * stops can read worse than both: the backdrop (center glow to canvas), the card gradient, and the
 * idle and engaged disks ([ThemeContrast.GRADIENT_STEPS]).
 *
 * - textPrimary and textMuted: 4.5:1 on the canvas (and its center glow), on a grid line there, the
 *   card gradient, surface solid, elevated pills (on the canvas, on a solid card and across the card
 *   gradient), the secondary bar and dialogs. The translucent cards, pills, bar and dialogs are
 *   measured over all of the backdrop's radial gradient: the plain canvas, the center glow and the
 *   gradient between them. The grid counts only for text drawn directly on a grid line on the
 *   backdrop: a see-through card, dialog or dial over a faint 1 px line isn't measured over it.
 * - The dial, at each idle disk color and between them: the weight number (textPrimary) and unit
 *   label, the WEIGHT OFF pill label on its pill, and the motor-status-unknown warning pill: 4.5:1.
 *   The disk is measured over what LoadDialView draws beneath it: the backdrop (all of its gradient)
 *   alone, with the idle accent spotlight of each accent swatch, and with that accent's spotlight and
 *   disk glow at full engagement (the start of their fade as weight goes off), the lowest ratio
 *   counting. The idle tick ring against the canvas, the center glow and the gradient between them:
 *   at least 90% of Classic's ratio there (it isn't text).
 * - The fixed warning / critical / success text on its own tint over every background textPrimary
 *   is checked on: 4.5:1. Award gold ink on a dialog (over all of the backdrop): 3:1 (large text).
 *
 * With each accent ("vs Classic" = at least the target, or 90% of Classic's ratio with the same
 * accent when Classic itself is below the target, so a pack is never much worse than Classic; a point
 * between two gradient stops is held to Classic's lowest ratio over that whole gradient):
 * - The weight number on the engaged disk (its accent-tinted center, its edge and between them) over
 *   the backdrop alone (the start of engagement, before the glow comes up; all of the backdrop's
 *   gradient): 4.5:1.
 * - On the engaged disk (center, edge and between them), over what LoadDialView draws beneath it:
 *   the backdrop alone and with the accent spotlight and disk glow at full engagement, the backdrop
 *   taken across its whole gradient (the dial sits between the canvas and the center glow), the
 *   lowest ratio counting: the weight number, the unit label, and the WEIGHT ON pill label at the low
 *   point of its pulse, when the pill's fill is most translucent and the disk under it shows through
 *   most: 4.5:1 vs Classic. The pill's colors are the accent's, but what shows through is the pack's.
 *   The label is also measured across the whole pulse (k/8 of the way from its low point to opaque),
 *   held to Classic's lowest ratio over the pulse: the opaque frame is the same with every pack (the
 *   accent and its text color), but a frame between can read worse than both ends.
 * - Accent ink (icons and accent text) on every background textPrimary is checked on: 3:1 vs Classic.
 * - Accent ink on a selected chip (the accent tint on a card: surface top, bottom, solid and the card
 *   gradient between top and bottom, over all of the backdrop): 4.5:1 vs Classic.
 */
object ThemePackValidator {
    /** A dark variant's canvas must be at most this light, a light variant's at least (mid grey). */
    const val CANVAS_LUMINANCE_SPLIT = 0.18

    internal const val CLASSIC_SHARE = 0.9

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
        bg.all().forEach { b ->
            need("textPrimary on ${b.name}", b.colors.minOf { textRatio(p.textPrimary, it) }, ThemeContrast.MIN_TEXT)
            need("textMuted on ${b.name}", b.colors.minOf { textRatio(p.textMuted, it) }, ThemeContrast.MIN_TEXT)
        }

        idleDiskChecks(p, spotlights, bg).forEach { (what, ratio) -> need(what, ratio, ThemeContrast.MIN_TEXT) }
        // The tick ring sits outside the spotlight's colored part, on the backdrop: both ends of it and
        // the gradient between them (a grid crosshair or line crossing a tick isn't counted).
        fun tickRing(q: SwonalPalette, backdrop: List<Int>) =
            backdrop.minOf { textRatio(ColorMath.withAlpha(q.textMuted, DialLook.IDLE_MAJOR_TICK_ALPHA), it) }
        val classicBg = Backgrounds(classic)
        bg.backdropParts().zip(classicBg.backdropParts()).forEach { (mine, theirs) ->
            need("idle tick ring on ${mine.name}", tickRing(p, mine.colors), tickRing(classic, theirs.span) * CLASSIC_SHARE)
        }

        bg.all().forEach { b ->
            fun onTint(text: Int, tint: Int) = b.colors.minOf { textRatio(text, ThemeContrast.composite(tint, it)) }
            need("warning text on ${b.name}", onTint(p.warningText, p.warningBg), ThemeContrast.MIN_TEXT)
            need("critical text on ${b.name}", onTint(p.criticalText, p.criticalBg), ThemeContrast.MIN_TEXT)
            need("success text on ${b.name}", onTint(p.successText, p.successBg), ThemeContrast.MIN_TEXT)
        }
        // A dialog sits over the backdrop wherever it opens: over all of its gradient.
        val gold = AwardColors.goldInk(p.isDark)
        need("award gold on a dialog", bg.backdrop.minOf { textRatio(gold, ThemeContrast.composite(p.bgDialog, it)) }, ThemeContrast.MIN_LARGE)
        return out
    }

    /**
     * The idle dial's text and pills at each idle disk stop and between them (LoadDialView draws the
     * disk as one gradient, mixed unpremultiplied, so a point between two stops can read worse than
     * both), each by its lowest ratio over what LoadDialView draws beneath the disk: the backdrop
     * (anywhere between the canvas and the center glow, a grid line or not) alone and with each of
     * [spotlights] (accentGlow colors) as the idle spotlight, and as the engaged spotlight and disk
     * glow at full strength, where their fade starts when weight goes off. A translucent disk shows
     * them through. All need [ThemeContrast.MIN_TEXT].
     */
    private fun idleDiskChecks(p: SwonalPalette, spotlights: List<Int>, bg: Backgrounds = Backgrounds(p)): List<Pair<String, Double>> {
        val unitLabel = ColorMath.withAlpha(p.textPrimary, DialLook.UNIT_LABEL_ALPHA)
        val weightOffFill = DialLook.pillFill(p, engaged = false, statusUnknown = false, pulseAlpha = 1f)
        val weightOffText = DialLook.pillText(p, engaged = false, statusUnknown = false)
        val unknownFill = DialLook.pillFill(p, engaged = false, statusUnknown = true, pulseAlpha = 1f)
        val unknownText = DialLook.pillText(p, engaged = false, statusUnknown = true)
        val spotlightAlpha = (DialLook.SPOTLIGHT_IDLE_ALPHA * 255f).toInt()
        // Settled, the idle spotlight; as weight goes off, the idle disk is drawn at once while the
        // engaged spotlight and disk glow fade out from full strength beneath it.
        val underIdleDisk = bg.backdrop.flatMap { backdrop ->
            listOf(backdrop) + spotlights.flatMap {
                listOf(ThemeContrast.composite(withPaintAlpha(it, spotlightAlpha), backdrop), engagedUnderDisk(it, backdrop))
            }
        }
        val (center, mid, edge) = DialLook.idleDiskColors(p).toList()
        fun between(from: Int, to: Int) = ThemeContrast.BETWEEN_STOPS.map { ThemeContrast.mixUnpremultiplied(from, to, it) }
        val disk = listOf(
            "center" to listOf(center),
            "between center and mid" to between(center, mid),
            "mid" to listOf(mid),
            "between mid and edge" to between(mid, edge),
            "edge" to listOf(edge)
        )
        return disk.flatMap { (name, colors) ->
            fun lowest(measure: (disk: Int) -> Double) =
                colors.minOf { color -> underIdleDisk.minOf { measure(ThemeContrast.composite(color, it)) } }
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
        // The engaged disk: the accent tint at its center blending into surface solid at its edge (a
        // two-stop gradient HWUI mixes premultiplied), at its stops and between them.
        fun engagedDisk(q: SwonalPalette): List<Bg> {
            val (center, edge) = DialLook.engagedDiskColors(q).toList()
            fun at(ts: List<Double>) = ts.map { ThemeContrast.mixPremultiplied(center, edge, it) }
            return listOf(
                Bg("center", listOf(center)),
                Bg("between center and edge", at(ThemeContrast.BETWEEN_STOPS), at(ThemeContrast.WHOLE_SEGMENT)),
                Bg("edge", listOf(edge))
            )
        }
        val disk = engagedDisk(p)
        val classicDisk = engagedDisk(classic)

        // The weight number on the bare engaged disk (before the glow comes up), anywhere on it, over
        // the backdrop's gradient (its ends and between): 4.5:1 whatever Classic does (Classic is far
        // above it).
        fun engagedWeight(q: SwonalPalette, qBg: Backgrounds, qDisk: List<Bg>) = qDisk.flatMap { it.colors }.minOf { color ->
            qBg.backdrop.minOf { textRatio(q.textPrimary, ThemeContrast.composite(color, it)) }
        }
        out += AccentCheck(
            "dial weight on the engaged disk",
            engagedWeight(p, bg, disk),
            engagedWeight(classic, classicBg, classicDisk),
            ThemeContrast.MIN_TEXT,
            vsClassic = false
        )

        // What sits on the engaged disk, measured at the disk's center and edge stops and between them
        // (a two-stop gradient HWUI mixes premultiplied) over what LoadDialView draws beneath the disk:
        // the backdrop alone (as engagement starts) and with the accent spotlight and disk glow at full
        // engagement. The backdrop under the dial lies anywhere between the canvas and the center glow,
        // so its whole gradient counts. The lowest ratio is the one checked.
        fun engagedUnders(q: SwonalPalette, qBg: Backgrounds) =
            qBg.backdrop.flatMap { backdrop -> listOf(backdrop, engagedUnderDisk(q.accentGlow, backdrop)) }
        val unders = engagedUnders(p, bg)
        val classicUnders = engagedUnders(classic, classicBg)
        fun onEngagedDisk(disk: List<Int>, unders: List<Int>, measure: (disk: Int) -> Double): Double =
            disk.minOf { color -> unders.minOf { under -> measure(ThemeContrast.composite(color, under)) } }
        fun weightOnDisk(q: SwonalPalette, disk: List<Int>, unders: List<Int>) =
            onEngagedDisk(disk, unders) { textRatio(q.textPrimary, it) }
        fun weightOnPillAt(pulseAlpha: Float, q: SwonalPalette, disk: List<Int>, unders: List<Int>) = onEngagedDisk(disk, unders) {
            val fill = DialLook.pillFill(q, engaged = true, statusUnknown = false, pulseAlpha = pulseAlpha)
            textRatio(DialLook.pillText(q, engaged = true, statusUnknown = false), ThemeContrast.composite(fill, it))
        }
        fun weightOnPill(q: SwonalPalette, disk: List<Int>, unders: List<Int>) =
            weightOnPillAt(DialLook.PILL_PULSE_MIN_ALPHA, q, disk, unders)
        // The whole pulse, its low point to opaque: the lowest frame counts, on both sides.
        fun weightOnPillPulse(q: SwonalPalette, disk: List<Int>, unders: List<Int>) =
            PULSE_ALPHAS.minOf { weightOnPillAt(it, q, disk, unders) }
        fun engagedUnitLabel(q: SwonalPalette, disk: List<Int>, unders: List<Int>) = onEngagedDisk(disk, unders) {
            textRatio(ColorMath.withAlpha(q.textPrimary, DialLook.UNIT_LABEL_ALPHA), it)
        }
        listOf(
            "dial weight on the engaged disk" to ::weightOnDisk,
            "WEIGHT ON pill label on the engaged disk" to ::weightOnPill,
            "WEIGHT ON pill label across its pulse on the engaged disk" to ::weightOnPillPulse,
            "dial unit label on the engaged disk" to ::engagedUnitLabel
        ).forEach { (what, measure) ->
            disk.zip(classicDisk).forEach { (mine, theirs) ->
                out += AccentCheck(
                    "$what ${mine.name}",
                    measure(p, mine.colors, unders),
                    measure(classic, theirs.span, classicUnders),
                    ThemeContrast.MIN_TEXT,
                    vsClassic = true
                )
            }
        }

        // Accent ink goes wherever text does: every background, over the canvas and the center glow.
        bg.all().zip(classicBg.all()).forEach { (mine, theirs) ->
            out += AccentCheck(
                "accent ink on ${mine.name}",
                mine.colors.minOf { textRatio(p.accentInk, it) },
                theirs.span.minOf { textRatio(classic.accentInk, it) },
                ThemeContrast.MIN_LARGE,
                vsClassic = true
            )
        }
        // A selected chip is the accent tint on a card, so on each card background.
        bg.cards().zip(classicBg.cards()).forEach { (mine, theirs) ->
            out += AccentCheck(
                if (mine.name == "surface solid") "accent ink on a selected chip" else "accent ink on a selected chip on ${mine.name}",
                mine.colors.minOf { textRatio(p.accentInk, ThemeContrast.composite(p.accentMuted, it)) },
                theirs.span.minOf { textRatio(classic.accentInk, ThemeContrast.composite(classic.accentMuted, it)) },
                ThemeContrast.MIN_TEXT,
                vsClassic = true
            )
        }
        return out
    }

    /**
     * What shows under the dial's disk at full engagement, as LoadDialView draws it: the [backdrop]
     * (opaque), then the spotlight and the disk glow (both [accentGlow], solid there) at their paint
     * alphas.
     */
    private fun engagedUnderDisk(accentGlow: Int, backdrop: Int): Int {
        val spotlightAlpha = ((DialLook.SPOTLIGHT_IDLE_ALPHA + DialLook.SPOTLIGHT_ENGAGED_GAIN).coerceIn(0f, 1f) * 255f).toInt()
        val glowAlpha = DialLook.DISK_GLOW_MAX_ALPHA.toInt()
        val spotlight = ThemeContrast.composite(withPaintAlpha(accentGlow, spotlightAlpha), backdrop)
        return ThemeContrast.composite(withPaintAlpha(accentGlow, glowAlpha), spotlight)
    }

    /**
     * The WEIGHT ON pill's fill alphas the check measures: its pulse from [DialLook.PILL_PULSE_MIN_ALPHA]
     * to opaque, at k / [ThemeContrast.GRADIENT_STEPS] of the way. Internal for the test that pins them.
     */
    internal val PULSE_ALPHAS: List<Float> = ThemeContrast.WHOLE_SEGMENT.map {
        (DialLook.PILL_PULSE_MIN_ALPHA + (1f - DialLook.PILL_PULSE_MIN_ALPHA) * it.toFloat())
    }

    /** [color] drawn by a paint at [paintAlpha] (0 to 255): the two alphas multiply. */
    private fun withPaintAlpha(color: Int, paintAlpha: Int): Int {
        val a = (((color ushr 24) and 0xFF) * paintAlpha / 255.0).roundToInt().coerceIn(0, 255)
        return (a shl 24) or (color and 0x00FFFFFF)
    }

    /**
     * Per mode (dark = true), each accent check's lowest ratio over the swatches, with Classic (for a
     * point between gradient stops, over Classic's whole gradient, as [Bg.span] says).
     */
    private val swatchLows: Map<Boolean, Map<String, Double>> by lazy {
        listOf(true, false).associateWith { isDark ->
            SwonalThemeTokens.ACCENT_SWATCHES
                .flatMap { s ->
                    val q = SwonalThemeTokens.resolveVariant(isDark, s.hex, ThemePacks.CLASSIC)
                    accentChecks(q, q)
                }
                .groupBy { it.what }
                .mapValues { (_, checks) -> checks.minOf { it.classicRatio } }
        }
    }

    /**
     * One background (or disk position) by [name]: the [colors] its check measures, the lowest ratio
     * counting, and the [span] of the gradient they lie in. A point between two gradient stops is
     * checked vs Classic against Classic's lowest ratio over its whole [span], ends included: between
     * the stops the check looks for a dip, not for a gradient that climbs more slowly than Classic's.
     */
    private class Bg(val name: String, val colors: List<Int>, val span: List<Int> = colors)

    /**
     * The palette's backgrounds as drawn, composited onto the (opaque) canvas. Two of them are
     * gradients, measured at their ends and between them as Android 6 draws them: the backdrop, a
     * radial gradient from the canvas center glow to the canvas (Skia, unpremultiplied), and a card, a
     * gradient from surface top to surface bottom (HWUI, premultiplied). The backdrop also has the
     * pack's grid drawn over all of it (crosshairs in the dark variant, lines in the light one), so text
     * drawn directly on the backdrop is also measured on a grid line. Everything see-through over the
     * backdrop (cards, pills, the secondary bar, dialogs and the dial) is measured over its gradient
     * alone: the grid is a faint 1 px line, and counting it under them would fail reasonable see-through
     * cards (a line of Classic's own grid takes a 20% white card's textMuted from 4.51 to 3.88:1).
     */
    private class Backgrounds(private val p: SwonalPalette) {
        private val canvas = p.bgCanvas
        private val canvasCenter = ThemeContrast.composite(p.bgCanvasCenter, canvas)

        private fun backdropAt(ts: List<Double>) =
            ts.map { ThemeContrast.composite(ThemeContrast.mixUnpremultiplied(p.bgCanvasCenter, canvas, it), canvas) }

        /** [colors] with a grid line drawn over each (AtmosphericBackdropView, opaque underneath). */
        private fun gridOver(colors: List<Int>) = colors.map { ThemeContrast.composite(p.gridLineColor, it) }

        /** The backdrop strictly between the center glow and the canvas. */
        private val canvasBetween = backdropAt(ThemeContrast.BETWEEN_STOPS)

        /**
         * The backdrop's gradient, from the center glow to the canvas: what the dial and dialogs are
         * measured over (not the grid; see [Backgrounds]).
         */
        val backdrop: List<Int> = listOf(canvasCenter) + canvasBetween + canvas

        /** The cards, pills, bar and dialogs drawn over [under] (part of the backdrop), named with [where]. */
        private class Over(private val p: SwonalPalette, under: Bg, where: String) {
            private fun on(color: Int, base: Bg, name: String) = Bg(
                name,
                base.colors.map { ThemeContrast.composite(color, it) },
                base.span.map { ThemeContrast.composite(color, it) }
            )
            private fun card(ts: List<Double>, unders: List<Int>) = unders.flatMap { u ->
                ts.map { ThemeContrast.composite(ThemeContrast.mixPremultiplied(p.bgSurfaceTop, p.bgSurfaceBottom, it), u) }
            }
            private val top = on(p.bgSurfaceTop, under, "surface top$where")
            private val bottom = on(p.bgSurfaceBottom, under, "surface bottom$where")
            private val solid = on(p.bgSurfaceSolid, under, "surface solid$where")
            private val cardBetween = Bg(
                "surface between top and bottom$where",
                card(ThemeContrast.BETWEEN_STOPS, under.colors),
                card(ThemeContrast.WHOLE_SEGMENT, under.span)
            )

            /** The card backgrounds: top, bottom and solid, then the card gradient between top and bottom. */
            val cards = listOf(top, bottom, solid, cardBetween)

            /** The same, solid first (the plain card, named first in the check's list). */
            val cardsSolidFirst = listOf(solid, top, bottom, cardBetween)

            val all = listOf(
                top,
                bottom,
                solid,
                on(p.bgElevated, under, "elevated$where"),
                on(p.bgElevated, solid, "elevated on a card$where"),
                on(p.bgElevated, top, "elevated on a card top$where"),
                on(p.bgElevated, bottom, "elevated on a card bottom$where"),
                on(p.bgSecondaryBar, under, "secondary bar$where"),
                on(p.bgDialog, under, "dialog$where"),
                cardBetween,
                on(p.bgElevated, cardBetween, "elevated on a card between top and bottom$where")
            )
        }

        private val parts = listOf(
            Bg("canvas", listOf(canvas)),
            Bg("canvas center", listOf(canvasCenter)),
            Bg("canvas between center and edge", canvasBetween, backdrop)
        )
        /** Text drawn directly on a grid line on the backdrop (only there: see [Backgrounds]). */
        private val gridParts = listOf(
            Bg("grid line on canvas", gridOver(listOf(canvas))),
            Bg("grid line on canvas center", gridOver(listOf(canvasCenter))),
            Bg("grid line on canvas between center and edge", gridOver(canvasBetween), gridOver(backdrop))
        )
        private val overCanvas = Over(p, parts[0], "")
        private val overCenter = Over(p, parts[1], " over the canvas center")
        private val overBetween = Over(p, parts[2], " over the canvas between center and edge")

        /** The backdrop's gradient by name, without the grid: the canvas, the center glow, and between them. */
        fun backdropParts(): List<Bg> = parts

        /** The card backgrounds (a selected chip sits on one), by name, over all of the backdrop. */
        fun cards(): List<Bg> = overCanvas.cardsSolidFirst + overCenter.cards + overBetween.cards

        /** Every background text can sit on, by name. */
        fun all(): List<Bg> =
            listOf(parts[0], gridParts[0], parts[1], gridParts[1]) + overCanvas.all + overCenter.all +
                parts[2] + gridParts[2] + overBetween.all
    }

    private fun fmt(v: Double): String = String.format(java.util.Locale.US, "%.2f", v)
}
