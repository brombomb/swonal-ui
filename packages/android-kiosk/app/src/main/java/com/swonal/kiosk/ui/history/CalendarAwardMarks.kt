package com.swonal.kiosk.ui.history

import com.swonal.kiosk.achievements.AwardState
import com.swonal.kiosk.history.HistoryCalendar
import java.util.TimeZone

/**
 * Which History calendar days get an award medal (pure, unit-tested). A day has a medal when the
 * lifter earned at least one award in a workout that started on it, by the local date of that
 * workout's start in the calendar's time zone (the same day keys as the grid's cells).
 */
internal object CalendarAwardMarks {

    /**
     * Everything one award read depends on. A read is reused while its key holds, so month steps never
     * read again; a set logged, edited or undone (`setsLoggedFlow`, which History edits and sync pulls
     * also bump), another lifter, week start or time zone, or a new local day reads again. The day
     * matters because week-based awards count only workouts started by now. [weekStart] is the one
     * the grid shows and only signals a change: the read takes the lifter's stored week start, which
     * the kiosk saves before its UI state shows the new value (and a sync refresh reads it from the
     * database), so a read keyed by a new week start already sees it.
     */
    data class Key(val lifterId: String, val tzId: String, val weekStart: Int, val todayKey: Int, val setsVersion: Long)

    fun key(lifterId: String, weekStart: Int, setsVersion: Long, nowMs: Long, tz: TimeZone): Key =
        Key(lifterId, tz.id, weekStart, HistoryCalendar.dayKey(nowMs, tz), setsVersion)

    /**
     * Awards earned per day key of the earning workout's local start in [tz]. Empty for a null state
     * (no read, or a failed one): no medals rather than wrong ones.
     */
    fun byDay(state: AwardState?, tz: TimeZone): Map<Int, Int> {
        val earned = state?.earned ?: return emptyMap()
        // Many awards share a workout: one Calendar lookup per workout start.
        val dayOfStart = HashMap<Long, Int>()
        val counts = HashMap<Int, Int>()
        for (award in earned) {
            val day = dayOfStart.getOrPut(award.sessionStartMs) { HistoryCalendar.dayKey(award.sessionStartMs, tz) }
            counts[day] = (counts[day] ?: 0) + 1
        }
        return counts
    }

    /** Awards to mark on [dayKey]; 0 for days after [todayKey] (future days never show a medal). */
    fun medalCount(marks: Map<Int, Int>?, dayKey: Int, todayKey: Int): Int =
        if (dayKey > todayKey) 0 else marks?.get(dayKey) ?: 0

    /** What TalkBack adds to the day's description: ", award earned", ", N awards earned", or nothing. */
    fun spokenSuffix(count: Int): String = when {
        count <= 0 -> ""
        count == 1 -> ", award earned"
        else -> ", $count awards earned"
    }
}
