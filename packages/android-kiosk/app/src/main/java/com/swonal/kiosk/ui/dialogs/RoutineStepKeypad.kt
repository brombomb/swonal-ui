package com.swonal.kiosk.ui.dialogs

import com.swonal.kiosk.model.RestTimerSettings
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.WeightLimits
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round

/**
 * The routine-builder value that [RoutineStepKeypadDialog] edits: a step's weight, sets or reps, or
 * [REST] and [SETUP], the rest and the setup time of a whole block (in seconds).
 */
enum class RoutineStepField { WEIGHT, SETS, REPS, REST, SETUP;
    /** Belongs to a block, not to a step in it. */
    val ofBlock: Boolean get() = this == REST || this == SETUP
}

/**
 * Rules and text for the routine builder's step keypad ([RoutineStepKeypadDialog]), which also edits
 * a block's rest: what a typed or picked number becomes, which quick choices can be picked, and the
 * title and range hint.
 */
object RoutineStepKeypad {
    /** The item index of a [RoutineStepField.REST] keypad, which belongs to its block, not to a step. */
    const val NO_ITEM_INDEX = -1

    /** Fewest sets a step can have. */
    const val MIN_SETS = 1

    /** Most sets a step can have: the server's `WorkoutItemSchema.sets` maximum and the builder's save clamp. */
    const val MAX_SETS = 100

    /** Fewest target reps a step can have. */
    const val MIN_REPS = 1

    /** Same limit as the routine API and the offline engine. */
    const val MAX_REPS = 500

    /** Quick choices for sets. */
    val SETS_PRESETS: List<Int> = listOf(1, 2, 3, 4, 5, 6, 8, 10)

    /** Quick choices for target reps. */
    val REPS_PRESETS: List<Int> = listOf(5, 6, 8, 10, 12, 15, 20, 25)

    /** The line under the AUTO choice. It is only offered while the lifter's Auto-Adjust Weights is on. */
    const val AUTO_EXPLANATION = "Adjusts after each set from your reps"

    /** The line on an AUTO step's weight keypad while the lifter's Auto-Adjust Weights is off (no AUTO choice). */
    const val AUTO_OFF_NOTE = "This step is AUTO. Type a weight to make it a fixed weight."

    /** Toast when AUTO is tapped on a fixed step after the lifter's Auto-Adjust Weights was turned off. */
    const val AUTO_UNAVAILABLE_MESSAGE = "Auto-Adjust is off for this lifter, so AUTO isn't available"

    /** Tolerance for comparing display weights. */
    private const val WEIGHT_EPSILON = 1e-9

    /** Weights go in 0.5 steps (0.5 kg, or 0.5 lb like the main keypad): two per kg or lb. */
    private const val WEIGHT_STEPS_PER_UNIT = 2.0

    /**
     * The count (or rest seconds) to save for [value] typed or picked on the [field] keypad: null
     * (the keypad stays open) when it isn't finite or is below the field's minimum; the maximum when
     * above it.
     * [field] must be [RoutineStepField.SETS], [RoutineStepField.REPS], [RoutineStepField.REST] or [RoutineStepField.SETUP]
     * (0 = no rest, up to [RestTimerSettings.MAX_SECONDS]).
     */
    fun chooseCount(field: RoutineStepField, value: Double): Int? {
        val range = countRange(field)
        if (!value.isFinite() || value < range.first) return null
        if (value > range.last) return range.last
        return value.toInt()
    }

    /**
     * The weight to save, in [unit], for [value] typed or picked on the weight keypad: null (the
     * keypad stays open) when it isn't finite or is 0 or less. It goes to the nearest 0.5 kg or 0.5 lb
     * (as the main keypad does in lb), so a weight already on that grid, like 99.5 lb, is kept as is.
     * Then it is kept inside [limits] as the dial shows them in [unit]; in kg those ends are the
     * dial's 0.5 kg values, which the motor command clamps to the daemon's lb range when sent.
     */
    fun chooseWeightDisplay(value: Double, unit: String, limits: WeightLimits): Double? {
        if (!value.isFinite() || value <= 0.0) return null
        val onGrid = round(value * WEIGHT_STEPS_PER_UNIT) / WEIGHT_STEPS_PER_UNIT
        return onGrid.coerceIn(limits.minDisplay(unit), limits.maxDisplay(unit))
    }

    /** Whether the quick weight [presetDisplay] (in [unit]) is inside both ends of [limits], compared in unrounded lb. */
    fun isWeightPresetEnabled(presetDisplay: Double, unit: String, limits: WeightLimits): Boolean =
        limits.fitsMin(presetDisplay, unit) && limits.fitsMax(presetDisplay, unit)

    /**
     * Whether tapping AUTO may make the step AUTO: always for a step that already is ([stepIsAuto]),
     * otherwise only while the active lifter's Auto-Adjust Weights is on now ([autoAdjustOn]).
     */
    fun mayChooseAuto(stepIsAuto: Boolean, autoAdjustOn: Boolean): Boolean = stepIsAuto || autoAdjustOn

    /**
     * Whether a keypad opened for drafts [keypadToken] belongs to the builder now showing drafts
     * [builderToken]. A recreated builder rebuilds its drafts under a new token, so a keypad restored
     * with it no longer matches.
     */
    fun isSameDraft(keypadToken: String?, builderToken: String?): Boolean =
        keypadToken != null && keypadToken == builderToken

    /**
     * Whether a keypad value for [field] may go into the builder's drafts: it was opened for them
     * ([isSameDraft]), and what it edits is still there. Rest: its block ([blockExists]). A step
     * value: the step ([stepExerciseId], null when it's gone) still holds the exercise the keypad
     * was opened for, and the drafts are in the value's unit.
     */
    fun fitsDrafts(
        field: RoutineStepField,
        keypadToken: String?,
        builderToken: String?,
        blockExists: Boolean,
        stepExerciseId: String?,
        resultExerciseId: String,
        resultUnit: String,
        draftUnit: String
    ): Boolean = isSameDraft(keypadToken, builderToken) && when (field) {
        RoutineStepField.REST, RoutineStepField.SETUP -> blockExists
        RoutineStepField.WEIGHT, RoutineStepField.SETS, RoutineStepField.REPS ->
            stepExerciseId != null && stepExerciseId == resultExerciseId && resultUnit == draftUnit
    }

    /** A quick rest choice's label: "Off" for 0 (no rest), else "30 s". */
    fun restPresetLabel(seconds: Int): String = if (seconds == 0) "Off" else "$seconds s"

    /** Whether the quick weight [presetDisplay] is the step's current weight (never while the step is AUTO). */
    fun isWeightPresetActive(presetDisplay: Double, currentDisplay: Double, auto: Boolean): Boolean =
        !auto && abs(presetDisplay - currentDisplay) < WEIGHT_EPSILON

    /**
     * Keypad title naming the exercise, e.g. "Bench Press: Target Weight (LB)", or for rest the block,
     * e.g. "Block 2: Rest" ([name] is then "Block 2").
     */
    fun title(field: RoutineStepField, name: String, unit: String): String = when (field) {
        RoutineStepField.WEIGHT -> "$name: Target Weight (${unit.uppercase(Locale.US)})"
        RoutineStepField.SETS -> "$name: Sets"
        RoutineStepField.REPS -> "$name: Target Reps"
        RoutineStepField.REST -> "$name: Rest"
        RoutineStepField.SETUP -> "$name: Setup Time"
    }

    /** Added to the weight hint: a weight outside the range is saved at its nearest end. */
    private const val WEIGHT_CLAMP_NOTE = "  •  other values use the nearest end"

    /**
     * The line under the number, which says what happens to a number outside the range (the keypad
     * shows no error for it). Weight: the main screen keypad's hint, then that note. Sets and reps:
     * the range, and what a larger number saves. Rest: the Default Rest keypad's hint.
     */
    fun rangeHint(field: RoutineStepField, unit: String, limits: WeightLimits): String = when (field) {
        RoutineStepField.WEIGHT -> "Valid range: " + limits.rangeLabel(unit, " – ") +
            (if (Units.isKg(unit)) " (0.5 KG steps)" else "") + WEIGHT_CLAMP_NOTE
        RoutineStepField.SETS -> "$MIN_SETS – $MAX_SETS sets  •  more is saved as $MAX_SETS"
        RoutineStepField.REPS -> "$MIN_REPS – $MAX_REPS reps  •  more is saved as $MAX_REPS"
        RoutineStepField.REST -> RestTimerSettings.RANGE_HINT
        RoutineStepField.SETUP -> "Before the first set  •  " + RestTimerSettings.RANGE_HINT
    }

    /** Toast when a step or rest button is tapped while weight is engaged (the keypad doesn't open then). */
    fun weightOnMessage(field: RoutineStepField): String = when (field) {
        RoutineStepField.WEIGHT -> "Turn weight off to change the weight"
        RoutineStepField.SETS -> "Turn weight off to change the sets"
        RoutineStepField.REPS -> "Turn weight off to change the reps"
        RoutineStepField.REST -> "Turn weight off to change the rest"
        RoutineStepField.SETUP -> "Turn weight off to change the setup time"
    }

    /** A display weight as the builder's weight button and the keypad show it: "137", "42.5". */
    fun formatDisplay(v: Double): String = String.format(Locale.US, "%.1f", v).removeSuffix(".0")

    private fun countRange(field: RoutineStepField): IntRange = when (field) {
        RoutineStepField.SETS -> MIN_SETS..MAX_SETS
        RoutineStepField.REPS -> MIN_REPS..MAX_REPS
        RoutineStepField.REST, RoutineStepField.SETUP -> 0..RestTimerSettings.MAX_SECONDS
        RoutineStepField.WEIGHT -> throw IllegalArgumentException("Weight is not a count")
    }
}
