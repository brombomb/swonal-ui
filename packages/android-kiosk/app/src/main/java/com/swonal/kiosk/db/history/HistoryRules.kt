package com.swonal.kiosk.db.history

import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.model.ModeCombos
import com.swonal.kiosk.model.SetRepsPolicy
import com.swonal.kiosk.model.SetVolume
import java.util.Locale
import java.util.TimeZone

/**
 * A set's lighter reps in SQL (alias `sl`), as [SetVolume.assistedReps]: NULL (not measured) and a corrupt
 * negative value read as 0, and only what the rep cap ([SetRepsPolicy.MAX_REPS]) leaves after the full reps counts.
 */
internal const val LIGHTER_REPS_SQL =
    "MIN(MAX(COALESCE(sl.assisted_reps, 0), 0), MAX(${SetRepsPolicy.MAX_REPS} - sl.reps_completed, 0))"

/**
 * A set's reps for rep totals in SQL (alias `sl`), as [HistoryRules.totalReps]: its full-weight reps plus
 * [LIGHTER_REPS_SQL].
 */
internal const val TOTAL_REPS_SQL = "(sl.reps_completed + $LIGHTER_REPS_SQL)"

/** One workout as History lists it: only the selected lifter's own, non-deleted sets count. */
data class WorkoutSummary(
    val sessionId: String,
    /** The routine's name, or null for a Free Lift. */
    val routineName: String?,
    val startMs: Long,
    val endMs: Long,
    val durationMs: Long,
    /** True when [endMs] is the last set's time because the workout wasn't finished promptly (see [HistoryRules.workoutTimes]). */
    val approximate: Boolean,
    val sets: Int,
    /** Full-weight and lighter reps ([HistoryRules.totalReps]). */
    val reps: Int,
    val volumeLb: Double,
    val exerciseCount: Int
)

/** One of the lifter's sets in a workout, with its exercise as it is named now. */
data class HistorySet(
    val id: String,
    val sessionId: String,
    val exerciseId: String,
    /** Null only if the exercise row is gone. */
    val exerciseName: String?,
    /** The catalog's muscle group (use [HistoryRules.displayMuscleGroup] to show it). */
    val muscleGroup: String?,
    val accessory: String?,
    val setNumber: Int,
    val mode: String,
    val weightLb: Double,
    /** Full-weight reps only (records and best sets read these). */
    val reps: Int,
    val volumeLb: Double,
    val timestampMs: Long,
    /** Lighter reps an assist gave the set, apart from [reps], as [LIGHTER_REPS_SQL] counts them; 0 when none or not measured (older sets). */
    val assistedReps: Int = 0,
    /** Side 1 or 2 of a one-side move's set (set_logs.side); null for any other set. */
    val side: Int? = null,
    /** Active Time Under Tension (seconds) accumulated while weight was engaged; null when not measured. */
    val timeUnderTensionSec: Int? = null
)

data class HistoryTotals(
    val workouts: Int = 0,
    val sets: Int = 0,
    /** Full-weight and lighter reps, as [WorkoutSummary.reps]. */
    val reps: Int = 0,
    val volumeLb: Double = 0.0,
    val durationMs: Long = 0L
) {
    operator fun plus(w: WorkoutSummary): HistoryTotals = HistoryTotals(
        workouts + 1, sets + w.sets, reps + w.reps, volumeLb + w.volumeLb, durationMs + w.durationMs
    )
}

/** Totals for one local day ([dayKey] is yyyymmdd, see [HistoryCalendar.dayKey]). */
data class DayTotals(val dayKey: Int, val totals: HistoryTotals)

/** A workout's end and whether it was estimated. */
data class WorkoutTimes(val endMs: Long, val durationMs: Long, val approximate: Boolean)

/** Pure History rules, kept apart from SQL so they can be unit-tested. */
object HistoryRules {

    /** A finish more than this long after the last set means the workout was left open. */
    const val MAX_FINISH_GAP_MS: Long = 30L * 60 * 1000

    const val LEGS_SQUAT = "Legs (squat)"
    const val LEGS_HINGE = "Legs (hinge)"
    const val OTHER = "Other"

    /** Display muscle groups in the order History shows them. */
    val MUSCLE_GROUP_ORDER: List<String> =
        listOf("Chest", "Back", "Shoulders", "Arms", "Core", LEGS_SQUAT, LEGS_HINGE, OTHER)

    private val KEPT_GROUPS: Map<String, String> =
        listOf("Chest", "Back", "Shoulders", "Arms", "Core").associateBy { it.lowercase(Locale.US) }

    /**
     * Duration rule: start to finish. If there's no finish, or the finish is more than
     * [MAX_FINISH_GAP_MS] after the last set, the workout ends at the last set and is approximate.
     */
    fun workoutTimes(startMs: Long, finishMs: Long?, lastSetMs: Long): WorkoutTimes {
        val approximate = finishMs == null || finishMs - lastSetMs > MAX_FINISH_GAP_MS
        // A finish stamped before the last set (clock skew) still ends no earlier than that set.
        val end = if (approximate) lastSetMs else maxOf(finishMs!!, lastSetMs)
        val safeEnd = maxOf(end, startMs)
        return WorkoutTimes(safeEnd, safeEnd - startMs, approximate)
    }

    /** The catalog's muscle group as History shows it; any custom group becomes [OTHER]. */
    fun displayMuscleGroup(catalogGroup: String?): String {
        val key = catalogGroup?.trim()?.lowercase(Locale.US) ?: return OTHER
        return when (key) {
            "legs" -> LEGS_SQUAT
            "legs / posterior" -> LEGS_HINGE
            else -> KEPT_GROUPS[key] ?: OTHER
        }
    }

    /** Merges per-catalog-group set counts into display groups, in [MUSCLE_GROUP_ORDER], omitting empty ones. */
    fun setsPerDisplayGroup(countsByCatalogGroup: Map<String?, Int>): Map<String, Int> {
        val merged = HashMap<String, Int>()
        for ((group, n) in countsByCatalogGroup) {
            val display = displayMuscleGroup(group)
            merged[display] = (merged[display] ?: 0) + n
        }
        return MUSCLE_GROUP_ORDER.filter { (merged[it] ?: 0) > 0 }.associateWith { merged.getValue(it) }
    }

    /**
     * A set's reps for rep totals: its full-weight reps plus the lighter reps an assist gave it, as
     * [SetVolume.assistedReps] counts them (null = not measured and a corrupt negative value add none; only
     * what the rep cap leaves after the full reps counts). Records, 1RM and best sets use the full reps alone.
     */
    fun totalReps(repsCompleted: Int, assistedReps: Int?): Int =
        repsCompleted + (SetVolume.assistedReps(assistedReps, repsCompleted) ?: 0)

    /**
     * "12 Burnout" for a set with lighter reps, named by its mode's assist ("12 lighter" when the mode
     * has none); null when the set has no lighter reps.
     */
    fun lighterRepsLabel(assistedReps: Int, mode: String): String? {
        if (assistedReps <= 0) return null
        val assist = ModeCombos.assistPart(mode.trim())
        return "$assistedReps ${if (assist != null) ModeCombos.label(assist) else "lighter"}"
    }

    fun totalsOf(workouts: List<WorkoutSummary>): HistoryTotals = workouts.fold(HistoryTotals()) { t, w -> t + w }

    /** Totals per local day, oldest first. A workout counts on the day it started, even if it crossed midnight. */
    fun totalsByDay(workouts: List<WorkoutSummary>, tz: TimeZone): List<DayTotals> =
        workouts.groupBy { HistoryCalendar.dayKey(it.startMs, tz) }
            .toSortedMap()
            .map { (day, ws) -> DayTotals(day, totalsOf(ws)) }
}
