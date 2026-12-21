package com.swonal.kiosk.db

import androidx.sqlite.execSQL
import com.swonal.kiosk.engine.LocalWorkoutEngine
import com.swonal.kiosk.model.AccessoryCatalog
import com.swonal.kiosk.model.ArmPositionSets
import com.swonal.kiosk.model.ExerciseFields
import com.swonal.kiosk.model.SwonalJson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID

/** packages/catalog/exercises.json: the same file server-app seeds from (see its exerciseCatalog.test.ts). */
class ExerciseCatalogTest {

    @TempDir
    lateinit var tempDir: Path

    companion object {
        // Unit tests run from packages/android-kiosk/app.
        val CATALOG_FILE = File("../../catalog/exercises.json")
        val FIELDS = setOf(
            "id", "key", "rev", "name", "muscleGroup", "muscleGroups", "muscleProfile", "accessory",
            "recommendedHeight", "recommendedRotation", "recommendedAngle",
            "allowedHeights", "allowedRotations", "allowedAngles",
            "unilateral", "sides", "place", "tracking", "notes", "mediaUrl"
        )
        /** Any accessory the app accepts (ankle straps since #31). */
        val ACCESSORIES = AccessoryCatalog.ALL.toSet()
        val UUID_RE = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

        fun catalogJson(): String {
            assertTrue(CATALOG_FILE.exists(), "packages/catalog/exercises.json must exist")
            return CATALOG_FILE.readText()
        }

        fun catalog(): List<CatalogExercise> = ExerciseCatalog.parse(catalogJson())

        val LEGACY_FILE = File("../../catalog/legacy-seed.json")

        /** The catalog and the old seed values, as the app loads them for the startup reconcile. */
        fun builtIn(entries: List<CatalogExercise> = catalog()): BuiltInExerciseCatalog =
            BuiltInExerciseCatalog(entries, ExerciseCatalog.parseLegacy(LEGACY_FILE.readText()))

        /** RFC 9562 UUIDv5 (SHA-1 via MessageDigest; API 23 safe). The server test computes the same ids. */
        fun uuidV5(namespace: String, name: String): String {
            val ns = namespace.replace("-", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val digest = MessageDigest.getInstance("SHA-1").apply {
                update(ns)
                update(name.toByteArray(Charsets.UTF_8))
            }.digest()
            val b = digest.copyOf(16)
            b[6] = ((b[6].toInt() and 0x0f) or 0x50).toByte()
            b[8] = ((b[8].toInt() and 0x3f) or 0x80).toByte()
            val h = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }
            return "${h.substring(0, 8)}-${h.substring(8, 12)}-${h.substring(12, 16)}-${h.substring(16, 20)}-${h.substring(20)}"
        }
    }

    @Test
    fun `uuidV5 matches the RFC 9562 example`() {
        assertEquals(
            "2ed6657d-e927-568b-95e1-2665a8aea6a2",
            uuidV5("6ba7b810-9dad-11d1-80b4-00c04fd430c8", "www.example.com")
        )
    }

    @Test
    fun `every entry has exactly the known fields`() {
        val raw = SwonalJson.parseToJsonElement(catalogJson()).jsonObject["exercises"]!!.jsonArray
        assertEquals(331, raw.size)
        for (entry in raw) {
            val obj = entry as JsonObject
            assertEquals(FIELDS, obj.keys, "fields of ${obj["key"]}")
            assertEquals(setOf("primary", "secondary"), obj["muscleProfile"]!!.jsonObject.keys)
            for (f in listOf("id", "key", "name", "muscleGroup", "accessory", "sides", "place", "tracking", "notes", "mediaUrl")) {
                assertTrue(obj[f]!!.jsonPrimitive.isString, "${obj["key"]}.$f is a string")
                assertTrue(obj[f]!!.jsonPrimitive.content.isNotBlank(), "${obj["key"]}.$f is not blank")
            }
        }
    }

    @Test
    fun `muscleGroups, place, sides and tracking are valid and agree with muscleGroup and unilateral`() {
        for (e in catalog()) {
            assertTrue(e.muscleGroups.isNotEmpty(), "muscleGroups of ${e.key}")
            assertEquals(e.muscleGroup, e.muscleGroups.first(), "muscleGroup of ${e.key} is the first group")
            assertEquals(e.muscleGroups.distinct(), e.muscleGroups, "no duplicate groups in ${e.key}")
            assertTrue(e.place in ExerciseFields.PLACES, "place of ${e.key}")
            assertTrue(e.sides in ExerciseFields.SIDES, "sides of ${e.key}")
            assertEquals(e.sides != ExerciseFields.SIDES_TOGETHER, e.unilateral, "unilateral of ${e.key}")
            assertTrue(e.tracking in ExerciseFields.TRACKINGS, "tracking of ${e.key}")
        }
        val pushUp = catalog().first { it.key == "push-up" }
        assertEquals(ExerciseFields.PLACE_OFF_TONAL, pushUp.place)
        assertEquals(ExerciseFields.SIDES_ALTERNATING, catalog().first { it.key == "alternating-reverse-lunge" }.sides)
    }

    @Test
    fun `keys, names and ids are unique and keys are slugs`() {
        val entries = catalog()
        assertEquals(entries.size, entries.map { it.key }.toSet().size, "unique keys")
        assertEquals(entries.size, entries.map { it.name.trim().lowercase() }.toSet().size, "unique names")
        assertEquals(entries.size, entries.map { it.id }.toSet().size, "unique ids")
        entries.forEach { assertTrue(Regex("^[a-z0-9]+(-[a-z0-9]+)*$").matches(it.key), "slug ${it.key}") }
    }

    @Test
    fun `id is uuidv5 of the key in the catalog namespace, never a v4 id`() {
        assertTrue(UUID_RE.matches(ExerciseCatalog.NAMESPACE))
        for (e in catalog()) {
            assertTrue(UUID_RE.matches(e.id), "uuid ${e.key}")
            assertEquals(uuidV5(ExerciseCatalog.NAMESPACE, e.key), e.id, "id of ${e.key}")
            assertEquals('5', e.id[14], "version nibble of ${e.key}")
            assertTrue(e.id[19] in "89ab", "variant of ${e.key}")
        }
    }

    @Test
    fun `accessory and arm positions are valid and allowed sets contain the recommended value`() {
        for (e in catalog()) {
            assertTrue(e.accessory in ACCESSORIES, "accessory of ${e.key}")
            val axes = listOf(
                Triple("height", e.recommendedHeight to e.allowedHeights, ArmPositionSets.HEIGHT_RANGE),
                Triple("rotation", e.recommendedRotation to e.allowedRotations, ArmPositionSets.ROTATION_RANGE),
                Triple("angle", e.recommendedAngle to e.allowedAngles, ArmPositionSets.ANGLE_RANGE)
            )
            for ((axis, values, range) in axes) {
                val (recommended, allowed) = values
                assertTrue(recommended in range, "${e.key} recommended $axis $recommended in $range")
                assertTrue(allowed.all { it in range }, "${e.key} allowed $axis $allowed in $range")
                assertEquals(allowed.distinct().sorted(), allowed, "${e.key} allowed $axis sorted, no duplicates")
                // Both engines would add a missing recommended value on their own; the catalog must not rely on it.
                assertTrue(allowed.isEmpty() || recommended in allowed, "${e.key} allowed $axis $allowed has $recommended")
                assertEquals(allowed, ArmPositionSets.normalize(allowed, recommended, range), "${e.key} $axis already normalised")
            }
        }
    }

    @Test
    fun `the moves fixed in rev 2 use the attachment a Tonal uses, and Barbell Bench Press keeps the bar version`() {
        val fixed = mapOf(
            "bench-press" to "HANDLES",
            "standing-overhead-press" to "HANDLES",
            "front-raise" to "HANDLES",
            "goblet-squat" to "HANDLES",
            "straight-arm-pulldown" to "HANDLES",
            "upright-row" to "ROPE",
            "rotational-lift" to "ROPE"
        )
        val entries = catalog().associateBy { it.key }
        for ((key, accessory) in fixed) {
            assertEquals(accessory, entries.getValue(key).accessory, "accessory of $key")
            assertTrue(entries.getValue(key).rev >= 2, "rev of $key")
        }
        val bench = entries.getValue("bench-press")
        val barbell = entries.getValue("barbell-bench-press")
        assertEquals("Barbell Bench Press", barbell.name)
        assertEquals("BAR", barbell.accessory)
        assertEquals("Chest", barbell.muscleGroup)
        assertEquals(1, barbell.rev)
        assertEquals(bench.recommendedHeight to bench.recommendedAngle, barbell.recommendedHeight to barbell.recommendedAngle)
    }

    @Test
    fun `a name or note that names an attachment agrees with the move's accessory`() {
        val words = listOf(
            Regex("\\bbar\\b|barbell", RegexOption.IGNORE_CASE) to "BAR",
            Regex("\\brope\\b", RegexOption.IGNORE_CASE) to "ROPE",
            Regex("\\bhandles?\\b", RegexOption.IGNORE_CASE) to "HANDLES",
            Regex("\\bankle straps?\\b", RegexOption.IGNORE_CASE) to "ANKLE_STRAPS"
        )
        for (e in catalog()) {
            for ((re, accessory) in words) {
                if (re.containsMatchIn(e.name)) assertEquals(accessory, e.accessory, "${e.key} name")
                if (re.containsMatchIn(e.notes)) assertEquals(accessory, e.accessory, "${e.key} notes")
            }
        }
    }

    @Test
    fun `every mediaUrl is a bundled kiosk asset`() {
        for (e in catalog()) {
            assertTrue(Regex("^/media/[a-z0-9-]+\\.svg$").matches(e.mediaUrl), "mediaUrl of ${e.key}")
            assertTrue(File("src/main/assets/media/${e.mediaUrl.removePrefix("/media/")}").exists(), e.mediaUrl)
        }
    }

    @Test
    fun `the build copies the catalog into the APK assets unchanged`() {
        // Written by syncCatalogAssets (app/build.gradle.kts), which runs before every build.
        val generated = File("build/generated/catalogAssets/${ExerciseCatalog.ASSET_PATH}")
        assertTrue(generated.exists(), "${generated.path} missing: syncCatalogAssets did not run")
        assertEquals(catalogJson(), generated.readText())
        val legacy = File("build/generated/catalogAssets/${ExerciseCatalog.LEGACY_ASSET_PATH}")
        assertTrue(legacy.exists(), "${legacy.path} missing: syncCatalogAssets did not copy legacy-seed.json")
        assertEquals(LEGACY_FILE.readText(), legacy.readText())
    }

    @Test
    fun `demo seed has no exercises of its own and only points at catalog ids`() {
        val seed = SwonalJson.decodeFromString<SeedCatalogDto>(File("src/main/assets/seed/seed_catalog.json").readText())
        val ids = catalog().map { it.id }.toSet()
        assertTrue(seed.exercises.isEmpty(), "seed_catalog.json must not define exercises")
        val refs = seed.templates.flatMap { t -> t.blocks.flatMap { b -> b.items.map { it.exerciseId } } } +
            seed.personalRecords.map { it.exerciseId }
        assertEquals(42, refs.size)
        refs.forEach { assertTrue(it in ids, "demo seed refers to unknown exercise $it") }
    }

    @Test
    fun `fresh install seeds only core exercises until a program is imported`() = runBlocking {
        val db = SwonalDatabase(tempDir.resolve("fresh.db").toFile().absolutePath)
        try {
            val engine = LocalWorkoutEngine(db = db, daemonSetWeight = { _, _, _ -> }, daemonResetReps = {})
            engine.initialize(
                File("src/main/assets/seed/seed_catalog.json").readText(),
                includeDemoUsersAndRoutines = true,
                catalog = builtIn()
            )
            val state = engine.getAppState(daemonConnected = false)
            val expected = catalog().filterNot { it.key in ProgramImport.rules.programKeys }
            assertEquals(146, expected.size)
            assertEquals(expected.size, state.exercises.size)
            val byId = state.exercises.associateBy { it.id }
            for (e in expected) {
                val row = byId[e.id]
                assertNotNull(row, e.key)
                assertEquals(e.toExercise(), row, e.key)
            }
            assertEquals(2, state.users.size)
            assertEquals(4, state.templates.size)
        } finally {
            db.close()
        }
    }

    @Test
    fun `demo seed on a library with older ids points at those rows and skips what is missing`() = runBlocking {
        // An install from before the catalog: the same 50 moves under other ids (old kiosk ids, or
        // ids remapped onto a server's), all profiles deleted (e.g. by sync), and one move gone
        // (here: a move the bundled catalog doesn't have, so the reconcile does not add it back).
        val db = SwonalDatabase(tempDir.resolve("legacy.db").toFile().absolutePath)
        try {
            val originalKeys = builtIn().legacy.map { it.key }.toSet()
            val originals = catalog().filter { it.key in originalKeys }
            val legacy = originals.map { it.toExercise().copy(id = UUID.randomUUID().toString(), catalogKey = null, catalogRev = null) }
            db.seedIfEmpty(SwonalJson.encodeToString(SeedCatalogDto(exercises = legacy)), includeDemoUsersAndRoutines = false)
            db.withTx { c -> c.execSQL("DELETE FROM exercises WHERE name = 'Pallof Press'") }

            val engine = LocalWorkoutEngine(db = db, daemonSetWeight = { _, _, _ -> }, daemonResetReps = {})
            engine.initialize(
                File("src/main/assets/seed/seed_catalog.json").readText(),
                includeDemoUsersAndRoutines = true,
                catalog = BuiltInExerciseCatalog(
                    originals.filter { it.name != "Pallof Press" },
                    builtIn().legacy.filter { it.key != "pallof-press" }
                )
            )

            val libraryIds = legacy.filter { it.name != "Pallof Press" }.map { it.id }.toSet()
            val state = engine.getAppState(daemonConnected = false)
            assertEquals(libraryIds, state.exercises.map { it.id }.toSet(), "no catalog rows added")
            assertEquals(2, state.users.size)
            // The one demo routine with Pallof Press is skipped; the others point at the old ids.
            assertEquals(3, state.templates.size)
            state.templates.flatMap { t -> t.blocks.flatMap { b -> b.items } }
                .forEach { assertTrue(it.exerciseId in libraryIds, "routine item ${it.exerciseId}") }
            val prExerciseIds = db.withDb { c ->
                c.prepare("SELECT exercise_id FROM personal_records").useStmt { s ->
                    val ids = mutableListOf<String>()
                    while (s.step()) ids += s.getText(0)
                    ids
                }
            }
            // 24 demo PRs, minus the 2 for Pallof Press.
            assertEquals(22, prExerciseIds.size)
            prExerciseIds.forEach { assertTrue(it in libraryIds, "PR exercise $it") }
        } finally {
            db.close()
        }
    }
}
