package com.swonal.kiosk.engine

import com.swonal.kiosk.db.history.HistoryEditResult
import com.swonal.kiosk.db.history.HistoryEditStatus
import com.swonal.kiosk.db.history.HistoryUndo
import com.swonal.kiosk.db.history.InProgressWorkouts
import com.swonal.kiosk.db.history.deleteHistorySet
import com.swonal.kiosk.db.history.deleteHistoryWorkout
import com.swonal.kiosk.db.history.editHistorySet
import com.swonal.kiosk.db.history.isLiveWorkoutUnlocked
import com.swonal.kiosk.db.history.undoHistoryEdit
import com.swonal.kiosk.model.SharedSessionState
import com.swonal.kiosk.model.User

// History edits through the engine, which knows the workouts in progress: they can't be edited or
// deleted from History (docs/history-design.md §13). The workouts in progress (the active one, any
// a workout start or finish holds, and any being finished: LocalWorkoutEngine.holdSession) are read
// inside the database transaction and can't change until the write is done (ActiveWorkoutGuard).
// The UI confirms first and offers Undo (ui/history, PR 15).

/** A new workout was deleted (from History) before it became active, so it was not started. */
class WorkoutDeletedException(val sessionId: String) : IllegalStateException("The new workout was deleted before it started")

/** The engine's workouts in progress, for the History edits in db/history/HistoryEdits.kt. */
val LocalWorkoutEngine.inProgressWorkouts: InProgressWorkouts
    get() = object : InProgressWorkouts {
        override fun <T> whileHeld(block: (inProgress: Set<String>) -> T): T =
            activeWorkoutGuard.whileHeld({ getSessionState().activeSessionId }) { held ->
                // Plus the workouts being finished (14b's holds, which pulls respect too).
                block(held + inProgressSessionIds())
            }
    }

suspend fun LocalWorkoutEngine.editHistorySet(setLogId: String, weightLb: Double?, reps: Int?): HistoryEditResult =
    db.editHistorySet(setLogId, weightLb, reps, inProgressWorkouts)

suspend fun LocalWorkoutEngine.deleteHistorySet(setLogId: String): HistoryEditResult =
    db.deleteHistorySet(setLogId, inProgressWorkouts)

suspend fun LocalWorkoutEngine.deleteHistoryWorkout(sessionId: String): HistoryEditResult =
    db.deleteHistoryWorkout(sessionId, inProgressWorkouts)

suspend fun LocalWorkoutEngine.undoHistoryEdit(undo: HistoryUndo): HistoryEditStatus =
    db.undoHistoryEdit(undo, inProgressWorkouts)

/**
 * Reads the session state and holds its active workout in one step, so History can't change that
 * workout until the hold is released, even once it stops being active. Release it once done.
 */
fun LocalWorkoutEngine.holdActiveWorkout(): Pair<ActiveWorkoutGuard.Hold, SharedSessionState> =
    activeWorkoutGuard.hold({ getSessionState() }) { it.activeSessionId }

/**
 * Holds [sessionId] (a workout being finished, still active) safe from History until released.
 * Never waits for a History change in progress, so it can be taken under the repository's locks.
 */
fun LocalWorkoutEngine.holdWorkout(sessionId: String?): ActiveWorkoutGuard.Hold = activeWorkoutGuard.hold(sessionId)

/**
 * Makes [sessionId] the active workout, and [userId] (if it names a lifter) the active lifter,
 * unless History deleted the workout (or it doesn't exist): in one step with History edits and with
 * other activations. A refusal changes nothing. Returns whether it is active now.
 */
suspend fun LocalWorkoutEngine.activateSessionIfLive(
    sessionId: String,
    exerciseId: String? = null,
    userId: String? = null,
): Boolean {
    val user = userId?.let { db.getUserById(it) } ?: return activateSessionIfLiveUnordered(sessionId, exerciseId, null)
    // The lifter's save is ordered with the other saves of the active lifter, as setActiveUser's
    // was: a switch whose save read its lifter before this publish can't write it after this
    // save, leaving the engine on this lifter and the next launch on that one.
    return withActiveUserSaveOrder { activateSessionIfLiveUnordered(sessionId, exerciseId, user) }
}

private suspend fun LocalWorkoutEngine.activateSessionIfLiveUnordered(
    sessionId: String,
    exerciseId: String?,
    user: User?,
): Boolean =
    db.withDb { c ->
        activeWorkoutGuard.activating {
            val live = db.inTxUnlocked(c) {
                if (!isLiveWorkoutUnlocked(c, sessionId)) return@inTxUnlocked false
                user?.let {
                    try {
                        db.setSettingUnlocked(c, LocalWorkoutEngine.SETTING_ACTIVE_USER_ID, it.id)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        runCatching { android.util.Log.w("LocalWorkoutEngine", "Active lifter not saved: ${t.message}", t) }
                    }
                }
                activeWorkoutGuard.beforeActivationCommitForTest?.invoke()
                true
            }
            // Published only once the writes are committed, still under the guard.
            if (live) activateWorkout(sessionId, exerciseId, user?.id)
            live
        }
    }
