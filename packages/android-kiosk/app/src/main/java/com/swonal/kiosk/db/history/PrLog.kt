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
    internal const val VERSION = 1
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
    }

    /** One-time replay of every set when [VERSION] is new to this database. Runs at open. */
    internal fun upgradeIfNeededUnlocked(c: SQLiteConnection) {
        val stored = c.prepare("SELECT value_json FROM app_settings WHERE key = ?").useStmt { s ->
            s.bindText(1, VERSION_SETTING_KEY)
            if (s.step()) s.getText(0) else null
        }
        if (stored == VERSION.toString()) return
        c.execSQL("SAVEPOINT pr_log_upgrade;")
        try {
            rebuildUnlocked(c)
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
        val whereSql = if (where.isEmpty()) "" else " WHERE " + where.joinToString(" AND ")
        fun bindFilters(s: androidx.sqlite.SQLiteStatement) {
            var i = 1
            if (userId != null) s.bindText(i++, userId)
            if (exerciseId != null) s.bindText(i, exerciseId)
        }
        c.prepare("DELETE FROM pr_events$whereSql").useStmt { s -> bindFilters(s); s.step() }

        val best = HashMap<Pair<String, String>, PrRule.Best>()
        c.prepare(
            "SELECT id, session_id, user_id, exercise_id, mode, modifier_pct, weight_lb, reps_completed, timestamp " +
                "FROM set_logs WHERE " + (where + "user_id IS NOT NULL" + LIVE_SET).joinToString(" AND ") +
                " ORDER BY timestamp, id"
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
                    val outcome = PrRule.evaluate(best[key], set.weightLb, set.reps)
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
    private const val LIVE_SET = "set_logs.deleted_at_ms IS NULL AND NOT EXISTS " +
        "(SELECT 1 FROM workout_sessions ws WHERE ws.id = set_logs.session_id AND ws.deleted_at_ms IS NOT NULL)"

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
     * a rebuild always agree.
     */
    internal fun recordUnlocked(c: SQLiteConnection, set: LoggedSet): PrRule.Outcome {
        val sortsLast = c.prepare(
            "SELECT 1 FROM set_logs WHERE user_id = ? AND exercise_id = ? AND id != ? " +
                "AND (timestamp > ? OR (timestamp = ? AND id > ?)) AND $LIVE_SET LIMIT 1"
        ).useStmt { s ->
            s.bindText(1, set.userId); s.bindText(2, set.exerciseId); s.bindText(3, set.setLogId)
            s.bindText(4, set.timestamp); s.bindText(5, set.timestamp); s.bindText(6, set.setLogId)
            !s.step()
        }
        if (!sortsLast) {
            rebuildUnlocked(c, set.userId, set.exerciseId)
            return c.prepare("SELECT kind, prev_weight_lb, prev_reps FROM pr_events WHERE set_log_id = ?").useStmt { s ->
                s.bindText(1, set.setLogId)
                if (!s.step()) PrRule.Outcome(null, null)
                else PrRule.Outcome(s.getText(0), if (s.isNull(1)) null else PrRule.Best(s.getDouble(1), s.getInt(2)))
            }
        }
        val current = currentBestUnlocked(c, set.userId, set.exerciseId)
        val outcome = PrRule.evaluate(current, set.weightLb, set.reps)
        if (outcome.kind != null) {
            c.prepare(INSERT_SQL).useStmt { s -> bindInsert(s, set, outcome); s.step() }
        }
        return outcome
    }

    /**
     * The latest event in replay order: each event beat the one before it by [PrRule], so the latest
     * is the best by that same rule (sorting by raw weight could disagree within its tolerance).
     */
    internal fun currentBestUnlocked(c: SQLiteConnection, userId: String, exerciseId: String): PrRule.Best? =
        c.prepare(
            "SELECT weight_lb, reps FROM pr_events WHERE user_id = ? AND exercise_id = ? " +
                "ORDER BY achieved_at DESC, set_log_id DESC LIMIT 1"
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
 * reps. Bodyweight sets (weight 0) therefore compare reps only. The weight is the base weight
 * the lifter set, whatever the mode. The first counted set is a "first", not a PR.
 */
object PrRule {
    data class Best(val weightLb: Double, val reps: Int)

    /** [kind] is [PrLog.KIND_PR], [PrLog.KIND_FIRST] or null (not a new best); [previous] is the best it beat. */
    data class Outcome(val kind: String?, val previous: Best?)

    private const val WEIGHT_EPSILON = 1e-6

    fun evaluate(current: Best?, weightLb: Double, reps: Int): Outcome {
        if (reps < 1 || weightLb.isNaN() || weightLb < 0.0) return Outcome(null, current)
        if (current == null) return Outcome(PrLog.KIND_FIRST, null)
        val heavier = weightLb > current.weightLb + WEIGHT_EPSILON
        val sameWeight = kotlin.math.abs(weightLb - current.weightLb) <= WEIGHT_EPSILON
        return if (heavier || (sameWeight && reps > current.reps)) {
            Outcome(PrLog.KIND_PR, current)
        } else {
            Outcome(null, current)
        }
    }
}
