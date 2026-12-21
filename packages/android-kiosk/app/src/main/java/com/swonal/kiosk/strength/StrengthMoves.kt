package com.swonal.kiosk.strength

import com.swonal.kiosk.db.history.ExerciseHistoryRules
import com.swonal.kiosk.db.history.HistoryRules
import com.swonal.kiosk.model.ExerciseFields

/**
 * A kind of movement: the region it trains, its baseline and whether it is a compound move.
 *
 * [baselineLb] is the estimated 1RM (dial lb, Tonal scale) of a typical intermediate lifter on Tonal; a
 * move scores [StrengthEngine.POINTS_AT_BASELINE] points at it. These are tunable estimates, not
 * Tonal's own values. `*_SINGLE` types are one-handle moves or single-leg hinges, with about half the
 * two-handle, two-leg baseline: a one-handle move takes the dial number at face value, and a single-leg
 * move loads both cables as usual but carries about half a two-leg lift. [HINGE_SINGLE] covers both the
 * one-handle deadlifts (suitcase, single-arm) and the single-leg RDLs. Alternating moves use their
 * two-handle type.
 * `GENERIC_*` types score custom exercises (and catalog moves edited into another region's group).
 */
enum class StrengthMoveType(val region: StrengthRegion, val baselineLb: Double, val compound: Boolean) {
    // Upper body
    HORIZONTAL_PRESS(StrengthRegion.UPPER, 120.0, true),
    HORIZONTAL_PRESS_SINGLE(StrengthRegion.UPPER, 60.0, true),
    CHEST_FLY(StrengthRegion.UPPER, 55.0, false),
    CHEST_FLY_SINGLE(StrengthRegion.UPPER, 28.0, false),
    VERTICAL_PULL(StrengthRegion.UPPER, 130.0, true),
    VERTICAL_PULL_SINGLE(StrengthRegion.UPPER, 65.0, true),
    ROW(StrengthRegion.UPPER, 120.0, true),
    ROW_SINGLE(StrengthRegion.UPPER, 60.0, true),
    STRAIGHT_ARM_PULL(StrengthRegion.UPPER, 55.0, false),
    STRAIGHT_ARM_PULL_SINGLE(StrengthRegion.UPPER, 28.0, false),
    OVERHEAD_PRESS(StrengthRegion.UPPER, 80.0, true),
    OVERHEAD_PRESS_SINGLE(StrengthRegion.UPPER, 40.0, true),
    SHOULDER_RAISE(StrengthRegion.UPPER, 30.0, false),
    SHOULDER_RAISE_SINGLE(StrengthRegion.UPPER, 15.0, false),
    UPRIGHT_ROW(StrengthRegion.UPPER, 65.0, true),
    SHRUG(StrengthRegion.UPPER, 140.0, false),
    CURL(StrengthRegion.UPPER, 65.0, false),
    CURL_SINGLE(StrengthRegion.UPPER, 33.0, false),
    TRICEPS(StrengthRegion.UPPER, 65.0, false),
    TRICEPS_SINGLE(StrengthRegion.UPPER, 33.0, false),
    KICKBACK(StrengthRegion.UPPER, 35.0, false),
    KICKBACK_SINGLE(StrengthRegion.UPPER, 18.0, false),
    GENERIC_CHEST(StrengthRegion.UPPER, 90.0, false),
    GENERIC_BACK(StrengthRegion.UPPER, 90.0, false),
    GENERIC_SHOULDERS(StrengthRegion.UPPER, 55.0, false),
    GENERIC_ARMS(StrengthRegion.UPPER, 65.0, false),

    // Lower body
    SQUAT(StrengthRegion.LOWER, 110.0, true),
    SQUAT_SINGLE(StrengthRegion.LOWER, 55.0, true),
    SPLIT_SQUAT(StrengthRegion.LOWER, 70.0, true),
    HINGE(StrengthRegion.LOWER, 140.0, true),
    HINGE_SINGLE(StrengthRegion.LOWER, 70.0, true),
    HIP_THRUST(StrengthRegion.LOWER, 140.0, true),
    PULL_THROUGH(StrengthRegion.LOWER, 100.0, true),
    SQUAT_PRESS(StrengthRegion.LOWER, 60.0, true),
    SQUAT_ROW(StrengthRegion.LOWER, 90.0, true),
    SQUAT_ROW_SINGLE(StrengthRegion.LOWER, 45.0, true),
    CALF_RAISE(StrengthRegion.LOWER, 140.0, false),
    ANKLE_STRAP(StrengthRegion.LOWER, 30.0, false),
    GENERIC_LEGS_SQUAT(StrengthRegion.LOWER, 90.0, false),
    GENERIC_LEGS_HINGE(StrengthRegion.LOWER, 120.0, false),

    // Core
    CORE_CHOP(StrengthRegion.CORE, 50.0, false),
    CORE_ANTI_ROTATION(StrengthRegion.CORE, 35.0, false),
    CORE_CRUNCH(StrengthRegion.CORE, 70.0, false),
    CORE_STABILITY(StrengthRegion.CORE, 30.0, false),
    GENERIC_CORE(StrengthRegion.CORE, 45.0, false)
}

/** How an exercise counts toward the Strength Score. */
sealed class StrengthClass {
    /** Counts in [group], scored against [type]'s baseline. */
    data class Scored(val group: StrengthGroup, val type: StrengthMoveType) : StrengthClass()

    /** Never counts, for [reason]. */
    data class NotScored(val reason: NotScoredReason) : StrengthClass()
}

/** Which group and movement type each exercise scores as. */
object StrengthMoves {

    /**
     * Classifies an exercise; the first matching rule wins:
     * 1. no exercise row → [NotScoredReason.UNKNOWN_EXERCISE];
     * 2. a bodyweight accessory (as History tells it) → [NotScoredReason.BODYWEIGHT];
     * 3. place `off-tonal` → [NotScoredReason.OFF_TONAL];
     * 4. tracked by time → [NotScoredReason.TIMED];
     * 5. a muscle group History shows as Other (custom text such as "Full Body", blank or none) →
     *    [NotScoredReason.OTHER_GROUP];
     * 6. otherwise scored in that group, as the catalog key's type when the key is known and its type
     *    is in the group's region, else as the group's generic type ([genericType]). A catalog move whose
     *    group was edited into another region therefore scores as that group's generic type.
     *
     * Place and tracking are compared trimmed and case-insensitively.
     */
    fun classify(ex: StrengthExercise?): StrengthClass {
        if (ex == null) return StrengthClass.NotScored(NotScoredReason.UNKNOWN_EXERCISE)
        if (ExerciseHistoryRules.isBodyweight(ex.accessory)) return StrengthClass.NotScored(NotScoredReason.BODYWEIGHT)
        if (ex.place.equalsTrimmedIgnoreCase(ExerciseFields.PLACE_OFF_TONAL)) return StrengthClass.NotScored(NotScoredReason.OFF_TONAL)
        if (ex.tracking.equalsTrimmedIgnoreCase(ExerciseFields.TRACKING_TIME)) return StrengthClass.NotScored(NotScoredReason.TIMED)
        val group = groupOf(HistoryRules.displayMuscleGroup(ex.muscleGroup))
            ?: return StrengthClass.NotScored(NotScoredReason.OTHER_GROUP)
        val keyType = ex.catalogKey?.let { TYPES[it] }?.takeIf { it.region == group.region }
        return StrengthClass.Scored(group, keyType ?: genericType(group))
    }

    /** The type a custom exercise in [group] scores as. */
    fun genericType(group: StrengthGroup): StrengthMoveType = when (group) {
        StrengthGroup.CHEST -> StrengthMoveType.GENERIC_CHEST
        StrengthGroup.BACK -> StrengthMoveType.GENERIC_BACK
        StrengthGroup.SHOULDERS -> StrengthMoveType.GENERIC_SHOULDERS
        StrengthGroup.ARMS -> StrengthMoveType.GENERIC_ARMS
        StrengthGroup.LEGS_SQUAT -> StrengthMoveType.GENERIC_LEGS_SQUAT
        StrengthGroup.LEGS_HINGE -> StrengthMoveType.GENERIC_LEGS_HINGE
        StrengthGroup.CORE -> StrengthMoveType.GENERIC_CORE
    }

    /** The group whose label is History's display group [displayGroup]; null for Other. */
    private fun groupOf(displayGroup: String): StrengthGroup? =
        StrengthGroup.values().firstOrNull { it.label == displayGroup }

    /** Whether [ex] alternates sides, so its logged reps count both sides (compared like place and tracking). */
    fun isAlternating(ex: StrengthExercise?): Boolean = ex?.sides.equalsTrimmedIgnoreCase(ExerciseFields.SIDES_ALTERNATING)

    private fun String?.equalsTrimmedIgnoreCase(value: String): Boolean = this?.trim().equals(value, ignoreCase = true)

    /**
     * Only rep-tracked cable exercises contribute to the strength score. A test pins this table to `packages/catalog/exercises.json`.
     */
    internal val TYPES: Map<String, StrengthMoveType> = mapOf(
        "bench-press" to StrengthMoveType.HORIZONTAL_PRESS,
        "incline-bench-press" to StrengthMoveType.HORIZONTAL_PRESS,
        "decline-bench-press" to StrengthMoveType.HORIZONTAL_PRESS,
        "cable-fly" to StrengthMoveType.CHEST_FLY,
        "incline-cable-fly" to StrengthMoveType.CHEST_FLY,
        "decline-cable-fly" to StrengthMoveType.CHEST_FLY,
        "single-arm-chest-press" to StrengthMoveType.HORIZONTAL_PRESS_SINGLE,
        "lat-pulldown" to StrengthMoveType.VERTICAL_PULL,
        "neutral-grip-lat-pulldown" to StrengthMoveType.VERTICAL_PULL,
        "seated-cable-row" to StrengthMoveType.ROW,
        "single-arm-low-row" to StrengthMoveType.ROW_SINGLE,
        "bent-over-barbell-row" to StrengthMoveType.ROW,
        "face-pull" to StrengthMoveType.STRAIGHT_ARM_PULL,
        "straight-arm-pulldown" to StrengthMoveType.STRAIGHT_ARM_PULL,
        "standing-reverse-fly" to StrengthMoveType.SHOULDER_RAISE,
        "single-arm-lat-pulldown" to StrengthMoveType.VERTICAL_PULL_SINGLE,
        "standing-overhead-press" to StrengthMoveType.OVERHEAD_PRESS,
        "seated-overhead-press" to StrengthMoveType.OVERHEAD_PRESS,
        "lateral-raise" to StrengthMoveType.SHOULDER_RAISE,
        "single-arm-cable-lateral-raise" to StrengthMoveType.SHOULDER_RAISE_SINGLE,
        "front-raise" to StrengthMoveType.SHOULDER_RAISE,
        "arnold-press" to StrengthMoveType.OVERHEAD_PRESS,
        "upright-row" to StrengthMoveType.UPRIGHT_ROW,
        "cable-shrug" to StrengthMoveType.SHRUG,
        "bicep-curl" to StrengthMoveType.CURL,
        "barbell-bicep-curl" to StrengthMoveType.CURL,
        "hammer-curl" to StrengthMoveType.CURL,
        "single-arm-concentration-curl" to StrengthMoveType.CURL_SINGLE,
        "overhead-bicep-curl" to StrengthMoveType.CURL,
        "tricep-extension" to StrengthMoveType.TRICEPS,
        "overhead-tricep-extension" to StrengthMoveType.TRICEPS,
        "single-arm-tricep-kickback" to StrengthMoveType.KICKBACK_SINGLE,
        "close-grip-bench-press" to StrengthMoveType.HORIZONTAL_PRESS,
        "goblet-squat" to StrengthMoveType.SQUAT,
        "barbell-front-squat" to StrengthMoveType.SQUAT,
        "resisted-split-squat" to StrengthMoveType.SPLIT_SQUAT,
        "bulgarian-split-squat" to StrengthMoveType.SPLIT_SQUAT,
        "alternating-reverse-lunge" to StrengthMoveType.SPLIT_SQUAT,
        "lateral-lunge" to StrengthMoveType.SPLIT_SQUAT,
        "standing-calf-raise" to StrengthMoveType.CALF_RAISE,
        "romanian-deadlift" to StrengthMoveType.HINGE,
        "sumo-deadlift" to StrengthMoveType.HINGE,
        "barbell-hip-thrust" to StrengthMoveType.HIP_THRUST,
        "single-leg-rdl" to StrengthMoveType.HINGE_SINGLE, // single-leg: about half a two-leg hinge
        "cable-pull-through" to StrengthMoveType.PULL_THROUGH,
        "pallof-press" to StrengthMoveType.CORE_ANTI_ROTATION,
        "standing-woodchopper" to StrengthMoveType.CORE_CHOP,
        "kneeling-cable-crunch" to StrengthMoveType.CORE_CRUNCH,
        "rotational-lift" to StrengthMoveType.CORE_CHOP,
        "tall-kneeling-single-arm-chest-press" to StrengthMoveType.HORIZONTAL_PRESS_SINGLE,
        "alternating-bench-press" to StrengthMoveType.HORIZONTAL_PRESS,
        "standing-decline-chest-press" to StrengthMoveType.HORIZONTAL_PRESS,
        "single-arm-decline-chest-fly" to StrengthMoveType.CHEST_FLY_SINGLE,
        "middle-chest-fly" to StrengthMoveType.CHEST_FLY,
        "bench-chest-fly" to StrengthMoveType.CHEST_FLY,
        "inline-chest-press" to StrengthMoveType.HORIZONTAL_PRESS_SINGLE,
        "isometric-split-squat-single-arm-chest-press" to StrengthMoveType.HORIZONTAL_PRESS_SINGLE,
        "standing-chest-press" to StrengthMoveType.HORIZONTAL_PRESS,
        "single-arm-bench-press" to StrengthMoveType.HORIZONTAL_PRESS_SINGLE,
        "wide-grip-barbell-bench-press" to StrengthMoveType.HORIZONTAL_PRESS,
        "single-arm-bent-over-row" to StrengthMoveType.ROW_SINGLE,
        "half-kneeling-single-arm-row" to StrengthMoveType.ROW_SINGLE,
        "bent-over-row" to StrengthMoveType.ROW,
        "rotational-row" to StrengthMoveType.ROW_SINGLE,
        "standing-single-arm-row" to StrengthMoveType.ROW_SINGLE,
        "half-kneeling-single-arm-pulldown" to StrengthMoveType.VERTICAL_PULL_SINGLE,
        "seated-alternating-row" to StrengthMoveType.ROW,
        "standing-alternating-push-pull" to StrengthMoveType.ROW,
        "tall-kneeling-single-arm-lat-pulldown" to StrengthMoveType.VERTICAL_PULL_SINGLE,
        "alternating-neutral-grip-lat-pulldown" to StrengthMoveType.VERTICAL_PULL,
        "crossover-pulldown" to StrengthMoveType.VERTICAL_PULL,
        "crossover-pulldown-with-triceps-extension" to StrengthMoveType.STRAIGHT_ARM_PULL,
        "barbell-chinup" to StrengthMoveType.VERTICAL_PULL,
        "neutral-single-arm-straight-arm-pulldown" to StrengthMoveType.STRAIGHT_ARM_PULL_SINGLE,
        "barbell-straight-arm-pulldown" to StrengthMoveType.STRAIGHT_ARM_PULL,
        "standing-incline-press" to StrengthMoveType.OVERHEAD_PRESS,
        "half-kneeling-single-arm-overhead-press" to StrengthMoveType.OVERHEAD_PRESS_SINGLE,
        "seated-single-arm-overhead-press" to StrengthMoveType.OVERHEAD_PRESS_SINGLE,
        "seated-alternating-overhead-press" to StrengthMoveType.OVERHEAD_PRESS,
        "half-kneeling-alternating-overhead-press" to StrengthMoveType.OVERHEAD_PRESS,
        "half-kneeling-overhead-press" to StrengthMoveType.OVERHEAD_PRESS,
        "y-pull" to StrengthMoveType.SHOULDER_RAISE,
        "barbell-pullover" to StrengthMoveType.STRAIGHT_ARM_PULL,
        "barbell-seated-overhead-press" to StrengthMoveType.OVERHEAD_PRESS,
        "skull-crusher" to StrengthMoveType.TRICEPS,
        "triceps-kickback" to StrengthMoveType.KICKBACK,
        "reverse-grip-triceps-extension" to StrengthMoveType.TRICEPS,
        "lying-biceps-curl" to StrengthMoveType.CURL,
        "seated-alternating-biceps-curl" to StrengthMoveType.CURL,
        "seated-biceps-curl" to StrengthMoveType.CURL,
        "alternating-biceps-curl" to StrengthMoveType.CURL,
        "lying-cable-curl" to StrengthMoveType.CURL,
        "reverse-grip-biceps-curl" to StrengthMoveType.CURL,
        "reverse-grip-barbell-biceps-curl" to StrengthMoveType.CURL,
        "single-arm-triceps-extension" to StrengthMoveType.TRICEPS_SINGLE,
        "barbell-skull-crusher" to StrengthMoveType.TRICEPS,
        "reverse-grip-barbell-triceps-extension" to StrengthMoveType.TRICEPS,
        "goblet-reverse-lunge" to StrengthMoveType.SPLIT_SQUAT,
        "neutral-grip-deadlift" to StrengthMoveType.HINGE,
        "goblet-curtsey-lunge" to StrengthMoveType.SPLIT_SQUAT,
        "suitcase-deadlift" to StrengthMoveType.HINGE_SINGLE,
        "single-arm-deadlift" to StrengthMoveType.HINGE_SINGLE,
        "offset-front-rack-squat" to StrengthMoveType.SQUAT_SINGLE,
        "goblet-split-squat" to StrengthMoveType.SPLIT_SQUAT,
        "reverse-lunge-with-single-arm-row" to StrengthMoveType.SQUAT_ROW_SINGLE,
        "front-rack-squat" to StrengthMoveType.SQUAT,
        "front-rack-reverse-lunge" to StrengthMoveType.SPLIT_SQUAT,
        "resisted-step-up" to StrengthMoveType.SPLIT_SQUAT,
        "handle-romanian-deadlift" to StrengthMoveType.HINGE,
        "suitcase-reverse-lunge" to StrengthMoveType.SPLIT_SQUAT,
        "resisted-alternating-lunge" to StrengthMoveType.SPLIT_SQUAT,
        "resisted-calf-raise" to StrengthMoveType.CALF_RAISE,
        "single-arm-squat-with-row" to StrengthMoveType.SQUAT_ROW_SINGLE,
        "squat-to-press" to StrengthMoveType.SQUAT_PRESS,
        "mini-sumo-squat" to StrengthMoveType.SQUAT,
        "bulgarian-split-squat-with-hip-internal-rotation" to StrengthMoveType.SPLIT_SQUAT,
        "alternating-goblet-reverse-lunge" to StrengthMoveType.SPLIT_SQUAT,
        "offset-split-squat-with-rotation" to StrengthMoveType.SPLIT_SQUAT,
        "goblet-squat-to-bench" to StrengthMoveType.SQUAT,
        "squat-to-bench" to StrengthMoveType.SQUAT,
        "barbell-deadlift" to StrengthMoveType.HINGE,
        "squat-with-row" to StrengthMoveType.SQUAT_ROW,
        "barbell-front-racked-split-squat" to StrengthMoveType.SPLIT_SQUAT,
        "barbell-lying-glute-bridge" to StrengthMoveType.HIP_THRUST,
        "barbell-single-leg-rdl" to StrengthMoveType.HINGE_SINGLE, // single-leg, though on the bar
        "barbell-front-racked-reverse-lunge" to StrengthMoveType.SPLIT_SQUAT,
        "barbell-squat-to-press" to StrengthMoveType.SQUAT_PRESS,
        "standing-hip-abduction" to StrengthMoveType.ANKLE_STRAP,
        "standing-straight-leg-glute-kickback" to StrengthMoveType.ANKLE_STRAP,
        "standing-diagonal-glute-kickback" to StrengthMoveType.ANKLE_STRAP,
        "quadruped-donkey-kick" to StrengthMoveType.ANKLE_STRAP,
        "standing-single-leg-hamstring-curl" to StrengthMoveType.ANKLE_STRAP,
        "half-kneeling-lift" to StrengthMoveType.CORE_CHOP,
        "half-kneeling-chop" to StrengthMoveType.CORE_CHOP,
        "bird-dog-with-row" to StrengthMoveType.CORE_STABILITY,
        "lateral-bridge-with-row" to StrengthMoveType.CORE_STABILITY,
        "straight-line-chop" to StrengthMoveType.CORE_CHOP,
        "pullover-crunch" to StrengthMoveType.CORE_CRUNCH,
        "isometric-split-squat-lift" to StrengthMoveType.CORE_CHOP,
        "half-kneeling-pallof-press" to StrengthMoveType.CORE_ANTI_ROTATION,
        "resisted-dead-bug" to StrengthMoveType.CORE_STABILITY,
        "resisted-star-reach" to StrengthMoveType.CORE_STABILITY,
        "single-arm-pullover-with-single-leg-hip-thrust" to StrengthMoveType.CORE_STABILITY,
        "rotational-chop" to StrengthMoveType.CORE_CHOP,
        "barbell-bench-press" to StrengthMoveType.HORIZONTAL_PRESS,
        "iso-split-squat-chop" to StrengthMoveType.CORE_CHOP,
        "single-leg-chop" to StrengthMoveType.CORE_CHOP,
        "middle-chop" to StrengthMoveType.CORE_CHOP,
        "half-turkish-get-up" to StrengthMoveType.CORE_STABILITY,
        "seated-cable-crunch" to StrengthMoveType.CORE_CRUNCH,
        "seated-oblique-cable-crunch" to StrengthMoveType.CORE_CRUNCH,
        "inline-lift" to StrengthMoveType.CORE_CHOP,
        "standing-lift" to StrengthMoveType.CORE_CHOP,
        "iso-split-squat-pallof-press" to StrengthMoveType.CORE_ANTI_ROTATION,
        "single-leg-pallof-press" to StrengthMoveType.CORE_ANTI_ROTATION,
        "tall-kneeling-pallof-press" to StrengthMoveType.CORE_ANTI_ROTATION,
        "seated-pallof-press" to StrengthMoveType.CORE_ANTI_ROTATION,
        "pillar-bridge-with-row" to StrengthMoveType.CORE_STABILITY,
        "resisted-dns-star" to StrengthMoveType.CORE_STABILITY,
        "single-arm-single-leg-rdl" to StrengthMoveType.HINGE_SINGLE,
        "kickstand-single-arm-rdl" to StrengthMoveType.HINGE_SINGLE,
        "kickstand-rdl" to StrengthMoveType.HINGE,
        "single-handle-rdl" to StrengthMoveType.HINGE_SINGLE,
        "barbell-sumo-squat-to-upright-row" to StrengthMoveType.SQUAT,
        "reverse-lunge-with-rotation" to StrengthMoveType.SPLIT_SQUAT,
        "resisted-deep-lunge" to StrengthMoveType.SPLIT_SQUAT,
        "reverse-lunge-to-single-arm-overhead-press" to StrengthMoveType.SQUAT_PRESS,
        "single-arm-squat-to-press" to StrengthMoveType.SQUAT_PRESS,
        "squat-to-alternating-rotational-press" to StrengthMoveType.SQUAT_PRESS,
        "suitcase-split-squat" to StrengthMoveType.SPLIT_SQUAT,
        "alternating-goblet-lateral-squat" to StrengthMoveType.SQUAT,
        "suitcase-bulgarian-split-squat" to StrengthMoveType.SPLIT_SQUAT,
        "barbell-back-squat" to StrengthMoveType.SQUAT,
        "floor-press" to StrengthMoveType.HORIZONTAL_PRESS,
        "single-leg-standing-chest-press" to StrengthMoveType.HORIZONTAL_PRESS_SINGLE,
        "single-arm-rotational-punch" to StrengthMoveType.CORE_STABILITY,
        "single-arm-incline-chest-fly" to StrengthMoveType.CHEST_FLY_SINGLE,
        "internal-shoulder-rotation" to StrengthMoveType.SHOULDER_RAISE_SINGLE,
        "external-shoulder-rotation" to StrengthMoveType.SHOULDER_RAISE_SINGLE,
        "barbell-front-raise" to StrengthMoveType.SHOULDER_RAISE,
        "barbell-lying-face-curl" to StrengthMoveType.CURL,
        "half-kneeling-vertical-push-pull" to StrengthMoveType.VERTICAL_PULL_SINGLE,
        "half-kneeling-single-arm-incline-press" to StrengthMoveType.HORIZONTAL_PRESS_SINGLE,
        "standing-barbell-overhead-press" to StrengthMoveType.OVERHEAD_PRESS,
        "seated-lat-pulldown" to StrengthMoveType.VERTICAL_PULL,
        "seated-single-arm-lat-pulldown" to StrengthMoveType.VERTICAL_PULL_SINGLE,
        "half-kneeling-single-arm-pulldown-ipsilateral" to StrengthMoveType.VERTICAL_PULL_SINGLE,
        "half-kneeling-single-arm-pulldown-contralateral" to StrengthMoveType.VERTICAL_PULL_SINGLE,
        "prone-bench-hamstring-curl" to StrengthMoveType.ANKLE_STRAP,
        "prone-bench-single-leg-hamstring-curl" to StrengthMoveType.ANKLE_STRAP,
        "standing-donkey-kick" to StrengthMoveType.ANKLE_STRAP,
        "standing-leg-extension" to StrengthMoveType.ANKLE_STRAP
    )
}
