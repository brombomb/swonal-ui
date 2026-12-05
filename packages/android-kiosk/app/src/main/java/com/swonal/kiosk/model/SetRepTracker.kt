package com.swonal.kiosk.model

/**
 * Holds the current set's rep count across the motor board's own counter resets.
 *
 * The Tonal V1 motor board zeroes its rep counter in the same telemetry frame that reports the
 * weight turning off. Recorded on a real V1 (rep_count / weight_enabled, printed on change):
 *
 *     0 on → 2 on → 3 on → 4 on → 0 off
 *
 * So by the time the user taps "Complete & Log Set", or the disengage auto-log runs, the raw
 * `rep_count` already reads 0 although 4 reps were counted and shown a second earlier.
 *
 * Rules:
 * - The set count follows the board's count while it is above zero, and is kept when the board
 *   drops back to 0 (weight off), until the set is logged or a new set starts.
 * - A later engagement that counts reps again replaces it: the latest engagement wins. Counts are
 *   not added up across a re-grip, and the highest count is not kept, so a second set done without
 *   logging the first is logged as itself, never as the sum or the larger of the two.
 * - [reset] (a set was logged, reps were reset, a workout started or ended) and a change of [setKey]
 *   (user, routine step or exercise changed, see [setKeyOf]) start a new set at 0. Whatever the board still shows at that moment (a set
 *   logged with the weight still on) belongs to the previous set: it becomes a baseline that is
 *   subtracted until the board count drops again, so those reps are never counted twice.
 * - Each new set gets a new [generation]. A log queued for a set (the disengage auto-log, a "No reps
 *   counted" confirmation) carries the generation it was queued in and is dropped if the set has
 *   ended by the time it runs.
 *
 * Pure Kotlin (no Android types) so it runs in JVM unit tests. Not thread-safe: the caller
 * serialises access (SwonalRepository uses its telemetry lock).
 */
class SetRepTracker {
    /** Reps of the current set: what COMPLETED REPS shows and what a log without an explicit count stores. */
    var setReps: Int = 0
        private set

    /**
     * Changes whenever the current set ends ([reset], or a [setKey] change). A queued log whose
     * generation no longer matches is for a set that was logged elsewhere, reset, or ended with its
     * workout, or whose user, step or exercise changed.
     */
    var generation: Long = 0L
        private set

    private var baseline = 0
    private var lastBoardReps = 0
    private var setKey: String? = null

    /**
     * Feed one telemetry frame.
     * @param boardReps the board's raw rep counter from the frame.
     * @param setKey identifies the current set ([setKeyOf]); a change starts a new set.
     * @return the current set's reps after this frame.
     */
    fun onFrame(boardReps: Int, setKey: String): Int {
        val reps = boardReps.coerceAtLeast(0)
        onSetKey(setKey)
        if (reps < baseline) baseline = 0 // the board restarted its count
        lastBoardReps = reps
        val counted = reps - baseline
        if (counted > 0) setReps = counted
        return setReps
    }

    /**
     * Apply a set change without waiting for a telemetry frame: a change of [setKey] starts a new set
     * at 0, as in [onFrame]. Called when the user changes and before a log reads [setReps], so the
     * previous user's count is never shown or logged for the next one.
     * @return the current set's reps.
     */
    fun onSetKey(setKey: String): Int {
        val previousKey = this.setKey
        this.setKey = setKey
        if (previousKey != null && previousKey != setKey) reset()
        return setReps
    }

    /** Start a new set at 0 (set logged, reps reset, workout ended). */
    fun reset() {
        baseline = lastBoardReps
        setReps = 0
        generation++
    }

    companion object {
        /**
         * Identifies the set the count belongs to: a change of user, routine step or exercise starts a
         * new set, so one lifter's reps are never logged for another. The workout session is not part
         * of it: Free Lift creates its session while logging the first set, which must not drop the
         * count being logged (starting or finishing a workout resets the count explicitly).
         */
        fun setKeyOf(userId: String?, stepIdx: Int, exerciseId: String?): String =
            "${userId ?: "none"}:$stepIdx:${exerciseId ?: "none"}"

        /**
         * Whether a "No reps counted" prompt opened in [promptSessionId] still belongs to the current
         * workout. A workout that ended (e.g. finished from the companion) or was replaced since then
         * invalidates it. No session yet when it opened (Free Lift before its first set) matches the
         * session that logging the set creates.
         */
        fun isSameWorkout(promptSessionId: String?, activeSessionId: String?): Boolean =
            promptSessionId == null || promptSessionId == activeSessionId

        /**
         * Whether a set that another client logged (a server `set_logged` broadcast) used up the held
         * count of the current set: same exercise, and the same session unless this kiosk has none
         * yet. A set for another exercise or session leaves the count alone. Sets logged through the
         * kiosk's own engine (the kiosk itself, or the companion via the embedded API) already reset
         * the count through LocalWorkoutEngine's daemonResetReps.
         */
        fun isLoggedForCurrentSet(
            loggedSessionId: String?,
            loggedExerciseId: String?,
            activeSessionId: String?,
            activeExerciseId: String?
        ): Boolean {
            if (loggedExerciseId.isNullOrBlank() || loggedExerciseId != activeExerciseId) return false
            return activeSessionId.isNullOrBlank() || loggedSessionId.isNullOrBlank() || loggedSessionId == activeSessionId
        }

        /**
         * Reps to auto-log when the weight turns off during a routine step, or null to not auto-log.
         * Uses the held set count, not the disengage frame's raw count (0 on a V1).
         */
        fun autoLogReps(setReps: Int, targetReps: Int): Int? =
            if (setReps > 0 && setReps >= targetReps) setReps else null
    }
}
