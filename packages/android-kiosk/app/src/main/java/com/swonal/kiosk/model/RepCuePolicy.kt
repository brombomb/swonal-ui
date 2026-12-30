package com.swonal.kiosk.model

/**
 * Which sound a counted rep plays, so the lifter can hear where they are in a routine set without
 * looking at the screen (as on a stock Tonal):
 *
 * - [RepCue.REP]: the usual short beep.
 * - [RepCue.CLOSING_IN]: the [CLOSING_IN_REPS] reps before the last one, a slightly higher beep.
 *   With the target rep they are the set's "last 3 reps".
 * - [RepCue.TARGET_REACHED]: the rep that reaches the step's target, a distinct rising double beep.
 *
 * Reaching the target does not end the set: reps past it keep counting and are logged with the set
 * when the weight turns off (a lifter may add reps on purpose, e.g. to say the weight was too
 * easy). They play the plain [RepCue.REP] beep. The set-complete chime belongs to the set being
 * logged, not to the target, so it never sounds like "stop".
 *
 * Only a routine step has a target. Free Lift (no target) always plays [RepCue.REP].
 * Short sets: with a target of 3 or less every rep before the last is [RepCue.CLOSING_IN] (target 1:
 * the only rep is [RepCue.TARGET_REACHED]).
 *
 * The count is the set's held count ([SetRepTracker.setReps]), the number the screen shows next to
 * "/ target" and the one the weight-off auto-log compares with the target, so all three agree.
 * The V1 board can report two reps in one frame (its first rep comes late: 0 then 2); the cue is
 * picked for where the count lands, and reaching the target that way still plays
 * [RepCue.TARGET_REACHED]. A first rep seen in the cables before that ([FirstRepDetector]) has its
 * own cue then.
 *
 * Pure Kotlin (no Android types) so it runs in JVM unit tests. Mirrored by `repCues.ts` in the web
 * client.
 */
object RepCuePolicy {
    enum class RepCue { REP, CLOSING_IN, TARGET_REACHED }

    /** Reps before the target rep that play [RepCue.CLOSING_IN]: with it, the last 3 reps. */
    const val CLOSING_IN_REPS: Int = 2

    /**
     * How long after the weight-off cue starts an end-of-set chime (set complete, PR) may start:
     * the weight-off cue lasts about 0.28 s, and the two played together blur into one sound.
     */
    const val WEIGHT_OFF_CUE_GAP_MS: Long = 350L

    /**
     * @param previousReps the set's count before this rep (0 when this frame started a new set).
     * @param setReps the set's count after it.
     * @param targetReps the routine step's target, or null with no target (Free Lift, or a step
     *   whose set was already logged and is waiting to advance).
     */
    fun cueFor(previousReps: Int, setReps: Int, targetReps: Int?): RepCue {
        if (targetReps == null || targetReps < 1 || setReps < 1) return RepCue.REP
        return when {
            setReps >= targetReps -> if (previousReps < targetReps) RepCue.TARGET_REACHED else RepCue.REP
            setReps >= targetReps - CLOSING_IN_REPS -> RepCue.CLOSING_IN
            else -> RepCue.REP
        }
    }

    /**
     * How long an end-of-set chime about to play at [nowMs] should wait so it starts
     * [WEIGHT_OFF_CUE_GAP_MS] after the weight-off cue that played at [weightOffCueAtMs] (same
     * clock; negative = never). 0 when that cue is long over.
     */
    fun endOfSetCueDelayMs(nowMs: Long, weightOffCueAtMs: Long): Long {
        if (weightOffCueAtMs < 0L) return 0L
        val since = nowMs - weightOffCueAtMs
        return (WEIGHT_OFF_CUE_GAP_MS - since).coerceIn(0L, WEIGHT_OFF_CUE_GAP_MS)
    }

    /** How long after the set-complete chime starts an award cue may start: once the chime is over. */
    const val AWARD_AFTER_SET_COMPLETE_MS: Long = 500L

    /** How long after the PR fanfare starts an award cue may start: as its chord settles. */
    const val AWARD_AFTER_PR_MS: Long = 750L

    /**
     * How long an award cue about to play at [nowMs] should wait so it follows the set's own cue
     * (the set-complete chime, or the PR fanfare when [afterPr]) that is due, or started, at
     * [endOfSetCueDueAtMs] (same clock; negative = none): [AWARD_AFTER_SET_COMPLETE_MS] or
     * [AWARD_AFTER_PR_MS] after it. 0 when that moment has passed, or with no such cue; never more
     * than [WEIGHT_OFF_CUE_GAP_MS] (the longest an end-of-set cue waits) plus that.
     */
    fun awardCueDelayMs(nowMs: Long, endOfSetCueDueAtMs: Long, afterPr: Boolean): Long {
        if (endOfSetCueDueAtMs < 0L) return 0L
        val after = if (afterPr) AWARD_AFTER_PR_MS else AWARD_AFTER_SET_COMPLETE_MS
        return (endOfSetCueDueAtMs + after - nowMs).coerceIn(0L, WEIGHT_OFF_CUE_GAP_MS + after)
    }
}
