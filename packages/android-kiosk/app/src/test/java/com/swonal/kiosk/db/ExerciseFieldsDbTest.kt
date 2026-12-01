package com.swonal.kiosk.db

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** Catalog part 3 fields (muscleGroups, place, sides, tracking): migration, writes and sync. */
class ExerciseFieldsDbTest {

    @TempDir
    lateinit var tempDir: Path

    /** The four columns as stored for [id] (null = unset), plus muscle_group and unilateral. */
    private fun stored(db: SwonalDatabase, id: String): List<Any?> = runBlocking {
        db.withDb { c ->
            c.prepare("SELECT muscle_groups, place, sides, tracking, muscle_group, unilateral FROM exercises WHERE id = ?").useStmt { s ->
                s.bindText(1, id)
                check(s.step())
                listOf(
                    db.getNullableText(s, 0), db.getNullableText(s, 1), db.getNullableText(s, 2),
                    db.getNullableText(s, 3), s.getText(4), s.getInt(5)
                )
            }
        }
    }

    private fun exec(db: SwonalDatabase, sql: String) = runBlocking { db.withTx { c -> c.execSQL(sql) } }

    @Test
    fun `an older install gets the four columns unset, and reads them as the defaults`() = runBlocking {
        val path = tempDir.resolve("old.db").toFile().absolutePath
        BundledSQLiteDriver().open(path).apply {
            execSQL(
                """
                CREATE TABLE exercises (
                    id TEXT PRIMARY KEY, name TEXT NOT NULL UNIQUE, muscle_group TEXT NOT NULL,
                    accessory TEXT NOT NULL DEFAULT 'HANDLES', recommended_height INTEGER NOT NULL DEFAULT 4,
                    recommended_rotation INTEGER NOT NULL DEFAULT 2, recommended_angle INTEGER NOT NULL DEFAULT 1,
                    unilateral INTEGER NOT NULL DEFAULT 0, notes TEXT, media_url TEXT,
                    updated_at_ms INTEGER NOT NULL, deleted_at_ms INTEGER, dirty_sync INTEGER NOT NULL DEFAULT 0,
                    allowed_heights TEXT NOT NULL DEFAULT '', allowed_rotations TEXT NOT NULL DEFAULT '',
                    allowed_angles TEXT NOT NULL DEFAULT '', catalog_key TEXT, catalog_rev INTEGER, catalog_hash TEXT
                );
                """.trimIndent()
            )
            execSQL(
                "INSERT INTO exercises(id, name, muscle_group, unilateral, updated_at_ms) VALUES ('ex-old', 'Old Row', 'Back', 1, 42)"
            )
            close()
        }
        val db = SwonalDatabase(path)
        try {
            val ex = db.getExerciseById("ex-old")!!
            assertEquals(listOf("Back"), ex.muscleGroups)
            assertEquals("tonal", ex.place)
            assertEquals("one-side", ex.sides)
            assertEquals("reps", ex.tracking)
            assertEquals(listOf(null, null, null, null, "Back", 1), stored(db, "ex-old"))
            // Pushed as stored: nothing set yet.
            exec(db, "UPDATE exercises SET dirty_sync = 1")
            val pushed = db.collectSyncPushRequest().exercises.single()
            assertNull(pushed.muscleGroups)
            assertNull(pushed.place)
            assertNull(pushed.sides)
            assertNull(pushed.tracking)
        } finally {
            db.close()
        }
    }

    @Test
    fun `create stores all four, update what it changes, and both keep muscleGroup and unilateral consistent`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val plain = db.createExercise(name = "Plain", muscleGroup = "Back")
            assertEquals(listOf("[\"Back\"]", "tonal", "together", "reps", "Back", 0), stored(db, plain.id))

            val rich = db.createExercise(
                name = "Rich", muscleGroup = "ignored", muscleGroups = listOf(" Legs ", "Core", "Legs"),
                place = "off-tonal", sides = "alternating", tracking = "time"
            )
            assertEquals(listOf("Legs", "Core"), rich.muscleGroups)
            assertEquals("Legs", rich.muscleGroup)
            assertTrue(rich.unilateral)
            assertEquals(listOf("[\"Legs\",\"Core\"]", "off-tonal", "alternating", "time", "Legs", 1), stored(db, rich.id))

            // muscleGroup alone moves to the front of the list; unilateral alone keeps alternating.
            db.updateExercise(rich.id, muscleGroup = "Core", unilateral = true)
            assertEquals(listOf("[\"Core\",\"Legs\"]", "off-tonal", "alternating", "time", "Core", 1), stored(db, rich.id))
            // unilateral false -> together; sides wins over unilateral.
            db.updateExercise(rich.id, unilateral = false)
            assertEquals("together", stored(db, rich.id)[2])
            db.updateExercise(rich.id, sides = "one-side", unilateral = false)
            assertEquals(listOf("one-side", 1), stored(db, rich.id).let { listOf(it[2], it[5]) })

            // A new main group on a full list drops the last group (the server's sync takes at most 12).
            val twelve = (1..12).map { "Group $it" }
            db.updateExercise(rich.id, muscleGroups = twelve)
            assertEquals(listOf("New Main") + twelve.take(11), db.updateExercise(rich.id, muscleGroup = "New Main")!!.muscleGroups)

            // An unset field stays unset on an update that leaves it out (an older peer may have dropped it
            // while another engine still holds it); the response still has the effective values.
            exec(db, "UPDATE exercises SET muscle_groups = NULL, place = NULL, sides = NULL, tracking = NULL, unilateral = 1 WHERE id = '${plain.id}'")
            db.updateExercise(plain.id, notes = "cue")!!.let {
                assertEquals(listOf("Back"), it.muscleGroups)
                assertEquals("one-side", it.sides)
            }
            assertEquals(listOf(null, null, null, null, "Back", 1), stored(db, plain.id))
            db.updateExercise(plain.id, muscleGroup = "Arms", unilateral = false, tracking = "time")
            assertEquals(listOf(null, null, null, "time", "Arms", 0), stored(db, plain.id))
            assertEquals("together", db.getExerciseById(plain.id)!!.sides)
        } finally {
            db.close()
        }
    }

    @Test
    fun `pull - absent keeps, a new row stays unset, only-old-field writes stay consistent`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val ex = db.createExercise(
                name = "Lunge", muscleGroup = "Legs", muscleGroups = listOf("Legs", "Core"),
                place = "tonal", sides = "alternating", tracking = "reps"
            )
            val base = db.exportRestoreBundle().exercises.single()
            assertEquals(listOf("Legs", "Core"), base.muscleGroups)
            assertEquals("alternating", base.sides)

            // An older server: none of the fields, muscleGroup changed, unilateral still true.
            db.applyPulledSync(SyncPullResponse(exercises = listOf(
                base.copy(muscleGroup = "Core", muscleGroups = null, place = null, sides = null, tracking = null, updatedAtMs = base.updatedAtMs + 1)
            )))
            assertEquals(listOf("[\"Core\",\"Legs\"]", "tonal", "alternating", "reps", "Core", 1), stored(db, ex.id))

            // unilateral false from an older peer turns alternating into together.
            db.applyPulledSync(SyncPullResponse(exercises = listOf(
                base.copy(muscleGroup = "Core", muscleGroups = null, place = null, sides = null, tracking = null, unilateral = false, updatedAtMs = base.updatedAtMs + 2)
            )))
            assertEquals("together", stored(db, ex.id)[2])

            // A newer server sends them; invalid values count as absent.
            db.applyPulledSync(SyncPullResponse(exercises = listOf(
                base.copy(place = "off-tonal", sides = "sideways", tracking = "time", updatedAtMs = base.updatedAtMs + 3)
            )))
            // (Its unilateral true turns the stored together into one-side, as from any older peer.)
            assertEquals(listOf("[\"Legs\",\"Core\"]", "off-tonal", "one-side", "time", "Legs", 1), stored(db, ex.id))

            // A losing write changes nothing.
            db.applyPulledSync(SyncPullResponse(exercises = listOf(base.copy(place = "tonal", updatedAtMs = 5))))
            assertEquals("off-tonal", stored(db, ex.id)[1])

            // A new row from an older server stays unset and reads as the defaults.
            db.applyPulledSync(SyncPullResponse(exercises = listOf(
                StoredExerciseSyncRecord(id = "srv-new", name = "From Server", muscleGroup = "Arms", unilateral = true, updatedAtMs = 9)
            )))
            assertEquals(listOf(null, null, null, null, "Arms", 1), stored(db, "srv-new"))
            db.getExerciseById("srv-new")!!.let {
                assertEquals(listOf("Arms"), it.muscleGroups)
                assertEquals("one-side", it.sides)
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `a name merge carries the stored fields onto the server id`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val local = db.createExercise(name = "Sled Pull", muscleGroup = "Back", place = "off-tonal", tracking = "time")
            val unsetLocal = db.createExercise(name = "Old Move", muscleGroup = "Arms")
            exec(db, "UPDATE exercises SET muscle_groups = NULL, place = NULL, sides = NULL, tracking = NULL WHERE id = '${unsetLocal.id}'")
            val bundle = db.exportRestoreBundle().exercises
            db.applyPulledSync(SyncPullResponse(exercises = bundle.map {
                // The server knows both under its own ids, from an older version (no fields), older stamps.
                it.copy(id = "srv-" + it.name, muscleGroups = null, place = null, sides = null, tracking = null, updatedAtMs = 1)
            }))
            assertEquals(listOf("[\"Back\"]", "off-tonal", "together", "time", "Back", 0), stored(db, "srv-Sled Pull"))
            assertEquals(listOf(null, null, null, null, "Arms", 0), stored(db, "srv-Old Move"))
            assertFalse(db.listExercises().any { it.id == local.id })
        } finally {
            db.close()
        }
    }
}
