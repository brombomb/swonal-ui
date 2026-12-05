package com.swonal.kiosk.engine

/**
 * Keeps History changes (docs/history-design.md §13) off the workout in progress.
 *
 * Every change of the engine's active workout runs under [activating], and every History change
 * reads the workouts in progress and writes under [whileHeld], so neither can land in the middle of
 * the other: a workout can't become active between History's check and its write.
 *
 * A workout start that may still put the previous workout back (a routine switch that doesn't
 * apply restores it) [hold]s that workout: it counts as in progress until the hold is released,
 * so History can't change it while it is only briefly not the active one.
 *
 * Lock order: the database mutex, then this guard, then the engine's state lock. Nothing that holds
 * this guard waits for the database, and nothing that holds the state lock takes this guard.
 */
class ActiveWorkoutGuard {
    private val lock = Any()

    /** Held workout id → number of holds on it. Guarded by [lock]. */
    private val held = HashMap<String, Int>()

    /** Runs [activate], a change of the active workout, never in the middle of a History change. */
    fun <T> activating(activate: () -> T): T = synchronized(lock) { activate() }

    /**
     * Runs [block] with the workouts in progress: [activeSessionId] and every held one. No workout
     * can become active or be held until it returns.
     */
    fun <T> whileHeld(activeSessionId: () -> String?, block: (inProgress: Set<String>) -> T): T = synchronized(lock) {
        val inProgress = HashSet<String>(held.keys)
        activeSessionId()?.let { inProgress += it }
        block(inProgress)
    }

    /** Holds the workout [activeSessionId] returns (read under the guard) until [Hold.release]. */
    fun hold(activeSessionId: () -> String?): Hold = synchronized(lock) {
        val id = activeSessionId() ?: return@synchronized Hold(null)
        held[id] = (held[id] ?: 0) + 1
        Hold(id)
    }

    /** Workouts held now (tests). */
    internal fun heldIds(): Set<String> = synchronized(lock) { HashSet(held.keys) }

    inner class Hold internal constructor(private val sessionId: String?) {
        private var released = false

        /** Ends this hold; later calls do nothing. */
        fun release() = synchronized(lock) {
            if (released || sessionId == null) return@synchronized
            released = true
            val n = (held[sessionId] ?: 1) - 1
            if (n <= 0) held.remove(sessionId) else held[sessionId] = n
        }
    }
}
