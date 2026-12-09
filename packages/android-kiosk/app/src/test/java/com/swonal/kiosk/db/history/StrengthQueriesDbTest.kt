package com.swonal.kiosk.db.history

import androidx.sqlite.execSQL
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.strength.StrengthExercise
import com.swonal.kiosk.strength.StrengthSetRow
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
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
