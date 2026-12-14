package com.swonal.kiosk.db.history

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.strength.StrengthEngine
import com.swonal.kiosk.strength.StrengthExercise
import com.swonal.kiosk.strength.StrengthReport
import com.swonal.kiosk.strength.StrengthSetRow
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// The read behind the Strength Score (docs/history-design.md, Strength Score): one lifter's rows
// (0 lb rows included) and the exercise rows they name, read under one database lock, then scored by
// StrengthEngine after the lock. Report-only: nothing here writes. Same rules as History:
//  - a set belongs to COALESCE(sl.user_id, ws.user_id); deleted sets and deleted workouts never count;
//  - a workout whose start can't be normalized (or is before 1970) is left out;
//  - weights come from the sets (never workout_sessions.total_volume or personal_records).
// Sets are grouped in SQL, so the rows read grow with workouts × exercises × distinct rep counts, not
// with sets.

private const val TAG = "SwonalStrength"

private const val NANOS_PER_MS = 1_000_000L

/**
 * [userId]'s Strength Score, or null when [userId] is blank (a blank lifter is no one) or the read or the
 * scoring failed: callers hide the score rather than show zeros. The rows are read under one `withDb`
 * and scored on [Dispatchers.Default] once the lock is released. A failure is logged by exception class
 * name only; cancellation propagates, including a closed database
 * ([com.swonal.kiosk.db.DatabaseClosedException]).
 */
suspend fun SwonalDatabase.strengthReportFor(userId: String): StrengthReport? {
    if (userId.isBlank()) return null
    return try {
        val read = withDb { c ->
            val started = System.nanoTime()
            val rows = strengthReadUnlocked(c, userId)
            rows to (System.nanoTime() - started)
        }
        withContext(Dispatchers.Default) {
            val (rows, readNanos) = read
            val scoreStarted = System.nanoTime()
            val report = StrengthEngine.report(rows.sets, rows.exercises)
            logTiming(rows.sets.size, rows.exercises.size, readNanos, System.nanoTime() - scoreStarted)
            report
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        runCatching { android.util.Log.w(TAG, "strength: failed (${e.javaClass.simpleName})") }
        null
    }
}

/** Counts and milliseconds only: no ids or names. */
private fun logTiming(rows: Int, exercises: Int, readNanos: Long, scoreNanos: Long) {
    runCatching {
        android.util.Log.i(
            TAG,
            "strength: $rows rows, $exercises exercises, read ${readNanos / NANOS_PER_MS} ms, score ${scoreNanos / NANOS_PER_MS} ms"
        )
    }
}

/** [column] (a stored ISO timestamp) normalized to UTC `yyyy-MM-ddTHH:mm:ss.SSSZ`; NULL if unparseable. */
private fun strengthUtcIso(column: String) = "strftime('%Y-%m-%dT%H:%M:%fZ', $column)"

private val STRENGTH_STARTED_AT = strengthUtcIso("ws.started_at")

/** The earliest start a workout can have and still count (also drops starts SQLite can't read, which are NULL). */
private const val STRENGTH_EARLIEST_START_ISO = "1970-01-01T00:00:00.000Z"

/** Exercise ids bound per `IN (...)` query, as `DerivedRecords` chunks them (well under SQLite's variable limit). */
private const val EXERCISE_ID_CHUNK = 500

/**
 * The Strength Score's rows (bind the lifter as ?1 and [Units.MAX_WEIGHT_LB] as ?2): per (workout,
 * exercise, raw `reps_completed`), the heaviest weight of the lifter's live sets with at least one
 * completed rep and a weight in `0..?2` lb (which also rejects ±Infinity, and NaN, stored as NULL).
 * Zero-weight rows are kept, so moves that don't count (bodyweight, off the Tonal) still list with their
 * reason; heavier rows are bogus data and left out. Reps are neither capped nor halved here: the engine
 * does both (a non-numeric `reps_completed`, which SQLite ranks above every number, reads as 0 and the
 * engine drops it). Rows come oldest workout first (normalized start, then session id, exercise id and
 * reps): the engine sorts workouts itself, so this order is only for a deterministic result.
 *
 * `live_ws` is the same rule as AwardQueries' `LIVE_WORKOUTS` (whose helpers are private to Awards):
 * live workouts with a readable start (≥ 1970) that the lifter owns or logged a live set in. Rows are
 * still attributed by `COALESCE(sl.user_id, ws.user_id) = ?1`; the scope only keeps the read from
 * growing with other lifters' history.
 */
internal val STRENGTH_ROWS_SQL = """
    WITH live_ws AS MATERIALIZED (
        SELECT ws.id, ws.user_id, $STRENGTH_STARTED_AT AS started
        FROM workout_sessions ws
        WHERE ws.id IN (
                SELECT id FROM workout_sessions WHERE user_id = ?1
                UNION
                SELECT session_id FROM set_logs WHERE user_id = ?1 AND deleted_at_ms IS NULL
              )
          AND ws.deleted_at_ms IS NULL AND $STRENGTH_STARTED_AT >= '$STRENGTH_EARLIEST_START_ISO'
    )
    SELECT sl.session_id, ws.started, sl.exercise_id, sl.reps_completed, MAX(sl.weight_lb)
    FROM live_ws ws
    JOIN set_logs sl ON sl.session_id = ws.id
    WHERE COALESCE(sl.user_id, ws.user_id) = ?1 AND sl.deleted_at_ms IS NULL
      AND sl.reps_completed >= 1
      AND sl.weight_lb >= 0 AND sl.weight_lb <= ?2
    GROUP BY sl.session_id, sl.exercise_id, sl.reps_completed
    ORDER BY ws.started, sl.session_id, sl.exercise_id, sl.reps_completed
""".trimIndent()

/** What [strengthReadUnlocked] reads: the engine's rows and the exercise rows they name, by id. */
internal class StrengthRead(val sets: List<StrengthSetRow>, val exercises: Map<String, StrengthExercise>)

/**
 * [userId]'s Strength Score rows ([STRENGTH_ROWS_SQL], oldest workout first) and the exercise rows they
 * name, on a connection the caller holds (under dbMutex): call it inside one `withDb`. Exercise rows are
 * read whatever their own `deleted_at_ms` (History still names a deleted exercise's sets); an id with no
 * row is simply absent from [StrengthRead.exercises].
 */
internal fun strengthReadUnlocked(c: SQLiteConnection, userId: String): StrengthRead {
    val sets = strengthRowsUnlocked(c, userId)
    return StrengthRead(sets, strengthExercisesUnlocked(c, sets.map { it.exerciseId }))
}

private fun strengthRowsUnlocked(c: SQLiteConnection, userId: String): List<StrengthSetRow> =
    c.prepare(STRENGTH_ROWS_SQL).useStmt { s ->
        s.bindText(1, userId)
        s.bindDouble(2, Units.MAX_WEIGHT_LB)
        val out = ArrayList<StrengthSetRow>()
        while (s.step()) {
            // The SQL already guarantees a readable start; the sentinel only guards a parse that disagrees.
            val startedMs = IsoTime.parseUtcMs(s.getText(1), Long.MIN_VALUE)
            if (startedMs == Long.MIN_VALUE) continue
            out += StrengthSetRow(
                sessionId = s.getText(0),
                startedMs = startedMs,
                exerciseId = s.getText(2),
                // Read as a long and clamped, so a corrupt huge count can't wrap to a small one.
                reps = s.getLong(3).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                weightLb = s.getDouble(4)
            )
        }
        out
    }

/** The exercise rows for [ids] (deleted ones too), chunked like `DerivedRecords`' exercise read. */
private fun strengthExercisesUnlocked(c: SQLiteConnection, ids: List<String>): Map<String, StrengthExercise> {
    val out = HashMap<String, StrengthExercise>()
    ids.distinct().chunked(EXERCISE_ID_CHUNK).forEach { chunk ->
        val params = chunk.indices.joinToString(",") { "?${it + 1}" }
        c.prepare(
            "SELECT id, name, catalog_key, muscle_group, accessory, place, sides, tracking FROM exercises WHERE id IN ($params)"
        ).useStmt { s ->
            chunk.forEachIndexed { i, id -> s.bindText(i + 1, id) }
            while (s.step()) {
                val ex = StrengthExercise(
                    id = s.getText(0),
                    name = s.textOrNull(1),
                    catalogKey = s.textOrNull(2),
                    muscleGroup = s.textOrNull(3),
                    accessory = s.textOrNull(4),
                    place = s.textOrNull(5),
                    sides = s.textOrNull(6),
                    tracking = s.textOrNull(7)
                )
                out[ex.id] = ex
            }
        }
    }
    return out
}

/** Column [index] as text, or null when it is NULL. */
private fun SQLiteStatement.textOrNull(index: Int): String? = if (isNull(index)) null else getText(index)
