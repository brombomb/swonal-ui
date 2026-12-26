package com.swonal.kiosk.model

import java.util.Locale

/**
 * A weight range, per cable. The kiosk's motor range ([KioskUiState.weightLimits], from [fromDaemon]) is the
 * daemon's `/health` `minimum_resistance_lb` / `maximum_resistance_lb` (its configured range, capped by the Tonal
 * model's own limit), so the dial, steppers, keypad and routine builder match what the daemon accepts on
 * `set_weight`. A mode's extra load counts toward [maxLb]. It is never above [Units.MAX_PER_CABLE_LB] (a Tonal 2's
 * 125 lb), and without the model's limit from the daemon (an older daemon, or none reachable) never above
 * [Units.DEFAULT_MAX_PER_CABLE_LB] (a Tonal 1's 100: [MACHINE_DEFAULT]). [DEFAULT] (5–200 lb) is what stored
 * weights (routines, templates, history) can hold, not what goes to the motor.
 *
 * The daemon still enforces its range on its own; this only keeps the kiosk from offering
 * weights it would refuse.
 */
data class WeightLimits(
    val minLb: Double = Units.MIN_WEIGHT_LB,
    val maxLb: Double = Units.MAX_WEIGHT_LB
) {
    fun clamp(weightLb: Double): Double = weightLb.coerceIn(minLb, maxLb)

    fun contains(weightLb: Double): Boolean = weightLb in minLb..maxLb

    /**
     * The error for a remote `set_weight` outside this range, or null when it's inside. Same
     * shape as server-app's `Invalid weight_lb: <value>` reply.
     */
    fun remoteWeightError(weightLb: Double): String? =
        if (contains(weightLb)) null
        else "Invalid weight_lb: ${format(weightLb)} (allowed ${buildRangeLabel("LB", "–")})"

    /**
     * "5–60 LB" or "2.5–27 KG", or "5 LB" for a one-value range. The kg ends are rounded like the
     * dial shows kg ([Units.lbToKg], nearest 0.5 kg), so the label and the dial agree at the ends.
     */
    fun rangeLabel(unit: String, separator: String = "–"): String {
        if (separator == "–") return if (Units.isKg(unit)) kgLabel else lbLabel
        return buildRangeLabel(unit, separator)
    }

    /**
     * The per-arm range on a Smart Bar move: this range, its top held to half of [BarWeight.MAX_TOTAL_LB] (125 lb per
     * arm, the most any Tonal takes per cable). The motor's range ([fromDaemon]) is already within the model's own
     * cap, so it is its own bar range: 100 lb per arm on a Tonal 1, 125 on a Tonal 2. A stored bar weight's range is
     * held to the machine's per-cable top first ([BarWeight.storedPerArmLimits]). A range whose bottom is above the cap (no real daemon reports one) keeps
     * nothing above it: its bottom comes down to it, and the daemon refuses what it won't take.
     */
    val barPerArm: WeightLimits by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val top = minOf(maxLb, BarWeight.MAX_TOTAL_LB / BarWeight.FACTOR)
        if (top == maxLb) this else WeightLimits(minOf(minLb, top), top)
    }

    /**
     * [barPerArm] as Smart Bar totals (twice each end, [BarWeight.shownLimits]): 10–200 lb on a Tonal 1, 10–250 on a
     * Tonal 2. Made once per
     * range, so its cached labels serve the dial's 30 Hz path too.
     */
    val barTotal: WeightLimits by lazy(LazyThreadSafetyMode.PUBLICATION) {
        WeightLimits(barPerArm.minLb * BarWeight.FACTOR, barPerArm.maxLb * BarWeight.FACTOR)
    }

    /** [rangeLabel] of [barTotal] plus " TOTAL": "10–200 LB TOTAL", made once per range and unit. */
    fun barTotalRangeLabel(unit: String): String = if (Units.isKg(unit)) barKgLabel else barLbLabel

    private val barLbLabel: String by lazy(LazyThreadSafetyMode.PUBLICATION) { barTotal.rangeLabel("LB") + " TOTAL" }
    private val barKgLabel: String by lazy(LazyThreadSafetyMode.PUBLICATION) { barTotal.rangeLabel("KG") + " TOTAL" }

    /**
     * [barTotalRangeLabel] for the dial's slot between the -1 and +1 buttons, on two lines: "10–200 LB" over "TOTAL".
     * The slot is a fixed width that fits about a dozen monospace characters on one line, so "10–120 LB TOTAL" there
     * read "10–120 LB TO…" on a Tonal. The range line alone is no wider than a per-arm label ("2.5–90.5 KG").
     */
    fun barTotalDialLabel(unit: String): String = if (Units.isKg(unit)) barKgDialLabel else barLbDialLabel

    private val barLbDialLabel: String by lazy(LazyThreadSafetyMode.PUBLICATION) { barTotal.rangeLabel("LB") + "\nTOTAL" }
    private val barKgDialLabel: String by lazy(LazyThreadSafetyMode.PUBLICATION) { barTotal.rangeLabel("KG") + "\nTOTAL" }

    // The dial shows the label on its 30 Hz telemetry path; format it once per range.
    private val lbLabel: String by lazy(LazyThreadSafetyMode.PUBLICATION) { buildRangeLabel("LB", "–") }
    private val kgLabel: String by lazy(LazyThreadSafetyMode.PUBLICATION) { buildRangeLabel("KG", "–") }

    private fun buildRangeLabel(unit: String, separator: String): String {
        val suffix = if (Units.isKg(unit)) "KG" else "LB"
        val lo = minDisplay(unit)
        val hi = maxDisplay(unit)
        return if (lo == hi) "${format(lo)} $suffix" else "${format(lo)}$separator${format(hi)} $suffix"
    }

    /** Lowest weight as the dial shows it in [unit] (kg: [Units.lbToKg]). */
    fun minDisplay(unit: String): Double = Units.formatDisplayWeight(minLb, unit)

    /** Highest weight as the dial shows it in [unit] (kg: [Units.lbToKg]). */
    fun maxDisplay(unit: String): Double = Units.formatDisplayWeight(maxLb, unit)

    /**
     * Whether [displayValue] (in [unit]) is at most [maxLb], compared in unrounded lb: under a 99 lb top the dial's
     * rounded 45 kg is really 99.2 lb, so it isn't. Same as the web client's quickWeightFits.
     */
    fun fitsMax(displayValue: Double, unit: String): Boolean = displayToLb(displayValue, unit) <= maxLb + EPSILON_LB

    /** Whether [displayValue] (in [unit]) is at least [minLb], compared as [fitsMax] compares. */
    fun fitsMin(displayValue: Double, unit: String): Boolean = displayToLb(displayValue, unit) >= minLb - EPSILON_LB

    private fun displayToLb(displayValue: Double, unit: String): Double =
        if (Units.isKg(unit)) displayValue * Units.KG_TO_LB else displayValue

    /**
     * What the lifter is told when a load they or the kiosk asked for ([askedLb] in [mode] at [askedPct]) goes out as
     * [sentLb] at [sentPct] because of this range, or null when nothing they could see changed. The base over the top
     * per cable: "185 LB is over the 100 LB per cable limit. Set to 100 LB." (not with [includeBase] false: the
     * dial's own steps stop at the range). The mode's extra trimmed so the peak fits ([Units.capModifierPct], Tonal's
     * own rule: the base is kept): "Eccentric trimmed to 25% to keep the peak within 100 LB per cable." Both, when
     * both happened. The dial's half pounds, a weight raised to the minimum, or a lowering that doesn't show in
     * [unit] (100.5 lb and 100 lb both read 45.5 KG) say nothing. On a Smart Bar move ([bar]) every number is the
     * bar total, as the dial shows it there ([BarWeight]): "240 LB total is over the 200 LB total limit. Set to 200
     * LB total."
     */
    fun loweredLoadMessage(
        askedLb: Double,
        sentLb: Double,
        mode: String,
        askedPct: Int,
        sentPct: Int,
        unit: String,
        includeBase: Boolean = true,
        bar: Boolean = false
    ): String? {
        val unitWord = (if (Units.isKg(unit)) "KG" else "LB") + if (bar) " ${BarWeight.TOTAL_WORD}" else ""
        // The number as the dial shows it: the bar total on a bar move.
        fun shown(lb: Double): String = Units.formatCompactWeight(BarWeight.shownLb(lb, bar), unit)
        val top = if (bar) "${shown(maxLb)} $unitWord" else "${shown(maxLb)} $unitWord per cable"
        val parts = mutableListOf<String>()
        if (includeBase && askedLb.isFinite() && sentLb.isFinite()) {
            val askedOnDial = kotlin.math.round(askedLb * 2.0) / 2.0
            // Only a weight over this top (a top that rose since a load was owed doesn't explain a lower one).
            if (sentLb < askedOnDial - 1e-9 && askedLb > maxLb + 1e-9 && shown(askedLb) != shown(sentLb)) {
                parts += "${shown(askedLb)} $unitWord is over the $top limit. Set to ${shown(sentLb)} $unitWord."
            }
        }
        val asked = Units.effectiveModifierPct(mode, askedPct)
        // Only a trim this range makes: one picked under another range (a send never goes heavier than its pick)
        // isn't explained by this top, so it isn't said against it.
        if (sentPct < asked && sentPct == Units.capModifierPct(sentLb, mode, askedPct, this)) {
            parts += "${ModeCombos.label(mode)} trimmed to $sentPct% to keep the peak within $top."
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }

    /**
     * The range that explains a load sized under [sizedUnderMaxLb]: this one, or that lower top when the range rose
     * since (an owed load still goes out as first sized, never heavier), so its notice names the top that lowered it.
     */
    fun explainingLowering(sizedUnderMaxLb: Double): WeightLimits =
        if (sizedUnderMaxLb < maxLb) copy(maxLb = sizedUnderMaxLb) else this

    private fun format(value: Double): String =
        String.format(Locale.US, "%.1f", value).removeSuffix(".0")

    companion object {
        /** Tolerance for comparing weights in lb, for the kg conversion's float noise. */
        private const val EPSILON_LB = 1e-9

        /**
         * What a stored or remote weight may hold (a routine, a template, a web client's `set_weight`): 5–200 lb.
         * Not what goes to the motor ([MACHINE_DEFAULT], [fromDaemon]): a heavier weight is lowered as it loads.
         */
        val DEFAULT = WeightLimits()

        /** The motor range before the daemon reports one: 5 lb to a Tonal 1's 100 lb per cable. */
        val MACHINE_DEFAULT = WeightLimits(Units.MIN_WEIGHT_LB, Units.DEFAULT_MAX_PER_CABLE_LB)

        /**
         * Range from the daemon's `/health` fields. A missing or unusable end keeps the kiosk
         * default for that end. The top never goes above the model's limit the daemon reports
         * ([modelMaxLb], itself never above [Units.MAX_PER_CABLE_LB]), or a Tonal 1's
         * [Units.DEFAULT_MAX_PER_CABLE_LB] when it reports none (a daemon older than per-model
         * limits, which still says 200). A one-value range (min == max, e.g. a first light-weight
         * motor test) is kept; an empty one (min above max) falls back to [MACHINE_DEFAULT] entirely.
         */
        fun fromDaemon(minimumLb: Double?, maximumLb: Double?, modelMaxLb: Double? = null): WeightLimits {
            val ceiling = modelMaxLb?.takeIf { it.isFinite() && it > 0.0 }
                ?.coerceAtMost(Units.MAX_PER_CABLE_LB) ?: Units.DEFAULT_MAX_PER_CABLE_LB
            val lo = minimumLb?.takeIf { it.isFinite() && it > 0.0 }
                ?.coerceAtLeast(Units.MIN_WEIGHT_LB) ?: Units.MIN_WEIGHT_LB
            val hi = maximumLb?.takeIf { it.isFinite() && it > 0.0 }
                ?.coerceAtMost(ceiling) ?: ceiling
            return if (lo <= hi) WeightLimits(lo, hi) else MACHINE_DEFAULT
        }

        fun fromDaemon(health: DaemonHealth): WeightLimits =
            fromDaemon(health.minimumResistanceLb, health.maximumResistanceLb, health.modelMaxPerCableLb)
    }
}
