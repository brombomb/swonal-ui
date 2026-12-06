package com.swonal.kiosk.db.history

import androidx.sqlite.execSQL
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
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

        val month = db.calendarMonth(alex, t0, t0, utc)
        assertEquals(setOf(20261203), month.days.keys)
        val dec3 = month.days.getValue(20261203)
        assertEquals(listOf("a", "b"), dec3.workouts.map { it.sessionId })
        assertEquals(500.0, dec3.volumeLb)
        assertFalse(month.graded)
        assertEquals(CalendarShading.SINGLE_LEVEL, dec3.level)

        val theirs = db.calendarMonth(taylor, t0, t0, utc)
        assertEquals(setOf(20261201, 20261203), theirs.days.keys)
        assertEquals(700.0, theirs.days.getValue(20261203).volumeLb)
    }

    @Test
    fun `a workout counts on the local day it started`() = runBlocking {
        // 2026-12-01T03:00Z is Nov 30, 22:00 in New York.
        val at = 1_796_094_000_000L
        session("late", alex, at)
        set("late1", "late", alex, at + 3 * 60 * min, reps = 5)
        assertEquals(setOf(20261201), db.calendarMonth(alex, t0, t0, utc).days.keys)
        assertTrue(db.calendarMonth(alex, t0, t0, ny).days.isEmpty())
        assertEquals(setOf(20261130), db.calendarMonth(alex, t0 - 10 * day, t0, ny).days.keys)
    }

    @Test
    fun `days are graded against the lifter's last 90 days`() = runBlocking {
        listOf(1, 2, 3, 4, 5, 6).forEachIndexed { i, reps -> workoutDaysAgo("n$i", 30 + i, reps) }
        workoutDaysAgo("dec1", 3, reps = 2)
        workoutDaysAgo("dec3", 1, reps = 8)
        // Taylor's heavy days never move Alex's scale.
        workoutDaysAgo("t", 2, reps = 80, lifter = taylor)

        val month = db.calendarMonth(alex, t0, t0, utc)
        assertTrue(month.graded)
        // Baseline (×100 lb): 1, 2, 2, 3, 4, 5, 6, 8.
        assertEquals(2, month.days.getValue(20261201).level)
        assertEquals(4, month.days.getValue(20261203).level)
        // An older month is shaded on the same recent scale.
        val nov = db.calendarMonth(alex, t0 - 30 * day, t0, utc)
        assertEquals(mapOf(20261101 to 3, 20261102 to 2, 20261103 to 2, 20261104 to 1), nov.days.mapValues { it.value.level })
    }

    @Test
    fun `days older than 90 days don't count toward the scale`() = runBlocking {
        listOf(1, 2, 3, 4, 5).forEachIndexed { i, reps -> workoutDaysAgo("r$i", 10 + i, reps) }
        listOf(6, 7, 8).forEachIndexed { i, reps -> workoutDaysAgo("o$i", 95 + i, reps) }
        val tooFew = db.calendarMonth(alex, t0, t0, utc)
        assertFalse(tooFew.graded)
        assertEquals(5, tooFew.baselineDays)
        workoutDaysAgo("r5", 89, reps = 6)
        assertTrue(db.calendarMonth(alex, t0, t0, utc).graded)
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
