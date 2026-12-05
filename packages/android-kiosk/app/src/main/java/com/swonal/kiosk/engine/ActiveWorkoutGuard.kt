package com.swonal.kiosk.engine

/**
 * Keeps History changes (docs/history-design.md §13) off the workout in progress.
 *
 * Every change of the engine's active workout runs under [activating], and every History change
 * reads the workouts in progress and writes under [whileHeld], so neither can land in the middle of
 * the other: a workout can't become active between History's check and its write.
 *
 * A workout that is about to stop being active but isn't finished with yet is [hold]-ed: a start
 * that may still put the previous workout back, a finish until its completion is written. It counts
 * as in progress until the hold is released. A hold must be taken while that workout is still the
 * active one: [whileHeld] reads the active workout first and the holds second, so a History change
 * sees the workout one way or the other.
 *
 * Holds have their own short lock, so taking or releasing one (a finish does it under the
 * repository's telemetryLock) never waits for a History write in progress.
 *
 * Lock order: the database mutex, then this guard, then the engine's state lock, then the holds'
 * lock. Nothing that holds this guard waits for the database, and nothing that holds the state lock
 * takes this guard.
 */
class ActiveWorkoutGuard {
    private val lock = Any()
    private val heldLock = Any()

    /** Held workout id → number of holds on it. Guarded by [heldLock]. */
    private val held = HashMap<String, Int>()

    /** Tests only: runs as an activation asks for the guard, before it waits for it. */
    @Volatile
    internal var beforeActivatingForTest: (() -> Unit)? = null

    /** Tests only: runs inside an activation's database transaction, after its writes, before it commits. */
    @Volatile
    internal var beforeActivationCommitForTest: (() -> Unit)? = null

    /** Runs [activate], a change of the active workout, never in the middle of a History change. */
    fun <T> activating(activate: () -> T): T {
        beforeActivatingForTest?.invoke()
        return synchronized(lock) { activate() }
    }

    /**
     * Runs [block] with the workouts in progress: [activeSessionId] and every held one. No workout
     * can become active until it returns.
     */
    fun <T> whileHeld(activeSessionId: () -> String?, block: (inProgress: Set<String>) -> T): T = synchronized(lock) {
        // The active workout first, then the holds: a hold is taken before its workout stops being active.
        val active = activeSessionId()
        val inProgress = heldIds()
        active?.let { inProgress += it }
        block(inProgress)
    }

    /**
     * Reads [state] under the guard and holds the workout [sessionIdOf] it gives, in one step: no
     * workout can become active between the read and the hold. Released with [Hold.release].
     */
    fun <S> hold(state: () -> S, sessionIdOf: (S) -> String?): Pair<Hold, S> = synchronized(lock) {
        val s = state()
        hold(sessionIdOf(s)) to s
    }

    /**
     * Holds [sessionId] until [Hold.release] without waiting for a History change in progress. Take
     * it while [sessionId] is still the active workout.
     */
    fun hold(sessionId: String?): Hold = synchronized(heldLock) {
        if (sessionId == null) return@synchronized Hold(null)
        held[sessionId] = (held[sessionId] ?: 0) + 1
        Hold(sessionId)
    }

    /** Workouts held now. */
    internal fun heldIds(): HashSet<String> = synchronized(heldLock) { HashSet(held.keys) }

    inner class Hold internal constructor(private val sessionId: String?) {
        private var released = false

        /** Ends this hold; later calls do nothing. */
        fun release() = synchronized(heldLock) {
            if (released || sessionId == null) return@synchronized
            released = true
            val n = (held[sessionId] ?: 1) - 1
            if (n <= 0) held.remove(sessionId) else held[sessionId] = n
        }
    }
}
