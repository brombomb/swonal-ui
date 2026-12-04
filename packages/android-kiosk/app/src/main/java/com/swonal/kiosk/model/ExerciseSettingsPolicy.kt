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

/**
 * Pure decision rules for remembered settings (no I/O, unit-testable).
 *
 * - A routine step's own prescription always loads: its weight, mode and modifier. Only its attachment
 *   can come from memory (the attachment row, [ExercisePref.SCOPE_ATTACHMENT]); Free Lift weights never
 *   carry into a routine.
 * - Free Lift restores what the lifter last did in Free Lift on that exercise. Free Lift and routine
 *   memories are kept apart, so a Free Lift weight never carries into a routine.
 * - A remembered attachment is never restored on an exercise whose catalog attachment is the BAR unless it
 *   is the BAR: the daemon only runs its bar-tilt cutout with the BAR attachment active.
 */
object ExerciseSettingsPolicy {

    /**
     * The attachment an exercise uses, most specific first: the routine item's own pick, then the lifter's
     * remembered attachment on this exercise ([remembered]: the one they last used on it, in Free Lift or a
     * routine), then their default ([userDefault]), then the exercise's catalog accessory. Bodyweight and
     * ankle-strap movements keep their own accessory unless the item itself picks one. A remembered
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
        if (catalog == Accessories.BODYWEIGHT || catalog == AccessoryCatalog.ANKLE_STRAPS) return catalog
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
     * the lifter has never done, load-adding modes (chains / eccentric / smart flex) from the previous
     * exercise ([currentMode]) reset to standard with a 0% modifier so they don't leak onto it; assist modes
     * like Spotter stay as they are. A routine row ([pref] in a routine scope) is never Free Lift memory.
     */
    fun forFreeLift(
        exercise: Exercise,
        pref: ExercisePref?,
        fallbackWeightLb: Double?,
        currentMode: String? = null
    ): ExerciseSettings {
        val freePref = pref?.takeIf { it.scope == ExercisePref.SCOPE_FREE_LIFT }
        if (freePref == null) {
            val resetMode = currentMode?.lowercase(Locale.US) in LOAD_MODES
            return ExerciseSettings(
                fallbackWeightLb,
                if (resetMode) "standard" else null,
                if (resetMode) 0 else null,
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
