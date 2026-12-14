package com.swonal.kiosk.db.history

import androidx.sqlite.execSQL
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class CalendarQueriesTest {

    private val db = SwonalDatabase(":memory:")
    private val min = 60_000L
    private val day = 24 * 60 * min
    private val utc = TimeZone.getTimeZone("UTC")
    private val ny = TimeZone.getTimeZone("America/New_York")

    /** 2026-12-04T15:00:00Z, a Friday (10:00 in New York). */
    private val t0 = 1_796_396_400_000L

    private val alex = runBlocking { db.createUser("Alex").id }
    private val taylor = runBlocking { db.createUser("Taylor").id }
    private val press = runBlocking { db.createExercise("Calendar Press", "Chest").id }

    @AfterEach
    fun close() = db.close()

    private fun exec(sql: String) = runBlocking { db.withDb { it.execSQL(sql) } }

    private fun session(id: String, owner: String, startMs: Long, deleted: Boolean = false) {
        val del = if (deleted) "1" else "NULL"
        exec("INSERT INTO workout_sessions(id, user_id, started_at, completed_at, updated_at_ms, deleted_at_ms) VALUES ('$id', '$owner', '${IsoTime.formatUtc(startMs)}', NULL, 0, $del)")
    }

    /** A set of [reps] at 100 lb (volume 100 × reps). */
    private fun set(id: String, sessionId: String, lifter: String?, atMs: Long, reps: Int, deleted: Boolean = false) {
        val who = lifter?.let { "'$it'" } ?: "NULL"
        val del = if (deleted) "1" else "NULL"
        exec(
            "INSERT INTO set_logs(id, session_id, exercise_id, set_number, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms, user_id, deleted_at_ms) " +
                "VALUES ('$id', '$sessionId', '$press', 1, 100, $reps, ${reps * 100}, '${IsoTime.formatUtc(atMs)}', 0, $who, $del)"
        )
    }

    /** One workout for [lifter] on the day [daysAgo] before t0, with a single set of [reps]. */
    private fun workoutDaysAgo(id: String, daysAgo: Int, reps: Int, lifter: String = alex) {
        val at = t0 - daysAgo * day
        session(id, lifter, at)
        set("$id-s", id, lifter, at + 5 * min, reps)
    }

    @Test
    fun `month groups the lifter's own live sets by local start day`() = runBlocking {
        // Dec 3: two workouts; the second is a partner workout where Taylor's sets don't count for Alex.
        session("a", alex, t0 - day)
        set("a1", "a", alex, t0 - day + min, reps = 2)
        set("a2", "a", alex, t0 - day + 2 * min, reps = 9, deleted = true)
        session("b", alex, t0 - day + 3 * 60 * min)
        set("b1", "b", null, t0 - day + 3 * 60 * min + min, reps = 3)
        set("b2", "b", taylor, t0 - day + 3 * 60 * min + 2 * min, reps = 7)
        // A deleted workout and a workout with only Taylor's sets don't show for Alex.
        session("c", alex, t0 - 2 * day, deleted = true)
        set("c1", "c", alex, t0 - 2 * day + min, reps = 4)
        session("d", taylor, t0 - 3 * day)
        set("d1", "d", taylor, t0 - 3 * day + min, reps = 4)
        // Nov 30 is outside December.
        workoutDaysAgo("e", 4, reps = 1)

        val month = db.calendarMonth(alex, t0, t0, utc, Calendar.SUNDAY)
        assertEquals(setOf(20261203), month.days.keys)
        val dec3 = month.days.getValue(20261203)
        assertEquals(listOf("a", "b"), dec3.workouts.map { it.sessionId })
        assertEquals(500.0, dec3.volumeLb)
        assertFalse(month.graded)
        assertEquals(CalendarShading.SINGLE_LEVEL, dec3.level)

        val theirs = db.calendarMonth(taylor, t0, t0, utc, Calendar.SUNDAY)
        assertEquals(setOf(20261201, 20261203), theirs.days.keys)
        assertEquals(700.0, theirs.days.getValue(20261203).volumeLb)
    }

    @Test
    fun `a workout counts on the local day it started`() = runBlocking {
        // 2026-12-01T03:00Z is Nov 30, 22:00 in New York.
        val at = 1_796_094_000_000L
        session("late", alex, at)
        set("late1", "late", alex, at + 3 * 60 * min, reps = 5)
        assertEquals(setOf(20261201), db.calendarMonth(alex, t0, t0, utc, Calendar.SUNDAY).days.keys)
        assertTrue(db.calendarMonth(alex, t0, t0, ny, Calendar.SUNDAY).days.isEmpty())
        assertEquals(setOf(20261130), db.calendarMonth(alex, t0 - 10 * day, t0, ny, Calendar.SUNDAY).days.keys)
    }

    /** The week rows of the month containing [anchorMs], each row as (first day, workouts, volume). */
    private fun weeks(userId: String, anchorMs: Long, tz: TimeZone, weekStart: Int) = runBlocking {
        db.calendarMonth(userId, anchorMs, anchorMs, tz, weekStart).weeks.map { Triple(it.startDayKey, it.workouts, it.volumeLb) }
    }

    /** A workout for [lifter] starting at local [hour]:[minute] on [dayKey] in [tz], with one set of [reps]. */
    private fun workoutAt(id: String, dayKey: Int, hour: Int, minute: Int, tz: TimeZone, reps: Int, lifter: String = alex): Long {
        val at = Calendar.getInstance(tz, Locale.US).apply {
            clear()
            set(dayKey / 10000, dayKey / 100 % 100 - 1, dayKey % 100, hour, minute)
        }.timeInMillis
        session(id, lifter, at)
        set("$id-s", id, lifter, at + min, reps)
        return at
    }

    @Test
    fun `a week crossing a month edge counts all seven days, the same in both months`() {
        // Sunday weeks: December 2026's grid runs Nov 29 - Jan 2.
        workoutAt("nov29", 20261129, 9, 0, utc, reps = 1)
        workoutAt("nov30", 20261130, 9, 0, utc, reps = 2)
        workoutAt("dec5", 20261205, 9, 0, utc, reps = 4)
        workoutAt("dec31", 20261231, 9, 0, utc, reps = 8)
        workoutAt("jan2", 20270102, 9, 0, utc, reps = 16)
        // Just outside the grid on both sides.
        workoutAt("nov28", 20261128, 23, 59, utc, reps = 32)
        workoutAt("jan3", 20270103, 0, 0, utc, reps = 64)

        val dec = weeks(alex, t0, utc, Calendar.SUNDAY)
        assertEquals(
            listOf(
                Triple(20261129, 3, 700.0), Triple(20261206, 0, 0.0), Triple(20261213, 0, 0.0),
                Triple(20261220, 0, 0.0), Triple(20261227, 2, 2400.0)
            ),
            dec
        )
        // The month's own days still only hold December.
        assertEquals(setOf(20261205, 20261231), runBlocking { db.calendarMonth(alex, t0, t0, utc, Calendar.SUNDAY).days.keys })
        // November's last row and January's first row are the same weeks, with the same totals.
        assertEquals(dec.first(), weeks(alex, t0 - 10 * day, utc, Calendar.SUNDAY).last())
        assertEquals(dec.last(), weeks(alex, t0 + 30 * day, utc, Calendar.SUNDAY).first())
    }

    @Test
    fun `week totals leave out deleted sets and workouts and a partner's sets`() {
        // Alex's partner workout: Alex's set and an unattributed one count, Taylor's and a deleted one don't.
        val at = workoutAt("p", 20261208, 9, 0, utc, reps = 2)
        set("p2", "p", null, at + 2 * min, reps = 3)
        set("p3", "p", taylor, at + 3 * min, reps = 7)
        set("p4", "p", alex, at + 4 * min, reps = 9, deleted = true)
        // A deleted workout, a workout whose only live set is deleted, and Taylor's own workout don't count for Alex.
        session("gone", alex, at + day, deleted = true)
        set("gone1", "gone", alex, at + day + min, reps = 4)
        session("empty", alex, at + 2 * day)
        set("empty1", "empty", alex, at + 2 * day + min, reps = 4, deleted = true)
        workoutAt("t", 20261210, 9, 0, utc, reps = 5, lifter = taylor)

        assertEquals(Triple(20261206, 1, 500.0), weeks(alex, t0, utc, Calendar.SUNDAY)[1])
        assertEquals(Triple(20261206, 2, 1200.0), weeks(taylor, t0, utc, Calendar.SUNDAY)[1])
    }

    @Test
    fun `rows follow the week start`() {
        workoutAt("sun", 20261129, 9, 0, utc, reps = 1)
        workoutAt("mon", 20261130, 9, 0, utc, reps = 2)
        workoutAt("sun2", 20261206, 9, 0, utc, reps = 4)

        assertEquals(
            listOf(20261129, 20261206, 20261213, 20261220, 20261227) zip listOf(2, 1, 0, 0, 0),
            weeks(alex, t0, utc, Calendar.SUNDAY).map { it.first to it.second }
        )
        // Monday weeks: Nov 29 belongs to the week before the grid; Dec 6 (a Sunday) ends the first row.
        assertEquals(
            listOf(20261130, 20261207, 20261214, 20261221, 20261228) zip listOf(2, 0, 0, 0, 0),
            weeks(alex, t0, utc, Calendar.MONDAY).map { it.first to it.second }
        )
        assertEquals(600.0, weeks(alex, t0, utc, Calendar.MONDAY).first().third)
    }

    @Test
    fun `rows are local weeks in the kiosk's time zone`() {
        // 2026-12-06T03:00Z: Sunday Dec 6 in UTC, still Saturday Dec 5 (22:00) in New York.
        val at = 1_796_526_000_000L
        session("late", alex, at)
        set("late1", "late", alex, at + min, reps = 5)

        assertEquals(listOf(0, 1, 0, 0, 0), weeks(alex, t0, utc, Calendar.SUNDAY).map { it.second })
        assertEquals(listOf(1, 0, 0, 0, 0), weeks(alex, t0, ny, Calendar.SUNDAY).map { it.second })
        assertEquals(listOf(20261129, 20261206, 20261213, 20261220, 20261227), weeks(alex, t0, ny, Calendar.SUNDAY).map { it.first })
    }

    @Test
    fun `a week across a DST change runs midnight to midnight`() {
        // New York falls back on Sunday Nov 1, 2026: that week is 169 hours long, so 7 x 24 h from its
        // start would end at 23:00 on Saturday Nov 7 and drop the 23:30 workout.
        workoutAt("first", 20261101, 0, 30, ny, reps = 1)
        workoutAt("last", 20261107, 23, 30, ny, reps = 2)
        workoutAt("next", 20261108, 0, 30, ny, reps = 4)
        val nov = weeks(alex, t0 - 30 * day, ny, Calendar.SUNDAY)
        assertEquals(Triple(20261101, 2, 300.0), nov[0])
        assertEquals(Triple(20261108, 1, 400.0), nov[1])
        // Spring forward (Sunday Mar 8, 2026): a 167-hour week; 7 x 24 h would take in 00:30 on Mar 15.
        workoutAt("spring", 20260314, 23, 30, ny, reps = 8)
        workoutAt("after", 20260315, 0, 30, ny, reps = 16)
        val mar = weeks(alex, 1_773_000_000_000L, ny, Calendar.SUNDAY) // 2026-03-08T20:00Z, a Sunday

        assertEquals(Triple(20260308, 1, 800.0), mar[1])
        assertEquals(Triple(20260315, 1, 1600.0), mar[2])
    }

    @Test
    fun `a week's total is the sum of the days its row shows, even in a repeated hour before midnight`() {
        // St John's fell back from 00:01 to 23:01 on Sunday 2010-11-07, so 23:01-00:00 Saturday Nov 6
        // happened twice. 03:00Z is the second 23:30 Saturday: after the Sunday week began, but its day is Saturday.
        val stJohns = TimeZone.getTimeZone("America/St_Johns")
        val at = 1_289_098_800_000L // 2010-11-07T03:00:00Z
        assertEquals(20101106, HistoryCalendar.dayKey(at, stJohns))
        session("repeat", alex, at)
        set("repeat1", "repeat", alex, at + min, reps = 5)

        val month = runBlocking { db.calendarMonth(alex, at, at, stJohns, Calendar.SUNDAY) }
        assertEquals(setOf(20101106), month.days.keys)
        assertEquals(listOf(Triple(20101031, 1, 500.0), Triple(20101107, 0, 0.0)), month.weeks.take(2).map { Triple(it.startDayKey, it.workouts, it.volumeLb) })
    }

    @Test
    fun `totals leave out workouts on days outside every row`() {
        val month = HistoryCalendar.periodContaining(HistoryCalendar.PeriodKind.MONTH, t0, utc, Calendar.SUNDAY)
        val rows = CalendarWeeks.rows(month, utc, Calendar.SUNDAY)
        fun w(id: String, atMs: Long, volume: Double) = WorkoutSummary(id, null, atMs, atMs + min, min, false, 1, 1, volume, 1)
        val before = w("before", rows.first().startMs - 1, 1.0)
        val first = w("first", rows.first().startMs, 10.0)
        val last = w("last", rows.last().endMs - 1, 100.0)
        val after = w("after", rows.last().endMs, 1000.0)
        val totals = CalendarWeeks.totals(rows, listOf(after, last, before, first), utc)
        assertEquals(listOf(1, 0, 0, 0, 1), totals.map { it.workouts })
        assertEquals(listOf(10.0, 0.0, 0.0, 0.0, 100.0), totals.map { it.volumeLb })
        assertTrue(CalendarWeeks.totals(emptyList(), listOf(first), utc).isEmpty())
    }

    @Test
    fun `days are graded against the lifter's last 90 days`() = runBlocking {
        listOf(1, 2, 3, 4, 5, 6).forEachIndexed { i, reps -> workoutDaysAgo("n$i", 30 + i, reps) }
        workoutDaysAgo("dec1", 3, reps = 2)
        workoutDaysAgo("dec3", 1, reps = 8)
        // Taylor's heavy days never move Alex's scale.
        workoutDaysAgo("t", 2, reps = 80, lifter = taylor)

        val month = db.calendarMonth(alex, t0, t0, utc, Calendar.SUNDAY)
        assertTrue(month.graded)
        // Baseline (×100 lb): 1, 2, 2, 3, 4, 5, 6, 8.
        assertEquals(2, month.days.getValue(20261201).level)
        assertEquals(4, month.days.getValue(20261203).level)
        // An older month is shaded on the same recent scale.
        val nov = db.calendarMonth(alex, t0 - 30 * day, t0, utc, Calendar.SUNDAY)
        assertEquals(mapOf(20261101 to 3, 20261102 to 2, 20261103 to 2, 20261104 to 1), nov.days.mapValues { it.value.level })
    }

    @Test
    fun `days older than 90 days don't count toward the scale`() = runBlocking {
        listOf(1, 2, 3, 4, 5).forEachIndexed { i, reps -> workoutDaysAgo("r$i", 10 + i, reps) }
        listOf(6, 7, 8).forEachIndexed { i, reps -> workoutDaysAgo("o$i", 95 + i, reps) }
        val tooFew = db.calendarMonth(alex, t0, t0, utc, Calendar.SUNDAY)
        assertFalse(tooFew.graded)
        assertEquals(5, tooFew.baselineDays)
        workoutDaysAgo("r5", 89, reps = 6)
        assertTrue(db.calendarMonth(alex, t0, t0, utc, Calendar.SUNDAY).graded)
    }

    @Test
    fun `a scale needs enough days that aren't all the same`() {
        assertNull(CalendarShading.scale(listOf(1.0, 2.0, 3.0, 4.0, 5.0)))
        assertNull(CalendarShading.scale(List(10) { 500.0 }))
        assertEquals(CalendarShading.SINGLE_LEVEL, CalendarShading.level(9999.0, null))
    }

    @Test
    fun `levels are quarters of the mid-rank percentile`() {
        val even = CalendarShading.scale((1..8).map { it.toDouble() })!!
        assertEquals(listOf(1, 1, 2, 2, 3, 3, 4, 4), (1..8).map { CalendarShading.level(it.toDouble(), even) })
        // Outside the baseline's range (e.g. an older month): lightest / heaviest.
        assertEquals(1, CalendarShading.level(0.0, even))
        assertEquals(4, CalendarShading.level(100.0, even))
    }

    @Test
    fun `a lone light or heavy day stands out from a run of equal days`() {
        val heavyOutlier = CalendarShading.scale(listOf(100.0, 100.0, 100.0, 100.0, 100.0, 200.0))!!
        assertEquals(listOf(2, 4), listOf(100.0, 200.0).map { CalendarShading.level(it, heavyOutlier) })
        val lightOutlier = CalendarShading.scale(listOf(100.0, 200.0, 200.0, 200.0, 200.0, 200.0))!!
        assertEquals(listOf(1, 3), listOf(100.0, 200.0).map { CalendarShading.level(it, lightOutlier) })
    }

    @Test
    fun `baseline is 90 local days ending today`() {
        val (from, until) = CalendarShading.baselineRange(t0, utc)
        assertEquals("2026-12-05T00:00:00.000Z", IsoTime.formatUtc(until))
        assertEquals(90 * day, until - from)
        // Across the November DST change New York's range still runs midnight to midnight.
        val (nyFrom, nyUntil) = CalendarShading.baselineRange(t0, ny)
        assertEquals("2026-12-05T05:00:00.000Z", IsoTime.formatUtc(nyUntil))
        assertEquals("2026-09-06T04:00:00.000Z", IsoTime.formatUtc(nyFrom))
    }
}
