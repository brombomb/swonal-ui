package com.swonal.kiosk.db

import androidx.sqlite.execSQL
import com.swonal.kiosk.model.ArmPositionSets
import com.swonal.kiosk.net.FormDemoMedia
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** The kiosk's startup reconcile (same rules as server-app's exerciseCatalogReconcile.test.ts). */
class ExerciseCatalogReconcileTest {

    @TempDir
    lateinit var tempDir: Path
    private lateinit var db: SwonalDatabase

    private val entries = ExerciseCatalogTest.catalog()
    private val catalog = ExerciseCatalogTest.builtIn()
    private fun entry(key: String) = entries.first { it.key == key }
    private fun legacy(key: String) = catalog.legacy.first { it.key == key }
    /** The original 50 (the moves older seeds wrote, legacy-seed.json) and the moves added after them. */
    private val originals = entries.filter { e -> catalog.legacy.any { it.key == e.key } }
    private val newer = entries.filter { it !in originals }
    private val originalCatalog = ExerciseCatalogTest.builtIn(originals)
    /** The pre-#25 values (rotation 2, no allowed sets) an older seed wrote, with media. */
    private fun preArmScales(key: String) =
        legacy(key).values.first { it.mediaUrl != null && it.allowedRotations.isEmpty() }

    private data class Row(
        val id: String,
        val name: String,
        val recommendedRotation: Int,
        val allowedRotations: String,
        val notes: String?,
        val mediaUrl: String?,
        val updatedAtMs: Long,
        val deletedAtMs: Long?,
        val dirty: Int,
        val catalogKey: String?,
        val catalogRev: Int?,
        val catalogHash: String?,
        /** Catalog part 3 columns as stored (null = unset). */
        val muscleGroups: String? = null,
        val place: String? = null,
        val sides: String? = null,
        val tracking: String? = null,
        val unilateral: Int = 0,
        val muscleGroup: String = ""
    )

    private fun rows(): List<Row> = runBlocking {
        db.withDb { c ->
            c.prepare(
                "SELECT id, name, recommended_rotation, allowed_rotations, notes, media_url, updated_at_ms, deleted_at_ms, " +
                    "dirty_sync, catalog_key, catalog_rev, catalog_hash, muscle_groups, place, sides, tracking, unilateral, " +
                    "muscle_group FROM exercises ORDER BY id"
            ).useStmt { s ->
                val out = mutableListOf<Row>()
                while (s.step()) {
                    out += Row(
                        s.getText(0), s.getText(1), s.getInt(2), s.getText(3), db.getNullableText(s, 4),
                        db.getNullableText(s, 5), s.getLong(6), db.getNullableLong(s, 7), s.getInt(8),
                        db.getNullableText(s, 9), db.getNullableLong(s, 10)?.toInt(), db.getNullableText(s, 11),
                        db.getNullableText(s, 12), db.getNullableText(s, 13), db.getNullableText(s, 14),
                        db.getNullableText(s, 15), s.getInt(16), s.getText(17)
                    )
                }
                out
            }
        }
    }

    private fun row(id: String) = rows().firstOrNull { it.id == id }

    private fun run(
        c: BuiltInExerciseCatalog = catalog,
        dirty: Boolean = false
    ): CatalogReconcileReport = runBlocking {
        db.seedIfEmpty("{}", includeDemoUsersAndRoutines = false, catalog = c, catalogInsertsDirty = dirty)!!
    }

    private fun withEntry(key: String, patch: (CatalogExercise) -> CatalogExercise) =
        ExerciseCatalogTest.builtIn(entries.map { if (it.key == key) patch(it) else it })

    private fun insertLegacyRow(
        v: LegacyExerciseValues,
        id: String = java.util.UUID.randomUUID().toString(),
        name: String = v.name,
        notes: String? = v.notes,
        mediaUrl: String? = v.mediaUrl,
        deletedAtMs: Long? = null,
        updatedAtMs: Long = 1_700_000_000_000L
    ): String = runBlocking {
        db.withTx { c ->
            c.prepare(
                """
                INSERT INTO exercises(id, name, muscle_group, accessory, recommended_height, recommended_rotation,
                    recommended_angle, unilateral, notes, media_url, updated_at_ms, deleted_at_ms, dirty_sync,
                    allowed_heights, allowed_rotations, allowed_angles)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?)
                """.trimIndent()
            ).useStmt { s ->
                s.bindText(1, id)
                s.bindText(2, name)
                s.bindText(3, v.muscleGroup)
                s.bindText(4, v.accessory)
                s.bindInt(5, v.recommendedHeight)
                s.bindInt(6, v.recommendedRotation)
                s.bindInt(7, v.recommendedAngle)
                s.bindInt(8, if (v.unilateral) 1 else 0)
                if (notes == null) s.bindNull(9) else s.bindText(9, notes)
                if (mediaUrl == null) s.bindNull(10) else s.bindText(10, mediaUrl)
                s.bindLong(11, updatedAtMs)
                if (deletedAtMs == null) s.bindNull(12) else s.bindLong(12, deletedAtMs)
                s.bindText(13, ArmPositionSets.toCsv(v.allowedHeights))
                s.bindText(14, ArmPositionSets.toCsv(v.allowedRotations))
                s.bindText(15, ArmPositionSets.toCsv(v.allowedAngles))
                s.step()
            }
        }
        id
    }

    private fun exec(sql: String) = runBlocking { db.withTx { c -> c.execSQL(sql) } }

    @BeforeEach
    fun open() {
        db = SwonalDatabase(tempDir.resolve("reconcile.db").toFile().absolutePath)
    }

    @AfterEach
    fun close() = db.close()

    @Test
    fun `managedHash matches the server-app vectors byte for byte`() {
        fun hash(key: String) = entry(key).managed().managedHash()
        assertEquals("0d7cbc15131718dfb44ea1fc5dec3995bb4928e73748ac6dbc2fc46f1c81e4e5", hash("bench-press"))
        assertEquals("a51e21fd8890debbfd1d1ea9a1cb321d39a9568b4b042f7c8ac0550409ac5c61", hash("cable-fly"))
        assertEquals("4aa8ba7c46b2e9120674ccf3310cfd3bf388737666bc057150430c1b9b7b54c2", hash("push-up"))
        assertEquals("0bdaed6e511beea242b760b5b27a2a142e7771f86b72c8fdf46339b4b478ee62", hash("alternating-reverse-lunge"))
        assertEquals("92e8ace80b80499e3e4b0af9ea93cbf8005a395c4a0f1c748f04f0c53102889b", hash("single-arm-chest-press"))
        // The previous version's hash (no muscleGroups, sides, place, tracking), still recognised on upgrade.
        fun part2(key: String) = entry(key).managed().part2Hash()
        assertEquals("094b6d567d412e2c3be3b608f369ebdaa9b46ce09b901e3f5776577427f0f0b6", part2("bench-press"))
        assertEquals("587a6f4cf51635925d56f36cd3f73054d500baf5874a6cda37e2f216e00cb76c", part2("cable-fly"))
        assertEquals("a6e85ca5de43b203ca5bdbfe89396701b14f6ad10acce196ea50af64fefc6da4", part2("push-up"))
        assertEquals("2fd9ee850ffb1a8492177930dc89894f2d23ee0dab208711f929f3b4125bdf22", part2("single-arm-chest-press"))
        // JSON.stringify(['Café — “quoted” \\ "x"', [], '', '']) in server-app's test.
        assertEquals(
            "58bdc02873e5003fcf7df951857ba9107ae2acc9bb291f2ec608c8a42acba968",
            CatalogHash.sha256OfJson(listOf("Café — “quoted” \\ \"x\"", emptyList<Int>(), "", ""))
        )
        // JSON.stringify escaping of control characters and lone surrogates.
        assertEquals("[\"a\\nb\\t\\u0001\\ud800\",true,null,-3]", CatalogHash.stringify(listOf("a\nb\t\u0001\ud800", true, null, -3)))
    }

    @Test
    fun `bundled catalog and legacy file pass validation, broken entries are reported`() {
        assertEquals(emptyList<String>(), catalog.validate())
        assertEquals(50, catalog.legacy.size)
        assertTrue(withEntry("bench-press") { it.copy(allowedRotations = listOf(5, 6)) }.validate().any { "must include recommendedRotation" in it })
        assertTrue(withEntry("bench-press") { it.copy(allowedRotations = listOf(5, 4)) }.validate().any { "sorted" in it })
        assertTrue(withEntry("bench-press") { it.copy(rev = 0) }.validate().any { "rev" in it })
        assertTrue(withEntry("bench-press") { it.copy(name = "Cable Fly") }.validate().any { "duplicate name" in it })
        assertTrue(withEntry("bench-press") { it.copy(muscleGroups = emptyList()) }.validate().any { "muscleGroups is empty" in it })
        assertTrue(withEntry("bench-press") { it.copy(muscleGroups = listOf("Chest", " ")) }.validate().any { "blank value" in it })
        assertTrue(withEntry("bench-press") { it.copy(muscleGroups = listOf("Chest", "Chest")) }.validate().any { "duplicate" in it })
        assertTrue(withEntry("bench-press") { it.copy(muscleGroups = listOf("Chest", " Back ")) }.validate().any { "spaces around it" in it })
        assertTrue(withEntry("bench-press") { it.copy(muscleGroup = " Chest", muscleGroups = listOf(" Chest")) }.validate().any { "spaces around it" in it })
        assertTrue(withEntry("bench-press") { it.copy(muscleGroups = listOf("Arms", "Chest")) }.validate().any { "muscleGroups[0]" in it })
        assertTrue(withEntry("bench-press") { it.copy(place = "gym") }.validate().any { "place gym" in it })
        assertTrue(withEntry("bench-press") { it.copy(sides = "both") }.validate().any { "sides both" in it })
        assertTrue(withEntry("bench-press") { it.copy(sides = "one-side") }.validate().any { "unilateral must be" in it })
        assertTrue(withEntry("bench-press") { it.copy(tracking = "distance") }.validate().any { "tracking distance" in it })
    }

    @Test
    fun `a partial demo pack works on fresh install and upgrade without changing custom media`() {
        val video = "file:///demos/bench-press.mp4"
        val demos = FormDemoMedia(catalog)
        fun installedDemo(exercise: com.swonal.kiosk.model.Exercise) =
            demos.resolve(exercise) { if (it == "bench-press") video else null }
        run()
        val installed = runBlocking { db.listExercises() }
        assertEquals(entries.size, installed.size)
        for (exercise in installed) {
            assertEquals(exercise.mediaUrl, demos.resolve(exercise))
            val expected = if (exercise.catalogKey == "bench-press") video else exercise.mediaUrl
            assertEquals(expected, installedDemo(exercise))
        }
        val bench = installed.single { it.catalogKey == "bench-press" }
        val review = bench.copy(mediaUrl = "/media/swonal-form-20261213/bench-press.mp4")
        assertEquals(bench.mediaUrl, demos.resolve(review))
        assertEquals(video, installedDemo(review))
        assertEquals(video, installedDemo(bench.copy(mediaUrl = null)))
        assertNull(demos.resolve(bench.copy(mediaUrl = null)))
        assertEquals(bench.mediaUrl, installedDemo(bench.copy(id = "custom", catalogKey = null)))
        val legacyBench = bench.copy(
            id = legacy("bench-press").ids.single(),
            catalogKey = null,
            mediaUrl = preArmScales("bench-press").mediaUrl
        )
        assertEquals(video, installedDemo(legacyBench))
        val custom = "/media/my-own-video.mp4"
        exec("UPDATE exercises SET media_url = '$custom' WHERE id = '${bench.id}'")
        run()
        val upgraded = runBlocking { db.listExercises() }.single { it.id == bench.id }
        assertEquals(custom, installedDemo(upgraded))
        assertEquals(custom, demos.resolve(upgraded))
    }

    @Test
    fun `fresh install gets every entry under its catalog id at epoch + 1 ms, and a second run writes nothing`() {
        val report = run()
        assertEquals(entries.size, report.inserted)
        assertEquals(emptyList<String>(), report.skipped)
        for (e in entries) {
            val r = row(e.id)
            assertNotNull(r, e.key)
            assertEquals(e.key, r!!.catalogKey)
            assertEquals(e.rev, r.catalogRev)
            assertEquals(e.managed().managedHash(), r.catalogHash)
            assertEquals(CATALOG_INSERT_UPDATED_AT_MS, r.updatedAtMs)
            assertEquals(0, r.dirty, "standalone: nothing queued")
        }
        val before = rows()
        assertEquals(CatalogReconcileReport(), run())
        assertEquals(before, rows())
    }

    @Test
    fun `with server sync configured the catalog writes are queued for the push`() {
        run(dirty = true)
        assertTrue(rows().all { it.dirty == 1 })
        val pushed = runBlocking { db.collectSyncPushRequest() }.exercises.first { it.id == entry("bench-press").id }
        assertEquals("bench-press", pushed.catalogKey)
        assertEquals(entry("bench-press").rev, pushed.catalogRev)
        assertEquals(entry("bench-press").managed().managedHash(), pushed.catalogHash)
    }

    @Test
    fun `an older kiosk install is updated in place by its old ids, a renamed row is kept`() {
        for (e in originals) insertLegacyRow(preArmScales(e.key), id = legacy(e.key).ids.single())
        val benchOld = legacy("bench-press").ids.single()
        exec("UPDATE exercises SET name = 'My Flat Bench', updated_at_ms = 7000 WHERE id = '$benchOld'")

        val report = run(dirty = true)
        assertEquals(newer.size, report.inserted)
        assertEquals(49, report.updated) // minus the renamed one (Push-Up gets its newer place field)
        assertEquals(entries.size, rows().size)
        val fly = row(legacy("cable-fly").ids.single())!!
        assertEquals(4, fly.recommendedRotation)
        assertEquals("3,4", fly.allowedRotations)
        assertEquals("cable-fly", fly.catalogKey)
        assertEquals(1_700_000_000_001L, fly.updatedAtMs)
        assertEquals(1, fly.dirty)
        val bench = row(benchOld)!!
        assertEquals("My Flat Bench", bench.name)
        assertEquals(2, bench.recommendedRotation)
        assertEquals("bench-press", bench.catalogKey)
        assertNull(bench.catalogRev)
        assertEquals(7000L, bench.updatedAtMs)
        assertEquals(0, bench.dirty)
        assertNull(row(entry("bench-press").id))
        val pushUp = row(legacy("push-up").ids.single())!!
        assertEquals(1_700_000_000_001L, pushUp.updatedAtMs, "an old seed's values: updated, stamped + 1 ms")
        assertEquals("push-up", pushUp.catalogKey)
        assertEquals("off-tonal", pushUp.place)
        row(legacy("alternating-reverse-lunge").ids.single())!!.let {
            assertEquals("alternating", it.sides)
            assertEquals(1, it.unilateral)
        }

        val settled = rows()
        run(dirty = true)
        assertEquals(settled, rows())
    }

    @Test
    fun `rows matched by name keep their ids, edited rows are only linked, deleted rows stay deleted`() {
        val byName = insertLegacyRow(preArmScales("face-pull"))
        val edited = insertLegacyRow(preArmScales("bench-press"), notes = "My own cue")
        val deleted = insertLegacyRow(preArmScales("cable-fly"), deletedAtMs = 5_000L)
        val report = run()
        assertEquals(entries.size - 3, report.inserted)
        assertEquals(1, report.updated)
        assertEquals(4, row(byName)!!.recommendedRotation)
        row(edited)!!.let {
            assertEquals("My own cue", it.notes)
            assertEquals(2, it.recommendedRotation)
            assertEquals("bench-press", it.catalogKey)
            assertNull(it.catalogHash)
        }
        row(deleted)!!.let {
            assertEquals(5_000L, it.deletedAtMs)
            assertEquals(preArmScales("cable-fly").recommendedRotation, it.recommendedRotation)
            assertEquals("cable-fly", it.catalogKey)
        }
        assertNull(row(entry("cable-fly").id), "a deleted built-in is not added back")
        assertEquals(entries.size, rows().size)
    }

    @Test
    fun `a renamed copy found by its old values is linked, two such copies are skipped`() {
        val renamed = insertLegacyRow(preArmScales("bench-press"), name = "My Flat Press")
        insertLegacyRow(preArmScales("cable-fly"), name = "Fly A")
        insertLegacyRow(preArmScales("cable-fly"), name = "Fly B")
        val report = run()
        assertEquals("bench-press", row(renamed)!!.catalogKey)
        assertEquals("My Flat Press", row(renamed)!!.name)
        assertNull(row(entry("bench-press").id))
        assertTrue(report.skipped.any { it.startsWith("cable-fly") })
        assertTrue(rows().none { it.catalogKey == "cable-fly" })
    }

    @Test
    fun `a row renamed to another move's name is not taken by that name when it belongs to another entry`() {
        // Cable Fly's row (its catalog id) was renamed "Bench Press"; Face Pull's row (linked, own id)
        // was renamed "Lat Pulldown". The real Bench Press and Lat Pulldown rows were renamed too.
        val fly = insertLegacyRow(preArmScales("cable-fly"), id = entry("cable-fly").id, name = "Bench Press")
        val face = insertLegacyRow(preArmScales("face-pull"), name = "Lat Pulldown")
        exec("UPDATE exercises SET catalog_key = 'face-pull' WHERE id = '$face'")
        val bench = insertLegacyRow(preArmScales("bench-press"), name = "My Flat Bench")
        val lat = insertLegacyRow(preArmScales("lat-pulldown"), name = "My Pulldown")
        val report = run()
        assertEquals(emptyList<String>(), report.skipped)
        assertEquals("cable-fly", row(fly)!!.catalogKey)
        assertEquals("face-pull", row(face)!!.catalogKey)
        assertEquals("bench-press", row(bench)!!.catalogKey)
        assertEquals("lat-pulldown", row(lat)!!.catalogKey)
        assertEquals(entries.size, rows().size)
    }

    @Test
    fun `a bumped rev reaches untouched rows only, and an older file never downgrades`() {
        run()
        exec("UPDATE exercises SET notes = 'Edited on this box', updated_at_ms = 5000 WHERE id = '${entry("cable-fly").id}'")
        val bumped = ExerciseCatalogTest.builtIn(entries.map {
            if (it.key == "bench-press" || it.key == "cable-fly") it.copy(rev = it.rev + 1, notes = it.notes + " (bumped)") else it
        })
        assertEquals(1, run(bumped).updated)
        row(entry("bench-press").id)!!.let {
            assertEquals(entry("bench-press").notes + " (bumped)", it.notes)
            assertEquals(entry("bench-press").rev + 1, it.catalogRev)
            assertEquals(CATALOG_INSERT_UPDATED_AT_MS + 1, it.updatedAtMs)
        }
        assertEquals("Edited on this box", row(entry("cable-fly").id)!!.notes)

        val afterV2 = rows()
        val older = run(catalog)
        assertEquals(1, older.newer)
        assertEquals(0, older.updated)
        assertEquals(afterV2, rows())
    }

    @Test
    fun `a rename onto a name that a later entry renames away goes through in the same run`() {
        run()
        // The first entry takes Cable Fly's name; Cable Fly (later in the file) moves to a new one, and a
        // new move takes Lat Pulldown's name while Lat Pulldown moves on too.
        val first = entries.first()
        val newMove = entry("cable-fly").copy(
            id = "0f8e6a52-4c1d-5b7e-9a3f-2d5c8b1e7a90", key = "zz-chain-move", name = "Lat Pulldown"
        )
        val renamed = entries.map {
            when (it.key) {
                first.key -> it.copy(rev = 2, name = "Cable Fly")
                "cable-fly" -> it.copy(rev = 2, name = "Cable Fly (chain test)")
                "lat-pulldown" -> it.copy(rev = 2, name = "Lat Pulldown (chain test)")
                else -> it
            }
        }.toMutableList().apply { add(1, newMove) } // before Lat Pulldown
        val c = ExerciseCatalogTest.builtIn(renamed)
        val report = run(c)
        assertEquals(emptyList<String>(), report.skipped)
        assertEquals(1, report.inserted)
        assertEquals(3, report.updated)
        assertEquals("Cable Fly", row(first.id)!!.name)
        assertEquals("Cable Fly (chain test)", row(entry("cable-fly").id)!!.name)
        assertEquals("Lat Pulldown", row(newMove.id)!!.name)
        val settled = rows()
        val again = run(c)
        assertEquals(0, again.inserted + again.updated + again.linked)
        assertEquals(settled, rows())
    }

    @Test
    fun `on an old install a new move taking a name that a set-aside rename gives up is added in the same run`() {
        for (e in originals) insertLegacyRow(preArmScales(e.key)) // own ids, no keys
        // Bench Press moves to Cable Fly's name (set aside until Cable Fly moves on), and a new move takes
        // the name "Bench Press". The old Bench Press row must not count as the user's own exercise.
        val newMove = entry("bench-press").copy(id = "0f8e6a52-4c1d-5b7e-9a3f-2d5c8b1e7a91", key = "zz-new-bench")
        val c = ExerciseCatalogTest.builtIn(
            entries.map {
                when (it.key) {
                    "bench-press" -> it.copy(rev = 2, name = "Cable Fly")
                    "cable-fly" -> it.copy(rev = 2, name = "Cable Fly (chain test)")
                    else -> it
                }
            } + newMove
        )
        val report = run(c)
        assertEquals(emptyList<String>(), report.skipped)
        assertEquals(newer.size + 1, report.inserted) // the test move and the newer moves
        row(newMove.id)!!.let {
            assertEquals("Bench Press", it.name)
            assertEquals("zz-new-bench", it.catalogKey)
        }
        assertEquals(1, rows().count { it.catalogKey == "bench-press" && it.name == "Cable Fly" })
        val settled = rows()
        val again = run(c)
        assertEquals(0, again.inserted + again.updated + again.linked)
        assertEquals(settled, rows())
    }

    @Test
    fun `on an old install a new move earlier in the file waits for an original move to give up its name`() {
        for (e in originals) insertLegacyRow(preArmScales(e.key)) // own ids, no keys
        // A new "Bench Press" comes first in the file; the original moves to "Flat Bench Press".
        val newMove = entry("bench-press").copy(id = "0f8e6a52-4c1d-5b7e-9a3f-2d5c8b1e7a92", key = "zz-new-bench")
        val c = ExerciseCatalogTest.builtIn(
            listOf(newMove) + entries.map { if (it.key == "bench-press") it.copy(rev = 2, name = "Flat Bench Press") else it }
        )
        val report = run(c)
        assertEquals(emptyList<String>(), report.skipped)
        assertEquals(newer.size + 1, report.inserted) // the test move and the newer moves
        row(newMove.id)!!.let {
            assertEquals("Bench Press", it.name)
            assertEquals("zz-new-bench", it.catalogKey)
        }
        assertEquals(1, rows().count { it.catalogKey == "bench-press" && it.name == "Flat Bench Press" })
        val settled = rows()
        val again = run(c)
        assertEquals(0, again.inserted + again.updated + again.linked)
        assertEquals(settled, rows())
    }

    @Test
    fun `a catalog rename onto the name of the user's own exercise is still skipped`() {
        run()
        val mine = insertLegacyRow(preArmScales("bench-press"), name = "My Own Move", notes = "mine")
        val report = run(withEntry("bench-press") { it.copy(rev = 2, name = "My Own Move") })
        assertEquals(0, report.updated)
        assertEquals(
            listOf("bench-press: renaming ${entry("bench-press").id} to \"My Own Move\" collides with $mine"),
            report.skipped
        )
    }

    @Test
    fun `an edit equal to an old seed's values is kept once the catalog has written the row`() {
        run()
        val benchId = entry("bench-press").id
        val old = preArmScales("bench-press")
        exec(
            "UPDATE exercises SET recommended_height = ${old.recommendedHeight}, recommended_rotation = ${old.recommendedRotation}, " +
                "recommended_angle = ${old.recommendedAngle}, allowed_rotations = '', updated_at_ms = 5000 WHERE id = '$benchId'"
        )
        val before = rows()
        val report = run(dirty = true)
        assertEquals(0, report.updated)
        assertEquals(before, rows())
        assertEquals(2, row(benchId)!!.recommendedRotation)
    }

    @Test
    fun `a renamed then deleted built-in is linked, stays deleted and is not added back`() {
        val gone = insertLegacyRow(preArmScales("bench-press"), name = "My Flat Press", deletedAtMs = 5_000L)
        assertEquals(entries.size - 1, run().inserted)
        row(gone)!!.let {
            assertEquals("bench-press", it.catalogKey)
            assertEquals(5_000L, it.deletedAtMs)
            assertEquals("My Flat Press", it.name)
        }
        assertNull(row(entry("bench-press").id))

        // A live renamed copy wins over the deleted one.
        exec("DELETE FROM exercises")
        val dead = insertLegacyRow(preArmScales("bench-press"), name = "Old Press", deletedAtMs = 5_000L)
        val alive = insertLegacyRow(preArmScales("bench-press"), name = "My Press")
        run()
        assertEquals("bench-press", row(alive)!!.catalogKey)
        assertNull(row(dead)!!.catalogKey)
    }

    @Test
    fun `a user exercise named like a newer move is left alone and the move skipped`() {
        val newMove = entry("bench-press").copy(
            id = "0f8e6a52-4c1d-5b7e-9a3f-2d5c8b1e7a90", key = "zz-sled-push", name = "Sled Push (test)"
        )
        val mine = insertLegacyRow(preArmScales("bench-press"), name = "Sled Push (test)", notes = "mine")
        val report = run(ExerciseCatalogTest.builtIn(entries + newMove))
        assertEquals(listOf("zz-sled-push: the name \"Sled Push (test)\" belongs to a user exercise ($mine)"), report.skipped)
        assertNull(row(mine)!!.catalogKey)
        assertNull(row(newMove.id))
    }

    @Test
    fun `an install with only the original 50 gets exactly the newer moves added, nothing else changes, rerun silent`() {
        run(originalCatalog) // the catalog before this version held exactly these 50 entries
        val mine = insertLegacyRow(preArmScales("bench-press"), name = "My Garage Sled Push", notes = "mine")
        val before = rows()
        val report = run()
        assertEquals(96, newer.size)
        assertEquals(CatalogReconcileReport(inserted = newer.size), report)
        val after = rows().associateBy { it.id }
        for (r in before) assertEquals(r, after[r.id], r.name)
        assertNull(row(mine)!!.catalogKey)
        for (e in newer) {
            val r = row(e.id)
            assertNotNull(r, e.key)
            assertEquals(e.name, r!!.name)
            assertEquals(e.key, r.catalogKey)
            assertEquals(1, r.catalogRev)
            assertEquals(e.managed().managedHash(), r.catalogHash)
            assertEquals(CATALOG_INSERT_UPDATED_AT_MS, r.updatedAtMs)
        }
        assertEquals(entries.size + 1, rows().size)
        val settled = rows()
        assertEquals(CatalogReconcileReport(), run())
        assertEquals(settled, rows())
    }

    @Test
    fun `a user's own exercise named like one of the newer moves stays theirs, only that move is skipped`() {
        run(originalCatalog)
        val mine = insertLegacyRow(preArmScales("bench-press"), name = "Skull Crusher", notes = "My EZ-bar version")
        val mineBefore = row(mine)
        val report = run()
        assertEquals(newer.size - 1, report.inserted)
        assertEquals(listOf("skull-crusher: the name \"Skull Crusher\" belongs to a user exercise ($mine)"), report.skipped)
        assertEquals(mineBefore, row(mine))
        assertNull(row(entry("skull-crusher").id))
        val again = run()
        assertEquals(0, again.inserted + again.updated + again.linked)
        assertEquals(mineBefore, row(mine))
    }

    @Test
    fun `pull merge by key or name keeps a deleted local built-in deleted`() = runBlocking {
        run()
        val flyLocal = entry("cable-fly").id
        val faceLocal = entry("face-pull").id
        exec("UPDATE exercises SET deleted_at_ms = 6000, updated_at_ms = 6000 WHERE id IN ('$flyLocal', '$faceLocal')")
        val bundle = db.exportRestoreBundle().exercises
        // The server holds both under other ids with older stamps: Cable Fly under another name (key
        // merge), Face Pull under its name (name merge). Neither is deleted there.
        db.applyPulledSync(SyncPullResponse(exercises = listOf(
            bundle.first { it.id == flyLocal }.copy(id = "server-fly", name = "Cable Crossover", deletedAtMs = null, updatedAtMs = 2_000),
            bundle.first { it.id == faceLocal }.copy(id = "server-face", deletedAtMs = null, updatedAtMs = 2_000)
        )))
        for (id in listOf("server-fly", "server-face")) {
            val r = row(id)!!
            assertEquals(6_000L, r.deletedAtMs, "$id stays deleted")
            assertNotNull(r.catalogKey)
        }
        assertNull(row(flyLocal))
        assertNull(row(faceLocal))
        assertTrue(db.listExercises().none { it.id == "server-fly" || it.id == "server-face" })
    }

    @Test
    fun `an id remap keeps a dirty local row dirty, so its newer edit is kept and still pushed`() = runBlocking {
        run()
        val flyLocal = entry("cable-fly").id
        val faceLocal = entry("face-pull").id
        exec("UPDATE exercises SET notes = 'kiosk edit', updated_at_ms = 6000, dirty_sync = 1 WHERE id IN ('$flyLocal', '$faceLocal')")
        val bundle = db.exportRestoreBundle().exercises
        // First sync: the server holds both under other ids with older stamps, Cable Fly under another
        // name (key merge), Face Pull under its name (name merge). The newer local edits win.
        db.applyPulledSync(SyncPullResponse(exercises = listOf(
            bundle.first { it.id == flyLocal }.copy(id = "server-fly", name = "Cable Crossover", notes = "server", updatedAtMs = 2_000),
            bundle.first { it.id == faceLocal }.copy(id = "server-face", notes = "server", updatedAtMs = 2_000)
        )), preferRemoteOnInitialImport = true)
        for (id in listOf("server-fly", "server-face")) {
            val r = row(id)!!
            assertEquals("kiosk edit", r.notes, id)
            assertEquals(1, r.dirty, id)
        }
        assertTrue(db.collectSyncPushRequest().exercises.map { it.id }.containsAll(listOf("server-fly", "server-face")))

        // Push acknowledged with a remap: a row edited after the push was collected stays dirty, the
        // other one is clean.
        val benchLocal = entry("bench-press").id
        val rowLocal = entry("bicep-curl").id
        exec("UPDATE exercises SET dirty_sync = 0")
        exec("UPDATE exercises SET dirty_sync = 1, updated_at_ms = 5000 WHERE id IN ('$benchLocal', '$rowLocal')")
        val pushed = db.collectSyncPushRequest()
        exec("UPDATE exercises SET notes = 'after the push', updated_at_ms = 7000 WHERE id = '$benchLocal'")
        db.markPushedClean(pushed, mapOf(benchLocal to "server-bench", rowLocal to "server-curl"))
        row("server-bench")!!.let {
            assertEquals("after the push", it.notes)
            assertEquals(1, it.dirty)
        }
        assertEquals(0, row("server-curl")!!.dirty)
    }

    @Test
    fun `a reconcile that throws rolls back only its own writes, startup and demo seeding go on`() = runBlocking {
        // Injected failure: inserting the 8th entry (Push-Up) aborts.
        exec(
            "CREATE TRIGGER fail_catalog BEFORE INSERT ON exercises WHEN NEW.catalog_key = 'push-up' " +
                "BEGIN SELECT RAISE(ABORT, 'injected failure'); END;"
        )
        val report = db.seedIfEmpty(
            java.io.File("src/main/assets/seed/seed_catalog.json").readText(),
            includeDemoUsersAndRoutines = true,
            catalog = catalog
        )!!
        // (The JVM test stub of android.database.SQLException drops the message; the device keeps it.)
        assertTrue(report.errors.single().startsWith("reconcile failed"), report.errors.toString())
        assertEquals(0, rows().size, "the 7 rows inserted before the failure were rolled back")
        assertEquals(2, db.listUsers().size, "demo profiles still seeded")

        exec("DROP TRIGGER fail_catalog")
        assertEquals(entries.size, run().inserted)
    }

    @Test
    fun `an invalid catalog writes nothing`() {
        val report = run(withEntry("bench-press") { it.copy(allowedRotations = listOf(5, 6)) })
        assertTrue(report.errors.isNotEmpty())
        assertEquals(0, rows().size)
    }

    @Test
    fun `pull keeps the catalog key fill-only, rev and hash ride a winning write, merge by key`() = runBlocking {
        run()
        val benchId = entry("bench-press").id
        val rev = entry("bench-press").rev
        val base = db.exportRestoreBundle().exercises.first { it.id == benchId }
        val h = "b".repeat(64)
        // A winning server write with a newer rev: rev and hash follow, the key cannot change.
        db.applyPulledSync(SyncPullResponse(exercises = listOf(
            base.copy(notes = "server", catalogKey = "someone-else", catalogRev = rev + 1, catalogHash = h, updatedAtMs = 9_000)
        )))
        row(benchId)!!.let {
            assertEquals("server", it.notes)
            assertEquals("bench-press", it.catalogKey)
            assertEquals(rev, it.catalogRev, "another key's rev is ignored")
        }
        db.applyPulledSync(SyncPullResponse(exercises = listOf(
            base.copy(catalogRev = rev + 1, catalogHash = h, updatedAtMs = 10_000)
        )))
        row(benchId)!!.let {
            assertEquals(rev + 1, it.catalogRev)
            assertEquals(h, it.catalogHash)
        }
        // An older server omits the fields: all kept.
        db.applyPulledSync(SyncPullResponse(exercises = listOf(
            base.copy(catalogKey = null, catalogRev = null, catalogHash = null, updatedAtMs = 11_000)
        )))
        row(benchId)!!.let {
            assertEquals("bench-press", it.catalogKey)
            assertEquals(rev + 1, it.catalogRev)
            assertEquals(h, it.catalogHash)
        }

        // The server holds Cable Fly under another id and a new name: merged into the local row by key.
        val flyLocal = entry("cable-fly").id
        val serverFly = db.exportRestoreBundle().exercises.first { it.id == flyLocal }
            .copy(id = "server-fly-id", name = "Cable Crossover (renamed)", updatedAtMs = 12_000)
        db.applyPulledSync(SyncPullResponse(exercises = listOf(serverFly)))
        assertNull(row(flyLocal))
        row("server-fly-id")!!.let {
            assertEquals("Cable Crossover (renamed)", it.name)
            assertEquals("cable-fly", it.catalogKey)
        }
        assertEquals(1, rows().count { it.catalogKey == "cable-fly" })
    }

    /** As the previous version left a row: its hash, rev 1, and none of the newer fields. */
    private fun asPart2(key: String) {
        val e = entry(key)
        val part2 = e.managed().part2Hash()
        exec(
            "UPDATE exercises SET muscle_groups = NULL, place = NULL, sides = NULL, tracking = NULL, " +
                "catalog_rev = 1, catalog_hash = '$part2' WHERE id = '${e.id}'"
        )
    }

    @Test
    fun `an install upgraded from the previous version - 48 linked, Push-Up and the lunge updated, rerun silent`() {
        run(originalCatalog) // the previous version's catalog held only the original 50
        for (e in originals) asPart2(e.key)
        exec("UPDATE exercises SET updated_at_ms = 5000")
        val report = run(dirty = true)
        assertEquals(newer.size, report.inserted)
        assertEquals(2, report.updated)
        assertEquals(48, report.linked)
        assertEquals(emptyList<String>(), report.skipped)
        row(entry("push-up").id)!!.let {
            assertEquals("off-tonal", it.place)
            assertEquals("together", it.sides)
            assertEquals("[\"Chest\"]", it.muscleGroups)
            assertEquals("reps", it.tracking)
            assertEquals(2, it.catalogRev)
            assertEquals(entry("push-up").managed().managedHash(), it.catalogHash)
            assertEquals(5001L, it.updatedAtMs)
            assertEquals(1, it.dirty)
        }
        row(entry("alternating-reverse-lunge").id)!!.let {
            assertEquals("alternating", it.sides)
            assertEquals(1, it.unilateral)
            assertEquals(2, it.catalogRev)
        }
        row(entry("bench-press").id)!!.let {
            assertEquals(entry("bench-press").managed().managedHash(), it.catalogHash, "hash moved to the new formula")
            assertEquals(entry("bench-press").rev, it.catalogRev)
            assertEquals(5000L, it.updatedAtMs, "bookkeeping only")
            assertEquals(0, it.dirty)
            assertNull(it.place, "newer fields stay unset; they read as the defaults")
        }
        val settled = rows()
        assertEquals(CatalogReconcileReport(), run(dirty = true))
        assertEquals(settled, rows())
    }

    @Test
    fun `a previous-version hash on a row whose newer fields are set counts as an edit`() {
        run()
        val pushUp = entry("push-up").id
        // Someone on this version set Push-Up back to on-Tonal, then an older peer synced its own hash in.
        exec(
            "UPDATE exercises SET place = 'tonal', catalog_rev = 1, " +
                "catalog_hash = '${entry("push-up").managed().part2Hash()}' WHERE id = '$pushUp'"
        )
        val before = rows()
        val report = run()
        assertEquals(0, report.updated)
        assertEquals(before, rows())
    }

    @Test
    fun `rows whose newer fields an older peer dropped count as untouched, and the fields stay unset`() {
        run()
        // The same row could carry an owner's change to one of these fields, made on a newer engine that
        // still holds it, so the values the rows are judged with are never stored.
        exec("UPDATE exercises SET muscle_groups = NULL, place = NULL, sides = NULL, tracking = NULL, updated_at_ms = 5000")
        val before = rows()
        assertEquals(CatalogReconcileReport(), run(dirty = true))
        assertEquals(before, rows())
    }

    @Test
    fun `a dropped-fields row whose demo media is filled is stamped, and the dropped fields stay unset`() {
        run()
        val pushUp = entry("push-up")
        exec(
            "UPDATE exercises SET muscle_groups = NULL, place = NULL, sides = NULL, tracking = NULL, media_url = NULL, " +
                "updated_at_ms = 5000 WHERE id = '${pushUp.id}'"
        )
        assertEquals(1, run(dirty = true).updated)
        row(pushUp.id)!!.let {
            assertEquals(pushUp.mediaUrl, it.mediaUrl)
            assertNull(it.place)
            assertNull(it.sides)
            assertNull(it.tracking)
            assertNull(it.muscleGroups)
            assertEquals(5001L, it.updatedAtMs)
            assertEquals(1, it.dirty)
        }
        val settled = rows()
        assertEquals(CatalogReconcileReport(), run(dirty = true))
        assertEquals(settled, rows())
    }

    @Test
    fun `a dropped-fields row holding an older rev is moved to the current rev, the dropped fields stay unset`() {
        run()
        val pushUp = entry("push-up")
        val v1 = pushUp.copy(rev = 1, notes = "Old push-up cue.")
        exec(
            "UPDATE exercises SET muscle_groups = NULL, place = NULL, sides = NULL, tracking = NULL, notes = 'Old push-up cue.', " +
                "catalog_rev = 1, catalog_hash = '${v1.managed().managedHash()}', updated_at_ms = 5000 WHERE id = '${pushUp.id}'"
        )
        assertEquals(1, run(dirty = true).updated)
        row(pushUp.id)!!.let {
            assertEquals(pushUp.notes, it.notes)
            assertNull(it.place)
            assertNull(it.sides)
            assertNull(it.tracking)
            assertNull(it.muscleGroups)
            assertEquals(2, it.catalogRev)
            assertEquals(pushUp.managed().managedHash(), it.catalogHash)
            assertEquals(5001L, it.updatedAtMs)
        }
        val settled = rows()
        assertEquals(CatalogReconcileReport(), run(dirty = true))
        assertEquals(settled, rows())
    }

    @Test
    fun `a row with only some newer fields dropped keeps the ones it holds and leaves the rest unset`() {
        run()
        val lunge = entry("alternating-reverse-lunge")
        val old = lunge.copy(rev = 1, notes = "Old cue.")
        exec(
            "UPDATE exercises SET muscle_groups = NULL, place = NULL, tracking = NULL, notes = 'Old cue.', " +
                "catalog_rev = 1, catalog_hash = '${old.managed().managedHash()}', updated_at_ms = 5000 WHERE id = '${lunge.id}'"
        )
        assertEquals(1, run(dirty = true).updated)
        row(lunge.id)!!.let {
            assertEquals(lunge.notes, it.notes)
            assertEquals("alternating", it.sides)
            assertNull(it.place)
            assertNull(it.tracking)
            assertNull(it.muscleGroups)
            assertEquals(lunge.managed().managedHash(), it.catalogHash)
        }
    }

    @Test
    fun `a dropped field the catalog changes is written, the ones it keeps stay unset`() {
        run()
        // Push-Up as a newer engine's rev 1 wrote it (on-Tonal), the fields then dropped by an older peer.
        // Rev 2 makes it off-Tonal: the catalog's own change, so it is stored.
        val pushUp = entry("push-up")
        val v1 = pushUp.copy(rev = 1, place = "tonal")
        exec(
            "UPDATE exercises SET muscle_groups = NULL, place = NULL, sides = NULL, tracking = NULL, " +
                "catalog_rev = 1, catalog_hash = '${v1.managed().managedHash()}', updated_at_ms = 5000 WHERE id = '${pushUp.id}'"
        )
        assertEquals(1, run(dirty = true).updated)
        row(pushUp.id)!!.let {
            assertEquals("off-tonal", it.place)
            assertNull(it.sides)
            assertNull(it.tracking)
            assertNull(it.muscleGroups)
            assertEquals(2, it.catalogRev)
        }
        val settled = rows()
        assertEquals(CatalogReconcileReport(), run(dirty = true))
        assertEquals(settled, rows())
    }

    @Test
    fun `a dropped field is recognised by its hash when the new rev changes it back to the default`() {
        run()
        // Push-Up as rev 2 wrote it (off-Tonal), the fields then dropped by an older peer. A rev 3 that makes
        // it on-Tonal again and changes its notes still applies: the hash proves the row held off-Tonal.
        val pushUp = entry("push-up")
        exec("UPDATE exercises SET muscle_groups = NULL, place = NULL, sides = NULL, tracking = NULL, updated_at_ms = 5000 WHERE id = '${pushUp.id}'")
        val rev3 = withEntry("push-up") { it.copy(rev = 3, place = "tonal", notes = "New push-up cue.") }
        val report = run(rev3, dirty = true)
        assertEquals(1, report.updated)
        assertEquals(emptyList<String>(), report.skipped)
        row(pushUp.id)!!.let {
            assertEquals("New push-up cue.", it.notes)
            assertEquals("tonal", it.place)
            assertNull(it.sides)
            assertNull(it.tracking)
            assertNull(it.muscleGroups)
            assertEquals(3, it.catalogRev)
            assertEquals(5001L, it.updatedAtMs)
        }
        val settled = rows()
        assertEquals(CatalogReconcileReport(), run(rev3, dirty = true))
        assertEquals(settled, rows())
    }

    @Test
    fun `a user edit of a newer field is kept`() = runBlocking {
        run()
        val pushUp = entry("push-up").id
        val edited = db.updateExercise(pushUp, place = "tonal")!!
        assertEquals("tonal", edited.place)
        val before = rows()
        val report = run()
        assertEquals(0, report.updated)
        assertEquals(before, rows())
        assertEquals("tonal", db.getExerciseById(pushUp)!!.place)
    }

    /** The values these entries had at rev 1, before the attachment fix. */
    private val beforeAttachmentFix: Map<String, (CatalogExercise) -> CatalogExercise> = mapOf(
        "bench-press" to { e -> e.copy(rev = 1, accessory = "BAR", notes = "Flat bench barbell press with Smart Bar.") },
        "standing-overhead-press" to { e -> e.copy(rev = 1, accessory = "BAR", notes = "Strict vertical barbell press overhead.") },
        "front-raise" to { e -> e.copy(rev = 1, accessory = "BAR", notes = "Raise Smart Bar to eye level.") },
        "upright-row" to { e -> e.copy(rev = 1, accessory = "BAR") },
        "goblet-squat" to { e -> e.copy(rev = 1, accessory = "BAR", notes = "Front-racked Smart Bar squat.") },
        "rotational-lift" to { e -> e.copy(rev = 1, accessory = "HANDLES") },
        "straight-arm-pulldown" to { e -> e.copy(rev = 1, accessory = "ROPE", notes = "Lock elbows slightly and sweep rope to thighs.") }
    )

    /** The catalog file as it was before the fix (no Barbell Bench Press yet). */
    private val beforeFixCatalog = ExerciseCatalogTest.builtIn(
        entries.filter { it.key != "barbell-bench-press" }.map { beforeAttachmentFix[it.key]?.invoke(it) ?: it }
    )

    @Test
    fun `the attachment fix reaches an install on the previous catalog, an edited move and an older file are left alone`() {
        run(beforeFixCatalog)
        val frontRaise = entry("front-raise").id
        exec("UPDATE exercises SET notes = 'My own bar cue', updated_at_ms = 5000 WHERE id = '$frontRaise'")
        val before = rows()

        assertEquals(CatalogReconcileReport(inserted = 1, updated = 6), run())
        for (key in beforeAttachmentFix.keys - "front-raise") {
            val e = entry(key)
            row(e.id)!!.let { // same id: routines and set logs still point at it
                assertEquals(e.notes, it.notes, key)
                assertEquals(2, it.catalogRev, key)
                assertEquals(e.managed().managedHash(), it.catalogHash, key)
                assertEquals(CATALOG_INSERT_UPDATED_AT_MS + 1, it.updatedAtMs, key)
            }
            assertEquals(e.accessory, runBlocking { db.getExerciseById(e.id) }!!.accessory, key)
        }
        // The owner edited Front Raise: it keeps its content (and the bar) and stays at rev 1.
        row(frontRaise)!!.let {
            assertEquals("My own bar cue", it.notes)
            assertEquals(1, it.catalogRev)
        }
        assertEquals("BAR", runBlocking { db.getExerciseById(frontRaise) }!!.accessory)
        runBlocking { db.getExerciseById(entry("barbell-bench-press").id) }!!.let {
            assertEquals("Barbell Bench Press", it.name)
            assertEquals("BAR", it.accessory)
        }
        // Every other move is unchanged.
        val after = rows().associateBy { it.id }
        for (r in before.filter { it.catalogKey !in beforeAttachmentFix }) assertEquals(r, after[r.id], r.name)

        val settled = rows()
        assertEquals(CatalogReconcileReport(), run())
        assertEquals(settled, rows())
        // A peer still on the previous file never moves them back.
        assertEquals(CatalogReconcileReport(newer = 6), run(beforeFixCatalog))
        assertEquals(settled, rows())
    }

    @Test
    fun `a newer move never adopts a differently named user row that holds its values`() {
        run()
        val newMove = entry("bench-press").copy(
            id = "0f8e6a52-4c1d-5b7e-9a3f-2d5c8b1e7a93", key = "zz-press-variant", name = "Press Variant (test)"
        )
        val mine = insertLegacyRow(newMove.asLegacyValues(), name = "My Press Copy")
        val report = run(ExerciseCatalogTest.builtIn(entries + newMove))
        assertEquals(1, report.inserted)
        assertEquals(emptyList<String>(), report.skipped)
        row(mine)!!.let {
            assertNull(it.catalogKey, "the user's own row stays theirs")
            assertEquals("My Press Copy", it.name)
        }
        assertEquals("zz-press-variant", row(newMove.id)!!.catalogKey)
    }
}
