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

// History edits through the engine, which knows the workout in progress: it can't be edited or
// deleted from History (docs/history-design.md §13). The workouts in progress (the active one and
// any a workout start holds) are read inside the database transaction and can't change until the
// write is done (ActiveWorkoutGuard). The UI confirms first and offers Undo (ui/history, PR 15).

/** The engine's workouts in progress, for the History edits in db/history/HistoryEdits.kt. */
val LocalWorkoutEngine.inProgressWorkouts: InProgressWorkouts
    get() = object : InProgressWorkouts {
        override fun <T> whileHeld(block: (inProgress: Set<String>) -> T): T =
            activeWorkoutGuard.whileHeld({ getSessionState().activeSessionId }, block)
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
 * Keeps the active workout (read now) safe from History until released: taken by a workout start
 * that may still put that workout back if the start doesn't apply. Release it once the start has
 * applied or put the workout back.
 */
fun LocalWorkoutEngine.holdActiveWorkout(): ActiveWorkoutGuard.Hold =
    activeWorkoutGuard.hold { getSessionState().activeSessionId }

/**
 * Puts [restoreTo] back as the active workout if [current] is still the active one, in one step
 * with History edits. A workout History deleted meanwhile (or that doesn't exist) isn't made active
 * again: no workout is active then. Returns whether [current] was still active (and so was replaced).
 */
suspend fun LocalWorkoutEngine.restoreActiveSessionIfStill(current: String, restoreTo: String?): Boolean =
    db.withDb { c ->
        activeWorkoutGuard.activating {
            if (getSessionState().activeSessionId != current) return@activating false
            setActiveSession(restoreTo?.takeIf { isLiveWorkoutUnlocked(c, it) })
            true
        }
    }
