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
     * What the lifter is told when a load they or the kiosk asked for ([askedLb]) goes out lighter ([sentLb], in
     * [mode] at [modifierPct]) because of this range: over the top per cable, or a mode whose extra load would take the
     * peak over it. Null when nothing was lowered (the dial's half pounds, or a weight raised to the minimum, aren't),
     * or the lowering doesn't show in [unit].
     */
    fun loweredLoadMessage(askedLb: Double, sentLb: Double, mode: String, modifierPct: Int, unit: String): String? {
        if (!askedLb.isFinite() || !sentLb.isFinite()) return null
        val askedOnDial = kotlin.math.round(askedLb * 2.0) / 2.0
        if (sentLb >= askedOnDial - 1e-9) return null
        val suffix = if (Units.isKg(unit)) "KG" else "LB"
        val top = "${Units.formatCompactWeight(maxLb, unit)} $suffix per cable"
        val sent = "${Units.formatCompactWeight(sentLb, unit)} $suffix"
        // Nothing the lifter could see changed (kg's half-kilo steps: 100.5 lb and 100 lb both read 45.5 KG).
        if (Units.formatCompactWeight(askedLb, unit) == Units.formatCompactWeight(sentLb, unit)) return null
        // What the range alone makes of it: lower still is the mode's extra load.
        val rangeOnly = Units.clampWeightForDynamicMode(askedLb, "standard", 0, this)
        val pct = Units.effectiveModifierPct(mode, modifierPct)
        return if (pct > 0 && sentLb < rangeOnly - 1e-9) {
            "${ModeCombos.label(mode)} adds $pct%, so the weight is $sent to keep the peak within $top."
        } else {
            "${Units.formatCompactWeight(askedLb, unit)} $suffix is over the $top limit. Set to $sent."
        }
    }

    private fun format(value: Double): String =
        String.format(Locale.US, "%.1f", value).removeSuffix(".0")

    companion object {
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
