package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/**
 * The +1 / −1 buttons on COMPLETED REPS ([SwonalRepository.adjustSetReps]) as the repository runs
 * them: the corrected count is shown and logged, the weight-off auto-log uses it but a tap never
 * logs by itself, the correction ends with the set, the Auto-Complete countdown follows the board's
 * count, and a tap sends nothing to the motor.
 */
class RepAdjustRepositoryTest {

    private class MemoryPrefs : SharedPreferences {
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
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { data.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
            }
        }
    }

    private val seedJson = """
        {
          "users": [ { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" } ],
          "exercises": [
            { "id": "ex-calf", "name": "Resisted Calf Raise", "muscleGroup": "Legs", "accessory": "HANDLES", "defaultWeight": 20, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
          ]
        }
    """.trimIndent()

    private class Harness(
        val repo: SwonalRepository,
        /** Every command the (fake) daemon received over its WebSocket, in order. */
        private val wsCommands: MutableList<JsonObject>,
        /** Every HTTP path the (fake) daemon was asked for, in order. */
        private val daemonPaths: MutableList<String>
    ) {
        /** What went to the motor since [clearCommands]: WebSocket commands (not the keepalive) and motor HTTP calls. */
        fun motorTraffic(): List<String> {
            val ws = synchronized(wsCommands) {
                wsCommands.mapNotNull { it["type"]?.jsonPrimitive?.content }.filter { it != "ping" }
            }
            val http = synchronized(daemonPaths) { daemonPaths.filter { it.startsWith("/api/") } }
            return ws + http
        }

        fun clearCommands() {
            synchronized(wsCommands) { wsCommands.clear() }
            synchronized(daemonPaths) { daemonPaths.clear() }
        }
    }

    private fun withRepo(body: suspend Harness.() -> Unit) {
        val tempDir = Files.createTempDirectory("swonal-rep-adjust-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefsStore = MemoryPrefs()
        val context = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefsStore
            override fun getApplicationContext(): Context = this
        }
        val daemon = MockWebServer()
        val paths = mutableListOf<String>()
        val wsCommands = mutableListOf<JsonObject>()
        val openSockets = AtomicInteger(0)
        val socketListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                openSockets.incrementAndGet()
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                openSockets.decrementAndGet()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                openSockets.decrementAndGet()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val obj = SwonalJson.parseToJsonElement(text).jsonObject
                synchronized(wsCommands) { wsCommands += obj }
                // Answer the kiosk's keepalive so it doesn't drop the socket as stalled.
                if (obj["type"]?.jsonPrimitive?.content == "ping") webSocket.send("""{"type":"pong"}""")
            }
        }
        daemon.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path == "/ws") return MockResponse().withWebSocketUpgrade(socketListener)
                synchronized(paths) { paths += path }
                return MockResponse().setResponseCode(200).setBody("{}")
            }
        }
        daemon.start()
        val repo = SwonalRepository(
            prefs = SwonalPreferences(context),
            scope = scope,
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:${daemon.port}" },
                scope = scope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = seedJson,
            secretCipherOverride = PlaintextTestCipher
        )
        try {
            runBlocking {
                repo.localEngine.initialize(seedJson, includeDemoUsersAndRoutines = false)
                repo.refreshAppState()
                repo.localDaemon.start()
                withTimeout(15_000) { while (!repo.localDaemon.connected.value) delay(20) }
                repo.start()
                withTimeout(5_000) { while (!repo.uiStateFlow.value.hardwareConnected) delay(20) }
                delay(300) // the start's own state refresh is done
                Harness(repo, wsCommands, paths).body()
            }
        } finally {
            // Close the daemon socket first, or the mock server can't shut down.
            repo.localDaemon.stop()
            runBlocking { withTimeout(5_000) { while (openSockets.get() > 0) delay(20) } }
            scope.cancel()
            daemon.shutdown()
            tempDir.deleteRecursively()
        }
    }

    /** Starts a calf raise routine of two sets of [targetReps], weight off, and clears the start's motor commands. */
    private suspend fun Harness.startRoutine(targetReps: Int) {
        val ui = repo.uiStateFlow.value
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "",
                userId = ui.users.first { it.name == "Alex" }.id,
                name = "Calves",
                blocks = listOf(
                    WorkoutBlock(
                        blockType = "STRAIGHT_SET",
                        restSeconds = 60,
                        items = listOf(
                            WorkoutBlockItem(
                                exerciseId = ui.exercises.first { it.name == "Resisted Calf Raise" }.id,
                                sets = 2,
                                targetReps = targetReps,
                                targetWeightLb = 20.0
                            )
                        )
                    )
                )
            )
        )
        // The start's set reset runs in the same locked step that shows the routine; its reset_reps
        // to the board goes out right after.
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.sessionState.activeSessionId == null ||
                repo.uiStateFlow.value.routineSteps.size != 2 ||
                "reset_reps" !in motorTraffic()
            ) delay(20)
        }
        clearCommands()
    }

    private suspend fun Harness.loggedReps(): List<Int> =
        repo.localEngine.listSessions("u-alex").flatMap { s -> s.setLogs.map { it.repsCompleted } }

    /** Weight on, then one frame per board rep count in [counts] (weight still on). */
    private fun Harness.lift(counts: List<Int>) {
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = 0))
        counts.forEach { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it)) }
    }

    /** The V1 board zeroes its counter in the frame that turns the weight off. */
    private fun Harness.weightOff() = repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = false, repCount = 0))

    @Test
    fun `taps that reach the target let the weight-off auto-log run with the corrected count`() = withRepo {
        startRoutine(targetReps = 5)
        lift(listOf(1, 2, 3)) // the board missed two reps
        repo.adjustSetReps(+1)
        repo.adjustSetReps(+1)
        assertEquals(5, repo.setRepCountFlow.value)
        assertEquals(2, repo.setRepAdjustmentFlow.value)
        // Reaching the target by tapping mid-set logs nothing: the lifter is still lifting.
        delay(400)
        assertEquals(emptyList<Int>(), loggedReps())

        weightOff()
        withTimeout(5_000) { while (loggedReps().isEmpty()) delay(20) }
        assertEquals(listOf(5), loggedReps())
        // Logged: the next set starts at 0 with no correction.
        withTimeout(5_000) { while (repo.setRepCountFlow.value != 0) delay(20) }
        assertEquals(0, repo.setRepAdjustmentFlow.value)
    }

    @Test
    fun `a tap with the weight off never logs by itself, and Complete and Log Set logs the corrected count`() = withRepo {
        startRoutine(targetReps = 5)
        lift(listOf(1, 2, 3))
        weightOff() // 3 of 5: no auto-log
        delay(300)
        assertEquals(emptyList<Int>(), loggedReps())
        assertEquals(3, repo.setRepCountFlow.value)

        repo.adjustSetReps(+1)
        repo.adjustSetReps(+1)
        assertEquals(5, repo.setRepCountFlow.value)
        // Frames keep coming with the weight off: still no log (the auto-log acts only at the weight-off edge).
        repeat(5) { weightOff() }
        delay(400)
        assertEquals(emptyList<Int>(), loggedReps())

        repo.logCompletedSet()
        withTimeout(5_000) { while (loggedReps().isEmpty()) delay(20) }
        assertEquals(listOf(5), loggedReps())
        withTimeout(5_000) { while (repo.setRepAdjustmentFlow.value != 0) delay(20) }
        assertEquals(0, repo.setRepCountFlow.value)
    }

    @Test
    fun `minus one never goes below 0, and a set taken to 0 asks instead of logging`() = withRepo {
        startRoutine(targetReps = 5)
        repo.adjustSetReps(-1)
        assertEquals(0, repo.setRepCountFlow.value)
        assertEquals(0, repo.setRepAdjustmentFlow.value)

        lift(listOf(1))
        repo.adjustSetReps(-1)
        repo.adjustSetReps(-1)
        assertEquals(0, repo.setRepCountFlow.value)
        assertEquals(-1, repo.setRepAdjustmentFlow.value)
        weightOff()
        delay(300)
        assertEquals(emptyList<Int>(), loggedReps(), "0 reps never auto-logs")
        // Complete & Log Set with 0 held takes the "No reps counted" path (SetRepsPolicy), which
        // logs nothing until the lifter enters a count.
        repo.logCompletedSet()
        delay(500)
        assertEquals(emptyList<Int>(), loggedReps(), "0 reps is never logged as is")
    }

    @Test
    fun `Reset Reps and a re-grip that counts again clear the correction`() = withRepo {
        startRoutine(targetReps = 10)
        lift(listOf(1, 2, 3, 4))
        repo.adjustSetReps(+1)
        assertEquals(5, repo.setRepCountFlow.value)
        repo.resetReps()
        assertEquals(0, repo.setRepCountFlow.value)
        assertEquals(0, repo.setRepAdjustmentFlow.value)

        weightOff()
        lift(listOf(1, 2, 3))
        weightOff()
        repo.adjustSetReps(+1)
        assertEquals(4, repo.setRepCountFlow.value)
        // Weight on again without logging: the new engagement's first rep replaces the held count and its +1.
        lift(listOf(1))
        assertEquals(1, repo.setRepCountFlow.value)
        assertEquals(0, repo.setRepAdjustmentFlow.value)
    }

    @Test
    fun `a tap sends nothing to the motor`() = withRepo {
        startRoutine(targetReps = 12)
        lift(listOf(2, 3, 4))
        delay(300)
        clearCommands()
        repo.adjustSetReps(+1)
        repo.adjustSetReps(+1)
        repo.adjustSetReps(-1)
        weightOff()
        clearCommands() // the weight-off frame's own traffic is not the taps'
        repo.adjustSetReps(+1)
        repo.adjustSetReps(-1)
        repo.adjustSetReps(+1)
        delay(500)
        assertEquals(emptyList<String>(), motorTraffic())
        assertNull(repo.owedWeightForTest())
        assertEquals(6, repo.setRepCountFlow.value)
    }

    @Test
    fun `the Auto-Complete countdown follows the board - a tap restarts a running one but never starts one`() = withRepo {
        repo.setAutoCompleteTimerSec(10)
        assertEquals(10, repo.uiStateFlow.value.autoCompleteTimerSec)
        startRoutine(targetReps = 12)

        // Nothing counted by the board: a +1 with the weight off starts no countdown.
        repo.adjustSetReps(+1)
        repeat(3) { weightOff(); delay(50) }
        assertNull(repo.uiStateFlow.value.autoCompleteCountdown)
        repo.adjustSetReps(-1)

        // The board counts 3 (of 12, no auto-log): the weight-off countdown starts.
        lift(listOf(1, 2, 3))
        weightOff()
        val first = repo.uiStateFlow.value.autoCompleteCountdown
        assertNotNull(first)
        delay(200)
        // A tap restarts it in full, from the next frame.
        repo.adjustSetReps(+1)
        assertNull(repo.uiStateFlow.value.autoCompleteCountdown)
        weightOff()
        val restarted = repo.uiStateFlow.value.autoCompleteCountdown
        assertNotNull(restarted)
        assertTrue(restarted!!.startedAtMs > first!!.startedAtMs, "restarted: $first -> $restarted")
        assertEquals(4, repo.setRepCountFlow.value)

        // A ✕ still holds it off: a tap doesn't re-arm it.
        repo.cancelAutoComplete()
        repo.adjustSetReps(+1)
        repeat(3) { weightOff(); delay(50) }
        assertNull(repo.uiStateFlow.value.autoCompleteCountdown)
        assertEquals(emptyList<Int>(), loggedReps())
    }
}
