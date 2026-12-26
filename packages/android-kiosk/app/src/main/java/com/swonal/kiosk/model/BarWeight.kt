package com.swonal.kiosk.model

import kotlin.math.ceil
import kotlin.math.floor

/**
 * Smart Bar moves show the weight on the bar (both arms), like stock Tonal ("40 lbs total"), while the motor,
 * the database, sync and every API keep the weight each cable pulls (per arm, 20 there).
 *
 * The motor's weight field is per cable: set 20 and each arm pulls 20, so a bar clipped to both pulls 40. Stock
 * shows that 40 on bar moves and sends half of it; handles, rope and one-arm moves show the per-arm number, as
 * swonal always did. Only what a lifter sees and types changes here: shown = per arm x 2, and a typed or stepped
 * total is halved before it is stored or sent.
 *
 * A bar move is decided by the move, as stock does: its own accessory is the BAR and both sides pull together.
 * The attachment picked for a routine item, the lifter's default and the attachment buttons don't change it
 * (history doesn't record them, and one move keeps one meaning everywhere). Anything unknown is not a bar move:
 * per arm, what swonal shows today.
 *
 * Same rules as server-app's client `utils/barWeight.ts`.
 */
object BarWeight {
    /** Shown weight / per-arm weight on a bar move. */
    const val FACTOR = 2.0

    /**
     * The most a Smart Bar move may total on any Tonal, whatever range it is given: twice the most any model takes
     * per cable ([Units.MAX_PER_CABLE_LB], a Tonal 2's 125 lb), 250 lb. A ceiling only: the bar's range is twice the
     * per-cable range it is given ([WeightLimits.barPerArm]), the motor's range ([WeightLimits.fromDaemon]) follows
     * the model's own per-cable cap, and a stored bar weight is held to the machine's too ([storedPerArmLimits]), so a
     * bar move tops out at twice the machine's: 200 lb on a Tonal 1 (stock's 100 per arm, Kevin 12-18), 250 on a
     * Tonal 2.
     */
    const val MAX_TOTAL_LB = Units.MAX_PER_CABLE_LB * FACTOR

    /**
     * The per-arm range a stored Smart Bar weight (a routine step, a History edit) can hold: the stored range
     * ([WeightLimits.DEFAULT]) held to [machine]'s per-cable top, so a bar move saves at most the machine's bar
     * total: 200 lb on a Tonal 1, 250 on a Tonal 2 (Kevin 12-20). [machine] is the motor's range from the daemon
     * (`KioskUiState.weightLimits`); without the model's ([WeightLimits.MACHINE_DEFAULT]) a Tonal 1's 100 per
     * cable. Handle moves keep the stored range itself (200 per cable), lowered with a notice when they load.
     */
    fun storedPerArmLimits(machine: WeightLimits): WeightLimits =
        WeightLimits(WeightLimits.DEFAULT.minLb, minOf(WeightLimits.DEFAULT.maxLb, machine.maxLb)).barPerArm

    /** Word after the unit on a bar move: "40 lb total", "TARGET LB TOTAL". */
    const val TOTAL_WORD = "total"

    /** Float slack for the round-down: 9.0718474 kg x KG_TO_LB is 19.99999… lb and must count as 20. */
    private const val EPSILON = 1e-6

    /** True for fields naming the BAR with both sides together. Not the whole rule (it can't see the place): use [isBarMove]. */
    internal fun isBarWithSidesTogether(accessory: String?, sides: String?, unilateral: Boolean): Boolean =
        AccessoryCatalog.normalizeOrNull(accessory) == Accessories.BAR &&
            ExerciseFields.effectiveSides(sides, unilateral) == ExerciseFields.SIDES_TOGETHER

    /**
     * [isBarMove] for [exercise]; null (no move, or one not in the library) is not a bar move, nor is one done off the
     * Tonal ([OffTonal.isOffTonal]): its weight is the barbell's as picked up and logged, never one arm's.
     */
    fun isBarMove(exercise: Exercise?): Boolean =
        exercise != null && !OffTonal.isOffTonal(exercise) && isBarWithSidesTogether(exercise.accessory, exercise.sides, exercise.unilateral)

    /** [isBarMove] for the exercise with [exerciseId] in [exercises]; an unknown id is not a bar move. */
    fun isBarMove(exerciseId: String?, exercises: List<Exercise>): Boolean =
        exerciseId != null && isBarMove(exercises.firstOrNull { it.id == exerciseId })

    /**
     * The ids of the Smart Bar moves in [exercises]: what a screen showing stored weights compares to see that a move
     * became a bar move or stopped being one (another client edited its attachment or sides), so its weights read
     * differently now.
     */
    fun barMoveIds(exercises: List<Exercise>): Set<String> =
        exercises.asSequence().filter { isBarMove(it) }.map { it.id }.toSet()

    fun factor(bar: Boolean): Double = if (bar) FACTOR else 1.0

    /** The lb to show for [perArmLb]: the bar total on a bar move, else the per-arm weight itself. */
    fun shownLb(perArmLb: Double, bar: Boolean): Double = perArmLb * factor(bar)

    /**
     * The per-arm lb for a weight [value] the lifter typed in [unit]. Not a bar move: exactly
     * [Units.parseDisplayWeightToLb]. A bar move: the total in lb, rounded DOWN to a whole lb, halved (so the
     * per-arm weight is on the 0.5 lb grid and twice it never exceeds what was typed), within the bar's per-arm range
     * ([WeightLimits.barPerArm] of [limits], its ends on the 0.5 lb grid: [onGrid]). A total below twice the minimum
     * goes up to the minimum, as a per-arm value below it does; one above the bar's top comes down to it.
     */
    fun perArmFromShown(value: Double, unit: String, bar: Boolean, limits: WeightLimits = WeightLimits.DEFAULT): Double {
        if (!bar) return Units.parseDisplayWeightToLb(value, unit, limits)
        val totalLb = if (Units.isKg(unit)) value * Units.KG_TO_LB else value
        return onGrid(limits.barPerArm).clamp(floor(totalLb + EPSILON) / FACTOR)
    }

    /**
     * [range] with its ends moved inward onto the 0.5 lb per-arm grid, so a weight clamped to it stays on the grid: a
     * machine's per-cable top is on the motor's 0.1 lb grid (60.3), and a bar entry clamped to it would store 60.3.
     * [range] itself when its ends are on the grid already, or when no grid point lies inside it.
     */
    internal fun onGrid(range: WeightLimits): WeightLimits {
        val lo = ceil(range.minLb * 2.0 - EPSILON) / 2.0
        val hi = floor(range.maxLb * 2.0 + EPSILON) / 2.0
        return if (lo > hi || (lo == range.minLb && hi == range.maxLb)) range else WeightLimits(lo, hi)
    }

    /**
     * The per-arm lb after one stepper tap of [deltaDisplay] (in [unit]) from [currentPerArmLb]. Not a bar
     * move: exactly [Units.stepWeightLb]. A bar move: the step moves the total as it is shown (kg rounded like
     * the dial), converted by [perArmFromShown]; a step up that the round-down would leave in place moves up
     * 0.5 lb per arm, so a tap always moves the way it points (until a range end), within the bar range on the 0.5
     * lb grid ([onGrid]). A weight above that grid's top (60.3 under a 60.3 machine top) comes down to it (60) on any
     * tap, as one above the bar's top does.
     */
    fun stepPerArm(
        currentPerArmLb: Double,
        deltaDisplay: Double,
        unit: String,
        bar: Boolean,
        limits: WeightLimits = WeightLimits.DEFAULT
    ): Double {
        if (!bar) return Units.stepWeightLb(currentPerArmLb, deltaDisplay, unit, limits)
        val shownTotal = Units.formatDisplayWeight(shownLb(currentPerArmLb, true), unit)
        var next = perArmFromShown(shownTotal + deltaDisplay, unit, true, limits)
        val range = onGrid(limits.barPerArm)
        if (deltaDisplay > 0 && next <= currentPerArmLb) next = range.clamp(floor(currentPerArmLb * 2.0) / 2.0 + 0.5)
        if (deltaDisplay < 0 && next >= currentPerArmLb) next = range.clamp(ceil(currentPerArmLb * 2.0) / 2.0 - 0.5)
        return next
    }

    /**
     * The per-arm lb a routine step takes from [value], a weight typed on its keypad in [unit] (the bar total when
     * [bar]). Not a bar move: exactly [Units.routineStepWeightLbToSave]. A bar move: [currentPerArmLb] (the step's
     * weight, null for none) while [value] is still the number it showed as, so an untouched weight is kept
     * exactly; else [perArmFromShown] within the stored bar range for [machine] ([storedPerArmLimits]: at most the
     * machine's bar total).
     */
    fun routineStepPerArmFromEntry(
        value: Double,
        unit: String,
        currentPerArmLb: Double?,
        bar: Boolean,
        machine: WeightLimits = WeightLimits.MACHINE_DEFAULT
    ): Double {
        if (!bar) return Units.routineStepWeightLbToSave(value, unit, currentPerArmLb)
        return if (currentPerArmLb != null && Units.formatDisplayWeight(shownLb(currentPerArmLb, true), unit) == value) {
            currentPerArmLb
        } else {
            perArmFromShown(value, unit, true, storedPerArmLimits(machine))
        }
    }

    /** The per-arm range a move takes: [WeightLimits.barPerArm] (held to half of [MAX_TOTAL_LB]) on a bar move. */
    fun perArmLimits(limits: WeightLimits, bar: Boolean): WeightLimits = if (bar) limits.barPerArm else limits

    /** The range to offer in shown numbers: twice the per-arm range on a bar move, held to [MAX_TOTAL_LB]. */
    fun shownLimits(limits: WeightLimits, bar: Boolean): WeightLimits = if (bar) limits.barTotal else limits

    /** "LB" / "KG", with " TOTAL" on a bar move (dial and keypad headings). */
    fun unitLabel(unit: String, bar: Boolean): String {
        val u = if (Units.isKg(unit)) "KG" else "LB"
        return if (bar) "$u TOTAL" else u
    }

    /** "lb" / "kg", with " total" on a bar move (running text: "80 lb total"). */
    fun unitWord(unit: String, bar: Boolean): String {
        val u = if (Units.isKg(unit)) "kg" else "lb"
        return if (bar) "$u $TOTAL_WORD" else u
    }

    /** [Units.formatCompactWeight] of the shown weight: "80" for 40 lb per arm on a bar move. */
    fun compact(perArmLb: Double, unit: String, bar: Boolean, exact: Boolean = false): String =
        Units.formatCompactWeight(shownLb(perArmLb, bar), unit, exact)
}
