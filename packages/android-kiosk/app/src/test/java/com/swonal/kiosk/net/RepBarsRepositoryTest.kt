package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.CableData
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.WsInboundMessage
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
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files

/** The "Rep bars" card fed from the repository's telemetry: per-cable load, live frames only, the counter's resets. */
class RepBarsRepositoryTest {

    init {
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var mockDaemon: NanoHTTPD
    private lateinit var localDaemon: LocalDaemonFailSafeClient
    private lateinit var repo: SwonalRepository
    private lateinit var tempDir: java.io.File
    @Volatile private var clockMs = 1_000L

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
        tempDir = Files.createTempDirectory("swonal-rep-bars-test-").toFile()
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
        repo.assistedRepClockForTest = { clockMs }
        runBlocking {
            repo.localEngine.initialize(SEED, includeDemoUsersAndRoutines = false)
            repo.refreshAppState()
        }
        assertEquals("u-alex", repo.uiStateFlow.value.activeUser?.id)
        assertEquals(BENCH, repo.uiStateFlow.value.activeExercise?.id)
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

    private var position = 0.0
    private var reps = 0

    private fun send(on: Boolean = true, snapshot: Boolean = false, repCount: Int = reps, fromServer: Boolean = snapshot) {
        clockMs += FRAME_MS
        val frame = TelemetryFrame(
                weightEnabled = on, repCount = repCount, targetWeightLb = 20.0,
                // An eccentric lift reads 24 lb applied; an older daemon's load_lb is half of it and isn't read
                appliedResistanceLb = if (on) 24.0 else 0.0,
                leftCable = CableData(position = position, velocity = 999.0, loadLb = 12.0),
                rightCable = CableData(position = position, velocity = 999.0, loadLb = 12.0),
                snapshot = snapshot
            )
        // A frame the server replays from its cache is shown, never counted
        if (fromServer) repo.handleServerMessageForTest(WsInboundMessage.Telemetry(frame))
        else repo.handleLocalTelemetryFrame(frame)
    }

    private fun lift() {
        repeat(8) { send() }
        repeat(20) { position += 2.0; send() }
        reps++
        send()
        repeat(20) { position -= 2.0; send() }
    }

    private fun bars() = repo.repBarsFlow.value.reps

    @Test
    fun `watts come from the applied load on each cable and the cable's position`() {
        lift()
        // Two tenths of an inch a frame
        val speedInPerSec = 2.0 * 0.1 / (FRAME_MS / 1000.0)
        val expected = 24.0 * speedInPerSec * 0.112984829
        assertEquals(expected, bars().single().leftWatts!!, expected * 0.03)
        assertEquals(expected, bars().single().rightWatts!!, expected * 0.03)
    }

    @Test
    fun `a replayed frame adds no reading and no rep`() {
        // No live frame first: a fresh local one would make the repository drop the server's
        repeat(8) { send(snapshot = true, repCount = 0) }
        repeat(20) { position += 2.0; send(snapshot = true, repCount = 3) }
        assertTrue(repo.repBarsFlow.value.isEmpty)
        // A live rep counted with the cables still: nothing of the replayed lift is its. Over the server too, as
        // a change of telemetry source forgets the strokes by itself
        send(repCount = 0, fromServer = true)
        send(repCount = 1, fromServer = true)
        assertNull(bars().single().totalWatts)
    }

    @Test
    fun `the bars follow the hand corrections, the weight off and Reset`() {
        lift()
        lift()
        assertEquals(2, bars().size)
        assertTrue(repo.adjustSetReps(1))
        assertEquals(3, bars().size)
        assertNull(bars().last().totalWatts)
        assertTrue(repo.adjustSetReps(-1))
        assertEquals(2, bars().size)
        send(on = false, repCount = 0)
        assertEquals(2, bars().size)
        repo.resetReps()
        assertTrue(repo.repBarsFlow.value.isEmpty)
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
        const val FRAME_MS = 33L

        val SEED = """
            {
              "users": [
                { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" },
                { "id": "u-sam", "name": "Sam", "avatarColor": "#F97316", "weightUnit": "LB" }
              ],
              "exercises": [
                { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Arms", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" },
                { "id": "ex-row", "name": "Seated Row", "muscleGroup": "Back", "accessory": "HANDLES", "defaultWeight": 40, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "LOW" },
                { "id": "ex-press", "name": "Overhead Press", "muscleGroup": "Shoulders", "accessory": "HANDLES", "defaultWeight": 20, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "LOW" }
              ]
            }
        """.trimIndent()
    }
}
