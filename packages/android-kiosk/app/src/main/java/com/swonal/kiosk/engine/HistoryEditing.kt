package com.swonal.kiosk.engine

import com.swonal.kiosk.db.history.HistoryEditResult
import com.swonal.kiosk.db.history.HistoryEditStatus
import com.swonal.kiosk.db.history.HistoryUndo
import com.swonal.kiosk.db.history.deleteHistorySet
import com.swonal.kiosk.db.history.deleteHistoryWorkout
import com.swonal.kiosk.db.history.editHistorySet
import com.swonal.kiosk.db.history.undoHistoryEdit

// History edits through the engine, which knows the workouts in progress: the active one and any
// being finished (held, see LocalWorkoutEngine.holdSession) can't be edited or deleted from History
// (docs/history-design.md §13). They are read inside the database transaction, at the moment of the
// write, not when the call starts. The UI confirms
// first and offers Undo (PR 15).

suspend fun LocalWorkoutEngine.editHistorySet(setLogId: String, weightLb: Double?, reps: Int?): HistoryEditResult =
    db.editHistorySet(setLogId, weightLb, reps) { inProgressSessionIds() }

suspend fun LocalWorkoutEngine.deleteHistorySet(setLogId: String): HistoryEditResult =
    db.deleteHistorySet(setLogId) { inProgressSessionIds() }

suspend fun LocalWorkoutEngine.deleteHistoryWorkout(sessionId: String): HistoryEditResult =
    db.deleteHistoryWorkout(sessionId) { inProgressSessionIds() }

suspend fun LocalWorkoutEngine.undoHistoryEdit(undo: HistoryUndo): HistoryEditStatus =
    db.undoHistoryEdit(undo) { inProgressSessionIds() }
