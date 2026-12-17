package com.swonal.kiosk.db.history

import androidx.sqlite.execSQL
import com.swonal.kiosk.db.DatabaseClosedException
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.strength.NotScoredReason
import com.swonal.kiosk.strength.StrengthExercise
import com.swonal.kiosk.strength.StrengthGroup
import com.swonal.kiosk.strength.StrengthMoveScore
import com.swonal.kiosk.strength.StrengthPoint
import com.swonal.kiosk.strength.StrengthRegion
import com.swonal.kiosk.strength.StrengthReport
import com.swonal.kiosk.strength.StrengthScore
import com.swonal.kiosk.strength.StrengthSetRow
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Calendar

class StrengthQueriesDbTest {

    private val db = SwonalDatabase(":memory:")

    private val alex = runBlocking { db.createUser("Alex", weekStart = Calendar.MONDAY).id }
    private val taylor = runBlocking { db.createUser("Taylor", weekStart = Calendar.SUNDAY).id }

    @AfterEach
    fun close() = db.close()

    private fun exec(sql: String) = runBlocking { db.withDb { it.execSQL(sql) } }

    private fun sql(value: String?) = value?.let { "'$it'" } ?: "NULL"

    /** An exercise row written straight to the table, so every field the read returns is set as given. */
    private fun exercise(
        id: String,
        name: String = "Strength $id",
        muscleGroup: String = "Chest",
        catalogKey: String? = null,
        accessory: String = "HANDLES",
        place: String? = null,
        sides: String? = null,
        tracking: String? = null,
        deletedAtMs: Long? = null
    ) = exec(
        "INSERT INTO exercises(id, name, muscle_group, accessory, updated_at_ms, catalog_key, place, sides, tracking, deleted_at_ms) " +
            "VALUES ('$id', '$name', '$muscleGroup', '$accessory', 0, ${sql(catalogKey)}, ${sql(place)}, ${sql(sides)}, " +
            "${sql(tracking)}, ${deletedAtMs ?: "NULL"})"
    )

    /** A workout whose start is stored exactly as given (a JSON restore can leave offsets or junk). */
    private fun session(id: String, startedAt: String, owner: String = alex, deleted: Boolean = false) = exec(
        "INSERT INTO workout_sessions(id, user_id, started_at, updated_at_ms, deleted_at_ms) " +
            "VALUES ('$id', '$owner', '$startedAt', 0, ${if (deleted) "1" else "NULL"})"
    )

    private var setSeq = 0

    /** A set; [lifter] null stores a NULL user_id (the workout owner's); [weight] is an SQL literal. */
    private fun set(
        sessionId: String,
        exerciseId: String = "press",
        weight: String = "50",
        reps: Int = 10,
        lifter: String? = alex,
        deleted: Boolean = false
    ) {
        val id = "s${++setSeq}"
        exec(
            "INSERT INTO set_logs(id, session_id, exercise_id, set_number, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms, user_id, deleted_at_ms) " +
                "VALUES ('$id', '$sessionId', '$exerciseId', $setSeq, $weight, $reps, 0, '2026-11-02T09:00:00.000Z', 0, " +
                "${sql(lifter)}, ${if (deleted) "1" else "NULL"})"
        )
    }

    private fun read(user: String): StrengthRead = runBlocking { db.withDb { strengthReadUnlocked(it, user) } }

    private fun rows(user: String): List<StrengthSetRow> = read(user).sets

    private fun ms(iso: String) = IsoTime.parseUtcMs(iso, Long.MIN_VALUE)

    private val nov2 = "2026-11-02T09:00:00.000Z"

    @Test
    fun `a set's own lifter wins and a set with no lifter is the workout owner's`() {
        exercise("press")
        session("w1", nov2, owner = alex)
        set("w1", weight = "60", lifter = null)
        set("w1", weight = "40", reps = 8, lifter = taylor)
        session("w2", "2026-11-03T09:00:00.000Z", owner = taylor)
        set("w2", weight = "30", reps = 5, lifter = taylor)
        set("w2", weight = "70", reps = 6, lifter = alex)

        assertEquals(
            listOf(
                StrengthSetRow("w1", ms(nov2), "press", 10, 60.0),
                StrengthSetRow("w2", ms("2026-11-03T09:00:00.000Z"), "press", 6, 70.0)
            ),
            rows(alex)
        )
        assertEquals(
            listOf(
                StrengthSetRow("w1", ms(nov2), "press", 8, 40.0),
                StrengthSetRow("w2", ms("2026-11-03T09:00:00.000Z"), "press", 5, 30.0)
            ),
            rows(taylor)
        )
    }

    @Test
    fun `another lifter's workouts are left out`() {
        exercise("press")
        session("w1", nov2, owner = taylor)
        set("w1", lifter = taylor)
        set("w1", lifter = null)

        assertEquals(emptyList<StrengthSetRow>(), rows(alex))
        assertTrue(read(alex).exercises.isEmpty())
        assertEquals(1, rows(taylor).size)
    }

    @Test
    fun `deleted sets and deleted workouts are left out`() {
        exercise("press")
        session("w1", nov2)
        set("w1", weight = "90", deleted = true)
        set("w1", weight = "50")
        session("w2", "2026-11-03T09:00:00.000Z", deleted = true)
        set("w2", weight = "100")

        assertEquals(listOf(StrengthSetRow("w1", ms(nov2), "press", 10, 50.0)), rows(alex))
    }

    @Test
    fun `rows without a completed rep are left out and zero-weight rows are kept`() {
        exercise("press")
        exercise("pushup", muscleGroup = "Chest", catalogKey = "push-up", accessory = "BODYWEIGHT")
        session("w1", nov2)
        set("w1", weight = "80", reps = 0)
        set("w1", weight = "80", reps = -1)
        set("w1", exerciseId = "pushup", weight = "0", reps = 15)

        assertEquals(listOf(StrengthSetRow("w1", ms(nov2), "pushup", 15, 0.0)), rows(alex))
        assertEquals(setOf("pushup"), read(alex).exercises.keys)
    }

    @Test
    fun `weights outside 0 to the machine max or not finite are left out`() {
        exercise("press")
        session("w1", nov2)
        set("w1", weight = "200", reps = 1)
        set("w1", weight = "200.5", reps = 2)
        set("w1", weight = "-5", reps = 3)
        set("w1", weight = "9e999", reps = 4) // +Infinity in SQLite
        set("w1", weight = "-9e999", reps = 5)

        assertEquals(listOf(StrengthSetRow("w1", ms(nov2), "press", 1, 200.0)), rows(alex))
    }

    @Test
    fun `sets with the same reps keep the heaviest and other rep counts stay apart`() {
        exercise("press")
        exercise("row", muscleGroup = "Back")
        session("w1", nov2)
        set("w1", weight = "50", reps = 10)
        set("w1", weight = "65", reps = 10)
        set("w1", weight = "55", reps = 10)
        set("w1", weight = "70", reps = 6)
        set("w1", exerciseId = "row", weight = "40", reps = 10)
        session("w2", "2026-11-03T09:00:00.000Z")
        set("w2", weight = "45", reps = 10)

        assertEquals(
            listOf(
                StrengthSetRow("w1", ms(nov2), "press", 6, 70.0),
                StrengthSetRow("w1", ms(nov2), "press", 10, 65.0),
                StrengthSetRow("w1", ms(nov2), "row", 10, 40.0),
                StrengthSetRow("w2", ms("2026-11-03T09:00:00.000Z"), "press", 10, 45.0)
            ),
            rows(alex)
        )
    }

    @Test
    fun `workouts with an unreadable or pre-1970 start are left out`() {
        exercise("press")
        session("junk", "not a date")
        set("junk", weight = "80")
        session("old", "1969-12-31T23:59:59.000Z")
        set("old", weight = "90")
        session("epoch", "1970-01-01T00:00:00.000Z")
        set("epoch", weight = "30")

        assertEquals(listOf(StrengthSetRow("epoch", 0L, "press", 10, 30.0)), rows(alex))
    }

    @Test
    fun `offset starts are normalized and sort by real time`() {
        exercise("press")
        // 09:00 at -05:00 is 14:00 UTC, after the 12:00 UTC workout though its text sorts first.
        session("a-offset", "2026-11-02T09:00:00-05:00")
        set("a-offset", weight = "60")
        session("b-utc", "2026-11-02T12:00:00Z")
        set("b-utc", weight = "50")

        assertEquals(
            listOf(
                StrengthSetRow("b-utc", ms("2026-11-02T12:00:00.000Z"), "press", 10, 50.0),
                StrengthSetRow("a-offset", ms("2026-11-02T14:00:00.000Z"), "press", 10, 60.0)
            ),
            rows(alex)
        )
    }

    @Test
    fun `workouts with the same start come in session id order`() {
        exercise("press")
        session("w-b", nov2)
        set("w-b", weight = "50")
        session("w-a", "2026-11-02T04:00:00-05:00") // the same instant, stored with an offset
        set("w-a", weight = "60")

        assertEquals(
            listOf(StrengthSetRow("w-a", ms(nov2), "press", 10, 60.0), StrengthSetRow("w-b", ms(nov2), "press", 10, 50.0)),
            rows(alex)
        )
    }

    @Test
    fun `a rep count past Int range is clamped rather than wrapped`() {
        exercise("press")
        session("w1", nov2)
        exec(
            "INSERT INTO set_logs(id, session_id, exercise_id, set_number, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms, user_id) " +
                "VALUES ('huge', 'w1', 'press', 1, 50, ${(1L shl 32) + 1}, 0, '$nov2', 0, '$alex')"
        )

        assertEquals(listOf(StrengthSetRow("w1", ms(nov2), "press", Int.MAX_VALUE, 50.0)), rows(alex))
    }

    @Test
    fun `the rows read reaches only the lifter's workouts, through indexes`() = runBlocking {
        val plan = db.withDb { c ->
            c.prepare("EXPLAIN QUERY PLAN $STRENGTH_ROWS_SQL").useStmt { s ->
                s.bindText(1, alex)
                s.bindDouble(2, Units.MAX_WEIGHT_LB)
                val out = ArrayList<Pair<Long, String>>()
                while (s.step()) out += s.getLong(1) to s.getText(3)
                out
            }
        }
        // As for Awards' LIVE_WORKOUTS: the one scan is of the materialized live_ws itself; workout_sessions
        // and set_logs are only searched.
        assertEquals(listOf(0L to "SCAN ws"), plan.filter { it.second.startsWith("SCAN") }, plan.toString())
        assertTrue(plan.any { it.second.startsWith("SEARCH workout_sessions USING INDEX idx_sessions_user_started") }, plan.toString())
        assertTrue(plan.any { it.second.startsWith("SEARCH set_logs USING INDEX idx_setlogs_user_") }, plan.toString())
        assertTrue(plan.any { it.second.startsWith("SEARCH sl USING INDEX idx_setlogs_session") }, plan.toString())
    }

    @Test
    fun `exercise rows come with every field, deleted ones too, and a missing row is absent`() {
        exercise(
            "lunge", name = "Alternating Lunge", muscleGroup = "Legs", catalogKey = "alternating-reverse-lunge",
            accessory = "HANDLES", place = "on-tonal", sides = "alternating", tracking = "reps", deletedAtMs = 5
        )
        exercise("plank", name = "Custom Plank", muscleGroup = "Core", place = "off-tonal", tracking = "time")
        session("w1", nov2)
        set("w1", exerciseId = "lunge", weight = "40", reps = 13)
        set("w1", exerciseId = "plank", weight = "0", reps = 1)
        exec("PRAGMA foreign_keys = OFF")
        set("w1", exerciseId = "gone", weight = "20", reps = 5)
        exec("PRAGMA foreign_keys = ON")

        val read = read(alex)
        assertEquals(listOf("gone", "lunge", "plank"), read.sets.map { it.exerciseId })
        assertEquals(
            mapOf(
                "lunge" to StrengthExercise(
                    "lunge", "Alternating Lunge", "alternating-reverse-lunge", "Legs", "HANDLES", "on-tonal", "alternating", "reps"
                ),
                "plank" to StrengthExercise("plank", "Custom Plank", null, "Core", "HANDLES", "off-tonal", null, "time")
            ),
            read.exercises
        )
    }

    @Test
    fun `the report scores a small fixture end to end`() = runBlocking {
        exercise("bench", name = "Bench Press", muscleGroup = "Chest", catalogKey = "bench-press")
        exercise("row", name = "Seated Cable Row", muscleGroup = "Back", catalogKey = "seated-cable-row")
        exercise("crunch", name = "Kneeling Cable Crunch", muscleGroup = "Core", catalogKey = "kneeling-cable-crunch")
        exercise("pushup", name = "Push-Up", muscleGroup = "Chest", catalogKey = "push-up", accessory = "BODYWEIGHT")
        session("w1", nov2)
        set("w1", exerciseId = "bench", weight = "100", reps = 1) // 1RM 100
        session("w2", "2026-11-04T09:00:00-05:00")
        set("w2", exerciseId = "bench", weight = "90", reps = 10) // 90 × (1 + 10/30) = 120
        set("w2", exerciseId = "bench", weight = "200", reps = 10, lifter = taylor) // the partner's: not Alex's
        set("w2", exerciseId = "row", weight = "60", reps = 15) // capped at 12: 60 × 1.4 = 84
        set("w2", exerciseId = "crunch", weight = "35", reps = 5) // 35 × (1 + 5/30) = 40.8 (0.1 lb)
        set("w2", exerciseId = "pushup", weight = "0", reps = 15, lifter = null)

        val report = db.strengthReportFor(alex)!!

        // Points = 500 × strength ÷ baseline: bench 500 × 120/120 = 500, row 500 × 84/120 = 350,
        // crunch 500 × 40.8/70 = 291.43. Upper = (500 + 350)/2 = 425; overall = (425 + 291.43)/2 = 358.21.
        val upper = StrengthRegion.UPPER
        val core = StrengthRegion.CORE
        assertEquals(
            StrengthScore(
                358, mapOf(upper to 425, core to 291),
                mapOf(StrengthGroup.CHEST to 500, StrengthGroup.BACK to 350, StrengthGroup.CORE to 291)
            ),
            report.current
        )
        // After w1 only the bench counted: 500 × 100/120 = 416.67.
        assertEquals(
            listOf(
                StrengthPoint(
                    "w1", ms(nov2), StrengthScore(417, mapOf(upper to 417), mapOf(StrengthGroup.CHEST to 417)),
                    setOf(StrengthGroup.CHEST)
                ),
                StrengthPoint(
                    "w2", ms("2026-11-04T14:00:00.000Z"), report.current!!,
                    setOf(StrengthGroup.CHEST, StrengthGroup.BACK, StrengthGroup.CORE)
                )
            ),
            report.history
        )
        assertEquals(
            listOf(
                StrengthMoveScore("bench", "Bench Press", StrengthGroup.CHEST, null, 500, 120.0, 2),
                StrengthMoveScore("row", "Seated Cable Row", StrengthGroup.BACK, null, 350, 84.0, 1),
                StrengthMoveScore("crunch", "Kneeling Cable Crunch", StrengthGroup.CORE, null, 291, 40.8, 1),
                StrengthMoveScore("pushup", "Push-Up", null, NotScoredReason.BODYWEIGHT, null, null, 1)
            ),
            report.moves
        )
    }

    @Test
    fun `a lifter with no sets gets an empty report, not null`() = runBlocking {
        assertEquals(StrengthReport(null, emptyList(), emptyList()), db.strengthReportFor(alex))
    }

    @Test
    fun `a blank lifter id is no one`() = runBlocking {
        exercise("press")
        session("w1", nov2, owner = alex)
        set("w1", lifter = "")
        set("w1", lifter = " ")

        assertNull(db.strengthReportFor(""))
        assertNull(db.strengthReportFor(" "))
    }

    @Test
    fun `a failed read is null rather than zeros`() = runBlocking {
        exercise("press")
        session("w1", nov2)
        set("w1")
        exec("ALTER TABLE exercises DROP COLUMN tracking")

        assertNull(db.strengthReportFor(alex))
    }

    @Test
    fun `a closed database propagates as cancellation`() {
        db.close()

        assertThrows(DatabaseClosedException::class.java) { runBlocking { db.strengthReportFor(alex) } }
    }

    @Test
    fun `exercise ids past one chunk are all read`() {
        session("w1", nov2)
        val ids = (1..1_201).map { "ex$it" }
        runBlocking {
            db.withDb { c ->
                for ((i, id) in ids.withIndex()) {
                    c.execSQL("INSERT INTO exercises(id, name, muscle_group, updated_at_ms) VALUES ('$id', 'Chunk $id', 'Back', 0)")
                    c.execSQL(
                        "INSERT INTO set_logs(id, session_id, exercise_id, set_number, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms, user_id) " +
                            "VALUES ('c$i', 'w1', '$id', 1, 10, 5, 50, '$nov2', 0, '$alex')"
                    )
                }
            }
        }

        val read = read(alex)
        assertEquals(ids.size, read.sets.size)
        assertEquals(ids.toSet(), read.exercises.keys)
        assertEquals("Chunk ex1201", read.exercises.getValue("ex1201").name)
    }
}
