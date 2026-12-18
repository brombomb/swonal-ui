package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.ExercisePref
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.PlaintextTestCipher
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A Work-In partner's weight in a routine is for the step they lift next: after Alex logs a set, Sam's
 * weight for the logged exercise goes out at once, as before (and is what `partner_rotated` announces),
 * and the advance to a next step unlike the logged set loads Sam's weight for that step (85% of Sam's PR
 * on its exercise, else the step's weight for Sam), capped for its mode and %, in that mode and %. A step
 * held as logged keeps Sam's load for the logged exercise. A next step like the logged set, and Free
 * Lift, keep the weight for the logged set. Same harness as [AutoAdjustRepositoryTest].
 */
class WorkInNextStepWeightTest {

    init {
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val rotationWeights = CopyOnWriteArrayList<Double>()
    /** How many emergency disengages reached the mock daemon's HTTP fallback. */
    private val disableRequests = AtomicInteger(0)
    /** Runs on the daemon's side as each disengage arrives (a test reports the weight off from it). */
    @Volatile private var onDisable: (() -> Unit)? = null
    private lateinit var mockDaemon: NanoHTTPD
    private lateinit var localDaemon: LocalDaemonFailSafeClient
    private lateinit var repo: SwonalRepository
    private lateinit var tempDir: File

    @BeforeEach
    fun setUp() {
        mockDaemon = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                if (session.uri == "/api/motor/disable") {
                    disableRequests.incrementAndGet()
                    onDisable?.invoke()
                }
                return newFixedLengthResponse(Response.Status.OK, "application/json", """{"ok":true}""")
            }
        }
        mockDaemon.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        localDaemon = LocalDaemonFailSafeClient(
            daemonBaseUrlProvider = { "http://127.0.0.1:${mockDaemon.listeningPort}" },
            scope = scope,
            uiAliveCheck = { true }
        )
        tempDir = Files.createTempDirectory("swonal-workin-next-step-test-").toFile()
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
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            repo.wsBroadcastFlow.collect { text ->
                val obj = SwonalJson.parseToJsonElement(text).jsonObject
                if (obj["type"]?.jsonPrimitive?.content == "partner_rotated") {
                    rotationWeights += obj["targetWeightLb"]!!.jsonPrimitive.double
                }
            }
        }
        assertEquals("u-alex", repo.uiStateFlow.value.activeUser?.id)
    }

    @AfterEach
    fun tearDown() {
        try {
            localDaemon.stop()
            // Closes its database connection
            runCatching { repo.stop() }
            scope.cancel()
            mockDaemon.stop()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun frame(on: Boolean, reps: Int = 0, lb: Double, mode: String, pct: Int) =
        repo.handleLocalTelemetryFrame(
            TelemetryFrame(weightEnabled = on, repCount = reps, targetWeightLb = lb, profileMode = mode, modifierPct = pct)
        )

    private fun telemetry() = repo.latestTelemetryFrame()

    private fun remember(pref: ExercisePref) = runBlocking {
        repo.localEngine.saveExercisePref(pref)
        repo.refreshAppState()
    }

    private fun item(exerciseId: String, lb: Double, mode: String = "standard", pct: Int = 0, sets: Int = 1, auto: Boolean = false) =
        WorkoutBlockItem(exerciseId, sets = sets, targetReps = 10, mode = mode, modifierPct = pct, targetWeightLb = lb, autoWeight = auto)

    /** Alex starts [blocks] with Work-In on (Sam is the partner) and the weight off. */
    private fun startWorkIn(blocks: List<WorkoutBlock>) {
        repo.setPartnerMode(true)
        frame(on = false, lb = 50.0, mode = "standard", pct = 0)
        repo.startWorkoutTemplate(WorkoutTemplate(id = "t-workin", userId = "u-alex", name = "Work-In", blocks = blocks))
        awaitTrue("routine started") { repo.uiStateFlow.value.routineSteps.isNotEmpty() }
    }

    /**
     * Alex lifts the step shown at [lb] in [mode] / [pct] and logs it, with the weight released (or still
     * on, [weightOn]); returns once the log has finished, so it sends nothing more, on Sam's turn on the
     * next step.
     */
    private fun alexLogsFirstStep(lb: Double, mode: String, pct: Int, weightOn: Boolean = false, stepAfter: Int = 1) {
        frame(on = false, lb = lb, mode = mode, pct = pct)
        frame(on = true, lb = lb, mode = mode, pct = pct)
        frame(on = true, reps = 8, lb = lb, mode = mode, pct = pct)
        if (!weightOn) frame(on = false, lb = lb, mode = mode, pct = pct)
        val logFinished = CountDownLatch(1)
        repo.beforeLogSetFinishForTest = { logFinished.countDown() }
        repo.logCompletedSet(8)
        assertTrue(logFinished.await(15, TimeUnit.SECONDS), "the log finished")
        assertEquals("u-sam", repo.localEngine.getSessionState().activeUserId)
        assertEquals(stepAfter, repo.uiStateFlow.value.currentStepIdx, if (stepAfter == 1) "advanced" else "held")
    }

    /**
     * Sam's turn, once the log has finished: [lb] loaded in [mode] at [pct], and exactly one rotation
     * announced, at Sam's weight for the logged exercise ([announcedLb]).
     */
    private fun assertPartnerLoad(lb: Double, mode: String, pct: Int, announcedLb: Double = lb) {
        awaitTrue("rotation announced") { rotationWeights.isNotEmpty() }
        assertEquals(listOf(announcedLb), rotationWeights)
        val t = telemetry()
        assertEquals(lb, t.targetWeightLb)
        assertEquals(mode, t.profileMode)
        assertEquals(pct, t.modifierPct)
    }

    @Test
    fun `a superset's next exercise gives the partner 85 percent of their PR on it, in its mode`() {
        // Sam's Free Lift memory on the row never reaches a routine step
        remember(ExercisePref("u-sam", ROW, 95.0))
        // Bench (chains 25%) then row (standard), two rounds
        startWorkIn(listOf(WorkoutBlock(blockType = "SUPERSET", items = listOf(item(BENCH, 100.0, "chains", 25, sets = 2), item(ROW, 60.0, sets = 2)))))
        assertEquals(listOf(BENCH, ROW, BENCH, ROW), repo.uiStateFlow.value.routineSteps.map { it.exerciseId })
        alexLogsFirstStep(100.0, "chains", 25)
        assertEquals(ROW, repo.uiStateFlow.value.activeExerciseId)
        // Sam's row PR is 100 lb: 85 lb in standard, not 85% of Sam's 140 lb bench (120 lb, still what the
        // rotation announces) with chains on
        assertPartnerLoad(85.0, "standard", 0, announcedLb = 120.0)
    }

    @Test
    fun `a next exercise the partner has no PR on gives them its prescribed weight`() {
        startWorkIn(listOf(WorkoutBlock(items = listOf(item(BENCH, 100.0, "chains", 25))), WorkoutBlock(items = listOf(item(PRESS, 60.0)))))
        alexLogsFirstStep(100.0, "chains", 25)
        assertEquals(PRESS, repo.uiStateFlow.value.activeExerciseId)
        assertPartnerLoad(60.0, "standard", 0, announcedLb = 120.0)
    }

    @Test
    fun `the same exercise in another mode gives the partner its mode and percent`() {
        startWorkIn(listOf(WorkoutBlock(items = listOf(item(BENCH, 100.0, "chains", 25))), WorkoutBlock(items = listOf(item(BENCH, 90.0)))))
        alexLogsFirstStep(100.0, "chains", 25)
        // 85% of Sam's 140 lb bench PR, in the next step's standard mode
        assertPartnerLoad(120.0, "standard", 0)
    }

    @Test
    fun `a set logged with the weight on turns it off, then loads the partner's next step in its mode`() {
        // The partner's weight (85% of Sam's 140 lb bench PR) is the weight Alex lifts: only the mode
        // and % change, so the weight must still go off and the next step's standard must go out
        startWorkIn(listOf(WorkoutBlock(items = listOf(item(BENCH, 120.0, "chains", 25))), WorkoutBlock(items = listOf(item(BENCH, 90.0)))))
        onDisable = { frame(on = false, lb = 120.0, mode = "chains", pct = 25) }
        val disablesBefore = disableRequests.get()
        // Logged while the weight is still on (an Auto-Complete log): the engine's own send is refused
        alexLogsFirstStep(120.0, "chains", 25, weightOn = true)
        assertTrue(disableRequests.get() > disablesBefore, "the weight was turned off first")
        assertEquals(false, telemetry().weightEnabled)
        assertPartnerLoad(120.0, "standard", 0)
    }

    @Test
    fun `the partner's next-step load goes out even when the dial showed it at the log`() {
        // Alex lifts bench at 85 lb standard, Sam's row weight (85% of their 100 lb row PR), and logs it
        // with the weight still on: the engine's send of Sam's bench weight is refused under load, so the
        // dial shows the row's load when the log looks. The weight-off frame the advance waits for shows
        // the motor on another load: Sam's row load must go out all the same
        startWorkIn(listOf(WorkoutBlock(blockType = "SUPERSET", items = listOf(item(BENCH, 85.0, sets = 2), item(ROW, 60.0, sets = 2)))))
        onDisable = { frame(on = false, lb = 120.0, mode = "standard", pct = 0) }
        alexLogsFirstStep(85.0, "standard", 0, weightOn = true)
        assertEquals(ROW, repo.uiStateFlow.value.activeExerciseId)
        assertPartnerLoad(85.0, "standard", 0, announcedLb = 120.0)
    }

    @Test
    fun `a step held as logged keeps the partner's load for the logged exercise`() {
        // Bench (chains 25%), then row. The engine's send of Sam's bench weight goes out with the weight
        // off; then the weight comes on before the advance (at the load the dial shows by then) and
        // doesn't go off, so the bench step is held
        startWorkIn(listOf(WorkoutBlock(blockType = "SUPERSET", items = listOf(item(BENCH, 100.0, "chains", 25, sets = 2), item(ROW, 60.0, sets = 2)))))
        repo.beforeLogSetAdvanceForTest = {
            repo.beforeLogSetAdvanceForTest = null
            val shown = telemetry()
            frame(on = true, lb = shown.targetWeightLb, mode = shown.profileMode, pct = shown.modifierPct)
        }
        alexLogsFirstStep(100.0, "chains", 25, stepAfter = 0)
        assertEquals(BENCH, repo.uiStateFlow.value.activeExerciseId)
        // Sam's bench load (85% of their 140 lb bench PR, in its chains), never their row's under the bench
        assertPartnerLoad(120.0, "chains", 25)
    }

    @Test
    fun `the same exercise, mode and percent next keeps the rotation weight as before`() {
        startWorkIn(listOf(WorkoutBlock(items = listOf(item(BENCH, 100.0, "chains", 25, sets = 2)))))
        alexLogsFirstStep(100.0, "chains", 25)
        assertPartnerLoad(120.0, "chains", 25)
    }

    @Test
    fun `a next step in a load-adding mode keeps the partner's weight and trims its extra`() {
        // Sam's squat PR is 200 lb: 170 lb; with chains at 50% the peak must stay within 200 lb, so chains is
        // trimmed to 17% (170 x 1.17 = 198.9), the base kept (Tonal's own rule)
        startWorkIn(listOf(WorkoutBlock(items = listOf(item(BENCH, 100.0))), WorkoutBlock(items = listOf(item(SQUAT, 80.0, "chains", 50)))))
        alexLogsFirstStep(100.0, "standard", 0)
        assertEquals(SQUAT, repo.uiStateFlow.value.activeExerciseId)
        assertPartnerLoad(170.0, "chains", 17, announcedLb = 120.0)
    }

    @Test
    fun `an AUTO next step gives the partner their own AUTO weight`() {
        // Both lifters have Auto-Adjust ON and a remembered AUTO press weight at 10 reps; Sam has no press PR
        runBlocking {
            repo.localEngine.setAutoAdjustWeights("u-alex", true)
            repo.localEngine.setAutoAdjustWeights("u-sam", true)
        }
        remember(ExercisePref("u-alex", PRESS, 30.0, scope = ExercisePref.routineScope(10)))
        remember(ExercisePref("u-sam", PRESS, 72.0, scope = ExercisePref.routineScope(10)))
        startWorkIn(listOf(WorkoutBlock(items = listOf(item(BENCH, 100.0, "chains", 25))), WorkoutBlock(items = listOf(item(PRESS, 45.0, auto = true)))))
        alexLogsFirstStep(100.0, "chains", 25)
        assertEquals(PRESS, repo.uiStateFlow.value.activeExerciseId)
        // Sam's AUTO weight, not Alex's (30), the step's stored 45 or a bench-based weight
        assertPartnerLoad(72.0, "standard", 0, announcedLb = 120.0)
    }

    @Test
    fun `a Free Lift Work-In rotation keeps the logged set's weight basis, mode and percent`() {
        // Free Lift opens on the seated row
        assertEquals(ROW, repo.uiStateFlow.value.activeExerciseId)
        repo.setPartnerMode(true)
        frame(on = false, lb = 100.0, mode = "chains", pct = 25)
        frame(on = true, lb = 100.0, mode = "chains", pct = 25)
        frame(on = true, reps = 8, lb = 100.0, mode = "chains", pct = 25)
        frame(on = false, lb = 100.0, mode = "chains", pct = 25)
        val logFinished = CountDownLatch(1)
        repo.beforeLogSetFinishForTest = { logFinished.countDown() }
        repo.logCompletedSet(8)
        assertTrue(logFinished.await(5, TimeUnit.SECONDS), "the log finished")
        assertEquals("u-sam", repo.localEngine.getSessionState().activeUserId)
        assertEquals(ROW, repo.uiStateFlow.value.activeExerciseId)
        // 85% of Sam's 100 lb row PR, with the set's chains at 25% kept
        assertPartnerLoad(85.0, "chains", 25)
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
        const val SQUAT = "ex-squat"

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
