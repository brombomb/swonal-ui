package com.swonal.kiosk.net

/**
 * Which lift last wrote a lifter's remembered settings for an exercise in one memory scope (Free Lift, or the
 * attachment row), so neither an out-of-order save nor a late rep correction (a Complete Set re-saving a
 * released lift with the logged reps) replaces the settings of a newer lift: a save applies only while its lift
 * is still the newest one written in that scope. Scopes are tracked apart, so a newer save in one never blocks
 * a save in another.
 *
 * Lifts are numbered by the repository ([liftId], bumped when the weight engages, and again when a set is
 * logged while it is still engaged, so reps after a mid-lift log count as a newer lift). A higher lift wins.
 * Within one lift, the save holding the logged reps wins over the raw release save in either order: the raw
 * save never replaces it, and it always lands after a raw one. The record never moves backwards.
 *
 * Pure (a synchronized map, API 23 safe) so it can be unit-tested without Android.
 */
class NewestReleaseTracker {
    private class Saved(val liftId: Long, val logged: Boolean)

    private val newest = HashMap<String, Saved>()

    private fun key(lifterId: String, exerciseId: String, scope: String) = "$lifterId\u0000$exerciseId\u0000$scope"

    /** Lift [liftId] just wrote this lifter's memory for [exerciseId] in [scope]; [logged] when it holds the logged reps. */
    fun record(lifterId: String, exerciseId: String, scope: String, liftId: Long, logged: Boolean = false) {
        val k = key(lifterId, exerciseId, scope)
        synchronized(newest) {
            val cur = newest[k]
            newest[k] = when {
                cur == null || liftId > cur.liftId -> Saved(liftId, logged)
                liftId == cur.liftId -> Saved(liftId, cur.logged || logged)
                else -> cur
            }
        }
    }

    /**
     * A save of lift [liftId], holding the logged reps when [logged], may still be applied: nothing newer wrote
     * this lifter's memory for [exerciseId] in [scope]; for the same lift, unless it is a raw save after a logged one.
     */
    fun isCurrent(lifterId: String, exerciseId: String, scope: String, liftId: Long, logged: Boolean = false): Boolean {
        val saved = synchronized(newest) { newest[key(lifterId, exerciseId, scope)] } ?: return true
        return when {
            liftId > saved.liftId -> true
            liftId == saved.liftId -> logged || !saved.logged
            else -> false
        }
    }
}
