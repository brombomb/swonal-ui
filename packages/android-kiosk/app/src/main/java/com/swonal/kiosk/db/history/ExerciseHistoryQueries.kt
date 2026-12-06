package com.swonal.kiosk.db.history

import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.model.Accessories
import com.swonal.kiosk.util.IsoTime
import java.util.Locale

// Exercises tab and exercise history page (docs/history-design.md §8). Same rules as HistoryQueries.kt:
// a set belongs to COALESCE(sl.user_id, ws.user_id); deleted sets/workouts never count; nothing reads
// workout_sessions.total_volume or personal_records. Deleted exercises still show (their sets are history),
// and a merged exercise's sets already point at the exercise it was merged into, so they show under its name.

/**
 * ws.started_at in one exact format, as HistoryQueries.kt reads it, so text order is time order even for a
 * timestamp stored with an offset or without milliseconds (a JSON restore). NULL when unparseable.
 */
private const val STARTED_AT = "strftime('%Y-%m-%dT%H:%M:%fZ', ws.started_at)"

/**
 * "This lifter's live sets" (aliases sl, ws, ex): bind the lifter first. Mirrors HistoryQueries.kt's private
 * fragment, and also leaves out workouts whose start can't be parsed (they can't be placed in time).
 */
private const val LIFTER_SETS = """
    FROM set_logs sl
    JOIN workout_sessions ws ON ws.id = sl.session_id
    LEFT JOIN exercises ex ON ex.id = sl.exercise_id
    WHERE COALESCE(sl.user_id, ws.user_id) = ?
      AND sl.deleted_at_ms IS NULL AND ws.deleted_at_ms IS NULL
      AND $STARTED_AT IS NOT NULL
"""

/** One exercise the lifter has done, for the Exercises tab. */
data class ExerciseListItem(
    val exerciseId: String,
    /** The exercise's current name; null only if its row is gone. */
    val name: String?,
    /** The catalog's muscle group (see [HistoryRules.displayMuscleGroup]). */
    val muscleGroup: String?,
    val lastDoneMs: Long,
    val timesDone: Int
) {
    val displayGroup: String get() = HistoryRules.displayMuscleGroup(muscleGroup)
}

/** The exercise history page's header. Weights are base weights (what the lifter set), in lb. */
data class ExerciseHistoryHeader(
    val exerciseId: String,
    val name: String?,
    val muscleGroup: String?,
    /** Bodyweight exercises are shown and compared by reps. */
    val bodyweight: Boolean,
    /** The current record from the PR log, or null before the first counted set. */
    val pr: PrRule.Best?,
    /** Best set in each non-Standard mode used, heaviest first. Information only: these are not PRs. */
    val modeBests: List<ModeBest>,
    val timesDone: Int,
    val firstDoneMs: Long?
)

data class ModeBest(val mode: String, val best: PrRule.Best)

/** One workout in an exercise's history: only that lifter's live sets of that exercise count. */
data class ExerciseWorkoutEntry(
    val sessionId: String,
    /** The routine's name, or null for a Free Lift. */
    val routineName: String?,
    val startMs: Long,
    val sets: Int,
    val reps: Int,
    val volumeLb: Double,
    /** The best set by [ExerciseHistoryRules.bestSet]; null if no set had a rep. */
    val best: PrRule.Best?,
    val bestMode: String?,
    /** True when the PR log has a PR (not a "first") from this workout. */
    val hadPr: Boolean
)

/** Opaque position after the last entry of a page: pass it back to load the next one. */
data class ExerciseHistoryCursor(val startedAtIso: String, val sessionId: String)

data class ExerciseHistoryPage(val entries: List<ExerciseWorkoutEntry>, val next: ExerciseHistoryCursor?)

/** Pure rules for the exercise page, kept apart from SQL so they can be unit-tested. */
object ExerciseHistoryRules {
    const val PAGE_SIZE = 20
    private const val WEIGHT_EPSILON = 1e-6

    /** One logged set, as the best-set rule sees it. */
    data class SetRow(val weightLb: Double, val reps: Int, val mode: String)

    fun isStandardMode(mode: String): Boolean = mode.trim().equals("standard", ignoreCase = true)

    /**
     * The best-set order (design §3): heaviest weight, more reps break a tie; for a [bodyweight]
     * exercise, most reps, more weight breaks a tie (a bodyweight move can still be logged with a
     * load). Same order as workout detail. Positive when [a] is better.
     */
    fun compare(a: SetRow, b: SetRow, bodyweight: Boolean): Int {
        val weight = if (kotlin.math.abs(a.weightLb - b.weightLb) <= WEIGHT_EPSILON) 0 else a.weightLb.compareTo(b.weightLb)
        val reps = a.reps.compareTo(b.reps)
        return if (bodyweight) (if (reps != 0) reps else weight) else (if (weight != 0) weight else reps)
    }

    /** The best set by [compare]; sets with no rep never count, and the earliest wins a full tie. */
    fun bestSet(sets: List<SetRow>, bodyweight: Boolean): SetRow? {
        var best: SetRow? = null
        for (s in sets) {
            if (s.reps < 1) continue
            if (best == null || compare(s, best, bodyweight) > 0) best = s
        }
        return best
    }

    /** Best per non-Standard mode, heaviest first (ties by mode name, so the order is stable). */
    fun modeBests(sets: List<SetRow>, bodyweight: Boolean): List<ModeBest> =
        sets.filter { !isStandardMode(it.mode) }
            .groupBy { it.mode.trim().lowercase(Locale.US) }
            .mapNotNull { (_, rows) -> bestSet(rows, bodyweight)?.let { ModeBest(it.mode.trim(), PrRule.Best(it.weightLb, it.reps)) } }
            .sortedWith { a, b ->
                val byBest = compare(SetRow(b.best.weightLb, b.best.reps, b.mode), SetRow(a.best.weightLb, a.best.reps, a.mode), bodyweight)
                if (byBest != 0) byBest else a.mode.lowercase(Locale.US).compareTo(b.mode.lowercase(Locale.US))
            }

    /** "eccentric" → "Eccentric", "smart_flex" → "Smart Flex"; unknown modes keep their own words. */
    fun modeLabel(mode: String): String =
        mode.trim().split('_', ' ').filter { it.isNotEmpty() }.joinToString(" ") { word ->
            word.lowercase(Locale.US).replaceFirstChar { it.titlecase(Locale.US) }
        }.ifEmpty { mode }

    /**
     * Bodyweight is the exercise's accessory (`BODYWEIGHT`), as the PR log decides it, whatever
     * weight its sets carry. A weighted exercise logged at 0 lb still picks the same best set,
     * since equal weights fall back to reps.
     */
    fun isBodyweight(accessory: String?): Boolean =
        // Trims the same characters as PrLog's SQL check (a REST edit can store " bodyweight "), so the two agree.
        accessory?.trim(' ', '\t', '\n', '\r').equals(Accessories.BODYWEIGHT, ignoreCase = true)
}

/** Every exercise the lifter has a live set of, most recently done first (ties by name). */
suspend fun SwonalDatabase.historyExercises(userId: String): List<ExerciseListItem> = withDb { c ->
    c.prepare(
        """
        SELECT sl.exercise_id, ex.name, ex.muscle_group, MAX($STARTED_AT), COUNT(DISTINCT ws.id)
        $LIFTER_SETS
        GROUP BY sl.exercise_id
        ORDER BY MAX($STARTED_AT) DESC, ex.name COLLATE NOCASE ASC, sl.exercise_id ASC
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, userId)
        val out = ArrayList<ExerciseListItem>()
        while (s.step()) {
            out += ExerciseListItem(
                exerciseId = s.getText(0),
                name = getNullableText(s, 1),
                muscleGroup = getNullableText(s, 2),
                lastDoneMs = IsoTime.parseUtcMs(s.getText(3)),
                timesDone = s.getInt(4)
            )
        }
        out
    }
}

/**
 * The header of [exerciseId]'s page for the lifter. The PR is the latest live event in the PR log:
 * each event beats the one before it by the log's own rule (PrRule, which treats bodyweight
 * differently), so the latest is the record, as in PrLog.currentBestUnlocked, in the same time order
 * (the instant, whatever achieved_at's stored format). A deleted set's event no longer counts, so the
 * earlier record shows until the log is rebuilt.
 */
suspend fun SwonalDatabase.exerciseHistoryHeader(userId: String, exerciseId: String): ExerciseHistoryHeader = withDb { c ->
    // An exercise whose bodyweight class changed is replayed before its events are read (as PrLogQueries does).
    PrLog.replayMarkedUnlocked(c)
    var name: String? = null
    var group: String? = null
    var accessory: String? = null
    c.prepare("SELECT name, muscle_group, accessory FROM exercises WHERE id = ?").useStmt { s ->
        s.bindText(1, exerciseId)
        if (s.step()) {
            name = getNullableText(s, 0)
            group = getNullableText(s, 1)
            accessory = getNullableText(s, 2)
        }
    }

    var timesDone = 0
    var firstMs: Long? = null
    c.prepare("SELECT COUNT(DISTINCT ws.id), MIN($STARTED_AT) $LIFTER_SETS AND sl.exercise_id = ?").useStmt { s ->
        s.bindText(1, userId)
        s.bindText(2, exerciseId)
        if (s.step()) {
            timesDone = s.getInt(0)
            firstMs = getNullableText(s, 1)?.let { IsoTime.parseUtcMs(it) }
        }
    }
    val bodyweight = ExerciseHistoryRules.isBodyweight(accessory)

    val pr = c.prepare(
        """
        SELECT pe.weight_lb, pe.reps
        FROM pr_events pe
        JOIN set_logs sl ON sl.id = pe.set_log_id
        JOIN workout_sessions ws ON ws.id = sl.session_id
        WHERE pe.user_id = ? AND pe.exercise_id = ?
          AND sl.deleted_at_ms IS NULL AND ws.deleted_at_ms IS NULL
        ORDER BY COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', pe.achieved_at), pe.achieved_at) DESC, pe.set_log_id DESC
        LIMIT 1
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, userId)
        s.bindText(2, exerciseId)
        if (s.step()) PrRule.Best(s.getDouble(0), s.getInt(1)) else null
    }

    val modeRows = ArrayList<ExerciseHistoryRules.SetRow>()
    c.prepare(
        "SELECT sl.weight_lb, sl.reps_completed, sl.mode $LIFTER_SETS AND sl.exercise_id = ? " +
            "AND sl.reps_completed >= 1 AND LOWER(TRIM(sl.mode)) <> 'standard'"
    ).useStmt { s ->
        s.bindText(1, userId)
        s.bindText(2, exerciseId)
        while (s.step()) modeRows += ExerciseHistoryRules.SetRow(s.getDouble(0), s.getInt(1), s.getText(2))
    }

    ExerciseHistoryHeader(
        exerciseId = exerciseId,
        name = name,
        muscleGroup = group,
        bodyweight = bodyweight,
        pr = pr,
        modeBests = ExerciseHistoryRules.modeBests(modeRows, bodyweight),
        timesDone = timesDone,
        firstDoneMs = firstMs
    )
}

/**
 * The workouts in which the lifter did [exerciseId], newest first, [limit] at a time. Pass the
 * previous page's [ExerciseHistoryPage.next] as [after] for the next page (keyset paging on
 * (started_at, id), so rows never repeat or skip between pages).
 */
suspend fun SwonalDatabase.exerciseHistoryWorkouts(
    userId: String,
    exerciseId: String,
    after: ExerciseHistoryCursor? = null,
    limit: Int = ExerciseHistoryRules.PAGE_SIZE
): ExerciseHistoryPage = withDb { c ->
    PrLog.replayMarkedUnlocked(c)
    val pageSize = limit.coerceAtLeast(1)
    data class Row(val id: String, val routine: String?, val startedAt: String, val sets: Int, val reps: Int, val volume: Double, val pr: Boolean)

    val rows = ArrayList<Row>()
    c.prepare(
        """
        SELECT ws.id, wt.name, $STARTED_AT, COUNT(*), COALESCE(SUM(sl.reps_completed), 0), COALESCE(SUM(sl.volume_lb), 0.0),
               EXISTS(SELECT 1 FROM pr_events pe JOIN set_logs ps ON ps.id = pe.set_log_id
                      WHERE pe.session_id = ws.id AND pe.user_id = ? AND pe.exercise_id = sl.exercise_id
                        AND pe.kind = '${PrLog.KIND_PR}' AND ps.deleted_at_ms IS NULL)
        FROM set_logs sl
        JOIN workout_sessions ws ON ws.id = sl.session_id
        LEFT JOIN workout_templates wt ON wt.id = ws.template_id
        WHERE COALESCE(sl.user_id, ws.user_id) = ?
          AND sl.deleted_at_ms IS NULL AND ws.deleted_at_ms IS NULL
          AND sl.exercise_id = ?
          AND $STARTED_AT IS NOT NULL
          ${if (after != null) "AND ($STARTED_AT < ? OR ($STARTED_AT = ? AND ws.id < ?))" else ""}
        GROUP BY ws.id
        ORDER BY $STARTED_AT DESC, ws.id DESC
        LIMIT ?
        """.trimIndent()
    ).useStmt { s ->
        var i = 1
        s.bindText(i++, userId)
        s.bindText(i++, userId)
        s.bindText(i++, exerciseId)
        if (after != null) {
            s.bindText(i++, after.startedAtIso)
            s.bindText(i++, after.startedAtIso)
            s.bindText(i++, after.sessionId)
        }
        // One extra row says whether there is another page.
        s.bindInt(i, pageSize + 1)
        while (s.step()) {
            rows += Row(s.getText(0), getNullableText(s, 1), s.getText(2), s.getInt(3), s.getInt(4), s.getDouble(5), s.getInt(6) != 0)
        }
    }
    val hasMore = rows.size > pageSize
    val page = if (hasMore) rows.subList(0, pageSize) else rows

    val setsBySession = HashMap<String, MutableList<ExerciseHistoryRules.SetRow>>()
    if (page.isNotEmpty()) {
        val marks = page.joinToString(",") { "?" }
        // Oldest set first (by instant, then id, as the PR log replays them), so bestSet's earliest-wins tie holds.
        c.prepare(
            "SELECT sl.session_id, sl.weight_lb, sl.reps_completed, sl.mode $LIFTER_SETS AND sl.exercise_id = ? AND sl.session_id IN ($marks) " +
                "ORDER BY COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', sl.timestamp), sl.timestamp), sl.id"
        ).useStmt { s ->
            s.bindText(1, userId)
            s.bindText(2, exerciseId)
            page.forEachIndexed { idx, r -> s.bindText(3 + idx, r.id) }
            while (s.step()) {
                setsBySession.getOrPut(s.getText(0)) { ArrayList() } +=
                    ExerciseHistoryRules.SetRow(s.getDouble(1), s.getInt(2), s.getText(3))
            }
        }
    }

    val accessory = c.prepare("SELECT accessory FROM exercises WHERE id = ?").useStmt { s ->
        s.bindText(1, exerciseId)
        if (s.step()) getNullableText(s, 0) else null
    }
    val bodyweight = ExerciseHistoryRules.isBodyweight(accessory)
    val entries = page.map { r ->
        val best = ExerciseHistoryRules.bestSet(setsBySession[r.id].orEmpty(), bodyweight)
        ExerciseWorkoutEntry(
            sessionId = r.id,
            routineName = r.routine,
            startMs = IsoTime.parseUtcMs(r.startedAt),
            sets = r.sets,
            reps = r.reps,
            volumeLb = r.volume,
            best = best?.let { PrRule.Best(it.weightLb, it.reps) },
            bestMode = best?.mode,
            hadPr = r.pr
        )
    }
    val last = page.lastOrNull()
    ExerciseHistoryPage(entries, if (hasMore && last != null) ExerciseHistoryCursor(last.startedAt, last.id) else null)
}
