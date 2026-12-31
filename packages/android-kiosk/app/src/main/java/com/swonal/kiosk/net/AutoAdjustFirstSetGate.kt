package com.swonal.kiosk.net

/**
 * Auto-Adjust "First Set Only": decides whether an AUTO routine lift may adjust the lifter's remembered
 * AUTO weight. With the setting on, only the first logged AUTO lift of each exercise in a workout does,
 * per lifter (Work-In partners each get their own first set) and across the exercise's rep goals.
 *
 * Remembers, per workout session, lifter and exercise, which lift was the first logged one, or that the
 * first set was logged with no lift ([noteLoggedWithoutLift]). That is recorded whatever the setting
 * says, so turning the setting on mid-workout stops further adjustments for exercises already done.
 * In memory only; the oldest entries are dropped past [capacity].
 *
 * Not thread-safe: the repository calls it under its telemetry lock.
 */
class AutoAdjustFirstSetGate(private val capacity: Int = DEFAULT_CAPACITY) {

    private data class Key(val sessionId: String, val lifterId: String, val exerciseId: String)

    private val firstLogged = object : LinkedHashMap<Key, Long>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Long>?): Boolean = size > capacity
    }

    /**
     * Whether lift [liftId] may adjust the AUTO weight. A [logged] lift is the set's logged save; otherwise
     * it is a release's raw save. With [firstSetOnly] off every lift may adjust (as without this gate). With
     * it on, a raw save never adjusts, and a logged one only if it is the first logged set of the exercise
     * (or that same lift noted again, such as after a late safety cutout). A first set logged with no lift
     * ([noteLoggedWithoutLift]) leaves no later lift to adjust.
     */
    fun admit(sessionId: String, lifterId: String, exerciseId: String, liftId: Long, logged: Boolean, firstSetOnly: Boolean): Boolean {
        val key = Key(sessionId, lifterId, exerciseId)
        val first = firstLogged[key]
        if (logged && first == null) firstLogged[key] = liftId
        if (!firstSetOnly) return true
        if (!logged) return false
        return first == null || first == liftId
    }

    /**
     * A set of the exercise was logged (saved) with no lift to [admit], e.g. reps entered with nothing
     * counted: it is the first logged set unless one is recorded already. Recorded whatever the setting says.
     */
    fun noteLoggedWithoutLift(sessionId: String, lifterId: String, exerciseId: String) {
        val key = Key(sessionId, lifterId, exerciseId)
        if (firstLogged[key] == null) firstLogged[key] = NO_LIFT
    }

    /**
     * Lift [side2LiftId] finishes the set lift [side1LiftId] began (the two sides of a one-side move): if
     * that one was the first logged set, this one is now, so the set is judged once both sides are done.
     */
    fun continueSet(sessionId: String, lifterId: String, exerciseId: String, side1LiftId: Long, side2LiftId: Long) {
        val key = Key(sessionId, lifterId, exerciseId)
        if (side1LiftId != NO_LIFT && firstLogged[key] == side1LiftId) firstLogged[key] = side2LiftId
    }

    private companion object {
        const val DEFAULT_CAPACITY = 512

        /** A first set logged with no lift: no lift number (they start at 1) matches it. */
        const val NO_LIFT = 0L
    }
}
