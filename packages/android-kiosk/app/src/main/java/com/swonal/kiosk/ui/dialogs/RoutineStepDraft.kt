package com.swonal.kiosk.ui.dialogs

import com.swonal.kiosk.model.Accessories
import com.swonal.kiosk.model.AutoAdjust
import com.swonal.kiosk.model.BarWeight
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.WeightLimits
import com.swonal.kiosk.model.WorkoutBlockItem

/**
 * One step being edited in [RoutineBuilderDialog].
 *
 * Its weight is held as what the step saves: the per-arm lb ([targetWeightLb]), never as the number on screen. On a
 * Smart Bar move the builder shows twice it, the bar total ([BarWeight]), and whether a move is a bar move can change
 * while the builder is open: a custom move's attachment edited from the Companion, MCP or a sync refresh updates the
 * library under it. A shown number read back later under the other status would save a bar total per arm (twice the
 * load) or halve the step. So the number is worked out only where it is shown ([shownWeight]) or typed
 * ([applyWeightEntry], with the status the keypad showed it under); saving ([toBlockItem]) never reads the library.
 */
internal data class RoutineStepDraft(
    var exerciseId: String,
    var sets: Int = 3,
    var targetReps: Int = 10,
    /** Per arm, in canonical lb: what the step saves and the motor gets. */
    var targetWeightLb: Double = AutoAdjust.FIXED_DEFAULT_WEIGHT_LB,
    var mode: String = "standard",
    var modifierPct: Int = 0,
    /** HANDLES / BAR / ROPE, or null to follow the lifter's default (then the exercise's own). */
    var accessory: String? = null,
    var autoWeight: Boolean = false,
    /** A program's per-set prescription; when set, the builder shows it read-only and saves it as is. */
    val setTargets: List<com.swonal.kiosk.model.SetTarget>? = null,
    val note: String? = null,
    val sourceSet: String? = null,
    /** A program step's load as a % of the lifter's working weight (kept only on AUTO steps). */
    val programLoadPct: Double? = null,
    val targetSeconds: Int? = null,
    /** Each set as Side 1 + Side 2; null = follow the exercise (one-side moves: yes). See [WorkoutBlockItem.perSide]. */
    var perSide: Boolean? = null,
    /** A library program row's side, kept as saved. See [WorkoutBlockItem.programSide]. */
    var programSide: String? = null
) {
    /** What of a program's prescription this step has, for [Units.perSideByDefault]. */
    fun prescription(): WorkoutBlockItem = WorkoutBlockItem(
        exerciseId = exerciseId, setTargets = setTargets, sourceSet = sourceSet,
        // As saved: a load % goes when the lifter types a weight
        programLoadPct = programLoadPct.takeIf { autoWeight }, targetSeconds = targetSeconds
    )

    /** Whether the step's move is a Smart Bar move in [exercises] (the library now). */
    fun isBarMove(exercises: List<Exercise>): Boolean = BarWeight.isBarMove(exerciseId, exercises)

    /** The weight to show in [unit]: the bar total when [bar], else the per-arm weight. */
    fun shownWeight(unit: String, bar: Boolean): Double =
        Units.formatDisplayWeight(BarWeight.shownLb(targetWeightLb, bar), unit)

    /** The weight button's text: "AUTO", "45 LB", or "90 LB TOTAL" when [bar]. */
    fun weightLabel(unit: String, bar: Boolean): String =
        if (autoWeight) "AUTO"
        else "${RoutineStepKeypad.formatDisplay(shownWeight(unit, bar))} ${BarWeight.unitLabel(unit, bar)}"

    /**
     * Applies a weight keypad result: AUTO ([auto]), or [value] in [unit], typed while the keypad showed the step
     * as a bar total ([shownAsBar]) or not. False, and nothing changes, when the step's move is now ([barNow]) the
     * other kind: the number was typed for a different meaning (a total read per arm is twice the load).
     * A value equal to what was shown keeps the step's weight exactly, even off the 0.5 grid.
     */
    fun applyWeightEntry(
        value: Double,
        unit: String,
        auto: Boolean,
        shownAsBar: Boolean,
        barNow: Boolean,
        machine: WeightLimits = WeightLimits.MACHINE_DEFAULT
    ): Boolean {
        if (auto) {
            // AUTO keeps the step's weight; nothing typed is read.
            autoWeight = true
            return true
        }
        if (shownAsBar != barNow) return false
        autoWeight = false
        // A bar step is held to the machine's bar total ([machine], the motor's range).
        targetWeightLb = BarWeight.routineStepPerArmFromEntry(value, unit, targetWeightLb, barNow, machine)
        return true
    }

    /** The step as saved, in canonical lb per arm. Reads nothing but the draft. */
    fun toBlockItem(): WorkoutBlockItem = WorkoutBlockItem(
        exerciseId = exerciseId,
        sets = setTargets?.size ?: sets.coerceIn(1, 20),
        setTargets = setTargets, note = note,
        targetReps = targetReps.coerceIn(1, 200),
        mode = mode,
        modifierPct = Units.routineItemModifierPct(mode, modifierPct),
        // AUTO items store 45 lb as the first-time weight for lifters with Auto-Adjust OFF (and for clients
        // that don't know the flag); a program step's % load stores the minimum instead.
        targetWeightLb = if (autoWeight) {
            if (programLoadPct != null) Units.MIN_WEIGHT_LB else AutoAdjust.FIXED_DEFAULT_WEIGHT_LB
        } else {
            targetWeightLb
        },
        accessory = Accessories.normalize(accessory),
        autoWeight = autoWeight,
        sourceSet = sourceSet,
        programLoadPct = programLoadPct.takeIf { autoWeight },
        targetSeconds = targetSeconds,
        perSide = perSide,
        programSide = programSide
    )

    companion object {
        /** A saved step as the builder opens it: its saved per-arm lb, and the % the motor command applies. */
        fun fromSaved(item: WorkoutBlockItem): RoutineStepDraft = RoutineStepDraft(
            exerciseId = item.exerciseId,
            sets = item.sets,
            targetReps = item.targetReps,
            targetWeightLb = item.targetWeightLb,
            mode = item.mode,
            // What the motor command applies: a % saved above the mode's cap by another client shows (and
            // saves) as the cap, not as a % never lifted.
            modifierPct = Units.effectiveModifierPct(item.mode, item.modifierPct),
            accessory = Accessories.normalize(item.accessory),
            autoWeight = item.autoWeight,
            setTargets = item.setTargets, note = item.note,
            sourceSet = item.sourceSet,
            programLoadPct = item.programLoadPct,
            targetSeconds = item.targetSeconds,
            perSide = item.perSide,
            programSide = item.programSide
        )
    }
}
