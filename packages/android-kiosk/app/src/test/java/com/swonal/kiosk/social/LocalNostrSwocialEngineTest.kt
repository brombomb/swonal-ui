package com.swonal.kiosk.social

import com.swonal.kiosk.db.ExerciseCatalogTest
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.getNostrCredentials
import com.swonal.kiosk.db.saveNostrIdentity
import com.swonal.kiosk.db.upsertFriendActivity
import com.swonal.kiosk.engine.LocalWorkoutEngine
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.ExerciseName
import com.swonal.kiosk.model.MissingExercise
import com.swonal.kiosk.model.SharedRoutineExercises
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.UnknownExerciseException
import com.swonal.kiosk.model.User
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.util.FallbackSecretCipher
import com.swonal.kiosk.util.IsoTime
import com.swonal.kiosk.util.LocalAesGcmCipher
import com.swonal.kiosk.util.SecretCipher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import java.security.ProviderException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.util.UUID

/** Shared routines (Nostr kind 30102) resolve exercises by name across installs; same rules as the server app. */
class LocalNostrSwocialEngineTest {

    @TempDir
    lateinit var tempDir: Path

    private lateinit var db: SwonalDatabase
    private lateinit var social: LocalNostrSwocialEngine
    private lateinit var alex: User
    private lateinit var exA: Exercise
    private lateinit var exB: Exercise

    @BeforeEach
    fun setUp() = runBlocking<Unit> {
        db = SwonalDatabase(tempDir.resolve("swocial_test.db").toFile().absolutePath)
        val engine = LocalWorkoutEngine(db = db, daemonSetWeight = { _, _, _ -> }, daemonResetReps = { })
        engine.initialize(
            File("src/main/assets/seed/seed_catalog.json").readText(),
            includeDemoUsersAndRoutines = true,
            catalog = ExerciseCatalogTest.builtIn()
        )
        social = LocalNostrSwocialEngine(db)
        alex = engine.listUsers()[0]
        // Keep publishRoutine off the internet: a closed local port fails at once.
        social.updateIdentitySettings(alex.id, relays = listOf("ws://127.0.0.1:1"))
        val sorted = db.listExercises().sortedBy { it.name }
        exA = sorted[0]
        exB = sorted[1]
    }

    @AfterEach
    fun tearDown() {
        db.close()
    }

    private fun block(vararg ids: String) = WorkoutBlock(
        blockType = "STRAIGHT_SET",
        restSeconds = 60,
        items = ids.map { WorkoutBlockItem(exerciseId = it, sets = 3, targetReps = 10, targetWeightLb = 30.0) }
    )

    private fun blocksJson(vararg blocks: WorkoutBlock) =
        SwonalJson.encodeToJsonElement(ListSerializer(WorkoutBlock.serializer()), blocks.toList())

    private fun ref(id: String, name: String) = buildJsonObject { put("id", id); put("name", name) }

    private suspend fun cacheShared(content: JsonObject): String {
        val eventId = UUID.randomUUID().toString().replace("-", "")
        val withType = JsonObject(mapOf("type" to JsonPrimitive("routine_share"), "name" to JsonPrimitive("Remote Push")) + content)
        db.upsertFriendActivity("cd".repeat(32), "Remote Friend", eventId, 30102, IsoTime.nowIso(), SwonalJson.encodeToString(JsonObject.serializer(), withType))
        return eventId
    }

    private fun stepIds(blocks: List<WorkoutBlock>) = blocks.flatMap { b -> b.items.map { it.exerciseId } }

    @Test
    fun `publishRoutine includes name, muscle group and accessory for each exercise, keeping the ids`() = runBlocking<Unit> {
        val tpl = db.createTemplate(alex.id, "Shared with names", null, listOf(block(exA.id, exB.id), block(exA.id)))
        val ev = social.publishRoutine(alex.id, tpl)
        val payload = SwonalJson.parseToJsonElement(ev.content).jsonObject
        val ids = payload["blocks"]!!.jsonArray.flatMap { b -> b.jsonObject["items"]!!.jsonArray.map { it.jsonObject["exerciseId"]!!.jsonPrimitive.content } }
        assertEquals(listOf(exA.id, exB.id, exA.id), ids)
        val expected = buildJsonArray {
            for (e in listOf(exA, exB)) add(buildJsonObject {
                put("id", e.id); put("name", e.name); put("muscleGroup", e.muscleGroup); put("accessory", e.accessory)
            })
        }
        assertEquals(expected, payload["exercises"])
    }

    @Test
    fun `imports a routine shared from another install by matching names, rewriting the ids`() = runBlocking<Unit> {
        val tpl = db.createTemplate(alex.id, "Round trip", null, listOf(block(exA.id, exB.id)))
        var content = social.publishRoutine(alex.id, tpl).content
        // Make it look like it came from an install whose seed gave other ids.
        content = content.replace(exA.id, UUID.randomUUID().toString()).replace(exB.id, UUID.randomUUID().toString())
        val payload = SwonalJson.parseToJsonElement(content).jsonObject
        val exercises = payload["exercises"]!!.jsonArray
        // Names differ only by case and surrounding spaces on the other install.
        val renamed = JsonArray(listOf(
            JsonObject(exercises[0].jsonObject + ("name" to JsonPrimitive("  ${exA.name.uppercase()} "))),
            exercises[1]
        ))
        val eventId = cacheShared(JsonObject(payload + ("exercises" to renamed)))

        val imported = social.importRoutine(alex.id, eventId)
        assertEquals(listOf(exA.id, exB.id), stepIds(imported.blocks))
        assertEquals(block(exB.id).items[0], imported.blocks[0].items[1])
        assertEquals(listOf(exA.id, exB.id), stepIds(db.getTemplateById(imported.id)!!.blocks))
    }

    @Test
    fun `keeps an id that exists here even when the payload names another exercise (same install)`() = runBlocking<Unit> {
        val eventId = cacheShared(buildJsonObject {
            put("blocks", blocksJson(block(exA.id)))
            put("exercises", buildJsonArray { add(ref(exA.id, exB.name)) })
        })
        assertEquals(listOf(exA.id), stepIds(social.importRoutine(alex.id, eventId).blocks))
    }

    @Test
    fun `imports an old payload without names by id, and refuses unknown ids like the server`() = runBlocking<Unit> {
        val ok = social.importRoutine(alex.id, cacheShared(buildJsonObject { put("blocks", blocksJson(block(exA.id))) }))
        assertEquals(listOf(exA.id), stepIds(ok.blocks))

        val bogus = UUID.randomUUID().toString()
        val before = db.listTemplates(alex.id).size
        val eventId = cacheShared(buildJsonObject { put("blocks", blocksJson(block(exA.id, bogus))) })
        val err = assertThrows(UnknownExerciseException::class.java) {
            runBlocking { social.importRoutine(alex.id, eventId) }
        }
        assertEquals("${UnknownExerciseException.IMPORT_PREFIX}: $bogus", err.message)
        assertEquals(before, db.listTemplates(alex.id).size)
    }

    @Test
    fun `refuses the whole import, listing missing exercises by name and id, and stores nothing`() = runBlocking<Unit> {
        val remoteA = UUID.randomUUID().toString()
        val remoteMissing = UUID.randomUUID().toString()
        val unnamed = UUID.randomUUID().toString()
        val before = db.listTemplates(alex.id).size
        val eventId = cacheShared(buildJsonObject {
            put("blocks", blocksJson(block(remoteA, remoteMissing, unnamed)))
            put("exercises", buildJsonArray { add(ref(remoteA, exA.name)); add(ref(remoteMissing, "Zercher Moonwalk")) })
        })
        val err = assertThrows(UnknownExerciseException::class.java) {
            runBlocking { social.importRoutine(alex.id, eventId) }
        }
        assertEquals(listOf(MissingExercise(remoteMissing, "Zercher Moonwalk"), MissingExercise(unnamed)), err.missing)
        assertTrue(err.message!!.contains("Zercher Moonwalk ($remoteMissing)"))
        assertEquals(before, db.listTemplates(alex.id).size)

        val body = err.toJson()
        assertEquals(buildJsonArray { add(JsonPrimitive(remoteMissing)); add(JsonPrimitive(unnamed)) }, body["unknownExerciseIds"])
        assertEquals("Zercher Moonwalk", body["missingExercises"]!!.jsonArray[0].jsonObject["name"]!!.jsonPrimitive.content)
        assertNull(body["missingExercises"]!!.jsonArray[1].jsonObject["name"])
    }

    @Test
    fun `never matches a deleted exercise by name, but falls back to the name when the shared id was deleted here`() = runBlocking<Unit> {
        val retired = db.createExercise(name = "Retired move", muscleGroup = "Test")
        assertTrue(db.deleteExerciseIfUnused(retired.id).isSuccess)

        val remote = UUID.randomUUID().toString()
        val refused = cacheShared(buildJsonObject {
            put("blocks", blocksJson(block(remote)))
            put("exercises", buildJsonArray { add(ref(remote, "Retired move")) })
        })
        val err = assertThrows(UnknownExerciseException::class.java) {
            runBlocking { social.importRoutine(alex.id, refused) }
        }
        assertEquals(listOf(MissingExercise(remote, "Retired move")), err.missing)

        val fallback = cacheShared(buildJsonObject {
            put("blocks", blocksJson(block(retired.id)))
            put("exercises", buildJsonArray { add(ref(retired.id, exB.name)) })
        })
        assertEquals(listOf(exB.id), stepIds(social.importRoutine(alex.id, fallback).blocks))
    }

    @Test
    fun `refuses a payload whose blocks can't be read instead of importing an empty routine`() = runBlocking<Unit> {
        val before = db.listTemplates(alex.id).size
        val eventId = cacheShared(buildJsonObject {
            put("blocks", buildJsonArray { add(buildJsonObject { put("items", buildJsonArray { add(buildJsonObject { put("sets", 3) }) }) }) })
        })
        val err = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { social.importRoutine(alex.id, eventId) }
        }
        assertEquals("Corrupt routine payload in activity record", err.message)
        assertEquals(before, db.listTemplates(alex.id).size)
    }

    @Test
    fun `refuses blocks that are not a list of blocks with item lists, like the server`() = runBlocking<Unit> {
        val before = db.listTemplates(alex.id).size
        val item = buildJsonObject { put("exerciseId", "missing") }
        val malformed = listOf(
            buildJsonObject { put("items", buildJsonArray { add(item) }) },
            JsonPrimitive(SwonalJson.encodeToString(JsonObject.serializer(), buildJsonObject { put("items", buildJsonArray { add(item) }) })),
            buildJsonArray { add(buildJsonObject { put("blockType", "STRAIGHT_SET"); put("items", item) }) },
            buildJsonArray { add(buildJsonObject { put("blockType", "STRAIGHT_SET"); put("items", buildJsonArray { add(JsonPrimitive("missing")) }) }) },
            buildJsonArray { add(blocksJson(block(exA.id)).jsonArray[0]); add(JsonPrimitive("not a block")) }
        )
        for (blocks in malformed) {
            val eventId = cacheShared(JsonObject(mapOf("blocks" to blocks)))
            val err = assertThrows(IllegalArgumentException::class.java) {
                runBlocking { social.importRoutine(alex.id, eventId) }
            }
            assertEquals("Corrupt routine payload in activity record", err.message, blocks.toString())
        }
        assertEquals(before, db.listTemplates(alex.id).size)
    }

    @Test
    fun `stores a block without items, or with null items, with an empty item list, like the server`() = runBlocking<Unit> {
        val eventId = cacheShared(buildJsonObject {
            put("blocks", buildJsonArray {
                add(blocksJson(block(exA.id)).jsonArray[0])
                add(buildJsonObject { put("blockType", "STRAIGHT_SET"); put("restSeconds", 60) })
                add(buildJsonObject { put("blockType", "STRAIGHT_SET"); put("restSeconds", 60); put("items", JsonNull) })
            })
        })
        val imported = social.importRoutine(alex.id, eventId)
        val expected = listOf(block(exA.id), WorkoutBlock(blockType = "STRAIGHT_SET", restSeconds = 60, items = emptyList()), WorkoutBlock(blockType = "STRAIGHT_SET", restSeconds = 60, items = emptyList()))
        assertEquals(expected, imported.blocks)
        assertEquals(expected, db.getTemplateById(imported.id)!!.blocks)
    }

    @Test
    fun `pickByName matches trimmed and case-insensitively, preferring an exact match, then name order, then id`() {
        val lib = listOf(
            ExerciseName("b", "bench press"),
            ExerciseName("a", "Bench Press "),
            ExerciseName("c", "BENCH PRESS"),
            ExerciseName("d", "Squat")
        )
        assertEquals("a", SharedRoutineExercises.pickByName(lib, "Bench Press")?.id)
        assertEquals("b", SharedRoutineExercises.pickByName(lib, " bench press")?.id)
        assertEquals("c", SharedRoutineExercises.pickByName(lib, "Bench press")?.id)
        assertNull(SharedRoutineExercises.pickByName(lib, "Deadlift"))
        assertEquals("x", SharedRoutineExercises.pickByName(listOf(ExerciseName("y", "X"), ExerciseName("x", "X")), "x")?.id)
    }

    @Test
    fun `getOrCreateIdentity generates valid npub and persists across calls`() = runBlocking<Unit> {
        val freshUser = db.createUser("Nostr Tester")
        val first = social.getOrCreateIdentity(freshUser.id)
        assertTrue(first.npub.startsWith("npub1"))
        assertEquals(64, first.pubkeyHex.length)
        val (decodedHex, decodedNpub) = NostrCrypto.normalizePubkey(first.npub)
        assertEquals(first.pubkeyHex, decodedHex)
        assertEquals(first.npub, decodedNpub)

        val second = social.getOrCreateIdentity(freshUser.id)
        assertEquals(first.npub, second.npub)
        assertEquals(first.pubkeyHex, second.pubkeyHex)
    }

    @Test
    fun `concurrent getOrCreateIdentity calls produce one stable identity`() = runBlocking<Unit> {
        val freshUser = db.createUser("Concurrent Lifter")
        val results = coroutineScope {
            (1..6).map { async { social.getOrCreateIdentity(freshUser.id) } }.awaitAll()
        }
        assertEquals(1, results.map { it.npub }.distinct().size)
        assertEquals(1, results.map { it.pubkeyHex }.distinct().size)
    }

    @Test
    fun `getOrCreateIdentity derives pubkey and npub from existing private key without rotating it`() = runBlocking<Unit> {
        val freshUser = db.createUser("Existing Key Lifter")
        val privHex = NostrCrypto.generateSecretKeyHex()
        val expectedPub = NostrCrypto.getPublicKeyHex(privHex)
        val expectedNpub = NostrCrypto.npubEncode(expectedPub)
        db.saveNostrIdentity(freshUser.id, privHex, null, null, LocalNostrSwocialEngine.DEFAULT_RELAYS, null)

        val ident = social.getOrCreateIdentity(freshUser.id)
        assertEquals(expectedPub, ident.pubkeyHex)
        assertEquals(expectedNpub, ident.npub)
        assertEquals(privHex, db.getNostrCredentials(freshUser.id)?.privKeyHex)
    }

    @Test
    fun `getOrCreateIdentity throws for unknown user`() {
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { social.getOrCreateIdentity("nonexistent-user-id") }
        }
    }

    @Test
    fun `getOrCreateIdentity succeeds when AndroidKeyStore fails by falling back to LocalAesGcmCipher`() = runBlocking<Unit> {
        val brokenKeystore = object : SecretCipher {
            override fun encrypt(plaintext: String): String =
                throw ProviderException("Simulated API 23 Keymaster failure")
            override fun decrypt(stored: String): String? = null
        }
        val keyFile = tempDir.resolve("fallback_aes.key").toFile()
        val fallbackCipher = FallbackSecretCipher(
            primary = brokenKeystore,
            fallback = LocalAesGcmCipher(keyFile)
        )
        val dbPath = tempDir.resolve("fallback_swocial.db").toFile().absolutePath
        val firstNpub: String
        val userId: String

        SwonalDatabase(dbPath, cipher = fallbackCipher).use { fallbackDb ->
            val user = fallbackDb.createUser("Tonal V1 Lifter")
            userId = user.id
            val engine = LocalNostrSwocialEngine(fallbackDb)
            val ident = engine.getOrCreateIdentity(userId)
            assertTrue(ident.npub.startsWith("npub1"))
            firstNpub = ident.npub

            val creds = fallbackDb.getNostrCredentials(userId)
            assertEquals(firstNpub, creds?.npub)
            assertEquals(64, creds?.privKeyHex?.length)
        }

        // Reopen with a new LocalAesGcmCipher instance pointing at the same key file
        val reopenedCipher = FallbackSecretCipher(
            primary = brokenKeystore,
            fallback = LocalAesGcmCipher(keyFile)
        )
        SwonalDatabase(dbPath, cipher = reopenedCipher).use { reopenedDb ->
            val engine = LocalNostrSwocialEngine(reopenedDb)
            val reloaded = engine.getOrCreateIdentity(userId)
            assertEquals(firstNpub, reloaded.npub)
        }
    }
}
