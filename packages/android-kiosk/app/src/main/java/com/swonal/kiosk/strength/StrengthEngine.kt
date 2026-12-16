package com.swonal.kiosk.strength

import com.swonal.kiosk.model.Units
import java.util.Locale

/**
 * The Strength Score: a just-for-fun number computed from logged sets. It is a report only: nothing
 * here reads or changes a weight, an attachment or the motor.
 *
 * Move → muscle group → region → overall:
 * - a move's strength is its best estimated 1RM ([Units.estimateEpley1Rm]; alternating reps halved, then
 *   reps capped at [MAX_COUNTED_REPS]) over its last [WINDOW_WORKOUTS] workouts with a counted set; its
 *   points are [POINTS_AT_BASELINE] × strength ÷ its type's baseline (no cap);
 * - a group is the weighted mean of its moves' points, each weighted by its counted workouts (at most
 *   [FREQUENCY_CAP]) × [COMPOUND_WEIGHT] for compound moves;
 * - a region is the plain mean of its groups that have a score, and the overall is the plain mean of
 *   the regions that have one. Untrained groups and regions are left out, never counted as 0.
 *
 * Apart from the estimate's own 0.1 lb rounding in [Units.estimateEpley1Rm], only the shown ints are
 * rounded (half up): every level is computed from the unrounded level below.
 */
object StrengthEngine {
    /** Reps above this count as this many (Epley overrates high-rep sets). */
    const val MAX_COUNTED_REPS = 12

    /** A move's strength is its best over this many of its latest workouts with a counted set. */
    const val WINDOW_WORKOUTS = 3

    /** The points a move scores when its strength equals its type's baseline. */
    const val POINTS_AT_BASELINE = 500.0

    /** A move's weight in its group grows with its workouts, up to this many. */
    const val FREQUENCY_CAP = 10

    /** Compound moves weigh this many times more in their group. */
    const val COMPOUND_WEIGHT = 2

    /**
     * The lifter's report from their rows ([StrengthSetRow]) and the exercises they name.
     *
     * - Workouts run oldest first: by `startedMs`, then `sessionId` (ordinal). A workout whose rows
     *   disagree on `startedMs` takes the earliest.
     * - A row counts toward a scored move when its weight is above 0. Rows with a non-finite weight, a
     *   weight below 0 or above [Units.MAX_WEIGHT_LB], or fewer than 1 rep are ignored entirely (the database
     *   read already drops them).
     * - [StrengthReport.history] has one point per workout with a counted row of a scored move, each the
     *   score right after it and the groups it had a counted row of; [StrengthReport.current] is the latest,
     *   or null when nothing is scored.
     * - [StrengthReport.moves] lists every exercise in the rows: scored moves first (by group, then
     *   points high to low, then name, then id), then the rest (by name, then id). A move that classifies
     *   as scored but has no row above 0 lb is listed as [NotScoredReason.NO_WEIGHT] and keeps its group;
     *   other not-scored moves have no group.
     */
    fun report(sets: List<StrengthSetRow>, exercises: Map<String, StrengthExercise>): StrengthReport {
        val workouts = sets.filter(::isReadable).groupBy { it.sessionId }
            .map { (sessionId, rows) -> Workout(sessionId, rows.minOf { it.startedMs }, rows) }
            .sortedWith(compareBy<Workout> { it.startedMs }.thenBy { it.sessionId })

        val moves = LinkedHashMap<String, MoveState>()
        val history = ArrayList<StrengthPoint>()
        for (workout in workouts) {
            val trained = LinkedHashSet<StrengthGroup>()
            for ((exerciseId, rows) in workout.rows.groupBy { it.exerciseId }) {
                val move = moves.getOrPut(exerciseId) { MoveState(exerciseId, exercises[exerciseId]) }
                move.workouts++
                val scored = move.scored ?: continue
                val best = rows.filter { it.weightLb > 0.0 }
                    .maxOfOrNull { Units.estimateEpley1Rm(it.weightLb, countedReps(it.reps, move.alternating)) }
                    ?: continue
                move.addWorkoutBest(best)
                trained += scored.group
            }
            if (trained.isNotEmpty()) {
                score(moves.values)?.let { history += StrengthPoint(workout.sessionId, workout.startedMs, it, trained) }
            }
        }
        return StrengthReport(history.lastOrNull()?.score, history, moves.values.sortedWith(MOVE_ORDER).map { it.toMoveScore() })
    }

    /** Counted reps of a row: halved (rounded up) for an alternating move, which logs both sides; then capped. */
    internal fun countedReps(reps: Int, alternating: Boolean): Int =
        minOf(if (alternating) reps / 2 + reps % 2 else reps, MAX_COUNTED_REPS)

    private fun isReadable(row: StrengthSetRow): Boolean =
        row.reps >= 1 && row.weightLb.isFinite() && row.weightLb >= 0.0 && row.weightLb <= Units.MAX_WEIGHT_LB

    /** The score of every move with a counted workout so far; null when none has one. */
    private fun score(moves: Collection<MoveState>): StrengthScore? {
        val byGroup = moves.groupBy { it.scoredGroup }
        val groups = LinkedHashMap<StrengthGroup, Double>()
        for (group in StrengthGroup.values()) {
            val inGroup = byGroup[group] ?: continue
            groups[group] = inGroup.sumOf { it.weight * it.points } / inGroup.sumOf { it.weight }
        }
        val regions = LinkedHashMap<StrengthRegion, Double>()
        for (region in StrengthRegion.values()) {
            val inRegion = groups.filterKeys { it.region == region }.values
            if (inRegion.isNotEmpty()) regions[region] = inRegion.average()
        }
        if (regions.isEmpty()) return null
        return StrengthScore(roundHalfUp(regions.values.average()), regions.mapValues { roundHalfUp(it.value) }, groups.mapValues { roundHalfUp(it.value) })
    }

    /** Half up, as every shown number is rounded. */
    private fun roundHalfUp(value: Double): Int = Math.round(value).toInt()

    private val NAME_ORDER: Comparator<MoveState> =
        compareBy<MoveState, String?>(nullsLast()) { it.exercise?.name?.lowercase(Locale.ROOT) }.thenBy { it.exerciseId }

    /** Scored moves first (by group, then points high to low), then the rest; ties by name, then id. */
    private val MOVE_ORDER: Comparator<MoveState> =
        compareBy<MoveState> { it.scoredGroup == null }
            .thenBy { it.scoredGroup?.ordinal ?: 0 }
            .thenByDescending { it.points }
            .then(NAME_ORDER)

    private class Workout(val sessionId: String, val startedMs: Long, val rows: List<StrengthSetRow>)

    /** One exercise's running state as the workouts are walked. */
    private class MoveState(val exerciseId: String, val exercise: StrengthExercise?) {
        val cls: StrengthClass = StrengthMoves.classify(exercise)

        /** Its class when it is scored; null when it never counts. */
        val scored: StrengthClass.Scored? = cls as? StrengthClass.Scored

        val alternating: Boolean = StrengthMoves.isAlternating(exercise)

        /** Its group once it has a counted workout; null while it doesn't count. */
        val scoredGroup: StrengthGroup?
            get() = if (counted > 0) scored?.group else null

        /** Workouts with any row of it. */
        var workouts = 0

        /** Workouts with a counted row of it (scored moves only). */
        var counted = 0
        private val window = ArrayDeque<Double>()

        /** Best estimated 1RM over the window; 0 until it has a counted workout. */
        var strengthLb = 0.0
            private set

        /** Unrounded move points. */
        var points = 0.0
            private set

        /** Its weight in its group. */
        var weight = 0
            private set

        /** Adds one workout's best estimate of this scored move. */
        fun addWorkoutBest(best: Double) {
            val type = checkNotNull(scored) { "only scored moves have a workout best" }.type
            window.addLast(best)
            if (window.size > WINDOW_WORKOUTS) window.removeFirst()
            counted++
            strengthLb = window.max()
            points = POINTS_AT_BASELINE * strengthLb / type.baselineLb
            weight = minOf(counted, FREQUENCY_CAP) * (if (type.compound) COMPOUND_WEIGHT else 1)
        }

        fun toMoveScore(): StrengthMoveScore {
            val name = exercise?.name
            return when (val c = cls) {
                is StrengthClass.Scored ->
                    if (counted > 0) StrengthMoveScore(exerciseId, name, c.group, null, roundHalfUp(points), strengthLb, counted)
                    else StrengthMoveScore(exerciseId, name, c.group, NotScoredReason.NO_WEIGHT, null, null, workouts)
                is StrengthClass.NotScored -> StrengthMoveScore(exerciseId, name, null, c.reason, null, null, workouts)
            }
        }
    }
}
