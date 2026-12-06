package com.swonal.kiosk.model

/**
 * The −1 / +1 buttons on COMPLETED REPS (see [SetRepTracker.adjust]): when they can be used, and how
 * the label says the count was corrected by hand.
 *
 * Usable while a set is live (the weight on) or its count is held (reps counted, or a correction
 * made, and not yet logged), never while the kiosk is locked. Between sets, with nothing held, they
 * stay in place but disabled, so the deck never shifts when a set starts. −1 needs a rep to take
 * back; +1 stops at [SetRepsPolicy.MAX_REPS].
 *
 * Pure Kotlin (no Android types) so it runs in JVM unit tests.
 */
object RepAdjustPolicy {
    data class Buttons(val minus: Boolean, val plus: Boolean)

    fun buttons(locked: Boolean, weightOn: Boolean, setReps: Int, adjustment: Int): Buttons {
        val live = !locked && (weightOn || setReps > 0 || adjustment != 0)
        return Buttons(minus = live && setReps > 0, plus = live && setReps < SetRepsPolicy.MAX_REPS)
    }

    /** The COMPLETED REPS label, naming a correction so a hand-corrected count is never mistaken for the board's. */
    fun label(adjustment: Int): String = when {
        adjustment > 0 -> "COMPLETED REPS · $adjustment ADDED"
        adjustment < 0 -> "COMPLETED REPS · ${-adjustment} REMOVED"
        else -> "COMPLETED REPS"
    }
}
