package com.swonal.kiosk.db.history

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.util.IsoTime
import java.util.UUID

/**
 * The PR log (`pr_events`): one row per new best set for a (lifter, exercise), derived from
 * `set_logs` and never synced (docs/history-design.md §1–2). Each device rebuilds its own by
 * replaying sets in (timestamp, id) order with [PrRule].
 */
object PrLog {
    const val KIND_PR = "pr"
    const val KIND_FIRST = "first"

    /** Bump to replay every set again on the next open (e.g. after a rule change). */
    internal const val VERSION = 4
    internal const val VERSION_SETTING_KEY = "pr_log_version"

    internal fun createSchemaUnlocked(c: SQLiteConnection) {
        c.execSQL(
            """
            CREATE TABLE IF NOT EXISTS pr_events (
                id TEXT PRIMARY KEY,
                user_id TEXT NOT NULL,
                exercise_id TEXT NOT NULL,
                session_id TEXT NOT NULL,
                set_log_id TEXT NOT NULL UNIQUE REFERENCES set_logs(id) ON DELETE CASCADE,
                kind TEXT NOT NULL,
                weight_lb REAL NOT NULL,
                reps INTEGER NOT NULL,
                mode TEXT NOT NULL,
                modifier_pct INTEGER NOT NULL,
                prev_weight_lb REAL,
                prev_reps INTEGER,
                achieved_at TEXT NOT NULL,
                achieved_at_ms INTEGER NOT NULL
            );
            """.trimIndent()
        )
        c.execSQL("CREATE INDEX IF NOT EXISTS idx_pr_events_user_time ON pr_events(user_id, achieved_at_ms);")
        c.execSQL("CREATE INDEX IF NOT EXISTS idx_pr_events_user_ex_time ON pr_events(user_id, exercise_id, achieved_at_ms);")
        c.execSQL("CREATE INDEX IF NOT EXISTS idx_pr_events_session ON pr_events(session_id);")
        // Rebuilds replay one lifter + exercise at a time.
        c.execSQL("CREATE INDEX IF NOT EXISTS idx_setlogs_user_ex_time ON set_logs(user_id, exercise_id, timestamp);")
        // An exercise that becomes (or stops being) bodyweight changes how its sets compare, whatever
        // path edits it (local edit, sync pull, catalog update): mark it, and [replayMarkedUnlocked]
        // replays it before the log is next read or written. (v1 of the trigger didn't trim.)
        c.execSQL("DROP TRIGGER IF EXISTS trg_pr_log_bodyweight;")
        c.execSQL("CREATE TABLE IF NOT EXISTS pr_log_stale (exercise_id TEXT PRIMARY KEY);")
        c.execSQL(
            """
            CREATE TRIGGER IF NOT EXISTS trg_pr_log_bodyweight_v2 AFTER UPDATE OF accessory ON exercises
            WHEN ${isBodyweightSql("OLD.accessory")} != ${isBodyweightSql("NEW.accessory")}
            BEGIN INSERT OR IGNORE INTO pr_log_stale(exercise_id) VALUES (NEW.id); END;
            """.trimIndent()
        )
    }

    private const val BODYWEIGHT = "BODYWEIGHT"

    /**
     * SQL for [column] (a stored ISO timestamp) in canonical UTC (`yyyy-MM-ddTHH:mm:ss.SSSZ`), so
     * text order is time order even for one a JSON restore stored without milliseconds or with an
     * offset; the raw text if SQLite can't parse it. Every replay-order comparison uses it.
     */
    private fun utcSql(column: String) = "COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', $column), $column)"

    /**
     * SQL that is 1 when [column] names the bodyweight accessory: case-insensitive, ignoring
     * surrounding spaces, tabs and line breaks (a REST edit can store " bodyweight "), else 0.
     * Every bodyweight check in the PR log uses it, so they always agree.
     */
    private fun isBodyweightSql(column: String) =
        "COALESCE(UPPER(TRIM($column, char(32, 9, 10, 13))) = '$BODYWEIGHT', 0)"

    /** Replays the exercises marked in `pr_log_stale` (see [createSchemaUnlocked]). Cheap when none are. */
    internal fun replayMarkedUnlocked(c: SQLiteConnection) {
        val marked = c.prepare("SELECT exercise_id FROM pr_log_stale").useStmt { s ->
            val out = ArrayList<String>()
            while (s.step()) out += s.getText(0)
            out
        }
        if (marked.isEmpty()) return
        c.execSQL("SAVEPOINT pr_log_marked;")
        try {
            for (exerciseId in marked) rebuildUnlocked(c, exerciseId = exerciseId)
            c.execSQL("DELETE FROM pr_log_stale;")
            c.execSQL("RELEASE pr_log_marked;")
        } catch (t: Throwable) {
            runCatching { c.execSQL("ROLLBACK TO pr_log_marked;"); c.execSQL("RELEASE pr_log_marked;") }
            throw t
        }
    }

    /** Whether [exerciseId]'s sets compare by reps only (a bodyweight exercise). */
    internal fun isBodyweightUnlocked(c: SQLiteConnection, exerciseId: String): Boolean =
        c.prepare("SELECT ${isBodyweightSql("accessory")} FROM exercises WHERE id = ?").useStmt { s ->
            s.bindText(1, exerciseId)
            s.step() && s.getLong(0) != 0L
        }

    /** One-time replay of every set when [VERSION] is new to this database. Runs at open. */
    internal fun upgradeIfNeededUnlocked(c: SQLiteConnection) {
        val stored = c.prepare("SELECT value_json FROM app_settings WHERE key = ?").useStmt { s ->
            s.bindText(1, VERSION_SETTING_KEY)
            if (s.step()) s.getText(0) else null
        }
        if (stored == VERSION.toString()) {
            replayMarkedUnlocked(c)
            return
        }
        c.execSQL("SAVEPOINT pr_log_upgrade;")
        try {
            rebuildUnlocked(c)
            c.execSQL("DELETE FROM pr_log_stale;")
            c.prepare(
                "INSERT INTO app_settings(key, value_json, updated_at_ms) VALUES (?, ?, ?) " +
                    "ON CONFLICT(key) DO UPDATE SET value_json = excluded.value_json, updated_at_ms = excluded.updated_at_ms"
            ).useStmt { s ->
                s.bindText(1, VERSION_SETTING_KEY)
                s.bindText(2, VERSION.toString())
                s.bindLong(3, System.currentTimeMillis())
                s.step()
            }
            c.execSQL("RELEASE pr_log_upgrade;")
        } catch (t: Throwable) {
            runCatching { c.execSQL("ROLLBACK TO pr_log_upgrade;"); c.execSQL("RELEASE pr_log_upgrade;") }
            throw t
        }
    }

    /**
     * Replays sets with [PrRule] and rewrites their events: all of them, one lifter, one exercise
     * (every lifter), or one (lifter, exercise). Call inside the caller's transaction.
     */
    internal fun rebuildUnlocked(c: SQLiteConnection, userId: String? = null, exerciseId: String? = null) {
        val where = buildList {
            if (userId != null) add("user_id = ?")
            if (exerciseId != null) add("exercise_id = ?")
        }
        val setWhere = where.map { "sl.$it" } + "sl.user_id IS NOT NULL" + liveSet("sl")
        val whereSql = if (where.isEmpty()) "" else " WHERE " + where.joinToString(" AND ")
        fun bindFilters(s: androidx.sqlite.SQLiteStatement) {
            var i = 1
            if (userId != null) s.bindText(i++, userId)
            if (exerciseId != null) s.bindText(i, exerciseId)
        }
        c.prepare("DELETE FROM pr_events$whereSql").useStmt { s -> bindFilters(s); s.step() }

        val best = HashMap<Pair<String, String>, PrRule.Best>()
        c.prepare(
            "SELECT sl.id, sl.session_id, sl.user_id, sl.exercise_id, sl.mode, sl.modifier_pct, sl.weight_lb, " +
                "sl.reps_completed, ${utcSql("sl.timestamp")} AS ts, ${isBodyweightSql("e.accessory")} " +
                "FROM set_logs sl LEFT JOIN exercises e ON e.id = sl.exercise_id WHERE " + setWhere.joinToString(" AND ") +
                " ORDER BY ts, sl.id"
        ).useStmt { s ->
            bindFilters(s)
            c.prepare(INSERT_SQL).useStmt { ins ->
                while (s.step()) {
                    val key = s.getText(2) to s.getText(3)
                    val set = LoggedSet(
                        setLogId = s.getText(0), sessionId = s.getText(1), userId = key.first,
                        exerciseId = key.second, mode = s.getText(4), modifierPct = s.getInt(5),
                        weightLb = s.getDouble(6), reps = s.getInt(7), timestamp = s.getText(8)
                    )
                    val outcome = PrRule.evaluate(best[key], set.weightLb, set.reps, bodyweight = s.getLong(9) != 0L)
                    if (outcome.kind != null) {
                        best[key] = PrRule.Best(set.weightLb, set.reps)
                        bindInsert(ins, set, outcome)
                        ins.step()
                        ins.reset()
                        ins.clearBindings()
                    }
                }
            }
        }
    }

    /** Deleted sets, and sets of deleted workouts, never count (history edits, §13). */
    private fun liveSet(table: String) = "$table.deleted_at_ms IS NULL AND NOT EXISTS " +
        "(SELECT 1 FROM workout_sessions ws WHERE ws.id = $table.session_id AND ws.deleted_at_ms IS NOT NULL)"

    internal data class LoggedSet(
        val setLogId: String,
        val sessionId: String,
        val userId: String,
        val exerciseId: String,
        val mode: String,
        val modifierPct: Int,
        val weightLb: Double,
        val reps: Int,
        val timestamp: String
    )

    /**
     * Live logging, called after [set] is inserted: evaluates it against the lifter's current best and
     * writes its event, if any. If another set of the pair sorts after it in replay order (a synced
     * set dated ahead, or the clock moved back), the pair is replayed instead, so live logging and
     * a rebuild always agree. If the exercise was marked for a replay, that replay already covers the
     * new set, so its stored event is the answer.
     */
    internal fun recordUnlocked(c: SQLiteConnection, set: LoggedSet): PrRule.Outcome {
        val exerciseMarked = c.prepare("SELECT 1 FROM pr_log_stale WHERE exercise_id = ?").useStmt { s ->
            s.bindText(1, set.exerciseId)
            s.step()
        }
        replayMarkedUnlocked(c)
        if (exerciseMarked) return storedOutcomeUnlocked(c, set.setLogId)
        val sortsLast = c.prepare(
            "SELECT 1 FROM set_logs WHERE user_id = ? AND exercise_id = ? AND id != ? " +
                "AND (${utcSql("timestamp")} > ${utcSql("?4")} OR (${utcSql("timestamp")} = ${utcSql("?4")} AND id > ?5)) " +
                "AND ${liveSet("set_logs")} LIMIT 1"
        ).useStmt { s ->
            s.bindText(1, set.userId); s.bindText(2, set.exerciseId); s.bindText(3, set.setLogId)
            s.bindText(4, set.timestamp); s.bindText(5, set.setLogId)
            !s.step()
        }
        if (!sortsLast) {
            rebuildUnlocked(c, set.userId, set.exerciseId)
            return storedOutcomeUnlocked(c, set.setLogId)
        }
        val current = currentBestUnlocked(c, set.userId, set.exerciseId)
        val outcome = PrRule.evaluate(current, set.weightLb, set.reps, isBodyweightUnlocked(c, set.exerciseId))
        if (outcome.kind != null) {
            c.prepare(INSERT_SQL).useStmt { s -> bindInsert(s, set, outcome); s.step() }
        }
        return outcome
    }

    /** The outcome a replay stored for [setLogId]: its event's kind and previous best, or none. */
    private fun storedOutcomeUnlocked(c: SQLiteConnection, setLogId: String): PrRule.Outcome =
        c.prepare("SELECT kind, prev_weight_lb, prev_reps FROM pr_events WHERE set_log_id = ?").useStmt { s ->
            s.bindText(1, setLogId)
            if (!s.step()) PrRule.Outcome(null, null)
            else PrRule.Outcome(s.getText(0), if (s.isNull(1)) null else PrRule.Best(s.getDouble(1), s.getInt(2)))
        }

    /**
     * The latest event in replay order: each event beat the one before it by [PrRule], so the latest
     * is the best by that same rule (sorting by raw weight could disagree within its tolerance).
     */
    internal fun currentBestUnlocked(c: SQLiteConnection, userId: String, exerciseId: String): PrRule.Best? =
        c.prepare(
            "SELECT weight_lb, reps FROM pr_events WHERE user_id = ? AND exercise_id = ? " +
                "ORDER BY ${utcSql("achieved_at")} DESC, set_log_id DESC LIMIT 1"
        ).useStmt { s ->
            s.bindText(1, userId)
            s.bindText(2, exerciseId)
            if (s.step()) PrRule.Best(s.getDouble(0), s.getInt(1)) else null
        }

    private const val INSERT_SQL = """
        INSERT OR REPLACE INTO pr_events(
            id, user_id, exercise_id, session_id, set_log_id, kind, weight_lb, reps, mode,
            modifier_pct, prev_weight_lb, prev_reps, achieved_at, achieved_at_ms
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
    """

    private fun bindInsert(s: androidx.sqlite.SQLiteStatement, set: LoggedSet, outcome: PrRule.Outcome) {
        s.bindText(1, UUID.randomUUID().toString())
        s.bindText(2, set.userId)
        s.bindText(3, set.exerciseId)
        s.bindText(4, set.sessionId)
        s.bindText(5, set.setLogId)
        s.bindText(6, outcome.kind!!)
        s.bindDouble(7, set.weightLb)
        s.bindInt(8, set.reps)
        s.bindText(9, set.mode)
        s.bindInt(10, set.modifierPct)
        val prev = outcome.previous
        if (prev != null) s.bindDouble(11, prev.weightLb) else s.bindNull(11)
        if (prev != null) s.bindInt(12, prev.reps) else s.bindNull(12)
        s.bindText(13, set.timestamp)
        s.bindLong(14, IsoTime.parseUtcMs(set.timestamp))
    }
}

/**
 * The PR rule (docs/history-design.md §2): a set with at least one rep is a new best for its
 * (lifter, exercise) when it is heavier than the current best, or the same top weight for more
 * reps. The weight is the base weight the lifter set, whatever the mode. A bodyweight exercise
 * (accessory BODYWEIGHT) compares reps only, whatever weight its sets carry. The first counted
 * set is a "first", not a PR.
 */
object PrRule {
    data class Best(val weightLb: Double, val reps: Int)

    /** [kind] is [PrLog.KIND_PR], [PrLog.KIND_FIRST] or null (not a new best); [previous] is the best it beat. */
    data class Outcome(val kind: String?, val previous: Best?)

    private const val WEIGHT_EPSILON = 1e-6

    fun evaluate(current: Best?, weightLb: Double, reps: Int, bodyweight: Boolean = false): Outcome {
        if (reps < 1 || weightLb.isNaN() || weightLb < 0.0) return Outcome(null, current)
        if (current == null) return Outcome(PrLog.KIND_FIRST, null)
        if (bodyweight) return Outcome(if (reps > current.reps) PrLog.KIND_PR else null, current)
        val heavier = weightLb > current.weightLb + WEIGHT_EPSILON
        val sameWeight = kotlin.math.abs(weightLb - current.weightLb) <= WEIGHT_EPSILON
        return if (heavier || (sameWeight && reps > current.reps)) {
            Outcome(PrLog.KIND_PR, current)
        } else {
            Outcome(null, current)
        }
    }
}
