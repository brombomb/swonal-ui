package com.swonal.kiosk.model

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.roundToInt

object Units {
    const val LB_TO_KG = 0.45359237
    const val KG_TO_LB = 1.0 / LB_TO_KG
    const val MIN_WEIGHT_LB = 5.0

    /**
     * The heaviest weight a logged set, template or remembered weight can hold. Not what the motor is asked for:
     * that is the machine's per-cable limit ([WeightLimits], [DEFAULT_MAX_PER_CABLE_LB] / [MAX_PER_CABLE_LB]), and a
     * heavier stored weight is lowered, with a message, when it loads.
     */
    const val MAX_WEIGHT_LB = 200.0

    /** A Tonal 1's limit per cable (stock: 5-100 lb): the kiosk's own until the daemon reports the machine's. */
    const val DEFAULT_MAX_PER_CABLE_LB = 100.0

    /** The most any Tonal is asked for per cable (a Tonal 2's 125 lb), whatever the daemon reports. */
    const val MAX_PER_CABLE_LB = 125.0
    const val CM_PER_INCH = 2.54
    const val MAX_CABLE_POSITION = 200.0

    /** The lowest modifier % [clampModifierPctForMode] sets for a mode with a modifier. */
    const val MIN_MODIFIER_PCT = 5

    /**
     * The highest modifier % the motor command applies for eccentric and smart_flex (alone or with an assist)
     * and the experimental modes.
     */
    const val MAX_MODIFIER_PCT = 60

    /** The highest modifier % the motor command applies for chains (alone or with an assist). */
    const val MAX_CHAINS_MODIFIER_PCT = 100

    fun isKg(unit: String): Boolean = unit.equals("KG", ignoreCase = true)

    fun lbToKg(weightLb: Double): Double = round((weightLb * LB_TO_KG) * 2.0) / 2.0

    fun lbToKgExact(weightLb: Double): Double = round((weightLb * LB_TO_KG) * 10.0) / 10.0

    fun formatDisplayWeight(weightLb: Double, unit: String, exact: Boolean = false): Double {
        return if (isKg(unit)) {
            if (exact) lbToKgExact(weightLb) else lbToKg(weightLb)
        } else {
            round(weightLb * 10.0) / 10.0
        }
    }

    fun formatDialWeightString(weightLb: Double, unit: String, exact: Boolean): String {
        val value = formatDisplayWeight(weightLb, unit, exact)
        return String.format(Locale.US, "%.1f", value).removeSuffix(".0")
    }

    fun formatCompactWeight(weightLb: Double, unit: String, exact: Boolean = false): String {
        val value = formatDisplayWeight(weightLb, unit, exact)
        return String.format(Locale.US, "%.1f", value).removeSuffix(".0")
    }

    fun formatExactWeight(weightLb: Double, unit: String): String {
        val value = formatDisplayWeight(weightLb, unit, exact = true)
        return String.format(Locale.US, "%.1f", value)
    }

    fun parseDisplayWeightToLb(
        displayValue: Double,
        unit: String,
        limits: WeightLimits = WeightLimits.DEFAULT
    ): Double {
        val rawLb = if (isKg(unit)) displayValue * KG_TO_LB else displayValue
        val halfRounded = round(rawLb * 2.0) / 2.0
        return limits.clamp(halfRounded)
    }

    /**
     * The canonical lb a routine builder step saves, from [displayWeight] (in [unit]) as the builder
     * shows it. [savedWeightLb] is the weight the step was saved with (null for a new step): while
     * the step still shows it as [formatDisplayWeight] did when the builder opened, it is kept as is,
     * so re-saving a routine never moves a weight nobody changed (0.5 kg display rounding would move
     * most lb weights by up to 0.5 lb). Otherwise [displayWeight] converts to lb on the dial's
     * 0.5 lb grid within 5-200 lb ([parseDisplayWeightToLb] with the default limits).
     */
    fun routineStepWeightLbToSave(displayWeight: Double, unit: String, savedWeightLb: Double?): Double =
        // Exact comparison: an unchanged step's [displayWeight] is this same formatDisplayWeight
        // result, and a typed one is on the 0.5 grid, which a Double holds exactly.
        if (savedWeightLb != null && formatDisplayWeight(savedWeightLb, unit) == displayWeight) {
            savedWeightLb
        } else {
            parseDisplayWeightToLb(displayWeight, unit)
        }

    fun stepWeightLb(
        currentLb: Double,
        deltaDisplay: Double,
        unit: String,
        limits: WeightLimits = WeightLimits.DEFAULT
    ): Double {
        val nextLb = if (isKg(unit)) {
            val currentKg = lbToKg(currentLb)
            round(((currentKg + deltaDisplay) * KG_TO_LB) * 2.0) / 2.0
        } else {
            round((currentLb + deltaDisplay) * 2.0) / 2.0
        }
        return limits.clamp(nextLb)
    }

    val EXPERIMENTAL_DYNAMIC_MODES: Set<String> = setOf(
        "bell_eccentric",
        "reverse_chains_eccentric",
        "chains_eccentric",
        "quadratic_eccentric",
        "perturbation",
        "reverse_chains",
        "eccentric_reduction"
    )

    /** The six standard modes (Tonal's own). */
    val BASE_DYNAMIC_MODES: List<String> = listOf("standard", "chains", "eccentric", "spotter", "burnout", "smart_flex")

    /**
     * Every mode a routine step saved here may hold: [BASE_DYNAMIC_MODES], [EXPERIMENTAL_DYNAMIC_MODES] and
     * the combined modes ([ModeCombos.COMPOSITE_MODES]). /api/state sends it as `routineModes`; the
     * Companion's routine builder offers an experimental mode only if it is listed. A step in an
     * experimental mode still loads only while experimental modes are turned on.
     */
    val ROUTINE_MODES: List<String> = BASE_DYNAMIC_MODES + EXPERIMENTAL_DYNAMIC_MODES + ModeCombos.COMPOSITE_MODES

    /** True for an experimental mode; a combined mode is never one. */
    fun isExperimentalMode(mode: String): Boolean =
        mode.lowercase(Locale.US) in EXPERIMENTAL_DYNAMIC_MODES

    /**
     * True when [mode] takes a modifier %. This and the modifier helpers below read a combined mode's
     * weight part ([ModeCombos.weightPart]): "chains+burnout" takes the modifier of chains, "spotter" none.
     */
    fun modeSupportsModifier(mode: String): Boolean {
        val norm = ModeCombos.weightPart(mode)
        return norm in setOf("eccentric", "chains", "smart_flex") || norm in EXPERIMENTAL_DYNAMIC_MODES
    }

    fun dynamicModeDefaultPct(mode: String): Int = when (ModeCombos.weightPart(mode)) {
        "eccentric", "chains", "smart_flex", in EXPERIMENTAL_DYNAMIC_MODES -> 25
        else -> 0
    }

    /**
     * The modifier % a routine item keeps when it is saved: its own, within 0-100, for every mode
     * that takes a modifier ([modeSupportsModifier], the same check the routine builder uses to
     * show the % button, so experimental modes included), else 0. The motor command applies the
     * mode's own cap ([effectiveModifierPct]).
     */
    fun routineItemModifierPct(mode: String, modifierPct: Int): Int =
        if (modeSupportsModifier(mode)) modifierPct.coerceIn(0, 100) else 0

    /**
     * Every modifier % the routine builder offers, lowest first: 5 to 60 in steps of 5, then
     * 70 to 100 in steps of 10 (only chains, alone or with an assist, goes past 60, see [maxModifierPctForMode]).
     */
    private val ROUTINE_MODIFIER_PCT_STEPS: List<Int> =
        (MIN_MODIFIER_PCT..MAX_MODIFIER_PCT step 5).toList() +
            ((MAX_MODIFIER_PCT + 10)..MAX_CHAINS_MODIFIER_PCT step 10).toList()

    /** The modifier % choices for [mode] in the routine builder: empty for modes without a modifier. */
    fun routineModifierPctSteps(mode: String): List<Int> {
        val maxPct = maxModifierPctForMode(mode)
        return ROUTINE_MODIFIER_PCT_STEPS.filter { it <= maxPct }
    }

    /**
     * The modifier % after one tap on the routine builder's % button: the next choice above
     * [currentPct] (a value between two choices goes to the one above it), wrapping to the lowest
     * choice from the highest (or from above it). 0 for modes without a modifier.
     */
    fun nextRoutineModifierPct(mode: String, currentPct: Int): Int {
        val steps = routineModifierPctSteps(mode)
        if (steps.isEmpty()) return 0
        return steps.firstOrNull { it > currentPct } ?: steps.first()
    }

    /**
     * The modifier % a routine item gets when the builder switches it to [nextMode]: 0 for modes
     * without a modifier; the mode's default ([dynamicModeDefaultPct]) when it had none; else its
     * own, within the new mode's range ([clampModifierPctForMode]): a chains step at 80% becomes
     * 60% in eccentric (what the motor command would apply anyway), and one below
     * [MIN_MODIFIER_PCT] goes up to it.
     */
    fun routineModifierPctForModeChange(nextMode: String, currentPct: Int): Int = when {
        !modeSupportsModifier(nextMode) -> 0
        currentPct <= 0 -> dynamicModeDefaultPct(nextMode)
        else -> clampModifierPctForMode(nextMode, currentPct)
    }

    /**
     * The highest modifier % the motor command applies for [mode]: [MAX_CHAINS_MODIFIER_PCT] for
     * chains (alone or with an assist), [MAX_MODIFIER_PCT] for the other modes with a modifier
     * (experimental modes, and eccentric or smart flex with an assist, included), else 0.
     */
    fun maxModifierPctForMode(mode: String): Int = when (ModeCombos.weightPart(mode)) {
        "eccentric", "smart_flex", in EXPERIMENTAL_DYNAMIC_MODES -> MAX_MODIFIER_PCT
        "chains" -> MAX_CHAINS_MODIFIER_PCT
        else -> 0
    }

    fun effectiveModifierPct(mode: String, modifierPct: Int): Int =
        modifierPct.coerceIn(0, maxModifierPctForMode(mode))

    fun clampModifierPctForMode(mode: String, pct: Int): Int {
        val maxPct = maxModifierPctForMode(mode)
        return if (maxPct < MIN_MODIFIER_PCT) 0 else pct.coerceIn(MIN_MODIFIER_PCT, maxPct)
    }

    fun calculateDynamicAddedWeightLb(baseWeightLb: Double, mode: String, modifierPct: Int): Double {
        val eff = effectiveModifierPct(mode, modifierPct)
        return if (eff <= 0) 0.0 else round((baseWeightLb * eff / 100.0) * 2.0) / 2.0
    }

    /**
     * The peak load, in lb, the motor builds for [weightLb] in [mode] at [modifierPct], as the daemon works it out
     * (`motor_bridge._profile_peak_lb`): the original weight rounded to one decimal place (half-to-even, matching
     * Python's `round(float, 1)`) before scaling to tenths, and the modifier added rounded half up. Finer than
     * [calculateDynamicAddedWeightLb]'s half pounds, which can call two loads equal whose peaks differ by 0.1 lb.
     */
    fun motorPeakLb(weightLb: Double, mode: String, modifierPct: Int): Double {
        if (!weightLb.isFinite()) return weightLb
        val roundedLb = BigDecimal(weightLb).setScale(1, RoundingMode.HALF_EVEN).toDouble()
        val baseTenths = round(roundedLb * 10.0)
        val eff = effectiveModifierPct(mode, modifierPct)
        val modifierTenths = if (eff <= 0) 0.0 else floor(baseTenths * eff / 100.0 + 0.5)
        return (baseTenths + modifierTenths) / 10.0
    }

    /**
     * Base weight to send for [profileMode]: the lifter's weight on the dial's half pounds, within [limits]. A mode that
     * adds load never lowers it (Tonal's own app keeps the base: DECISIONS section 14); its extra is trimmed instead,
     * so the peak stays within [limits]'s top ([capModifierPct]). [profileMode] and [modifierPct] no longer change the
     * result; they are kept so callers read as before.
     */
    @Suppress("UNUSED_PARAMETER")
    fun clampWeightForDynamicMode(
        weightLb: Double,
        profileMode: String,
        modifierPct: Int,
        limits: WeightLimits = WeightLimits.DEFAULT
    ): Double {
        // A fractional owner top (60.26 lb) is sent as its 0.1 lb step down (60.2): the daemon rounds a weight to 0.1 lb,
        // and 60.3 would peak over the top. Whole and one-decimal tops (60, 60.3, 100, 125) stay as they are.
        var gridTop = floor(limits.maxLb * 10.0 + 1e-6) / 10.0
        // The tolerance can't lift it over the max itself (an older daemon's 60.29999999): then the step below.
        if (gridTop > limits.maxLb) gridTop = (kotlin.math.round(gridTop * 10.0) - 1.0) / 10.0
        val top = max(gridTop, limits.minLb)
        // At or above the top: the top itself, so a base already capped (60.2) stays 60.2 when worked out again.
        if (weightLb >= top - 1e-9) return top
        return min(limits.clamp(round(weightLb * 2.0) / 2.0), top)
    }

    /**
     * The modifier % to send with [baseLb] in [mode]: its effective % ([effectiveModifierPct] of [modifierPct]), or
     * less, so the peak stays within [limits]'s top, as Tonal's own app scales a mode's extra down (`yl5.q`; DECISIONS
     * section 14). The largest whole % for which both the total the daemon checks (base x (1 + % / 100)) and the
     * peak the motor builds in its 0.1 lb steps ([motorPeakLb]) stay within the top; 0 when no extra fits (the base
     * is at the top). A mode with no modifier keeps its 0.
     */
    fun capModifierPct(baseLb: Double, mode: String, modifierPct: Int, limits: WeightLimits = WeightLimits.DEFAULT): Int {
        var pct = effectiveModifierPct(mode, modifierPct)
        if (!baseLb.isFinite()) return pct
        while (pct > 0 && (baseLb * (1.0 + pct / 100.0) > limits.maxLb || motorPeakLb(baseLb, mode, pct) > limits.maxLb)) {
            pct--
        }
        return pct
    }

    /**
     * How fast a cable moves, in inches per second. An older daemon sends no speed: its `velocity` is a stand-in of
     * about half of it, in tenths of an inch, so then this is an estimate (a little low at the peaks of recorded sets).
     */
    fun cableSpeedInS(cable: CableData, velocity: Double = cable.velocity): Double =
        cable.speedInS ?: (abs(velocity) * 0.2)

    fun convertVelocity(inPerSec: Double, unit: String): Double {
        return if (isKg(unit)) inPerSec * CM_PER_INCH else inPerSec
    }

    fun velocityUnitLabel(unit: String): String = if (isKg(unit)) "cm/s" else "in/s"

    fun formatVelocity(inPerSec: Double, unit: String): String {
        val converted = convertVelocity(inPerSec, unit)
        return String.format(Locale.US, "%.1f %s", converted, velocityUnitLabel(unit))
    }

    fun formatVelocityValue(inPerSec: Double, unit: String): String {
        val converted = convertVelocity(inPerSec, unit)
        return String.format(Locale.US, "%.1f", converted)
    }

    fun cableTravelPercent(position: Double): Float {
        return ((position / MAX_CABLE_POSITION) * 100.0).coerceIn(0.0, 100.0).toFloat()
    }

    /** Epley 1RM. A set with no completed reps proves nothing about strength, so it estimates 0. */
    fun estimateEpley1Rm(weightLb: Double, reps: Int): Double {
        if (reps < 1) return 0.0
        val raw = if (reps == 1) weightLb else weightLb * (1.0 + reps / 30.0)
        return round(raw * 10.0) / 10.0
    }

    /** Invalid native prescriptions must fail closed instead of running item-level defaults. */
    internal fun validProgramTargets(
        blocks: List<WorkoutBlock>, allowLegacyFixedPercent: Boolean = false
    ): Boolean = blocks.all { block ->
        block.items.all itemValid@{ item ->
            val targets = item.setTargets
            val native = targets != null || item.targetSeconds != null || item.programLoadPct != null
            if (!native) return@itemValid true
            item.sets in 1..100 && item.targetReps in 1..500 &&
                item.targetSeconds?.let { it in 1..3600 } != false &&
                (item.programLoadPct == null || item.autoWeight || allowLegacyFixedPercent) && validProgramLoad(item.programLoadPct) &&
                (targets == null || (targets.size == item.sets && targets.all { target ->
                    target.reps?.let { it in 1..500 } != false &&
                        target.seconds?.let { it in 1..3600 } != false &&
                        target.restSeconds?.let { it >= 0 } != false &&
                        (target.programLoadPct == null || item.autoWeight || allowLegacyFixedPercent) && validProgramLoad(target.programLoadPct)
                }))
        }
    }

    private fun validProgramLoad(pct: Double?) = pct == null || pct.isFinite() && pct in 1.0..100.0

    /**
     * The rest after the first side of a per-side set: the short "Switch sides" pause, never longer
     * than the set's own rest (0 = no timer). Same value in server-app's workoutHistory and the web's
     * utils/perSide (packages/catalog/fixtures/per-side-steps.json checks all three).
     */
    const val SWITCH_SIDES_REST_SECONDS = 10

    /** Whether each exercise (by id) is a one-side move, by its effective sides; unknown ids are not. */
    fun oneSideLookup(exercises: List<Exercise>): (String) -> Boolean {
        val oneSide = exercises.filter { it.sides == ExerciseFields.SIDES_ONE_SIDE }.mapTo(HashSet()) { it.id }
        return { id -> id in oneSide }
    }

    /**
     * Whether [item] is a program's prescription (its source set, load %, per-set targets or seconds say
     * so; only a program writes those). A program writes each side of a one-side move as its own set
     * (docs/PROGRAM_UPLOAD.md), so its sets run as written and never split by themselves.
     */
    fun isProgramPrescription(item: WorkoutBlockItem): Boolean =
        item.sourceSet != null || item.programLoadPct != null || item.setTargets != null || item.targetSeconds != null

    /** Whether [item]'s sets split into sides when it doesn't say: a [oneSideMove] outside a library program. */
    fun perSideByDefault(item: WorkoutBlockItem, oneSideMove: Boolean): Boolean =
        oneSideMove && !isProgramPrescription(item)

    /** Whether [item] runs each set as two steps: its own [WorkoutBlockItem.perSide], else [perSideByDefault]. */
    fun runsPerSide(item: WorkoutBlockItem, isOneSide: (String) -> Boolean): Boolean =
        item.perSide ?: perSideByDefault(item, isOneSide(item.exerciseId))

    /**
     * A routine's steps in the order they run: STRAIGHT_SET (and WARMUP) blocks item by item, SUPERSET
     * and CIRCUIT blocks round by round. Each set of a per-side item ([runsPerSide]) is two steps back
     * to back, side 1 then side 2, with the same target (that set's own reps, seconds, mode, load % and
     * note included); side 1 rests only [SWITCH_SIDES_REST_SECONDS] (or the set's rest, if shorter),
     * side 2 the set's rest. Must match server-app's `flattenPlanSteps` and the web's
     * `flattenTemplateBlocks` step for step: set logs store the step index, and history matches sets to
     * the plan with it.
     */
    fun flattenTemplateBlocks(
        blocks: List<WorkoutBlock>,
        isOneSide: (String) -> Boolean = { false }
    ): List<RoutineStep> {
        if (!validProgramTargets(blocks)) return emptyList()
        val result = mutableListOf<RoutineStep>()
        blocks.forEachIndexed { bIdx, block ->
            fun append(iIdx: Int, item: WorkoutBlockItem, s: Int) {
                val target = item.setTargets?.takeIf { it.size == item.sets }?.get(s - 1)
                val mode = target?.mode ?: item.mode
                val step = RoutineStep(
                    blockIndex = bIdx, blockType = block.blockType, itemIndex = iIdx,
                    exerciseId = item.exerciseId, setNumber = s, totalSetsInItem = item.sets,
                    targetSeconds = target?.seconds ?: item.targetSeconds.takeIf { target?.reps == null },
                    targetReps = target?.reps ?: if (target?.seconds != null) 1 else item.targetReps,
                    targetWeightLb = item.targetWeightLb, mode = mode,
                    modifierPct = target?.modifierPct ?: if (mode == item.mode) item.modifierPct else dynamicModeDefaultPct(mode),
                    restSeconds = target?.restSeconds ?: block.restSeconds,
                    accessory = item.accessory, autoWeight = item.autoWeight,
                    sourceSet = target?.sourceSet ?: item.sourceSet,
                    programLoadPct = target?.programLoadPct ?: item.programLoadPct,
                    note = target?.note ?: item.note
                )
                if (runsPerSide(item, isOneSide)) {
                    result += step.copy(side = 1, restSeconds = minOf(step.restSeconds, SWITCH_SIDES_REST_SECONDS))
                    result += step.copy(side = 2)
                } else {
                    result += step
                }
            }
            if (block.blockType == "SUPERSET" || block.blockType == "CIRCUIT") {
                for (s in 1..(block.items.maxOfOrNull { it.sets } ?: 0)) {
                    block.items.forEachIndexed { i, item -> if (s <= item.sets) append(i, item, s) }
                }
            } else {
                block.items.forEachIndexed { i, item -> for (s in 1..item.sets) append(i, item, s) }
            }
        }
        return result
    }

    fun formatCountdown(totalSeconds: Int): String {
        val safe = max(0, totalSeconds)
        val mins = safe / 60
        val secs = safe % 60
        return String.format(Locale.US, "%d:%02d", mins, secs)
    }

    fun formatDurationHuman(durationSec: Long): String {
        val safe = max(0L, durationSec)
        val hours = safe / 3600
        val mins = (safe % 3600) / 60
        val secs = safe % 60
        return when {
            hours > 0 -> "${hours}h ${mins}m"
            mins > 0 -> String.format(Locale.US, "%dm %02ds", mins, secs)
            else -> "${secs}s"
        }
    }
}

enum class SymmetryStatus { BALANCED, DRIFT, CRITICAL }

data class SymmetryMetrics(
    val positionDelta: Double = 0.0,
    val signedBalance: Double = 0.0,
    val leftLoadPct: Int = 50,
    val rightLoadPct: Int = 50,
    val status: SymmetryStatus = SymmetryStatus.BALANCED
) {
    val puckPercent: Float
        get() {
            // Apply ±8.0 deadzone and dampened scaling so normal bilateral reps feel smooth and stable
            val adjusted = when {
                abs(signedBalance) <= 8.0 -> 0.0
                signedBalance > 0 -> signedBalance - 8.0
                else -> signedBalance + 8.0
            }
            return (50.0 + adjusted * 0.35).coerceIn(6.0, 94.0).toFloat()
        }

    companion object {
        fun from(frame: TelemetryFrame, smoothedSigned: Double? = null): SymmetryMetrics {
            val rawSigned = frame.rightCable.position - frame.leftCable.position
            val signed = smoothedSigned ?: rawSigned
            val delta = abs(signed)
            val totalLoad = frame.leftCable.loadLb + frame.rightCable.loadLb
            val leftPct = if (totalLoad > 0.0) ((frame.leftCable.loadLb / totalLoad) * 100.0).roundToInt() else 50
            val rightPct = if (totalLoad > 0.0) 100 - leftPct else 50
            val status = when {
                delta > 80.0 -> SymmetryStatus.CRITICAL
                delta > 35.0 -> SymmetryStatus.DRIFT
                else -> SymmetryStatus.BALANCED
            }
            return SymmetryMetrics(
                positionDelta = delta,
                signedBalance = signed,
                leftLoadPct = leftPct,
                rightLoadPct = rightPct,
                status = status
            )
        }
    }
}

/**
 * The velocities come from the cables' `velocity`, which is no real speed: they are for the drop, the fatigue alert and
 * the gauge only. The speeds are the ones to show.
 */
data class VbtMetrics(
    val currentVelocity: Double = 0.0,
    val peakSetVelocity: Double = 0.0,
    val firstRepPeak: Double = 0.0,
    val lastRepPeak: Double = 0.0,
    val currentSpeedInS: Double = 0.0,
    val peakSetSpeedInS: Double = 0.0,
    val velocityDropPct: Double = 0.0,
    val fatigueAlert: Boolean = false,
    val symmetry: SymmetryMetrics = SymmetryMetrics()
) {
    val gaugeFillPercent: Float
        get() = if (currentVelocity >= 0.5) {
            min(100.0, (currentVelocity / max(peakSetVelocity, 60.0)) * 100.0).toFloat()
        } else {
            min(100.0, velocityDropPct * 2.0).toFloat()
        }
}

class VbtTracker {
    private var lastWeightEnabled = false
    private var lastRepCount = 0
    private var currentRepPeakVel = 0.0
    private var firstRepPeakVel = 0.0
    private var lastRepPeakVel = 0.0
    private var peakSetVelocity = 0.0
    private var velocityDropPct = 0.0
    private var fatigueAlert = false
    private var prevLeftPos: Double? = null
    private var prevRightPos: Double? = null
    private var prevSampleMs: Long = 0L
    private var smoothedVelocity = 0.0
    private var smoothedSignedBalance = 0.0
    private var peakSetSpeed = 0.0

    fun update(frame: TelemetryFrame): VbtMetrics {
        val nowMs = System.currentTimeMillis()
        var leftVel = abs(frame.leftCable.velocity)
        var rightVel = abs(frame.rightCable.velocity)

        // Fallback to position-derivative velocity when hardware cable_speed is 0 while cables move
        val pL = prevLeftPos
        val pR = prevRightPos
        if (pL != null && pR != null && prevSampleMs > 0L) {
            val dtSec = (nowMs - prevSampleMs) / 1000.0
            if (dtSec in 0.015..0.5) {
                val deltaL = abs(frame.leftCable.position - pL)
                val deltaR = abs(frame.rightCable.position - pR)
                val derivL = if (deltaL >= 0.6) (deltaL / dtSec) * 0.5 else 0.0
                val derivR = if (deltaR >= 0.6) (deltaR / dtSec) * 0.5 else 0.0
                if (leftVel < 0.1 && derivL >= 2.0) leftVel = derivL
                if (rightVel < 0.1 && derivR >= 2.0) rightVel = derivR
            }
        }
        prevLeftPos = frame.leftCable.position
        prevRightPos = frame.rightCable.position
        prevSampleMs = nowMs

        // Use active cable velocity (works for both bilateral and unilateral exercises)
        val rawVel = when {
            leftVel > 2.0 && rightVel > 2.0 -> (leftVel + rightVel) / 2.0
            else -> max(leftVel, rightVel)
        }.let { if (it < 2.5) 0.0 else it }

        smoothedVelocity = if (rawVel < 2.5) {
            smoothedVelocity * 0.65
        } else {
            0.18 * rawVel + 0.82 * smoothedVelocity
        }
        val avgVel = if (smoothedVelocity < 1.5) 0.0 else smoothedVelocity

        val leftSpeed = Units.cableSpeedInS(frame.leftCable, leftVel)
        val rightSpeed = Units.cableSpeedInS(frame.rightCable, rightVel)
        val speed = if (leftSpeed > MOVING_IN_S && rightSpeed > MOVING_IN_S) {
            (leftSpeed + rightSpeed) / 2.0
        } else {
            max(leftSpeed, rightSpeed)
        }

        // Smooth symmetry balance to prevent jitter
        val rawSigned = frame.rightCable.position - frame.leftCable.position
        smoothedSignedBalance = 0.25 * rawSigned + 0.75 * smoothedSignedBalance

        if (!frame.weightEnabled && lastWeightEnabled) {
            resetSet()
        } else if (!frame.weightEnabled && frame.repCount == 0) {
            resetSet()
        } else if (frame.weightEnabled) {
            // Reset VBT state if rep counter was explicitly cleared mid-engagement
            if (frame.repCount < lastRepCount) {
                resetSet()
            }
            if (rawVel > currentRepPeakVel) currentRepPeakVel = rawVel
            if (rawVel > peakSetVelocity) peakSetVelocity = rawVel
            if (speed > peakSetSpeed) peakSetSpeed = speed

            if (frame.repCount > lastRepCount) {
                val repPeak = max(currentRepPeakVel, rawVel)
                if (firstRepPeakVel == 0.0 && repPeak > 0.1) {
                    firstRepPeakVel = repPeak
                }
                lastRepPeakVel = repPeak
                currentRepPeakVel = 0.0
                velocityDropPct = if (firstRepPeakVel > 0.0) {
                    max(0.0, ((firstRepPeakVel - repPeak) / firstRepPeakVel) * 100.0)
                } else {
                    0.0
                }
                fatigueAlert = velocityDropPct >= 25.0 && frame.repCount >= 2
            }
        }
        lastWeightEnabled = frame.weightEnabled
        lastRepCount = frame.repCount
        return VbtMetrics(
            currentVelocity = avgVel,
            peakSetVelocity = peakSetVelocity,
            firstRepPeak = firstRepPeakVel,
            lastRepPeak = lastRepPeakVel,
            currentSpeedInS = speed,
            peakSetSpeedInS = peakSetSpeed,
            velocityDropPct = velocityDropPct,
            fatigueAlert = fatigueAlert,
            symmetry = SymmetryMetrics.from(frame, smoothedSignedBalance)
        )
    }

    fun resetSet() {
        currentRepPeakVel = 0.0
        firstRepPeakVel = 0.0
        lastRepPeakVel = 0.0
        peakSetVelocity = 0.0
        velocityDropPct = 0.0
        fatigueAlert = false
        smoothedVelocity = 0.0
        peakSetSpeed = 0.0
    }

    private companion object {
        /** A cable slower than this isn't part of the lift. */
        const val MOVING_IN_S = 0.5
    }
}

object ColorMath {
    fun parseHexColor(hex: String, fallback: Int = 0xFF00F0FF.toInt()): Int {
        val cleaned = hex.trim().removePrefix("#")
        return when (cleaned.length) {
            6 -> runCatching { (0xFF000000L or cleaned.toLong(16)).toInt() }.getOrDefault(fallback)
            8 -> runCatching { cleaned.toLong(16).toInt() }.getOrDefault(fallback)
            else -> fallback
        }
    }

    fun getContrastTextColor(bgColor: Int): Int {
        val r = ((bgColor shr 16) and 0xFF) / 255.0
        val g = ((bgColor shr 8) and 0xFF) / 255.0
        val b = (bgColor and 0xFF) / 255.0
        fun lin(s: Double) = if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        val lum = 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b)
        return if (lum > 0.42) 0xFF07090E.toInt() else 0xFFFFFFFF.toInt()
    }

    /** Light mode --accent-ink: color-mix(in srgb, accent 52%, #0f172a) */
    fun mixAccentInkLight(accentColor: Int): Int {
        val ar = (accentColor shr 16) and 0xFF
        val ag = (accentColor shr 8) and 0xFF
        val ab = accentColor and 0xFF
        val r = (0.52 * ar + 0.48 * 15).roundToInt().coerceIn(0, 255)
        val g = (0.52 * ag + 0.48 * 23).roundToInt().coerceIn(0, 255)
        val b = (0.52 * ab + 0.48 * 42).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    fun withAlpha(color: Int, alphaFraction: Float): Int {
        val a = (alphaFraction.coerceIn(0f, 1f) * 255f).roundToInt()
        return (a shl 24) or (color and 0x00FFFFFF)
    }

    fun toHexString(color: Int): String {
        return String.format(Locale.US, "#%06X", color and 0x00FFFFFF)
    }
}
