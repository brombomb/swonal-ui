package com.swonal.kiosk.achievements

import com.swonal.kiosk.db.history.HistoryRules
import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.model.ModeCombos
import com.swonal.kiosk.model.PerSide
import java.util.TimeZone

// Award engine types. Plain data, computed on demand from History data: never stored, synced or
// serialized (no @Serializable), so changing a rule only changes what is computed next time.

/** Every award, in display order. The first seven are ladders (see [AwardCatalog.LADDERS]); the rest are badges. */
enum class AwardId {
    TOTAL_WEIGHT, WORKOUTS, WEEKLY_STREAK, PRS_SET, EXERCISES_TRIED, REPS, HEAVY_HITTER,
    PR_HAUL, BIG_DAY, WORK_IN, FULL_BODY_WEEK, COMEBACK, STRONG_WEEK, MODE_EXPLORER,
    NEW_HIGH, LEVEL_UP, ANNIVERSARY
}

/** One workout of the lifter: a live session with ≥1 of their live sets and a readable start. */
data class AwardWorkout(
    val sessionId: String,
    val startMs: Long,
    /** Live sets of this lifter (for display; the engine doesn't use it). */
    val sets: Int,
    /** Full-weight reps plus lighter reps ([HistoryRules.totalReps]). */
    val reps: Long,
    val volumeLb: Double,
    /** Own sets with a `pr` event for this lifter. */
    val prs: Int,
    /** Max weight over non-bodyweight sets with full-weight reps ≥ 1; null if none. */
    val heaviestLb: Double?,
    val exerciseIds: Set<String>,
    /** Raw `ex.muscle_group` values; the engine maps them with [HistoryRules.displayMuscleGroup]. */
    val catalogGroups: Set<String?>,
    /** Allowlisted modes used ([AwardCatalog.EXPLORER_MODES]), normalized (trim + lowercase); see [addExplorerModes]. */
    val modes: Set<String>,
    /**
     * First live set by any other lifter in the session (the workout's start when none of their set
     * times is readable); null if no other lifter has a live set. The engine only checks presence.
     */
    val partnerJoinMs: Long?,
    /** Per exercise with a set of ≥ 1 rep: its top set, which Level up compares with last time. */
    val topSets: Map<String, AwardTopSet> = emptyMap()
)

/**
 * One exercise's top set in one workout, from its sets with reps ≥ 1 (Level up compares it with the
 * same exercise's top set last time). A weighted exercise's top set is its heaviest finite weight
 * ([weightLb]) and the most reps at exactly that weight ([reps]); [weightLb] is null when none of
 * those sets has a finite weight (corrupt rows), and such a top set never beats or is beaten. A
 * [bodyweight] exercise's top set is the most reps in one set, whatever its weight ([weightLb] null).
 */
data class AwardTopSet(val weightLb: Double?, val reps: Int, val bodyweight: Boolean)

/** One live set of a workout, in logged order (used to cut a workout before/after a set). */
data class AwardSetRow(
    /** The set's id, so a caller can cut the workout at it (not read by [awardWorkoutOf]). */
    val setId: String,
    val exerciseId: String,
    val weightLb: Double,
    val reps: Int,
    val volumeLb: Double,
    val mode: String?,
    val catalogGroup: String?,
    val bodyweight: Boolean,
    val isPr: Boolean,
    /** Lighter reps an assist gave the set, apart from [reps] (full-weight reps), as [HistoryRules.totalReps] counts them; 0 when none or not measured. */
    val assistedReps: Int = 0,
    /** Side 1 or 2 of a one-side move's set, else null: both sides count as one set ([PerSide.setCount]). */
    val side: Int? = null
)

/**
 * Builds a workout from its rows (null when [rows] is empty). Every row counts for every total, 0-rep
 * sets included (the two sides of a one-side set count as one set), and the rep total adds each set's lighter reps; only the heaviest set and the top sets
 * ([AwardTopSet]) need full-weight reps ≥ 1 (and read full-weight reps only), and the heaviest set a
 * non-bodyweight exercise. A non-finite weight or volume (corrupt row) is ignored; the
 * row's other fields still count. Modes count as [addExplorerModes] counts them.
 */
fun awardWorkoutOf(sessionId: String, startMs: Long, rows: List<AwardSetRow>, partnerJoinMs: Long?): AwardWorkout? {
    if (rows.isEmpty()) return null
    var reps = 0L
    var volume = 0.0
    var prs = 0
    var heaviest: Double? = null
    val exercises = HashSet<String>()
    val groups = HashSet<String?>()
    val modes = HashSet<String>()
    val tops = HashMap<String, TopSetTally>()
    for (r in rows) {
        reps += HistoryRules.totalReps(r.reps, r.assistedReps)
        if (r.volumeLb.isFinite()) volume += r.volumeLb
        if (r.isPr) prs++
        if (!r.bodyweight && r.reps >= 1 && r.weightLb.isFinite() && (heaviest == null || r.weightLb > heaviest)) {
            heaviest = r.weightLb
        }
        exercises += r.exerciseId
        groups += r.catalogGroup
        addExplorerModes(r.mode, modes)
        if (r.reps >= 1) {
            val weight = if (r.weightLb.isFinite()) r.weightLb else null
            tops.getOrPut(r.exerciseId) { TopSetTally() }.add(weight, r.reps, r.reps, r.bodyweight)
        }
    }
    return AwardWorkout(
        sessionId, startMs, PerSide.setCountPer(rows, { it.exerciseId }, { it.side }), reps, volume, prs, heaviest, exercises, groups, modes, partnerJoinMs,
        tops.mapValues { it.value.topSet() }
    )
}

/**
 * One exercise's top set in one workout ([AwardTopSet]), built from its sets with reps ≥ 1 one at a
 * time ([awardWorkoutOf]) or a group of sets at a time (the award read groups them by mode and weight
 * in SQL). Groups merge exactly as single sets do, so both give the same top set.
 */
internal class TopSetTally {
    private var heaviestLb: Double? = null
    private var repsAtHeaviest = 0
    private var mostReps = 0
    private var bodyweight = false

    /**
     * Adds sets with reps ≥ 1 of the exercise: their heaviest finite weight [heaviestLb] (null when none
     * is finite), the most reps at exactly that weight [repsAtHeaviest], and the most reps in any of them
     * [mostReps]. [bodyweight] is the exercise's catalog flag.
     */
    fun add(heaviestLb: Double?, repsAtHeaviest: Int, mostReps: Int, bodyweight: Boolean) {
        val top = this.heaviestLb
        if (heaviestLb != null) {
            if (top == null || heaviestLb > top) {
                this.heaviestLb = heaviestLb
                this.repsAtHeaviest = repsAtHeaviest
            } else if (heaviestLb == top && repsAtHeaviest > this.repsAtHeaviest) {
                this.repsAtHeaviest = repsAtHeaviest
            }
        }
        if (mostReps > this.mostReps) this.mostReps = mostReps
        if (bodyweight) this.bodyweight = true
    }

    fun topSet(): AwardTopSet {
        val heaviest = heaviestLb
        return when {
            bodyweight -> AwardTopSet(null, mostReps, bodyweight = true)
            heaviest == null -> AwardTopSet(null, 0, bodyweight = false)
            else -> AwardTopSet(heaviest, repsAtHeaviest, bodyweight = false)
        }
    }
}

/**
 * Adds each part of [mode] (trimmed, lowercase) that is one of [AwardCatalog.EXPLORER_MODES] to [into]:
 * "chains" adds chains, "spotter" adds spotter, a combined "chains+burnout" adds chains and burnout
 * ([ModeCombos]); Standard, experimental and unknown modes add nothing.
 */
internal fun addExplorerModes(mode: String?, into: MutableSet<String>) {
    val trimmed = mode?.trim() ?: return
    ModeCombos.weightPart(trimmed).takeIf { it in AwardCatalog.EXPLORER_MODES }?.let { into += it }
    ModeCombos.assistPart(trimmed)?.takeIf { it in AwardCatalog.EXPLORER_MODES }?.let { into += it }
}

/**
 * What the engine folds over. [weekStart] is the lifter's week start as a [java.util.Calendar] day
 * constant; an out-of-range value falls back to the region default, as [HistoryCalendar.resolveWeekStart] does.
 */
data class AwardInputs(
    /** Any order; the engine orders by (startMs, sessionId). */
    val workouts: List<AwardWorkout>,
    val weekStart: Int,
    val tz: TimeZone,
    val nowMs: Long
)

/** One award earned in one workout. */
data class EarnedAward(
    val id: AwardId,
    /** Ladders: 1-based tier ([AwardCatalog.Ladder.tierCount] `+ k` = the k-th endless repeat); badges: instance 1..N. */
    val tier: Int,
    /** Ladders: the tier's threshold (e.g. Total weight 10_000, 6_000_000 for its first endless repeat); badges: null. */
    val threshold: Long?,
    val points: Int,
    /** The workout that earned it. */
    val sessionId: String,
    val sessionStartMs: Long,
    /** Streak tiers and week-based badges (Strong week, Full-body week, Comeback): week-start epoch day. */
    val weekKey: Long?
)

/** How far the lifter is toward the next award of [id]. */
data class AwardProgress(val id: AwardId, val current: Double, val target: Double)

/**
 * One lifter's awards as of `nowMs`. The this-week fields use only workouts started by now;
 * [modesUsed] and [partnerWorkouts] count every workout. Sets are unordered: show groups in
 * [com.swonal.kiosk.db.history.HistoryRules.MUSCLE_GROUP_ORDER].
 */
data class AwardState(
    /** Workout order; within a workout, [AwardId] declaration order then tier. */
    val earned: List<EarnedAward>,
    /** In [AwardId] order: unfinished ladders, then Work-in, Full-body week, Strong week, Mode explorer when open. */
    val progress: List<AwardProgress>,
    /** Σ [earned] points. */
    val score: Int,
    /** History's streak: `HistoryCalendar.weeklyStreak(day keys ≤ now, today, weekStart)`. */
    val streak: HistoryCalendar.Streak,
    /** The week holding now has a workout started by now. */
    val thisWeekHasWorkout: Boolean,
    /** Different days with a workout this week (Strong week needs [AwardCatalog.STRONG_WEEK_DAYS]). */
    val strongWeekDaysThisWeek: Int,
    /** Full-body display groups trained this week (Other excluded). */
    val fullBodyGroupsThisWeek: Set<String>,
    /** Built-in modes ever used ([AwardCatalog.EXPLORER_MODES]). */
    val modesUsed: Set<String>,
    /** Workouts in which another lifter also logged a set. */
    val partnerWorkouts: Int
)
