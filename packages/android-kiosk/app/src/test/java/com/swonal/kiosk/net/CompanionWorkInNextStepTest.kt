package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.ExercisePref
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.server.EmbeddedSwonalServer
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.PlaintextTestCipher
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files

/**
 * A Work-In set a Companion logs through the kiosk's embedded API while it runs a routine (the kiosk shows the
 * set, but no routine of its own): the body names the step the set is followed by (`nextStep`), and the partner
 * the log rotates to gets their weight for that step (85% of their PR on its exercise, else the step's weight for
 * them, their AUTO weight for an AUTO step), in its mode and %, never Free Lift memory. A step the kiosk holds as
 * logged in its own routine keeps the partner's load for the logged exercise. Same seed as [WorkInNextStepWeightTest].
 */
class CompanionWorkInNextStepTest {

    init {
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var mockDaemon: NanoHTTPD
    private lateinit var localDaemon: LocalDaemonFailSafeClient
    private lateinit var repo: SwonalRepository
    private lateinit var tempDir: java.io.File

    @BeforeEach
    fun setUp() {
        mockDaemon = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response =
                newFixedLengthResponse(Response.Status.OK, "application/json", """{"ok":true}""")
        }
        mockDaemon.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        localDaemon = LocalDaemonFailSafeClient(
            daemonBaseUrlProvider = { "http://127.0.0.1:${mockDaemon.listeningPort}" },
            scope = scope,
            uiAliveCheck = { true }
        )
        tempDir = Files.createTempDirectory("swonal-companion-workin-test-").toFile()
        val prefs = SwonalPreferences(testContext(tempDir))
        prefs.localDaemonUrl = "http://127.0.0.1:${mockDaemon.listeningPort}"
        repo = SwonalRepository(
            prefs = prefs,
            scope = scope,
            localDaemonOverride = localDaemon,
            localDbPath = ":memory:",
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )
        repo.useLegacyWeightRangeForTest()
        runBlocking {
            repo.localEngine.initialize(SEED, includeDemoUsersAndRoutines = false)
            repo.refreshAppState()
        }
        assertEquals("u-alex", repo.uiStateFlow.value.activeUser?.id)
    }

    @AfterEach
    fun tearDown() {
        try {
            localDaemon.stop()
            runCatching { repo.stop() }
            scope.cancel()
            mockDaemon.stop()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun frame(on: Boolean, lb: Double, mode: String, pct: Int) =
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = on, targetWeightLb = lb, profileMode = mode, modifierPct = pct))

    private fun telemetry() = repo.latestTelemetryFrame()

    private fun remember(pref: ExercisePref) = runBlocking {
        repo.localEngine.saveExercisePref(pref)
        repo.refreshAppState()
    }

    /**
     * Work-In on (Alex, then Sam) and a session for Alex, the kiosk showing the seated row in Free Lift at
     * 100 lb chains 25%, the weight off: what the kiosk shows while a Companion runs a routine on that row.
     */
    private fun companionRoutineOnRow(): String {
        assertEquals(ROW, repo.uiStateFlow.value.activeExerciseId)
        repo.setPartnerMode(true)
        val sessionId = runBlocking {
            val session = repo.localEngine.createSession("u-alex", null)
            repo.refreshAppState()
            session.id
        }
        frame(on = false, lb = 100.0, mode = "chains", pct = 25)
        return sessionId
    }

    /**
     * Alex's phone logs set 1 of [exerciseId] at 100 lb chains 25% with [nextStep] and [extraFields] (more body
     * fields, each starting with a comma): the response body.
     */
    private fun postSet(sessionId: String, exerciseId: String, nextStep: String?, extraFields: String = ""): JsonObject {
        val mediaDir = Files.createTempDirectory("swonal-companion-workin-media-").toFile()
        val server = EmbeddedSwonalServer(
            repo = repo, port = 0, mediaDir = mediaDir, webAssetOpener = { null }, mediaAssetOpener = { null }
        )
        server.startServer()
        try {
            val next = nextStep?.let { ""","nextStep":$it""" } ?: ""
            val body = """{"userId":"u-alex","exerciseId":"$exerciseId","setNumber":1,"mode":"chains","modifierPct":25,""" +
                """"weightLb":100,"repsCompleted":8$next$extraFields}"""
            val conn = java.net.URL("http://127.0.0.1:${server.listeningPort}/api/sessions/$sessionId/sets").openConnection()
                as java.net.HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(body.toByteArray()) }
                assertEquals(201, conn.responseCode)
                return SwonalJson.parseToJsonElement(conn.inputStream.bufferedReader().readText()).jsonObject
            } finally {
                conn.disconnect()
            }
        } finally {
            server.stopServer()
            mediaDir.deleteRecursively()
        }
    }

    private fun rotationWeightIn(response: JsonObject): Double? =
        (response["partnerRotation"] as? JsonObject)?.get("targetWeightLb")?.jsonPrimitive?.double

    /** Sam is the lifter shown, with [lb] loaded in [mode] at [pct]. */
    private fun awaitSamLoaded(lb: Double, mode: String, pct: Int) {
        awaitTrue("Sam active") { repo.uiStateFlow.value.activeUser?.id == "u-sam" }
        awaitTrue("Sam's load ($lb $mode $pct%), now ${telemetry()}") {
            val t = telemetry()
            t.targetWeightLb == lb && t.profileMode == mode && t.modifierPct == pct
        }
    }

    @Test
    fun `a Companion's routine log gives the partner 85 percent of their PR on the next step's exercise, in its mode`() {
        val sessionId = companionRoutineOnRow()
        val response = postSet(sessionId, ROW, """{"exerciseId":"$BENCH","mode":"standard","modifierPct":0,"targetWeightLb":60,"targetReps":8}""")
        // Sam's bench PR is 140 lb: 120 lb in standard, not 85% of Sam's 100 lb row PR with chains on
        assertEquals(120.0, rotationWeightIn(response))
        awaitSamLoaded(120.0, "standard", 0)
    }

    @Test
    fun `the rest a Companion's log starts is setup when it says so`() {
        val sessionId = companionRoutineOnRow()
        val next = """{"exerciseId":"$BENCH","mode":"standard","modifierPct":0,"targetWeightLb":60,"targetReps":8}"""
        postSet(sessionId, ROW, next, ""","blockIndex":0,"stepIndex":0,"restSeconds":90,"restIsSetup":true""")
        awaitTrue("setup") { repo.uiStateFlow.value.restIsSetup }
        repo.addRestSeconds(15)
        assertTrue(repo.uiStateFlow.value.restIsSetup, "made longer")
        repo.toggleRestPause()
        repo.toggleRestPause()
        assertTrue(repo.uiStateFlow.value.restIsSetup, "paused and gone on")
        repo.addRestSeconds(-5)
        repo.skipRestTimer()
        repo.addRestSeconds(60)
        repo.noteCompanionSetup("another workout")
        assertTrue(repo.uiStateFlow.value.run { sessionState.restTimerEndsAt != null && !restIsSetup }, "a rest of its own")
        repo.skipRestTimer()
        repo.addRestSeconds(60, companionSetup = true)
        assertTrue(repo.uiStateFlow.value.restIsSetup, "a phone's setup after its pause")
        postSet(sessionId, BENCH, null, ""","blockIndex":1,"stepIndex":1,"restSeconds":60""")
        awaitTrue("an ordinary rest") { repo.uiStateFlow.value.run { sessionState.restTimerEndsAt != null && !restIsSetup } }
    }

    @Test
    fun `a Companion's AUTO next step gives the partner their own AUTO weight`() {
        runBlocking { repo.localEngine.setAutoAdjustWeights("u-sam", true) }
        remember(ExercisePref("u-sam", PRESS, 72.0, scope = ExercisePref.routineScope(10)))
        val sessionId = companionRoutineOnRow()
        val response = postSet(
            sessionId, ROW,
            """{"exerciseId":"$PRESS","mode":"standard","modifierPct":0,"targetWeightLb":45,"targetReps":10,"autoWeight":true}"""
        )
        // Sam's AUTO press weight at 10 reps, not the step's stored 45 (Sam has no press PR)
        assertEquals(72.0, rotationWeightIn(response))
        awaitSamLoaded(72.0, "standard", 0)
    }

    @Test
    fun `a Companion's routine log never gives the partner Free Lift memory`() {
        // Sam's remembered Free Lift row weight would load after a Free Lift log; this set is a routine step's
        remember(ExercisePref("u-sam", ROW, 95.0))
        val sessionId = companionRoutineOnRow()
        // The next step is the same row in the same mode and %: the partner's weight for the logged set
        val response = postSet(sessionId, ROW, """{"exerciseId":"$ROW","mode":"chains","modifierPct":25,"targetWeightLb":100,"targetReps":8}""")
        // 85% of Sam's 100 lb row PR
        assertEquals(85.0, rotationWeightIn(response))
        awaitSamLoaded(85.0, "chains", 25)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            // A mode the kiosk doesn't know, a % out of range, an experimental mode not opted into, and
            // combinations that aren't one of the six combined modes (Standard + assist is written as the
            // assist alone; an experimental mode never combines; the weight mode comes first)
            """"mode":"warp","modifierPct":0""",
            """"mode":"chains","modifierPct":150""",
            """"mode":"perturbation","modifierPct":20""",
            """"mode":"standard+spotter","modifierPct":0""",
            """"mode":"perturbation+spotter","modifierPct":20""",
            """"mode":"burnout+chains","modifierPct":25"""
        ]
    )
    fun `a Companion's next step the kiosk can't load is ignored, so the partner gets their weight for the set`(modeFields: String) {
        assertFalse(repo.prefs.experimentalModesEnabled)
        val sessionId = companionRoutineOnRow()
        val response = postSet(sessionId, ROW, """{"exerciseId":"$BENCH",$modeFields,"targetWeightLb":60,"targetReps":8}""")
        // 85% of Sam's 100 lb row PR in the row's chains 25%, as with no next step: never sent in that mode
        assertEquals(85.0, rotationWeightIn(response))
        awaitSamLoaded(85.0, "chains", 25)
    }

    @Test
    fun `a Companion's next step in a combined mode loads in it, in lower case`() {
        val sessionId = companionRoutineOnRow()
        val response = postSet(sessionId, ROW, """{"exerciseId":"$BENCH","mode":"Chains+Burnout","modifierPct":25,"targetWeightLb":60,"targetReps":8}""")
        // 85% of Sam's 140 lb bench PR, in the step's combined mode and %
        assertEquals(120.0, rotationWeightIn(response))
        awaitSamLoaded(120.0, "chains+burnout", 25)
    }

    @Test
    fun `a Companion's experimental next step loads once the owner has opted in`() {
        repo.prefs.experimentalModesEnabled = true
        val sessionId = companionRoutineOnRow()
        val response = postSet(sessionId, ROW, """{"exerciseId":"$BENCH","mode":"perturbation","modifierPct":20,"targetWeightLb":60,"targetReps":8}""")
        assertEquals(120.0, rotationWeightIn(response))
        awaitSamLoaded(120.0, "perturbation", 20)
    }

    @Test
    fun `a Companion's experimental next step gives the partner their weight for the set if the owner opts out as it saves`() {
        repo.prefs.experimentalModesEnabled = true
        val sessionId = companionRoutineOnRow()
        // Accepted as the log came in; the owner opts out while it saves, before the rotation chooses the load
        repo.afterRemoteLogResetForTest = {
            repo.afterRemoteLogResetForTest = null
            repo.prefs.experimentalModesEnabled = false
        }
        val response = postSet(sessionId, ROW, """{"exerciseId":"$BENCH","mode":"perturbation","modifierPct":20,"targetWeightLb":60,"targetReps":8}""")
        // 85% of Sam's 100 lb row PR in the row's chains 25%, as with no next step, and reported as that
        assertEquals(85.0, rotationWeightIn(response))
        awaitSamLoaded(85.0, "chains", 25)
        val owed = repo.owedWeightForTest()
        assertTrue(owed == null || owed == 85.0, "owed $owed")
    }

    @Test
    fun `a Companion's experimental next step chosen before an opt-out still never sends the refused weight`() {
        repo.prefs.experimentalModesEnabled = true
        val sessionId = companionRoutineOnRow()
        // The rotation has chosen the experimental step; the owner opts out before the switch loads it
        repo.beforeRemoteRotationForTest = {
            repo.beforeRemoteRotationForTest = null
            repo.prefs.experimentalModesEnabled = false
        }
        val response = postSet(sessionId, ROW, """{"exerciseId":"$BENCH","mode":"perturbation","modifierPct":20,"targetWeightLb":60,"targetReps":8}""")
        // The response states the weight the rotation chose (one read of the opt-in), as server-app's does
        assertEquals(120.0, rotationWeightIn(response))
        // The switch reads it again as it loads: the set's 85 lb chains 25%, never the perturbation the motor would refuse
        awaitSamLoaded(85.0, "chains", 25)
        // Any weight owed until a motor link takes it (this fixture's daemon has none) is that one, never the
        // experimental step's 120 lb, which the motor would refuse
        val owed = repo.owedWeightForTest()
        assertTrue(owed == null || owed == 85.0, "owed $owed")
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            // No rep goal, one out of range, an exercise the kiosk doesn't have: the step's own weight
            """"exerciseId":"ex-press","autoWeight":true""",
            """"exerciseId":"ex-press","autoWeight":true,"targetReps":0""",
            """"exerciseId":"ex-unknown","autoWeight":true,"targetReps":10"""
        ]
    )
    fun `a Companion's AUTO next step the kiosk can't work out loads the step's own weight, as server-app does`(fields: String) {
        runBlocking { repo.localEngine.setAutoAdjustWeights("u-sam", true) }
        remember(ExercisePref("u-sam", PRESS, 72.0, scope = ExercisePref.routineScope(10)))
        val sessionId = companionRoutineOnRow()
        val response = postSet(sessionId, ROW, """{$fields,"mode":"standard","modifierPct":0,"targetWeightLb":45}""")
        // Sam has no PR on either: the step's stored 45, never their AUTO press weight
        assertEquals(45.0, rotationWeightIn(response))
        awaitSamLoaded(45.0, "standard", 0)
    }

    @Test
    fun `a Companion's log of a routine's last step never gives the partner Free Lift memory either`() {
        remember(ExercisePref("u-sam", ROW, 95.0))
        val sessionId = companionRoutineOnRow()
        // No next step, but the plan places the set in a routine
        val response = postSet(sessionId, ROW, null, ""","targetReps":8,"targetWeightLb":100,"blockIndex":1,"stepIndex":3""")
        // 85% of Sam's 100 lb row PR, not the remembered 95
        assertEquals(85.0, rotationWeightIn(response))
        awaitSamLoaded(85.0, "chains", 25)
    }

    @Test
    fun `a Companion's Free Lift log with an out-of-range plan index still gives the partner Free Lift memory`() {
        remember(ExercisePref("u-sam", ROW, 95.0))
        val sessionId = companionRoutineOnRow()
        // No next step, and indexes no routine has (the log drops them): a Free Lift set, not a routine's
        val response = postSet(sessionId, ROW, null, ""","blockIndex":-1,"stepIndex":-1""")
        // Sam's remembered 95 lb row, not 85% of their PR
        assertEquals(95.0, rotationWeightIn(response))
        awaitSamLoaded(95.0, "chains", 25)
    }

    @Test
    fun `a phone's log of a step the kiosk's own routine holds keeps the partner's load for the logged exercise`() {
        // Regression guard (as on main): the kiosk runs bench (chains 25%) then row; Alex's phone logs bench
        repo.setPartnerMode(true)
        frame(on = false, lb = 100.0, mode = "chains", pct = 25)
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "t-workin", userId = "u-alex", name = "Work-In",
                blocks = listOf(
                    WorkoutBlock(items = listOf(WorkoutBlockItem(BENCH, sets = 1, targetReps = 8, mode = "chains", modifierPct = 25, targetWeightLb = 100.0))),
                    WorkoutBlock(items = listOf(WorkoutBlockItem(ROW, sets = 1, targetReps = 8, targetWeightLb = 60.0)))
                )
            )
        )
        awaitTrue("routine started") { repo.uiStateFlow.value.routineSteps.isNotEmpty() }
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        frame(on = false, lb = 100.0, mode = "chains", pct = 25)
        val response = postSet(sessionId, BENCH, """{"exerciseId":"$ROW","mode":"standard","modifierPct":0,"targetWeightLb":60,"targetReps":8}""")
        // Held as logged on bench: 85% of Sam's 140 lb bench PR in bench's chains 25%, not Sam's row weight
        assertEquals(120.0, rotationWeightIn(response))
        awaitSamLoaded(120.0, "chains", 25)
        assertEquals(0, repo.uiStateFlow.value.currentStepIdx)
    }

    @Test
    fun `a Companion's log of a set off the Tonal answers with the weight the motor gets, the lowest`() {
        // The row is done off the Tonal (dumbbells): while the kiosk shows it, only the motor's lowest weight goes out,
        // so the partner's rotation weight the response reports is that, not 85% of Sam's bench PR for the next step.
        runBlocking {
            repo.localEngine.updateExercise(ROW, place = "off-tonal")
            repo.refreshAppState()
        }
        val sessionId = companionRoutineOnRow()
        val response = postSet(sessionId, ROW, """{"exerciseId":"$BENCH","mode":"standard","modifierPct":0,"targetWeightLb":60,"targetReps":8}""")
        assertEquals(repo.uiStateFlow.value.weightLimits.minLb, rotationWeightIn(response))
        awaitSamLoaded(repo.uiStateFlow.value.weightLimits.minLb, "standard", 0)
    }

    private fun awaitTrue(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        throw AssertionError("Timed out waiting for $what")
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
            }
        }
    }

    private fun testContext(dir: java.io.File): Context {
        val prefs = InMemorySharedPreferences()
        return object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): java.io.File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getApplicationContext(): Context = this
        }
    }

    private companion object {
        const val BENCH = "ex-bench"
        const val ROW = "ex-row"
        const val PRESS = "ex-press"

        /** Sam's PRs: bench 140 lb, row 100 lb, squat 200 lb; none on press. */
        val SEED = """
            {
              "users": [
                { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" },
                { "id": "u-sam", "name": "Sam", "avatarColor": "#F97316", "weightUnit": "LB" }
              ],
              "exercises": [
                { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" },
                { "id": "ex-row", "name": "Seated Row", "muscleGroup": "Back", "accessory": "HANDLES", "defaultWeight": 40, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "LOW" },
                { "id": "ex-press", "name": "Overhead Press", "muscleGroup": "Shoulders", "accessory": "HANDLES", "defaultWeight": 20, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "LOW" },
                { "id": "ex-squat", "name": "Front Squat", "muscleGroup": "Legs", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "LOW" }
              ],
              "personalRecords": [
                { "id": "pr-sam-bench", "userId": "u-sam", "exerciseId": "ex-bench", "maxWeightLb": 140, "oneRepMaxEst": 160 },
                { "id": "pr-sam-row", "userId": "u-sam", "exerciseId": "ex-row", "maxWeightLb": 100, "oneRepMaxEst": 120 },
                { "id": "pr-sam-squat", "userId": "u-sam", "exerciseId": "ex-squat", "maxWeightLb": 200, "oneRepMaxEst": 230 }
              ]
            }
        """.trimIndent()
    }
}
