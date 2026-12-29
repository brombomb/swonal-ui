package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.SetLog
import com.swonal.kiosk.model.SetPlan
import com.swonal.kiosk.model.SwonalJson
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
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** The kiosk's workout runner saves the current routine step's plan with each set it logs. */
class SetPlanRepositoryTest {

    init {
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val logged = CopyOnWriteArrayList<SetLog>()
    private lateinit var mockDaemon: NanoHTTPD
    private lateinit var localDaemon: LocalDaemonFailSafeClient
    private lateinit var repo: SwonalRepository

    @BeforeEach
    fun setUp() {
        // The daemon's HTTP routes (weight, reps reset, attachment) all just answer OK.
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
        val prefs = SwonalPreferences(testContext(Files.createTempDirectory("swonal-set-plan-test-").toFile()))
        prefs.localDaemonUrl = "http://127.0.0.1:${mockDaemon.listeningPort}"
        repo = SwonalRepository(
            prefs = prefs,
            scope = scope,
            localDaemonOverride = localDaemon,
            localDbPath = ":memory:",
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )
        runBlocking {
            repo.localEngine.initialize(SEED, includeDemoUsersAndRoutines = false)
            repo.refreshAppState()
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            repo.wsBroadcastFlow.collect { text ->
                val obj = SwonalJson.parseToJsonElement(text).jsonObject
                if (obj["type"]?.jsonPrimitive?.content == "set_logged") {
                    logged += SwonalJson.decodeFromJsonElement(SetLog.serializer(), obj["setLog"]!!)
                }
            }
        }
    }

    @AfterEach
    fun tearDown() {
        localDaemon.stop()
        runCatching { repo.stop() }
        scope.cancel()
        mockDaemon.stop()
    }

    @Test
    fun `routine sets carry their step's plan, a free-lift set after the routine has none`() {
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "t-plan", userId = "u-alex", name = "Plan",
                blocks = listOf(
                    WorkoutBlock(items = listOf(WorkoutBlockItem("ex-bench", sets = 1, targetReps = 8, targetWeightLb = 50.0))),
                    WorkoutBlock(
                        blockType = "SUPERSET",
                        items = listOf(
                            WorkoutBlockItem("ex-row", sets = 1, targetReps = 12, targetWeightLb = 30.0),
                            WorkoutBlockItem("ex-bench", sets = 1, targetReps = 6, targetWeightLb = 55.0)
                        )
                    )
                )
            )
        )
        awaitTrue("routine started") {
            repo.uiStateFlow.value.sessionState.activeSessionId != null && repo.uiStateFlow.value.routineSteps.size == 3
        }

        for (n in 1..3) {
            repo.logCompletedSet(7)
            awaitTrue("set $n logged and the routine moved on") {
                val ui = repo.uiStateFlow.value
                logged.size == n && (if (n < 3) ui.currentStepIdx == n else ui.routineSteps.isEmpty())
            }
        }
        assertEquals(
            listOf(SetPlan(8, 50.0, 0, 0), SetPlan(12, 30.0, 1, 1), SetPlan(6, 55.0, 1, 2)),
            logged.map { planOf(it) }
        )
        assertEquals(listOf("ex-bench", "ex-row", "ex-bench"), logged.map { it.exerciseId })

        // Back in a free lift: no plan.
        val bench = repo.uiStateFlow.value.exercises.first { it.id == "ex-bench" }
        repo.selectFreeExercise(bench)
        awaitTrue("free lift on bench") { repo.uiStateFlow.value.activeExercise?.id == "ex-bench" }
        repo.logCompletedSet(5)
        awaitTrue("free-lift set logged") { logged.size == 4 }
        assertEquals(SetPlan.NONE, planOf(logged[3]))

        // What the broadcast showed is what was stored.
        val stored = runBlocking { repo.localEngine.db.getRecentSetLogsForExercise("u-alex", "ex-bench", 10) }
        assertTrue(stored.any { planOf(it) == SetPlan(6, 55.0, 1, 2) }, "stored: $stored")
    }

    @Test
    fun `a new session's sets are read at once, and a saved set is there before the routine moves on`() {
        repo.start()
        startBench()
        // Known, and empty, before anything is logged (recentSessions has no such session yet)
        awaitTrue("the new session's sets read") { repo.uiStateFlow.value.activeSessionSets?.isEmpty() == true }
        // No more reads: only the save itself can add the sets from here
        repo.afterSessionSetsReadForTest = { awaitCancellation() }
        // No state may show the routine past a step without that step's set
        val missing = CopyOnWriteArrayList<Int>()
        scope.launch(Dispatchers.Unconfined) {
            repo.uiStateFlow.collect { ui ->
                if (ui.routineSteps.size == 3 && ui.activeSessionSets.orEmpty().size < ui.currentStepIdx) {
                    missing += ui.currentStepIdx
                }
            }
        }
        for (n in 1..2) {
            repo.logCompletedSet(7)
            awaitTrue("set $n logged and the routine moved on") { repo.uiStateFlow.value.currentStepIdx == n }
            assertEquals((0 until n).toList(), repo.uiStateFlow.value.activeSessionSets?.map { it.stepIndex })
        }
        assertTrue(missing.isEmpty(), "moved on without the set: $missing")
    }

    @Test
    fun `sets saved by another path are read when the sets change`() {
        repo.start()
        startBench()
        awaitTrue("the new session's sets read") { repo.uiStateFlow.value.activeSessionSets?.isEmpty() == true }
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        runBlocking {
            repo.logSetFromCompanion({ false }) {
                repo.localEngine.logSet(sessionId, "u-alex", "ex-bench", setNumber = 1, weightLb = 50.0, repsCompleted = 8)
            }
        }
        awaitTrue("the companion's set read") { repo.uiStateFlow.value.activeSessionSets?.size == 1 }
    }

    @Test
    fun `a set saved without being noted shows once the sets change`() {
        repo.start()
        startBench()
        awaitTrue("the new session's sets read") { repo.uiStateFlow.value.activeSessionSets?.isEmpty() == true }
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        runBlocking {
            // As a sync pull or a History edit: the database changes, then only the change count moves
            repo.localEngine.logSet(sessionId, "u-alex", "ex-bench", setNumber = 1, weightLb = 50.0, repsCompleted = 8)
            repo.refreshAfterHistoryEdit()
        }
        awaitTrue("the sets read again") { repo.uiStateFlow.value.activeSessionSets?.size == 1 }
    }

    @Test
    fun `a read still on its way when a set is saved doesn't drop that set`() {
        repo.start()
        startBench()
        awaitTrue("the new session's sets read") { repo.uiStateFlow.value.activeSessionSets?.isEmpty() == true }
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val readAgain = CompletableDeferred<Unit>()
        val reads = AtomicInteger()
        repo.afterSessionSetsReadForTest = {
            if (reads.incrementAndGet() == 1) {
                // Holds its result, the sets from before the save, past its own cancellation
                withContext(NonCancellable) { held.complete(Unit); release.await() }
            } else {
                readAgain.complete(Unit)
                awaitCancellation()
            }
        }
        runBlocking {
            repo.refreshAfterHistoryEdit()
            withTimeout(5_000L) { held.await() }
            repo.logCompletedSet(7)
            awaitTrue("set logged and the routine moved on") { repo.uiStateFlow.value.currentStepIdx == 1 }
            release.complete(Unit)
            // The next read starts only once the held one is over, published or not
            withTimeout(5_000L) { readAgain.await() }
        }
        assertEquals(listOf(0), repo.uiStateFlow.value.activeSessionSets?.map { it.stepIndex })
    }

    private fun startBench() {
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "t-sets", userId = "u-alex", name = "Sets",
                blocks = listOf(WorkoutBlock(items = listOf(WorkoutBlockItem("ex-bench", sets = 3, targetReps = 8, targetWeightLb = 50.0))))
            )
        )
        awaitTrue("routine started") { repo.uiStateFlow.value.routineSteps.size == 3 }
    }

    private fun planOf(l: SetLog) = SetPlan(l.targetReps, l.targetWeightLb, l.blockIndex, l.stepIndex)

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
        val SEED = """
            {
              "users": [ { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" } ],
              "exercises": [
                { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" },
                { "id": "ex-row", "name": "Seated Row", "muscleGroup": "Back", "accessory": "HANDLES", "defaultWeight": 40, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "LOW" }
              ]
            }
        """.trimIndent()
    }
}
