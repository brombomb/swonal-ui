package com.swonal.kiosk.db

import androidx.sqlite.SQLiteConnection
import com.swonal.kiosk.model.CheckIn

/**
 * How hard a set felt (RPE 6 to 10), told after it was logged. Only once: false when it has one already, or is gone. Its
 * revision stays (this is no History edit, which would take the set out of the records); sync fills it in where it is missing.
 */
suspend fun SwonalDatabase.rateSet(setId: String, rpe: Double): Boolean = withTx { c ->
    c.prepare("UPDATE set_logs SET rpe = ?, dirty_sync = 1 WHERE id = ? AND rpe IS NULL AND deleted_at_ms IS NULL").useStmt { s ->
        s.bindDouble(1, rpe.coerceIn(1.0, 10.0))
        s.bindText(2, setId)
        s.step()
    }
    queryLongUnlocked(c, "SELECT changes()") > 0
}

/**
 * What the lifter answered so far, added to what is saved: each question's first answer stays, so answers saved out of
 * order all stay too. A workout started ahead of time stays unsent until it is under way.
 */
suspend fun SwonalDatabase.saveCheckIn(sessionId: String, checkIn: CheckIn) = withTx { c ->
    val all = checkIn.addedTo(storedCheckIn(c, sessionId))
    c.prepare(
        "UPDATE workout_sessions SET check_in_json = ?, updated_at_ms = MAX(?, updated_at_ms + 1), " +
            "dirty_sync = CASE WHEN prepared = 0 THEN 1 ELSE dirty_sync END WHERE id = ? AND deleted_at_ms IS NULL"
    ).useStmt { s ->
        s.bindText(1, all.toJson())
        s.bindLong(2, System.currentTimeMillis())
        s.bindText(3, sessionId)
        s.step()
    }
    Unit
}

internal fun storedCheckIn(c: SQLiteConnection, sessionId: String): CheckIn? =
    c.prepare("SELECT check_in_json FROM workout_sessions WHERE id = ?").useStmt { s ->
        s.bindText(1, sessionId)
        if (s.step() && !s.isNull(0)) CheckIn.parse(s.getText(0)) else null
    }
