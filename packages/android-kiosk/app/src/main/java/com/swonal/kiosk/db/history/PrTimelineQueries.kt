package com.swonal.kiosk.db.history

import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.model.ModeCombos
import com.swonal.kiosk.model.BarWeight
import com.swonal.kiosk.model.Units
import java.util.Locale
import java.util.TimeZone

/** One row of the PR timeline (design §9): a PR-log event with its exercise as it is named now. */
data class PrTimelineEntry(
    val eventId: String,
    val sessionId: String,
    val exerciseId: String,
    /** Null only if the exercise row is gone. */
    val exerciseName: String?,
    /**
     * The catalog says bodyweight (accessory `BODYWEIGHT`): the PR rule compares reps only
     * ([PrRule.evaluate] with `bodyweight = true`), so the gain is reps whatever the weight.
     */
    val bodyweight: Boolean,
    val isFirst: Boolean,
    /** The base weight the lifter set, whatever the mode. */
    val weightLb: Double,
    val reps: Int,
    val mode: String,
    val prevWeightLb: Double?,
    val prevReps: Int?,
    val achievedAtMs: Long
)

/** What a PR beat the previous record by: more weight, or more reps (same weight, or a bodyweight exercise). */
sealed class PrGain {
    data class Weight(val lb: Double) : PrGain()
    data class Reps(val reps: Int) : PrGain()
}

/** One month of the timeline ([monthKey] is yyyymm in the kiosk's time zone), newest entries first. */
data class PrMonth(val monthKey: Int, val entries: List<PrTimelineEntry>)

/**
 * The lifter's PR-log events, newest first; `first` events only when [includeFirsts], one exercise
 * only when [exerciseId] is set. Events whose set or workout is deleted are skipped. Reads only
 * `pr_events` (never `personal_records`).
 */
suspend fun SwonalDatabase.prTimeline(
    userId: String,
    includeFirsts: Boolean = true,
    exerciseId: String? = null
): List<PrTimelineEntry> = withDb { c ->
    // Like every PR-log reader: first replay exercises whose bodyweight flag changed since the last read.
    PrLog.replayMarkedUnlocked(c)
    c.prepare(
        """
        SELECT pe.id, pe.session_id, pe.exercise_id, ex.name, ex.accessory, pe.kind, pe.weight_lb, pe.reps,
               pe.mode, pe.prev_weight_lb, pe.prev_reps, pe.achieved_at_ms
        FROM pr_events pe
        JOIN set_logs sl ON sl.id = pe.set_log_id
        JOIN workout_sessions ws ON ws.id = pe.session_id
        LEFT JOIN exercises ex ON ex.id = pe.exercise_id
        WHERE pe.user_id = ?1
          AND COALESCE(sl.user_id, ws.user_id) = ?1
          AND sl.deleted_at_ms IS NULL AND ws.deleted_at_ms IS NULL
        """.trimIndent() +
            (if (includeFirsts) "" else "\n  AND pe.kind = '${PrLog.KIND_PR}'") +
            (if (exerciseId != null) "\n  AND pe.exercise_id = ?2" else "") +
            // Newest first in the PR log's replay order (timestamp, then set id), so events in the same
            // millisecond still list the later record above the one it beat.
            "\nORDER BY pe.achieved_at DESC, pe.set_log_id DESC"
    ).useStmt { s ->
        s.bindText(1, userId)
        if (exerciseId != null) s.bindText(2, exerciseId)
        val out = ArrayList<PrTimelineEntry>()
        while (s.step()) {
            val weight = s.getDouble(6)
            out += PrTimelineEntry(
                eventId = s.getText(0),
                sessionId = s.getText(1),
                exerciseId = s.getText(2),
                exerciseName = getNullableText(s, 3),
                bodyweight = PrTimelineRules.isBodyweight(getNullableText(s, 4)),
                isFirst = s.getText(5) == PrLog.KIND_FIRST,
                weightLb = weight,
                reps = s.getInt(7),
                mode = s.getText(8),
                prevWeightLb = if (s.isNull(9)) null else s.getDouble(9),
                prevReps = if (s.isNull(10)) null else s.getInt(10),
                achievedAtMs = s.getLong(11)
            )
        }
        out
    }
}

/** Pure PR-timeline rules, kept apart from SQL and views so they can be unit-tested. */
object PrTimelineRules {
    private const val WEIGHT_EPSILON = 1e-6

    /**
     * Same test as the PR log's replay (`UPPER(TRIM(accessory, char(32, 9, 10, 13))) = 'BODYWEIGHT'`):
     * only space, tab, LF and CR are trimmed, so the timeline and the PR log never disagree.
     */
    fun isBodyweight(accessory: String?): Boolean =
        accessory?.trim(' ', '\t', '\n', '\r').equals("BODYWEIGHT", ignoreCase = true)

    /**
     * What [e] gained over the record it beat, following [PrRule]: a bodyweight exercise gains reps
     * (even at a lower weight); otherwise weight first, then reps at the same weight. Null for a
     * first, or an event with no gain.
     */
    fun gain(e: PrTimelineEntry): PrGain? {
        if (e.isFirst) return null
        if (e.bodyweight) {
            val repsDelta = e.reps - (e.prevReps ?: return null)
            return if (repsDelta > 0) PrGain.Reps(repsDelta) else null
        }
        val prevWeight = e.prevWeightLb ?: return null
        val weightDelta = e.weightLb - prevWeight
        if (weightDelta > WEIGHT_EPSILON) return PrGain.Weight(weightDelta)
        val prevReps = e.prevReps ?: return null
        val repsDelta = e.reps - prevReps
        return if (repsDelta > 0 && weightDelta >= -WEIGHT_EPSILON) PrGain.Reps(repsDelta) else null
    }

    /**
     * The record as the row shows it, in [unit]: "185 lb (+10)", "185 lb × 8 (+2 reps)" when only
     * reps went up, "15 reps (+3)" for a set with no added weight, and no "(…)" for a first. A
     * bodyweight move done with added weight shows its weight and reps ("20 lb × 16 (+1 rep)", or
     * "20 lb × 5" for a first), so neither is hidden. Weight gains are the difference of the shown
     * weights, so a kg row never reads "60 kg (+0)". A Smart Bar move ([bar]) shows bar totals,
     * "370 lb total (+20)" ([BarWeight]).
     */
    fun recordText(e: PrTimelineEntry, unit: String, bar: Boolean = false): String {
        val label = BarWeight.unitWord(unit, bar)
        val gain = gain(e)
        val weight = { lb: Double -> Units.formatDisplayWeight(BarWeight.shownLb(lb, bar), unit, exact = true) }
        fun fmt(v: Double) = String.format(Locale.US, "%.1f", v).removeSuffix(".0")
        val shownWeight = "${fmt(weight(e.weightLb))} $label"
        val repsOnly = e.weightLb <= WEIGHT_EPSILON
        val base = when {
            repsOnly -> "${e.reps} ${if (e.reps == 1) "rep" else "reps"}"
            // A bodyweight record is its reps, so even a first shows them beside the added weight.
            gain is PrGain.Reps || e.bodyweight -> "$shownWeight × ${e.reps}"
            else -> shownWeight
        }
        val suffix = when (gain) {
            null -> ""
            is PrGain.Reps -> if (repsOnly) " (+${gain.reps})" else " (+${gain.reps} ${if (gain.reps == 1) "rep" else "reps"})"
            is PrGain.Weight -> {
                val delta = weight(e.weightLb) - weight(e.prevWeightLb ?: e.weightLb)
                if (delta <= 0.0) "" else " (+${fmt(delta)})"
            }
        }
        return base + suffix
    }

    /** A small tag for non-Standard modes ("Chains + Burnout" for a combined one); unknown modes show their raw name (design §2). */
    fun modeTag(mode: String?): String? {
        val raw = mode?.trim().orEmpty()
        return when (raw.lowercase(Locale.US)) {
            "", "standard" -> null
            "eccentric" -> "Eccentric"
            "chains" -> "Chains"
            "spotter" -> "Spotter"
            "burnout" -> "Burnout"
            "smart_flex" -> "Smart Flex"
            else -> if (ModeCombos.isComposite(raw)) ModeCombos.label(raw) else raw
        }
    }

    /** yyyymm of [epochMs] in [tz]. */
    fun monthKey(epochMs: Long, tz: TimeZone): Int = HistoryCalendar.dayKey(epochMs, tz) / 100

    /** Groups newest-first [entries] into months, newest month first, keeping the entries' order. */
    fun byMonth(entries: List<PrTimelineEntry>, tz: TimeZone): List<PrMonth> {
        val months = LinkedHashMap<Int, MutableList<PrTimelineEntry>>()
        entries.forEach { months.getOrPut(monthKey(it.achievedAtMs, tz)) { ArrayList() } += it }
        return months.entries.sortedByDescending { it.key }.map { PrMonth(it.key, it.value) }
    }

    /** The exercises in [entries] for the filter, by name (case-insensitive), unnamed last. */
    fun exercises(entries: List<PrTimelineEntry>): List<Pair<String, String?>> =
        entries.associate { it.exerciseId to it.exerciseName }.toList()
            .sortedWith(compareBy<Pair<String, String?>>({ it.second == null }, { it.second?.lowercase(Locale.US) }, { it.first }))

    /** What the tab lists: firsts only when [showFirsts], one exercise when [exerciseId] is set. */
    fun visible(entries: List<PrTimelineEntry>, exerciseId: String?, showFirsts: Boolean): List<PrTimelineEntry> =
        entries.filter { (showFirsts || !it.isFirst) && (exerciseId == null || it.exerciseId == exerciseId) }
}
