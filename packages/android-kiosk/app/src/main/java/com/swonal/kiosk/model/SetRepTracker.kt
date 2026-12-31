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
 *   not added up across a re-grip, and the highest count is not kept.
 * - Except a paused set: in Free Lift until it is logged, on a routine step while the held count is
 *   below the step's target ([onFrame]'s `continueBelow`), an engagement at the same load as the one
 *   released (weight, mode, modifier) goes on counting from the held count, its correction kept (the
 *   lifter turned the weight off to reset their stance). Not at another load (the reps would be logged
 *   at a load they weren't lifted at), not for a count that was logged while its set went on
 *   ([noteLogged]), and not when the board restarted its count without the weight going off.
 * - A held count replaced because the load differs, and never logged, is reported ([replaced]) so the
 *   caller can save it as its own set.
 * - [reset] (a set was logged, reps were reset, a workout started or ended) and a change of [setKey]
 *   (user, routine step or exercise changed, see [setKeyOf]) start a new set at 0. Whatever the board still shows at that moment (a set
 *   logged with the weight still on) belongs to the previous set: it becomes a baseline that is
 *   subtracted until the board count drops again, so those reps are never counted twice.
 * - Each new set gets a new [generation]. A log queued for a set (the disengage auto-log, a "No reps
 *   counted" confirmation) carries the generation it was queued in and is dropped if the set has
 *   ended by the time it runs.
 * - [countId] names the count held: it changes with each new set and with each engagement's first
 *   counted rep (the latest engagement wins), so a lift released with one count is not credited with
 *   a later engagement's reps.
 *
 * Manual adjustment (the +1 / −1 buttons on COMPLETED REPS, [adjust]): the board can miss reps on
 * short moves (a calf raise travels about 2.7 in), so the lifter can add a rep it missed, or take
 * back one it counted by mistake, without stopping. [setReps] is the board's held count
 * ([countedReps]) plus that [adjustment], never below 0, and a correction never takes it above
 * [SetRepsPolicy.MAX_REPS]. The adjustment belongs to the count it corrects: it is kept when a
 * paused set continues (above), and cleared
 * whenever the set ends ([reset], a [setKey] change) and when a later engagement's reps replace
 * the held count (latest engagement wins, as above), also when that held count was only a
 * correction (reps added by hand, none counted by the board, before the weight went off). A
 * correction made in an engagement before the board's first rep of it is kept (the board's reps
 * add to it) when nothing was held from an earlier engagement. While a held count is shown (the
 * weight went off with it), a tap edits that count, the one on screen, so it goes with it when the
 * new engagement's first rep replaces it, also a tap made after the re-grip. The board zeroing
 * its counter at weight off does not clear it: the held count, and its correction, stay until the
 * set is logged or replaced. Nothing here sends anything to the motor.
 *
 * Pure Kotlin (no Android types) so it runs in JVM unit tests. Not thread-safe: the caller
 * serialises access (SwonalRepository uses its telemetry lock).
 */
class SetRepTracker {
    /**
     * The board's count for the current set, held across the board's reset at weight off, without
     * the lifter's [adjustment]. Volatile: the repository's motor paths read it outside its lock.
     */
    @Volatile
    var countedReps: Int = 0
        private set

    /** Reps the lifter added (+) or took back (−) by hand for this set; 0 when the set ends. */
    var adjustment: Int = 0
        private set

    /**
     * Reps of the current set: what COMPLETED REPS shows, what the weight-off auto-log compares with
     * the target, and what a log without an explicit count stores. The board's held count plus the
     * lifter's [adjustment], never below 0 (the tracker keeps that sum at 0 or more, and a correction
     * never takes it above [SetRepsPolicy.MAX_REPS], so the clamp is only a guard).
     */
    val setReps: Int
        get() = (countedReps + adjustment).coerceAtLeast(0)

    /**
     * Changes whenever the current set ends ([reset], or a [setKey] change). A queued log whose
     * generation no longer matches is for a set that was logged elsewhere, reset, or ended with its
     * workout, or whose user, step or exercise changed.
     */
    var generation: Long = 0L
        private set

    /**
     * Names the count held: changes when the set ends (as [generation] does) and when an engagement's
     * board count starts, at its first counted rep (from 0, or from a reset's baseline; it replaces a
     * count held from an earlier engagement, or continues it, [carriedReps]). The lifter's corrections don't change it: they edit the
     * count held. A lift's load recorded with this at its release belongs to the count only while it
     * is unchanged (SwonalRepository logs a set at that load). Lets [AssistedRepTracker] drop what a new count replaced.
     */
    var countId: Long = 0L
        private set

    /**
     * Whether the set is held for the −1 / +1 buttons with the weight off: reps counted, a
     * correction, or a tap accepted for it (so a set counted only by hand and taken back to 0 can
     * still get its +1 back). False once the set ends.
     */
    val isHeld: Boolean
        get() = countedReps > 0 || adjustment != 0 || tapped

    /**
     * The count shown was held from an earlier engagement: the weight went off with it, and this
     * engagement's board has counted nothing yet. A tap now edits that held count (it goes with it at
     * the next counted rep), not a count of this engagement.
     */
    val heldFromEarlierEngagement: Boolean
        get() = heldAcrossRelease

    /**
     * A held count the last frame's rep replaced because the load differs: its [reps] (correction
     * included) and the [countId] and [generation] they were held under.
     */
    data class Replaced(val reps: Int, val countId: Long, val generation: Long)

    /** Set by the [onFrame] whose rep replaced a never-logged held count at another load; null after any other frame. */
    var replaced: Replaced? = null
        private set

    /** A tap was accepted for the current set (cleared with the correction). */
    private var tapped = false
    /**
     * The weight went off with something held ([isHeld]): the next engagement's first counted rep
     * replaces it, a correction made only by hand included.
     */
    private var heldAcrossRelease = false

    /**
     * The board's reps of this set from before the weight was last turned back on, when the count goes
     * on from them (a paused set); part of [countedReps]. 0 for a set counted in one engagement.
     */
    var carriedReps: Int = 0
        private set

    /**
     * The reps held (the lifter's correction included) when the count went on after a pause; 0 for a set
     * counted in one engagement. They count toward the rep goal, never past it (`RememberedLift.pausedReps`).
     */
    var pausedReps: Int = 0
        private set

    /** The held count was logged but its set didn't end ([noteLogged]): a later engagement never adds to it. */
    private var loggedInPart = false

    /** The load the held count was released at (weight, mode, modifier %). */
    private var releasedLb = Double.NaN
    private var releasedMode: String? = null
    private var releasedModifierPct = 0
    private var baseline = 0
    private var lastBoardReps = 0
    /** The board's count for this set on the previous frame: 0 between engagements. */
    private var lastCounted = 0
    private var lastWeightOn = false
    private var setKey: String? = null

    /**
     * Feed one telemetry frame.
     * @param boardReps the board's raw rep counter from the frame.
     * @param setKey identifies the current set ([setKeyOf]); a change starts a new set.
     * @param weightOn the frame's weight state: a frame with the weight off ends the engagement, so
     *   the next one's first counted rep replaces what the set held, or continues it (below).
     *   Defaults to on (no release).
     * @param continueBelow a set released with fewer reps held goes on from them at the next
     *   engagement: the routine step's target, or `Int.MAX_VALUE` in Free Lift (until logged). Null
     *   (off the Tonal, or a step whose set is already logged): never.
     * @param targetLb the frame's target weight, with its [mode] and [modifierPct]: a set only
     *   continues at the load it was released at.
     * @return the current set's reps after this frame.
     */
    fun onFrame(
        boardReps: Int,
        setKey: String,
        weightOn: Boolean = true,
        continueBelow: Int? = null,
        targetLb: Double = 0.0,
        mode: String? = null,
        modifierPct: Int = 0
    ): Int {
        val reps = boardReps.coerceAtLeast(0)
        replaced = null
        onSetKey(setKey)
        if (reps < baseline) baseline = 0 // the board restarted its count
        lastBoardReps = reps
        // Off on the frame before too, with a released count held: a late frame's reps are no new engagement's.
        val late = !weightOn && !lastWeightOn && heldAcrossRelease && lastCounted <= 0
        lastWeightOn = weightOn
        val counted = if (late) 0 else reps - baseline
        if (counted > 0) {
            // A board that keeps its count at weight off may start the next one without a 0 between them
            if (lastCounted <= 0 || (heldAcrossRelease && weightOn && counted < lastCounted)) {
                val sameLoad = targetLb == releasedLb && mode == releasedMode && modifierPct == releasedModifierPct
                val continues = heldAcrossRelease && !loggedInPart &&
                    continueBelow != null && setReps > 0 && setReps < continueBelow && sameLoad
                if (heldAcrossRelease && !loggedInPart && setReps > 0 && !sameLoad) {
                    replaced = Replaced(setReps, countId, generation)
                }
                if (continues) {
                    // A paused set: count on from what it held, correction included.
                    carriedReps = countedReps
                    pausedReps = setReps
                } else {
                    // The first rep of a later engagement replaces the held count, and the correction
                    // made to it (also one made by hand alone, with no board count, before the weight
                    // went off, and a tap made on that held count after the re-grip). One made in this
                    // engagement before its first rep, with nothing held before it, is kept.
                    if (countedReps > 0 || heldAcrossRelease) {
                        adjustment = 0
                        tapped = false
                    }
                    carriedReps = 0
                    pausedReps = 0
                    loggedInPart = false
                }
                heldAcrossRelease = false
                countId++
            }
            countedReps = carriedReps + counted
            // The board restarted its count below a −1 correction: keep the sum at 0, not below it,
            // so the stored correction is what the label shows and the next tap moves the count shown.
            if (countedReps + adjustment < 0) adjustment = -countedReps
            // The board counted on past a +1 accepted at the most a set can log: keep the sum there.
            if (adjustment > 0 && countedReps + adjustment > SetRepsPolicy.MAX_REPS) {
                adjustment = (SetRepsPolicy.MAX_REPS - countedReps).coerceAtLeast(0)
            }
        }
        lastCounted = counted.coerceAtLeast(0)
        if (!weightOn && isHeld && !heldAcrossRelease) {
            heldAcrossRelease = true
            releasedLb = targetLb
            releasedMode = mode
            releasedModifierPct = modifierPct
        }
        return setReps
    }

    /**
     * The held count was logged, but its set goes on (a phone's log that didn't end it): those reps
     * are saved, so the next engagement's count replaces them and never adds to them. Until the set
     * ends or that count starts.
     */
    fun noteLogged() {
        if (isHeld) loggedInPart = true
    }

    /**
     * Add [delta] reps to the current set by hand (+1: a rep the board missed, −1: one it counted by
     * mistake). Refused, returning false, if the count would go below 0 or above [maxReps]. Does not
     * start a new set or change [generation]: a log already queued for this set still runs.
     *
     * Checked against the count shown ([setReps]), and the correction is set so that the board's
     * count plus it is exactly the new count: the sum never stays below 0 (where [setReps] would
     * clamp it), so every accepted tap moves the count shown by [delta].
     */
    fun adjust(delta: Int, maxReps: Int = SetRepsPolicy.MAX_REPS): Boolean {
        if (delta == 0) return false
        val next = setReps + delta
        if (next < 0 || next > maxReps) return false
        adjustment = next - countedReps
        tapped = true
        return true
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

    /** Start a new set at 0 (set logged, reps reset, workout ended), with no adjustment. */
    fun reset() {
        baseline = lastBoardReps
        lastCounted = 0
        countedReps = 0
        adjustment = 0
        tapped = false
        heldAcrossRelease = false
        carriedReps = 0
        pausedReps = 0
        loggedInPart = false
        generation++
        countId++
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
         * Uses the held set count, not the disengage frame's raw count (0 on a V1), with the lifter's
         * adjustment ([setReps]): a +1 that reaches the target lets the weight-off auto-log run as if
         * the board had counted it. Only called at the weight-off edge, so a tap never logs by itself.
         */
        fun autoLogReps(setReps: Int, targetReps: Int): Int? =
            if (setReps > 0 && setReps >= targetReps) setReps else null
    }
}
