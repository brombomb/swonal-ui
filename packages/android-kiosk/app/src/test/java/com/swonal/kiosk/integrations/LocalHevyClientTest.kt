package com.swonal.kiosk.integrations

import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.listHevyExerciseMappings
import com.swonal.kiosk.db.listHevyRoutineLinks
import com.swonal.kiosk.model.Accessories
import com.swonal.kiosk.model.ExerciseFields
import com.swonal.kiosk.model.ExercisePref
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.util.LocalAesGcmCipher
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

class LocalHevyClientTest {

    private lateinit var tempDir: File
    private lateinit var db: SwonalDatabase
    private lateinit var cipher: LocalAesGcmCipher
    private lateinit var server: MockWebServer
    private val recordedRequests = CopyOnWriteArrayList<RecordedRequest>()

    @BeforeEach
    fun setUp() {
        tempDir = Files.createTempDirectory("swonal-hevy-test").toFile()
        cipher = LocalAesGcmCipher(File(tempDir, ".aes_key"))
        db = SwonalDatabase(File(tempDir, "test.db").absolutePath, cipher = cipher)
        recordedRequests.clear()
        server = MockWebServer()
        server.start()
    }

    @AfterEach
    fun tearDown() {
        runCatching { server.shutdown() }
        runCatching { db.close() }
        tempDir.deleteRecursively()
    }

    @Test
    fun `weight converter handles per_arm vs total and kg to lb accurately`() {
        // 49.895220037920375 kg == 110.0 lb
        assertEquals(110.0, HevyWeightConverter.hevyKgToSwonalLb(49.895220037920375, HevyWeightMode.PER_ARM, isOffTonal = false))
        assertEquals(55.0, HevyWeightConverter.hevyKgToSwonalLb(49.895220037920375, HevyWeightMode.TOTAL, isOffTonal = false))

        // 68.94612223421724 kg == 152.0 lb (Romanian Deadlift Barbell -> 76 lb per arm for Smart Bar)
        assertEquals(76.0, HevyWeightConverter.hevyKgToSwonalLb(68.94612223421724, HevyWeightMode.TOTAL, isOffTonal = false))

        // 29.937132022752223 kg == 66.0 lb (Single Arm Cable Row -> 66 lb per arm)
        assertEquals(66.0, HevyWeightConverter.hevyKgToSwonalLb(29.937132022752223, HevyWeightMode.PER_ARM, isOffTonal = false))

        // Light off-Tonal dumbbell (1.134 kg = 2.5 lb) allowed below 5 lb motor floor, while on-Tonal clamps to 5 lb
        assertEquals(2.5, HevyWeightConverter.hevyKgToSwonalLb(1.13398, HevyWeightMode.PER_ARM, isOffTonal = true))
        assertEquals(Units.MIN_WEIGHT_LB, HevyWeightConverter.hevyKgToSwonalLb(1.13398, HevyWeightMode.PER_ARM, isOffTonal = false))

        // Null / zero returns null
        assertNull(HevyWeightConverter.hevyKgToSwonalLb(null, HevyWeightMode.PER_ARM, isOffTonal = true))
        assertNull(HevyWeightConverter.hevyKgToSwonalLb(0.0, HevyWeightMode.TOTAL, isOffTonal = false))
    }

    @Test
    fun `api 23 iso timestamp parser handles Z and explicit offsets`() {
        val msZ = HevyIsoTime.parseEpochMs("2026-12-23T20:39:44.768Z")
        val msOffset = HevyIsoTime.parseEpochMs("2026-12-23T19:49:30+00:00")
        assertTrue(msZ > msOffset)
        // 50 minutes 14.768 seconds difference
        assertEquals((50 * 60 + 14) * 1000L + 768L, msZ - msOffset)

        val msMinus8 = HevyIsoTime.parseEpochMs("2026-12-23T11:49:30-08:00")
        assertEquals(msOffset, msMinus8)
    }

    @Test
    fun `api key is encrypted at rest and never exposed in status`() = runBlocking {
        val client = LocalHevyClient(
            db = db,
            cipher = cipher,
            baseUrl = server.url("/").toString().removeSuffix("/"),
            httpClientOverride = OkHttpClient()
        )

        val secretKey = "hevy-test-secret-api-key-999"
        val status = client.updateConfig(apiKey = secretKey)
        assertTrue(status.configured)
        assertTrue(status.readOnly)

        val statusJson = SwonalJson.encodeToString(HevyStatus.serializer(), status)
        assertFalse(statusJson.contains(secretKey), "Status JSON must never expose plaintext API key")

        val rawStored = db.getSetting(LocalHevyClient.SETTING_HEVY_CONFIG)
        assertNotNull(rawStored)
        assertFalse(rawStored!!.contains(secretKey), "SQLite app_settings must store encrypted key, not plaintext")

        val cleared = client.updateConfig(clearApiKey = true)
        assertFalse(cleared.configured)
    }

    @Test
    fun `syncFromHevy is strictly GET-only, uses workouts and exercise_history, and sets routine default weights`() = runBlocking {
        // Seed a lifter and a built-in BAR exercise to verify auto-matching + off-Tonal handling
        val user = db.createUser("Alex", "#3B82F6", "#00F0FF", "dark", "LB")
        val rdlEx = db.createExercise(
            name = "Romanian Deadlift",
            muscleGroup = "Legs",
            accessory = Accessories.BAR,
            place = ExerciseFields.PLACE_TONAL,
            sides = ExerciseFields.SIDES_TOGETHER
        )
        val latPulldownEx = db.createExercise(
            name = "Lat Pulldown",
            muscleGroup = "Back",
            accessory = Accessories.BAR,
            place = ExerciseFields.PLACE_TONAL,
            sides = ExerciseFields.SIDES_TOGETHER
        )

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                recordedRequests.add(request)
                if (request.getHeader("api-key") != "my-hevy-pro-key") {
                    return MockResponse().setResponseCode(401).setBody("""{"error":"unauthorized"}""")
                }
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/v1/routines") -> MockResponse().setBody(
                        """
                        {
                          "page": 1,
                          "page_count": 1,
                          "routines": [
                            {
                              "id": "routine-pull-1",
                              "title": "Sample Pull",
                              "updated_at": "2026-12-23T20:39:44.639Z",
                              "exercises": [
                                {
                                  "index": 0,
                                  "title": "Stretching",
                                  "notes": "thread the needle",
                                  "exercise_template_id": "527DA061",
                                  "superset_id": null,
                                  "rest_seconds": 0,
                                  "sets": [{"index": 0, "type": "normal", "weight_kg": null, "reps": null, "duration_seconds": 45}]
                                },
                                {
                                  "index": 1,
                                  "title": "Lat Pulldown (Cable)",
                                  "exercise_template_id": "6A6C31A5",
                                  "superset_id": null,
                                  "rest_seconds": 120,
                                  "sets": [
                                    {"index": 0, "type": "normal", "weight_kg": 49.895220037920375, "reps": null, "rep_range": {"start": 8, "end": 10}},
                                    {"index": 1, "type": "normal", "weight_kg": 49.895220037920375, "reps": null, "rep_range": {"start": 8, "end": 10}}
                                  ]
                                },
                                {
                                  "index": 2,
                                  "title": "Chest Supported Incline Row (Dumbbell)",
                                  "exercise_template_id": "914F3A96",
                                  "superset_id": null,
                                  "rest_seconds": 120,
                                  "sets": [
                                    {"index": 0, "type": "normal", "weight_kg": 39.916176030336295, "reps": 10}
                                  ]
                                },
                                {
                                  "index": 3,
                                  "title": "Romanian Deadlift (Barbell)",
                                  "exercise_template_id": "2B4B7310",
                                  "superset_id": null,
                                  "rest_seconds": 150,
                                  "sets": [
                                    {"index": 0, "type": "normal", "weight_kg": 63.50300732098956, "reps": 10}
                                  ]
                                }
                              ]
                            }
                          ]
                        }
                        """.trimIndent()
                    )
                    // Recent workouts has Lat Pulldown (updated to 54.8847 kg = 121 lb) and Incline DB Row (49.8952 kg = 110 lb),
                    // intentionally omitting Romanian Deadlift (2B4B7310) so exercise_history fallback is exercised!
                    path.startsWith("/v1/workouts") -> MockResponse().setBody(
                        """
                        {
                          "page": 1,
                          "page_count": 1,
                          "workouts": [
                            {
                              "id": "workout-1",
                              "title": "Sample Pull",
                              "start_time": "2026-12-23T19:49:30+00:00",
                              "end_time": "2026-12-23T20:39:42+00:00",
                              "exercises": [
                                {
                                  "index": 0,
                                  "title": "Lat Pulldown (Cable)",
                                  "exercise_template_id": "6A6C31A5",
                                  "sets": [
                                    {"index": 0, "type": "warmup", "weight_kg": 22.6796, "reps": 10},
                                    {"index": 1, "type": "normal", "weight_kg": 54.43114913227677, "reps": 10}
                                  ]
                                },
                                {
                                  "index": 1,
                                  "title": "Chest Supported Incline Row (Dumbbell)",
                                  "exercise_template_id": "914F3A96",
                                  "sets": [
                                    {"index": 0, "type": "normal", "weight_kg": 49.895220037920375, "reps": 8}
                                  ]
                                }
                              ]
                            }
                          ]
                        }
                        """.trimIndent()
                    )
                    path == "/v1/exercise_history/2B4B7310" -> MockResponse().setBody(
                        """
                        {
                          "exercise_history": [
                            {
                              "workout_id": "older-w-1",
                              "workout_start_time": "2026-12-10T10:00:00Z",
                              "exercise_template_id": "2B4B7310",
                              "weight_kg": 63.50300732098956,
                              "reps": 10,
                              "set_type": "normal"
                            },
                            {
                              "workout_id": "older-w-2",
                              "workout_start_time": "2026-12-20T16:51:15+00:00",
                              "exercise_template_id": "2B4B7310",
                              "weight_kg": 68.94612223421724,
                              "reps": 10,
                              "set_type": "normal"
                            }
                          ]
                        }
                        """.trimIndent()
                    )
                    path.startsWith("/v1/exercise_history/") -> MockResponse().setBody("""{"exercise_history":[]}""")
                    path == "/v1/exercise_templates/914F3A96" -> MockResponse().setBody(
                        """{"id":"914F3A96","title":"Chest Supported Incline Row (Dumbbell)","type":"weight_reps","primary_muscle_group":"upper_back","equipment":"dumbbell"}"""
                    )
                    path.startsWith("/v1/exercise_templates/") -> MockResponse().setResponseCode(404)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val client = LocalHevyClient(
            db = db,
            cipher = cipher,
            baseUrl = server.url("/").toString().removeSuffix("/"),
            httpClientOverride = OkHttpClient()
        )
        client.updateConfig(apiKey = "my-hevy-pro-key")

        val summary = client.syncFromHevy(user.id)
        assertEquals(1, summary.routinesSynced)
        assertEquals(1, summary.routinesCreated)
        assertEquals(0, summary.routinesUpdated)
        assertEquals(1, summary.workoutsScanned)
        assertTrue(summary.exerciseHistoryLookups >= 1)

        // Verify strictly GET-only outbound requests with api-key header
        assertTrue(recordedRequests.isNotEmpty())
        assertTrue(recordedRequests.all { it.method == "GET" }, "Expected strictly GET-only requests to Hevy")
        assertTrue(recordedRequests.all { it.getHeader("api-key") == "my-hevy-pro-key" })
        assertTrue(recordedRequests.any { it.path == "/v1/exercise_history/2B4B7310" })

        // Verify mappings table
        val mappings = db.listHevyExerciseMappings().associateBy { it.hevyTemplateId }
        assertEquals(4, mappings.size)

        // Lat Pulldown matched built-in BAR exercise, weight_mode=total -> 54.4311 kg (120 lb) / 2 = 60.0 lb per arm
        val latMap = mappings["6A6C31A5"]!!
        assertEquals(latPulldownEx.id, latMap.swonalExerciseId)
        assertFalse(latMap.isOffTonal)
        assertEquals(HevyWeightMode.TOTAL, latMap.weightMode)
        assertEquals(60.0, latMap.lastWeightLb)

        // Romanian Deadlift used exercise_history fallback -> 68.9461 kg (152 lb) / 2 = 76.0 lb per arm
        val rdlMap = mappings["2B4B7310"]!!
        assertEquals(rdlEx.id, rdlMap.swonalExerciseId)
        assertFalse(rdlMap.isOffTonal)
        assertEquals(HevyWeightMode.TOTAL, rdlMap.weightMode)
        assertEquals(76.0, rdlMap.lastWeightLb)

        // Dumbbell row auto-flagged off-Tonal -> created with place="off-tonal", last weight 49.8952 kg = 110.0 lb (per_arm default)
        val dbRowMap = mappings["914F3A96"]!!
        assertTrue(dbRowMap.isOffTonal)
        assertEquals(ExerciseFields.PLACE_OFF_TONAL, dbRowMap.swonalExercisePlace)
        assertEquals(110.0, dbRowMap.lastWeightLb)

        // Verify synced WorkoutTemplate default weights match last logged Hevy weights with autoWeight = false
        val templates = db.listTemplates(user.id)
        assertEquals(1, templates.size)
        val items = templates.first().blocks.flatMap { it.items }
        assertEquals(4, items.size)
        assertEquals(0.0, items[0].targetWeightLb) // Stretching (off-tonal bodyweight/timed)
        assertEquals(45, items[0].targetSeconds)
        assertEquals("thread the needle", items[0].note)
        assertEquals(60.0, items[1].targetWeightLb) // Lat Pulldown (60 lb/arm -> 120 lb bar total)
        assertFalse(items[1].autoWeight)
        assertEquals(110.0, items[2].targetWeightLb) // Dumbbell row
        assertEquals(76.0, items[3].targetWeightLb) // RDL (76 lb/arm -> 152 lb bar total)

        // Verify exercise_settings seeded with last Hevy weights
        val rdlPref = db.getExercisePref(user.id, rdlEx.id, ExercisePref.SCOPE_FREE_LIFT)
        assertEquals(76.0, rdlPref?.weightLb)

        // Now user changes Dumbbell row weight_mode to "total" (so 110 lb combined -> 55 lb per dumbbell)
        val updatedRowMap = client.updateMapping("914F3A96", weightMode = HevyWeightMode.TOTAL)
        assertEquals(55.0, updatedRowMap.lastWeightLb)
        assertFalse(updatedRowMap.autoMapped)

        // Synced template weight immediately propagated to 55.0 lb
        val tplAfterEdit = db.listTemplates(user.id).first()
        assertEquals(55.0, tplAfterEdit.blocks.flatMap { it.items }[2].targetWeightLb)

        // Re-running sync is idempotent (updates existing routine, preserves user's custom weightMode!)
        val resync = client.syncFromHevy(user.id)
        assertEquals(1, resync.routinesSynced)
        assertEquals(0, resync.routinesCreated)
        assertEquals(1, resync.routinesUpdated)
        assertEquals(1, db.listTemplates(user.id).size)
        assertEquals(1, db.listHevyRoutineLinks(user.id).size)
        assertEquals(HevyWeightMode.TOTAL, db.listHevyExerciseMappings().first { it.hevyTemplateId == "914F3A96" }.weightMode)
        assertEquals(55.0, db.listTemplates(user.id).first().blocks.flatMap { it.items }[2].targetWeightLb)

        // Switching a Dumbbell move to a Tonal alternative updates place/isOffTonal, and toggling back to Off-Tonal
        // automatically restores an off-Tonal Swonal exercise.
        val tonalBench = db.createExercise(
            name = "Bench Press",
            muscleGroup = "Chest",
            accessory = Accessories.HANDLES,
            place = ExerciseFields.PLACE_TONAL,
            sides = ExerciseFields.SIDES_TOGETHER
        )
        val switchedToTonal = client.updateMapping(
            hevyTemplateId = "914F3A96",
            swonalExerciseId = tonalBench.id,
            updateSwonalExerciseId = true,
            isOffTonal = false,
            weightMode = HevyWeightMode.TOTAL
        )
        assertFalse(switchedToTonal.isOffTonal)
        assertEquals(tonalBench.id, switchedToTonal.swonalExerciseId)
        assertEquals(ExerciseFields.PLACE_TONAL, switchedToTonal.swonalExercisePlace)

        // Switching a mapping onto Tonal with a specific attachment (e.g. HANDLES for Incline Bench Press)
        // creates/updates a custom On-Tonal exercise without mutating built-in catalog exercises.
        val handlesOverride = client.updateMapping(
            hevyTemplateId = "914F3A96",
            isOffTonal = false,
            tonalAccessory = Accessories.HANDLES
        )
        assertFalse(handlesOverride.isOffTonal)
        assertEquals(ExerciseFields.PLACE_TONAL, handlesOverride.swonalExercisePlace)
        val handlesEx = db.getExerciseById(handlesOverride.swonalExerciseId!!)
        assertEquals(Accessories.HANDLES, handlesEx?.accessory)
        assertEquals(ExerciseFields.PLACE_TONAL, handlesEx?.place)

        // Switching the same move to ROPE updates the custom exercise cleanly.
        val ropeOverride = client.updateMapping(
            hevyTemplateId = "914F3A96",
            isOffTonal = false,
            tonalAccessory = Accessories.ROPE
        )
        assertEquals(Accessories.ROPE, db.getExerciseById(ropeOverride.swonalExerciseId!!)?.accessory)
        assertFalse(ropeOverride.autoMapped)

        // Reset to Auto restores inferred defaults (dumbbell -> off-tonal, per_arm -> 110.0 lb) locally
        // with ZERO additional HTTP requests to Hevy.
        val requestsBeforeReset = recordedRequests.size
        val resetRow = client.resetMappingToAuto("914F3A96")
        assertEquals(requestsBeforeReset, recordedRequests.size, "resetMappingToAuto must not make HTTP calls")
        assertTrue(resetRow.autoMapped)
        assertTrue(resetRow.isOffTonal)
        assertEquals(HevyWeightMode.PER_ARM, resetRow.weightMode)
        assertEquals(110.0, resetRow.lastWeightLb)
        assertEquals(110.0, db.listTemplates(user.id).first().blocks.flatMap { it.items }[2].targetWeightLb)

        // Per-item Hevy provenance stays glued to each WorkoutBlockItem and flattened RoutineStep
        val syncedTpl = db.listTemplates(user.id).first()
        val syncedItems = syncedTpl.blocks.flatMap { it.items }
        assertEquals("914F3A96", syncedItems[2].hevyTemplateId)
        val flattenedSteps = Units.flattenTemplateBlocks(syncedTpl.blocks)
        assertTrue(flattenedSteps.any { it.hevyTemplateId == "914F3A96" })

        // Deleting an earlier block in the routine builder must NOT cause positional drift when a mapping updates
        val editedBlocks = syncedTpl.blocks.drop(1) // remove Stretching block (index 0)
        db.updateTemplate(templateId = syncedTpl.id, blocks = editedBlocks)
        client.updateMapping("527DA061", isOffTonal = false) // change removed block's mapping
        val afterRemovedEdit = db.getTemplateById(syncedTpl.id)!!.blocks.flatMap { it.items }
        assertEquals("6A6C31A5", afterRemovedEdit[0].hevyTemplateId)
        assertEquals(latPulldownEx.id, afterRemovedEdit[0].exerciseId) // Lat Pulldown untouched!

        // Reset to Auto restores duration-only move (Stretching) back to Off-Tonal using persisted isDurationOnly
        val resetStretch = client.resetMappingToAuto("527DA061")
        assertTrue(resetStretch.autoMapped)
        assertTrue(resetStretch.isOffTonal)
        assertTrue(resetStretch.isDurationOnly)

        // Manual non-Hevy routines never carry Hevy provenance
        val manualTpl = db.createTemplate(
            userId = user.id,
            name = "Manual Routine",
            description = null,
            blocks = listOf(
                com.swonal.kiosk.model.WorkoutBlock(
                    blockType = "STRAIGHT_SET",
                    restSeconds = 60,
                    items = listOf(com.swonal.kiosk.model.WorkoutBlockItem(exerciseId = latPulldownEx.id, sets = 3, targetReps = 10))
                )
            )
        )
        assertNull(manualTpl.blocks.first().items.first().hevyTemplateId)
        assertNull(client.findLegacyMappingForHevyTemplate(manualTpl.id, latPulldownEx.id))
    }

    @Test
    fun `updateConfig rejects control characters so OkHttp never leaks secrets in errors`() = runBlocking {
        val client = LocalHevyClient(
            db = db,
            cipher = cipher,
            httpClientOverride = OkHttpClient()
        )
        var threw = false
        try {
            client.updateConfig(apiKey = "secret\ninjected")
        } catch (e: IllegalArgumentException) {
            threw = true
            assertFalse(e.message.orEmpty().contains("secret"))
        }
        assertTrue(threw, "Expected IllegalArgumentException for API key with newline")
        assertFalse(client.getStatus().configured)
    }

    @Test
    fun `suggestTonalAlternatives ranks relevant built-in tonal exercises for dumbbell moves`() {
        val catalog = listOf(
            com.swonal.kiosk.model.Exercise(id = "e1", name = "Bench Press", muscleGroup = "Chest", accessory = Accessories.HANDLES, catalogKey = "bench-press", place = ExerciseFields.PLACE_TONAL),
            com.swonal.kiosk.model.Exercise(id = "e2", name = "Barbell Bench Press", muscleGroup = "Chest", accessory = Accessories.BAR, catalogKey = "barbell-bench-press", place = ExerciseFields.PLACE_TONAL),
            com.swonal.kiosk.model.Exercise(id = "e3", name = "Seated Overhead Press", muscleGroup = "Shoulders", accessory = Accessories.HANDLES, catalogKey = "seated-overhead-press", place = ExerciseFields.PLACE_TONAL),
            com.swonal.kiosk.model.Exercise(id = "e4", name = "Hammer Curl", muscleGroup = "Arms", accessory = Accessories.ROPE, catalogKey = "hammer-curl", place = ExerciseFields.PLACE_TONAL),
            com.swonal.kiosk.model.Exercise(id = "e5", name = "Bench Press (Dumbbell)", muscleGroup = "Chest", accessory = Accessories.HANDLES, catalogKey = null, place = ExerciseFields.PLACE_OFF_TONAL)
        )

        val benchAlts = HevyExerciseInference.suggestTonalAlternatives("Bench Press (Dumbbell)", catalog, limit = 4)
        assertTrue(benchAlts.any { it.id == "e1" })
        assertTrue(benchAlts.any { it.id == "e2" })
        assertFalse(benchAlts.any { it.id == "e5" }, "Off-Tonal moves must not appear in Tonal alternatives")

        val shoulderAlts = HevyExerciseInference.suggestTonalAlternatives("Shoulder Press (Dumbbell)", catalog, limit = 4)
        assertEquals("e3", shoulderAlts.firstOrNull()?.id)

        val curlAlts = HevyExerciseInference.suggestTonalAlternatives("Cross Body Hammer Curl", catalog, limit = 4)
        assertEquals("e4", curlAlts.firstOrNull()?.id)

        // Changing target Swonal exercise preserves Hevy's source weightMode unless user explicitly flips it
        assertEquals(HevyWeightMode.PER_ARM, HevyExerciseInference.suggestedWeightModeForSwonalExercise(catalog[1], HevyWeightMode.PER_ARM))
        assertEquals(HevyWeightMode.TOTAL, HevyExerciseInference.suggestedWeightModeForSwonalExercise(catalog[3], HevyWeightMode.TOTAL))
    }
}
