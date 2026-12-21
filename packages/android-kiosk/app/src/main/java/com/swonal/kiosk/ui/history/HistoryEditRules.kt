package com.swonal.kiosk.ui.history

import com.swonal.kiosk.db.history.HistoryEditStatus
import com.swonal.kiosk.db.history.MAX_EDIT_REPS
import com.swonal.kiosk.model.BarWeight
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.WeightLimits
import java.util.Locale
import kotlin.math.floor
import kotlin.math.round

/** What a History edit asks for (the result of a confirmation dialog). */
internal enum class HistoryEditKind { EDIT_SET, DELETE_SET, DELETE_WORKOUT }

/**
 * What decides whether a workout page shows edit controls. A workout page is re-rendered when it
 * changes (the kiosk locks, or a workout becomes or stops being the active one).
 */
internal data class HistoryEditGate(val authRequired: Boolean, val activeSessionId: String?) {
    fun canEdit(sessionId: String): Boolean = HistoryEditRules.canEdit(sessionId, activeSessionId, authRequired)
}

/** Pure rules for the History edit buttons and dialogs (design §13), unit-tested. */
internal object HistoryEditRules {
    /** How long Undo stays offered after a change. */
    const val UNDO_MS = 6_000L

    /** Edit controls show only for a workout that isn't in progress, on an unlocked kiosk. */
    fun canEdit(sessionId: String, activeSessionId: String?, authRequired: Boolean): Boolean =
        !authRequired && sessionId != activeSessionId

    fun isKg(unit: String): Boolean = Units.isKg(unit)

    /** The small and large weight steps in the lifter's unit. */
    fun weightSteps(unit: String): Pair<Double, Double> = if (isKg(unit)) 0.5 to 2.5 else 1.0 to 5.0

    /**
     * Highest weight in the lifter's unit (200 lb, or 90.7 kg: never above 200 lb once converted); on a Smart Bar
     * move ([bar]), whose sets show and are edited as the bar total ([BarWeight]), the machine's bar total
     * ([BarWeight.storedPerArmLimits] of [machine], the motor's range: 200 lb on a Tonal 1, 250 on a Tonal 2, a Tonal
     * 1's when the model is unknown). A handle set may hold 200 lb per arm, above the motor's top.
     */
    fun maxWeight(unit: String, bar: Boolean = false, machine: WeightLimits = WeightLimits.MACHINE_DEFAULT): Double {
        val lb = maxTotalLb(bar, machine)
        return if (isKg(unit)) floor(lb * Units.LB_TO_KG * 10.0) / 10.0 else lb
    }

    /** [maxWeight] in lb: 200 per arm, or on a bar move the machine's bar total. */
    private fun maxTotalLb(bar: Boolean, machine: WeightLimits): Double =
        if (bar) BarWeight.storedPerArmLimits(machine).maxLb * BarWeight.FACTOR else Units.MAX_WEIGHT_LB

    /** A stored (per-arm) weight in the lifter's unit, to one decimal: the bar total on a bar move. */
    fun toDisplay(weightLb: Double, unit: String, bar: Boolean = false): Double {
        val shown = BarWeight.shownLb(weightLb, bar)
        return round1(if (isKg(unit)) shown * Units.LB_TO_KG else shown)
    }

    /**
     * A weight in the lifter's unit back to per-arm lb within 0–200 lb (on a bar move up to the machine's per-cable
     * top, [maxWeight]): to one decimal, or on a bar move the total to one decimal, halved (so twice the weight
     * stored is exactly the total shown).
     */
    fun toLb(
        display: Double,
        unit: String,
        bar: Boolean = false,
        machine: WeightLimits = WeightLimits.MACHINE_DEFAULT
    ): Double {
        val lb = round1(if (isKg(unit)) display * Units.KG_TO_LB else display)
        return (lb / BarWeight.factor(bar)).coerceIn(0.0, maxTotalLb(bar, machine) / BarWeight.factor(bar))
    }

    /**
     * [display] after a stepper tap of [delta], within 0 and [maxWeight]. A + tap at or above the top changes nothing:
     * a bar set saved above this machine's bar total (logged on a Tonal 2, or before an owner lowered the top), or
     * shown rounded just above it in kg, isn't lowered by a tap that points up.
     */
    fun stepWeight(
        display: Double,
        delta: Double,
        unit: String,
        bar: Boolean = false,
        machine: WeightLimits = WeightLimits.MACHINE_DEFAULT
    ): Double {
        val max = maxWeight(unit, bar, machine)
        if (delta > 0 && display >= max) return display
        return round1(display + delta).coerceIn(0.0, max)
    }

    fun stepReps(reps: Int, delta: Int): Int = (reps + delta).coerceIn(1, MAX_EDIT_REPS)

    /**
     * What to save from the edit dialog: (weight in lb or null, reps or null), null for a value left
     * as it was, so an unchanged weight is never rewritten through a unit round trip. Null when
     * nothing changed.
     */
    fun change(
        origWeightLb: Double,
        draftDisplay: Double,
        origReps: Int,
        draftReps: Int,
        unit: String,
        bar: Boolean = false,
        machine: WeightLimits = WeightLimits.MACHINE_DEFAULT
    ): Pair<Double?, Int?>? {
        val weight = if (draftDisplay == toDisplay(origWeightLb, unit, bar)) null else toLb(draftDisplay, unit, bar, machine)
        val reps = if (draftReps == origReps) null else draftReps
        return if (weight == null && reps == null) null else weight to reps
    }

    /** "102.5" or "100". */
    fun formatWeight(display: Double): String =
        if (display == floor(display)) display.toLong().toString() else String.format(Locale.US, "%.1f", display)

    /** Whether the workout's page closes after [kind] ended with [status]: it was deleted, now or before. */
    fun closesWorkout(kind: HistoryEditKind, status: HistoryEditStatus): Boolean =
        kind == HistoryEditKind.DELETE_WORKOUT && (status == HistoryEditStatus.DONE || status == HistoryEditStatus.NOT_FOUND)

    /** The message after a change. */
    fun doneMessage(kind: HistoryEditKind): String = when (kind) {
        HistoryEditKind.EDIT_SET -> "Set updated"
        HistoryEditKind.DELETE_SET -> "Set deleted"
        HistoryEditKind.DELETE_WORKOUT -> "Workout deleted"
    }

    /** Why a change or undo didn't happen, or null when it did. */
    fun refusalMessage(status: HistoryEditStatus, undo: Boolean): String? = when (status) {
        HistoryEditStatus.DONE -> null
        HistoryEditStatus.IN_PROGRESS ->
            if (undo) "Can't undo: that workout is in progress." else "This workout is in progress. Finish it before editing."
        HistoryEditStatus.NOT_FOUND ->
            if (undo) "Can't undo: it changed again since." else "It was already changed or deleted."
        HistoryEditStatus.INVALID -> "Those values can't be saved."
    }

    private fun round1(v: Double): Double = round(v * 10.0) / 10.0
}
