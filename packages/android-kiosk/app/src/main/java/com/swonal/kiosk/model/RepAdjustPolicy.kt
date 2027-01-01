package com.swonal.kiosk.model

/**
 * The −1 / +1 buttons on COMPLETED REPS (see [SetRepTracker.adjust]): when they can be used, and how
 * the label says the count was corrected by hand.
 *
 * Usable while a set is live (the weight on) or held ([SetRepTracker.isHeld]: reps counted, a
 * correction, or a tap made for it, and not yet logged), never while the kiosk is locked. So a set
 * counted only by hand and taken back to 0 with the weight off still gets its +1 back. Also usable
 * on a move done off the Tonal ([OffTonal]), where the weight never turns on: the count set here is
 * what "Done off the Tonal" starts from, and with no motor the only way to give one. Between
 * sets, with nothing held, they stay in place but disabled, so the deck never shifts when a set
 * starts. −1 needs a rep to take back; +1 stops at [SetRepsPolicy.MAX_REPS]. Both are disabled
 * while the weight-off auto-log for the set shown is queued or running (`releaseLogPending`): it
 * logs the count taken at the release, so a tap then would be dropped.
 *
 * Pure Kotlin (no Android types) so it runs in JVM unit tests.
 */
object RepAdjustPolicy {
    data class Buttons(val minus: Boolean, val plus: Boolean)

    // The four states, made once: [buttons] runs on every telemetry frame and allocates nothing.
    private val NONE = Buttons(minus = false, plus = false)
    private val MINUS = Buttons(minus = true, plus = false)
    private val PLUS = Buttons(minus = false, plus = true)
    private val BOTH = Buttons(minus = true, plus = true)

    fun buttons(locked: Boolean, weightOn: Boolean, setReps: Int, held: Boolean, releaseLogPending: Boolean = false, offTonal: Boolean = false): Buttons {
        val live = !locked && !releaseLogPending && (weightOn || held || offTonal)
        val minus = live && setReps > 0
        val plus = live && setReps < SetRepsPolicy.MAX_REPS
        return when {
            minus && plus -> BOTH
            minus -> MINUS
            plus -> PLUS
            else -> NONE
        }
    }

    /**
     * Whether tapping COMPLETED REPS may open the rep-adjuster dialog. Never while weight is engaged
     * (so WEIGHT OFF is never obstructed), while the kiosk is locked, or while a weight-off auto-log
     * is in flight for the current set.
     */
    fun canOpenDialog(
        locked: Boolean,
        weightOn: Boolean,
        releaseLogPending: Boolean = false
    ): Boolean = !locked && !weightOn && !releaseLogPending

    /** The COMPLETED REPS label, naming a correction so a hand-corrected count is never mistaken for the board's. */
    fun label(adjustment: Int): String = when {
        adjustment > 0 -> "COMPLETED REPS · $adjustment ADDED"
        adjustment < 0 -> "COMPLETED REPS · ${-adjustment} REMOVED"
        else -> "COMPLETED REPS"
    }
}
