package com.swonal.kiosk.model

import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor

/**
 * The resistance range the kiosk lets you dial: the daemon's configured
 * `safety.minimum_resistance_lb` / `safety.maximum_resistance_lb` (reported on its `/health`),
 * so the dial, steppers, keypad and routine builder match what the daemon accepts on
 * `set_weight`. Without a reported range (an older daemon, or no daemon reachable) it is the
 * kiosk's own 5–200 lb.
 *
 * The daemon still enforces its range on its own; this only keeps the kiosk from offering
 * weights it would refuse.
 */
data class WeightLimits(
    val minLb: Double = Units.MIN_WEIGHT_LB,
    val maxLb: Double = Units.MAX_WEIGHT_LB
) {
    fun clamp(weightLb: Double): Double = weightLb.coerceIn(minLb, maxLb)

    /**
     * "5–60 LB" or "2.5–27 KG". The kg ends round inward to the dial's 0.5 kg steps, so the
     * label never shows a kg value the dial can't reach.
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
        return "${format(minDisplay(unit))}$separator${format(maxDisplay(unit))} $suffix"
    }

    /** Lowest weight in [unit]; kg rounds up to the next 0.5 kg so it stays inside the range. */
    fun minDisplay(unit: String): Double =
        if (Units.isKg(unit)) ceil(minLb * Units.LB_TO_KG * 2.0 - 1e-9) / 2.0 else minLb

    /** Highest weight in [unit]; kg rounds down to a 0.5 kg step so it stays inside the range. */
    fun maxDisplay(unit: String): Double =
        if (Units.isKg(unit)) floor(maxLb * Units.LB_TO_KG * 2.0 + 1e-9) / 2.0 else maxLb

    /**
     * The routine builder's weight button: up one step (5 lb / 2.5 kg), back to one step after
     * the top of the range.
     */
    fun nextRoutineWeightDisplay(currentDisplay: Double, unit: String): Double {
        val step = if (Units.isKg(unit)) 2.5 else 5.0
        return if (currentDisplay + step > maxDisplay(unit) + 1e-9) step else currentDisplay + step
    }

    private fun format(value: Double): String =
        String.format(Locale.US, "%.1f", value).removeSuffix(".0")

    companion object {
        val DEFAULT = WeightLimits()

        /**
         * Range from the daemon's `/health` fields. A missing or unusable end keeps the kiosk
         * default for that end; the result never goes outside 5–200 lb, and an empty range
         * (min not below max) falls back to the default entirely.
         */
        fun fromDaemon(minimumLb: Double?, maximumLb: Double?): WeightLimits {
            val lo = minimumLb?.takeIf { it.isFinite() && it > 0.0 }
                ?.coerceAtLeast(Units.MIN_WEIGHT_LB) ?: Units.MIN_WEIGHT_LB
            val hi = maximumLb?.takeIf { it.isFinite() && it > 0.0 }
                ?.coerceAtMost(Units.MAX_WEIGHT_LB) ?: Units.MAX_WEIGHT_LB
            return if (lo < hi) WeightLimits(lo, hi) else DEFAULT
        }

        fun fromDaemon(health: DaemonHealth): WeightLimits =
            fromDaemon(health.minimumResistanceLb, health.maximumResistanceLb)
    }
}
