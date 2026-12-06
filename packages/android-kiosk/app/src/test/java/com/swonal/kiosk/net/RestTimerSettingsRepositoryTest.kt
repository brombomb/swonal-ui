package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.RestTimerPrefs
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.PlaintextTestCipher
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files

/** The per-profile Rest Timer / Default Rest settings: saved, shown, and used when the kiosk logs a set. */
class RestTimerSettingsRepositoryTest {

    init {
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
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
        val prefs = SwonalPreferences(testContext(Files.createTempDirectory("swonal-rest-timer-test-").toFile()))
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
    }

    @AfterEach
    fun tearDown() {
        localDaemon.stop()
        scope.cancel()
        mockDaemon.stop()
    }

    @Test
    fun `settings show at once, are saved per profile, and read back on a refresh`() {
        assertEquals(RestTimerPrefs(), repo.uiStateFlow.value.restTimerPrefs, "On, 60 s before anything is set")

        repo.setRestTimerEnabled(false)
        repo.setDefaultRestSec(45)
        assertEquals(RestTimerPrefs(enabled = false, defaultSec = 45), repo.uiStateFlow.value.restTimerPrefs)
        awaitTrue("both choices saved") {
            runBlocking { repo.localEngine.getRestTimerPrefs("u-alex") } == RestTimerPrefs(false, 45)
        }

        // Out of range is clamped; a refresh shows what is stored.
        repo.setDefaultRestSec(5000)
        awaitTrue("clamped default saved") {
            runBlocking { repo.localEngine.getRestTimerPrefs("u-alex") } == RestTimerPrefs(false, 600)
        }
        runBlocking {
            repo.localEngine.setRestTimerPrefs("u-alex", RestTimerPrefs(true, 30))
            repo.refreshAppState()
        }
        assertEquals(RestTimerPrefs(true, 30), repo.uiStateFlow.value.restTimerPrefs)
    }

    @Test
    fun `Free Lift rests for the Default Rest, a routine block for its own, and Off starts none`() {
        val bench = repo.uiStateFlow.value.exercises.first { it.id == "ex-bench" }
        repo.setDefaultRestSec(25)
        awaitTrue("default saved") { runBlocking { repo.localEngine.getRestTimerPrefs("u-alex") }.defaultSec == 25 }

        repo.selectFreeExercise(bench)
        awaitTrue("free lift on bench") { repo.uiStateFlow.value.activeExercise?.id == "ex-bench" }
        assertEquals(25, restAfterLogging(), "Free Lift uses the Default Rest (was a fixed 60 s)")

        repo.setRestTimerEnabled(false)
        awaitTrue("Off saved") { !runBlocking { repo.localEngine.getRestTimerPrefs("u-alex") }.enabled }
        assertEquals(0, restAfterLogging(), "Off: no rest after a Free Lift set")

        repo.setRestTimerEnabled(true)
        awaitTrue("On saved") { runBlocking { repo.localEngine.getRestTimerPrefs("u-alex") }.enabled }
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "t-rest", userId = "u-alex", name = "Rest",
                blocks = listOf(
                    WorkoutBlock(restSeconds = 75, items = listOf(WorkoutBlockItem("ex-bench", sets = 2, targetReps = 8, targetWeightLb = 50.0)))
                )
            )
        )
        awaitTrue("routine started") { repo.uiStateFlow.value.routineSteps.size == 2 }
        assertEquals(75, restAfterLogging(), "the block's own rest wins over the 25 s default")

        repo.setRestTimerEnabled(false)
        awaitTrue("Off saved") { !runBlocking { repo.localEngine.getRestTimerPrefs("u-alex") }.enabled }
        assertEquals(0, restAfterLogging(), "Off: no rest in a routine either")
    }

    /** Clears any rest, logs the shown set, and returns the rest it started in whole seconds (0 = none). */
    private fun restAfterLogging(): Int {
        repo.localEngine.setRestTimer(null)
        val before = System.currentTimeMillis()
        val setsBefore = storedSets()
        repo.logCompletedSet(6)
        awaitTrue("set logged") { storedSets() > setsBefore }
        // The rest (if any) starts in the same engine call that saved the set, just after it.
        Thread.sleep(200)
        val endsAt = repo.localEngine.getSessionState().restTimerEndsAt ?: return 0
        return Math.round((endsAt - before) / 1000.0).toInt()
    }

    private fun storedSets(): Int =
        runBlocking { repo.localEngine.db.getRecentSetLogsForExercise("u-alex", "ex-bench", 100).size }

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
