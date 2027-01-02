package com.swonal.kiosk.model

import java.util.Locale
import kotlin.math.round

/** Weight / mode / accessory to load for an exercise. Null fields mean "leave as is". */
data class ExerciseSettings(
    val weightLb: Double?,
    val mode: String?,
    val modifierPct: Int?,
    val accessory: String?,
    /** True when the weight/mode come from the lifter's remembered settings (not catalog/routine defaults). */
    val remembered: Boolean = false,
    /** True when [accessory] is the lifter's remembered attachment rather than the catalog's. */
    val accessoryRemembered: Boolean = false
)

/** How a finished set changed the lifter's remembered weight (Auto-Adjust ON, AUTO routine steps only). */
sealed class WeightChange {
    data class Adjusted(val newWeightLb: Double, val pctChange: Int, val repDelta: Int) : WeightChange()
    data class AtMaximum(val weightLb: Double) : WeightChange()
    data class AtMinimum(val weightLb: Double) : WeightChange()
}

/** What to remember after a finished AUTO set, and how the weight changed (null = unchanged). */
data class SetOutcome(
    val pref: ExercisePref,
    val change: WeightChange?
)

/**
 * Imported steps use the lifter’s baseline regardless of Auto-Adjust. Only progression is optional.
 * Pure decision rules for remembered settings and Auto-Adjust Weights (no I/O, unit-testable).
 *
 * - A routine step's own prescription wins: its mode and modifier always load, and so does its weight
 *   unless it is an AUTO step and the lifter has Auto-Adjust ON. Only then is the lifter's remembered
 *   weight from their last AUTO set at the *same rep goal* used (adjusted by how that set went:
 *   [autoStepAfterSet]). Otherwise only its attachment can come from memory (the attachment row,
 *   [ExercisePref.SCOPE_ATTACHMENT]); Free Lift weights never carry into a routine.
 * - Free Lift restores what the lifter last did in Free Lift on that exercise. Free Lift and routine
 *   memories are kept apart, so a Free Lift weight never carries into a routine.
 * - A remembered attachment is never restored on an exercise whose catalog attachment is the BAR unless it
 *   is the BAR: the daemon only runs its bar-tilt cutout with the BAR attachment active.
 */
object ExerciseSettingsPolicy {

    /**
     * The attachment an exercise uses, most specific first: the routine item's own pick, then the lifter's
     * remembered attachment on this exercise ([remembered]: the one they last used on it, in Free Lift or a
     * routine), then their default ([userDefault]), then the exercise's catalog accessory. Bodyweight,
     * ankle-strap and pilates-loop movements keep their own accessory unless the item itself picks one. A remembered
     * attachment never replaces the BAR on a BAR exercise (the daemon only runs its bar-tilt cutout with the
     * BAR active) and falls through to the default; an explicit pick or default is honoured as chosen. A
     * blank, unknown or non-selectable remembered value falls through too.
     *
     * Kept apart from [Accessories.resolve] so its positional callers (exercise, item, default) keep their
     * meaning.
     */
    fun resolveAccessory(
        exerciseAccessory: String?,
        itemAccessory: String? = null,
        remembered: String? = null,
        userDefault: String? = null
    ): String {
        Accessories.normalize(itemAccessory)?.let { return it }
        val catalog = Accessories.resolve(exerciseAccessory)
        if (catalog == Accessories.BODYWEIGHT ||
            catalog == AccessoryCatalog.ANKLE_STRAPS ||
            catalog == AccessoryCatalog.PILATES_LOOPS
        ) return catalog
        val memory = Accessories.normalize(remembered)?.takeUnless { catalog == Accessories.BAR && it != Accessories.BAR }
        return memory ?: Accessories.resolve(exerciseAccessory, null, userDefault)
    }

    /** Key of the remembered-attachment map: one remembered attachment per lifter and exercise. */
    fun rememberedAccessoryKey(userId: String, exerciseId: String): String = userId + "|" + exerciseId

    /**
     * The attachment each lifter last used per exercise (see [rememberedAccessoryKey]) from saved settings: the
     * attachment memory ([ExercisePref.SCOPE_ATTACHMENT], written for every finished set, Free Lift or routine),
     * else, for settings saved before it existed, the Free Lift row's attachment. Routine rep-goal rows never
     * count (they hold AUTO weights, not a record of the attachment last used).
     */
    fun rememberedAccessories(prefs: List<ExercisePref>): Map<String, String> {
        val out = HashMap<String, String>()
        for (p in prefs) if (p.scope == ExercisePref.SCOPE_FREE_LIFT) out[rememberedAccessoryKey(p.userId, p.exerciseId)] = p.accessory
        for (p in prefs) if (p.scope == ExercisePref.SCOPE_ATTACHMENT) out[rememberedAccessoryKey(p.userId, p.exerciseId)] = p.accessory
        return out
    }

    /** The attachment memory row for a finished set (Free Lift or routine): only its accessory is read back. */
    fun attachmentAfterSet(userId: String, exerciseId: String, weightLb: Double, accessory: String): ExercisePref? {
        if (accessory.isBlank()) return null
        return ExercisePref(userId, exerciseId, weightLb = weightLb, accessory = accessory, scope = ExercisePref.SCOPE_ATTACHMENT)
    }

    /** Modes that add load on top of the weight (chains / eccentric / smart flex). */
    private val LOAD_MODES = setOf("chains", "eccentric", "smart_flex")

    /**
     * Free Lift: the remembered Free Lift settings, else the suggestion ([fallbackWeightLb]). On an exercise
     * the lifter has never done, a load-adding weight mode (chains / eccentric / smart flex) from the previous
     * exercise ([currentMode], its [ModeCombos.weightPart]) resets to standard with a 0% modifier so it doesn't
     * leak onto it, keeping any assist ("chains+burnout" becomes "burnout"); a mode with no load-adding weight
     * part, like Spotter, stays as it is. A routine row ([pref] in a routine scope) is never Free Lift memory.
     */
    fun forFreeLift(
        exercise: Exercise,
        pref: ExercisePref?,
        fallbackWeightLb: Double?,
        currentMode: String? = null
    ): ExerciseSettings {
        val freePref = pref?.takeIf { it.scope == ExercisePref.SCOPE_FREE_LIFT }
        if (freePref == null) {
            val resetFrom = currentMode?.takeIf { ModeCombos.weightPart(it) in LOAD_MODES }
            return ExerciseSettings(
                fallbackWeightLb,
                resetFrom?.let { ModeCombos.compose(ModeCombos.STANDARD, ModeCombos.assistPart(it)) },
                if (resetFrom != null) 0 else null,
                exercise.accessory,
                remembered = false
            )
        }
        val (accessory, accessoryRemembered) = accessoryFor(exercise, freePref.accessory)
        return ExerciseSettings(
            freePref.weightLb, freePref.mode, freePref.modifierPct, accessory,
            remembered = true,
            accessoryRemembered = accessoryRemembered
        )
    }

    /**
     * Attachment to load: the remembered one, except that a BAR exercise only ever restores the BAR
     * automatically. Anything else there is the lifter's pick each time, since with another attachment
     * active the daemon skips the bar-tilt safety cutout. Returns the attachment and whether it is the
     * remembered one.
     */
    fun accessoryFor(exercise: Exercise?, remembered: String?): Pair<String?, Boolean> {
        // Canonical values (AccessoryCatalog), so e.g. "ankle straps" is ANKLE_STRAPS: a normal non-BAR attachment
        val catalog = exercise?.accessory?.let(::canonicalAccessory)
        val rem = remembered?.let(::canonicalAccessory)
        return when {
            rem == null -> catalog to false
            catalog == null -> null to false
            catalog == "BAR" && rem != "BAR" -> catalog to false
            else -> rem to (rem != catalog)
        }
    }

    private fun canonicalAccessory(raw: String): String =
        AccessoryCatalog.normalizeOrNull(raw) ?: raw.uppercase(Locale.US)

    /**
     * The weight a routine step loads for a lifter: its own (typed) weight, except on an AUTO step for a
     * lifter with Auto-Adjust ON ([autoAdjustOn]). There it is their remembered weight at this rep goal
     * ([pref], the [ExercisePref.routineScope] row), else a first-time weight from their history on the
     * exercise ([prMaxWeightLb], [prOneRepMaxLb]; see [AutoAdjust.firstTimeWeightLb]). The step's mode and
     * modifier always load as typed. A Work-In partner gets the rotation weight instead (DECISIONS.md §7).
     */
    fun routineStepWeightLb(
        step: RoutineStep,
        pref: ExercisePref?,
        autoAdjustOn: Boolean,
        prMaxWeightLb: Double?,
        prOneRepMaxLb: Double? = null
    ): Double {
        // Imported programs recall weights even with progression disabled. Never use the
        // generic first-time AUTO weight for an exercise with no personal history.
        if (step.autoWeight && step.programLoadPct != null) {
            val pct = step.programLoadPct.takeIf { it.isFinite() && it in 1.0..100.0 } ?: return Units.MIN_WEIGHT_LB
            val saved = pref?.takeIf { it.exerciseId == step.exerciseId &&
                (it.scope == ExercisePref.routineScope(step.targetReps) || it.scope == ExercisePref.SCOPE_FREE_LIFT) }
                ?.weightLb?.takeIf { it.isFinite() && it > 0 }
            val base = saved ?: prMaxWeightLb?.takeIf { it.isFinite() && it > 0 }?.let {
                AutoAdjust.firstTimeWeightLb(Units.MIN_WEIGHT_LB, true, true, it, prOneRepMaxLb, step.targetReps)
            } ?: Units.MIN_WEIGHT_LB
            val scaled = if (pct == 100.0) base else kotlin.math.floor(base.coerceAtMost(Units.MAX_WEIGHT_LB) * pct / 100.0)
            return scaled.coerceIn(Units.MIN_WEIGHT_LB, Units.MAX_WEIGHT_LB)
        }
        val autoStep = step.autoWeight && autoAdjustOn
        val remembered = pref?.takeIf { autoStep && it.scope == ExercisePref.routineScope(step.targetReps) }
        if (remembered != null) return remembered.weightLb.coerceIn(Units.MIN_WEIGHT_LB, Units.MAX_WEIGHT_LB)
        return AutoAdjust.firstTimeWeightLb(
            step.targetWeightLb, step.autoWeight, autoAdjustOn, prMaxWeightLb, prOneRepMaxLb, step.targetReps
        )
    }

    /**
     * What to remember after a set on an AUTO routine step for a lifter with Auto-Adjust ON: the weight the
     * next AUTO set at this rep goal ([routineTargetReps]) loads, adjusted by how this set went against its
     * goal ([AutoAdjust.nextWeightLb], in the lifter's display [unit]).
     *
     * @param safetyCutout a safety cutout (e.g. bar tilt) ended the set: remember it, but don't treat it as a
     *   missed goal (the weight stays)
     * @param stepMode / [stepModifierPct] the step's own mode and modifier: the next AUTO set loads these (not
     *   what this set was lifted at), so the motor ceiling for the adjusted weight is theirs. Null: [mode] /
     *   [modifierPct].
     */
    fun autoStepAfterSet(
        userId: String,
        exerciseId: String,
        weightLb: Double,
        mode: String,
        modifierPct: Int,
        accessory: String,
        reps: Int,
        routineTargetReps: Int,
        unit: String,
        safetyCutout: Boolean = false,
        stepMode: String? = null,
        stepModifierPct: Int? = null,
        maxLb: Double = Units.MAX_WEIGHT_LB
    ): SetOutcome {
        var savedLb = weightLb
        var change: WeightChange? = null
        if (!safetyCutout) {
            val result = AutoAdjust.nextWeightLb(weightLb, reps, routineTargetReps, unit)
            if (result.adjusted) {
                // The base the next set sends: within the machine's per-cable top ([maxLb], the motor range when the
                // lift was saved), so "Next set" never names more than goes out. A mode's extra is trimmed at the send,
                // the base kept.
                val nextMode = stepMode ?: mode
                val nextPct = if (stepMode != null) stepModifierPct ?: 0 else modifierPct
                val applied = Units.clampWeightForDynamicMode(
                    result.weightLb, nextMode, Units.effectiveModifierPct(nextMode, nextPct),
                    WeightLimits(Units.MIN_WEIGHT_LB, maxLb.coerceIn(Units.MIN_WEIGHT_LB, Units.MAX_WEIGHT_LB))
                )
                change = when {
                    // At (or above) the machine's top: the top is the most the next set loads, so that is what is saved
                    // and reported
                    result.pctChange > 0 && applied <= weightLb -> {
                        savedLb = applied
                        WeightChange.AtMaximum(applied)
                    }
                    result.pctChange < 0 && applied >= weightLb -> WeightChange.AtMinimum(weightLb)
                    else -> {
                        savedLb = applied
                        WeightChange.Adjusted(applied, result.pctChange, result.repDelta)
                    }
                }
            }
        }
        return SetOutcome(
            pref = ExercisePref(
                userId = userId,
                exerciseId = exerciseId,
                weightLb = savedLb,
                mode = mode,
                modifierPct = modifierPct,
                accessory = accessory,
                lastReps = reps,
                lastTargetReps = routineTargetReps,
                scope = ExercisePref.routineScope(routineTargetReps)
            ),
            change = change
        )
    }

    /**
     * True when the next set really loads the weight just saved for this lifter, so a change can be announced
     * as "Next set". Only when the same lifter lifts next (no Work-In rotation), the next step is this
     * exercise's AUTO step with the same rep goal (it loads the same remembered weight), and it uses the same
     * mode and mode-% as the step just lifted (a chains step can have a lower ceiling than a standard one).
     */
    fun nextSetLoadsSavedWeight(
        nextStep: RoutineStep?,
        exerciseId: String,
        routineTargetReps: Int?,
        liftedStepMode: String?,
        liftedStepModifierPct: Int?,
        sameLifterNext: Boolean
    ): Boolean {
        val next = nextStep ?: return false
        return sameLifterNext &&
            next.exerciseId == exerciseId &&
            next.progressionEligible &&
            next.targetReps == routineTargetReps &&
            liftedStepMode != null && next.mode.equals(liftedStepMode, ignoreCase = true) &&
            next.modifierPct == (liftedStepModifierPct ?: 0)
    }

    /**
     * Message for a weight change. [exerciseName] is shown when the next set isn't this exercise's AUTO set
     * (superset, last set, end of workout), so the lifter never mistakes it for the weight that loads next.
     * [lifterName] prefixes it when someone else lifts next. On a Smart Bar move ([barTotal]) the weights are bar
     * totals ([BarWeight]).
     */
    fun changeMessage(
        change: WeightChange,
        unit: String,
        exerciseName: String?,
        nextSetIsSameExercise: Boolean,
        lifterName: String? = null,
        barTotal: Boolean = false
    ): String {
        val prefix = if (nextSetIsSameExercise || exerciseName == null) null else exerciseName
        val text = when (change) {
            is WeightChange.Adjusted -> {
                val reason = AutoAdjust.describe(AutoAdjust.Result(change.newWeightLb, change.pctChange, change.repDelta))
                val head = if (prefix != null) "$prefix next time" else "Next set"
                "$head: ${format(change.newWeightLb, unit, barTotal)} ($reason)"
            }
            is WeightChange.AtMaximum ->
                (if (prefix != null) "$prefix: m" else "M") + "aximum weight reached (${format(change.weightLb, unit, barTotal)})"
            is WeightChange.AtMinimum ->
                (if (prefix != null) "$prefix: m" else "M") + "inimum weight reached (${format(change.weightLb, unit, barTotal)})"
        }
        return if (lifterName != null) "$lifterName: $text" else text
    }

    fun format(weightLb: Double, unit: String, barTotal: Boolean = false): String =
        "${BarWeight.compact(weightLb, unit, barTotal)} ${BarWeight.unitWord(unit, barTotal)}"

    /** 85% of a best weight, rounded to 5 lb (the existing Work-In / profile-switch suggestion). */
    fun prBasedStartLb(prMaxWeightLb: Double): Double =
        (round((prMaxWeightLb * 0.85) / 5.0) * 5.0).coerceIn(Units.MIN_WEIGHT_LB, Units.MAX_WEIGHT_LB)

    /**
     * What to remember after a finished set: exactly what was lifted, for Free Lift sets. Null for a routine
     * set ([routineTargetReps] set): fixed routine steps always load their own prescription, so there is
     * no weight to remember (only the attachment, through [attachmentAfterSet]).
     */
    fun afterSet(
        userId: String,
        exerciseId: String,
        weightLb: Double,
        mode: String,
        modifierPct: Int,
        accessory: String,
        reps: Int,
        routineTargetReps: Int?
    ): ExercisePref? {
        if (routineTargetReps != null) return null
        return ExercisePref(
            userId = userId,
            exerciseId = exerciseId,
            weightLb = weightLb,
            mode = mode,
            modifierPct = modifierPct,
            accessory = accessory,
            lastReps = reps,
            lastTargetReps = null,
            scope = ExercisePref.SCOPE_FREE_LIFT
        )
    }
}
