package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.CableData
import com.swonal.kiosk.model.SetPlan
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.model.WsInboundMessage
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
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
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The +1 / −1 buttons on COMPLETED REPS ([SwonalRepository.adjustSetReps]) as the repository runs
 * them: the corrected count is shown and logged, the weight-off auto-log uses it but a tap never
 * logs by itself, the correction ends with the set (a log here or from a phone, a reset, a lifter
 * switch, a Work-In rotation), the Auto-Complete countdown follows the board's count except that a
 * set counted only by hand starts it at weight off, and a tap sends nothing to the motor.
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
          "users": [
            { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" },
            { "id": "u-sam", "name": "Sam", "avatarColor": "#10B981", "weightUnit": "LB" }
          ],
          "exercises": [
            { "id": "ex-calf", "name": "Resisted Calf Raise", "muscleGroup": "Legs", "accessory": "HANDLES", "defaultWeight": 20, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" },
            { "id": "ex-pallof", "name": "Pallof Press", "muscleGroup": "Core", "accessory": "HANDLES", "defaultWeight": 20, "unilateral": true, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" },
            { "id": "ex-row", "name": "Seated Row", "muscleGroup": "Back", "accessory": "HANDLES", "defaultWeight": 20, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
          ]
        }
    """.trimIndent()

    private class Harness(
        val repo: SwonalRepository,
        /** Every command the (fake) daemon received over its WebSocket, in order. */
        private val wsCommands: MutableList<JsonObject>,
        /** Every HTTP path the (fake) daemon was asked for, in order. */
        private val daemonPaths: MutableList<String>,
        /** The (fake) daemon's end of the kiosk's local socket. */
        private val daemonSocket: AtomicReference<WebSocket?>
    ) {
        /** A message from the daemon over the local socket, as the real daemon sends its frames. */
        fun daemonSends(json: String) {
            assertTrue(daemonSocket.get()?.send(json) == true, "no daemon socket to send on")
        }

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
        val daemonSocket = AtomicReference<WebSocket?>(null)
        val socketListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                openSockets.incrementAndGet()
                daemonSocket.set(webSocket)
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
                Harness(repo, wsCommands, paths, daemonSocket).body()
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
    private suspend fun Harness.startRoutine(targetReps: Int, duration: Int? = null, perSide: Boolean? = null) {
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
                                // Per side, one set is the two steps the other routines' two sets are
                                sets = if (perSide == true) 1 else 2, perSide = perSide,
                                targetReps = targetReps, targetSeconds = duration,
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

    /** A phone's log of 2 reps to a session of Alex's that the kiosk doesn't show. */
    private suspend fun Harness.phoneLogsElsewhere(exerciseId: String): String {
        val prepared = repo.localEngine.prepareSession("u-alex")
        repo.localEngine.persistActiveUser(prepared)
        val other = prepared.session.id
        repo.logRemoteSet(other, exerciseId, "u-alex", setNumber = 1) { lifterId ->
            repo.localEngine.logSet(
                sessionId = other, userId = lifterId, exerciseId = exerciseId, setNumber = 1,
                weightLb = 15.0, repsCompleted = 2, remote = true
            )
        }.getOrThrow()
        return other
    }

    private val Harness.calfId: String
        get() = repo.uiStateFlow.value.exercises.first { it.name == "Resisted Calf Raise" }.id

    private suspend fun Harness.awaitLifter(id: String) =
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != id) delay(20) }

    private fun Harness.assertNoCorrection(reps: Int = 0) {
        assertEquals(reps, repo.setRepCountFlow.value)
        assertEquals(0, repo.setRepAdjustmentFlow.value)
    }

    /** Weight on, then one frame per board rep count in [counts] (weight still on). */
    private fun Harness.lift(counts: List<Int>, lb: Double = TelemetryFrame().targetWeightLb) {
        (listOf(0) + counts).forEach {
            repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it, targetWeightLb = lb))
        }
    }

    /** The V1 board zeroes its counter in the frame that turns the weight off. */
    private fun Harness.weightOff() = repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = false, repCount = 0))

    @Test
    fun `Free Lift rest remains paused across timer ticks`() = withRepo {
        val exercise = repo.uiStateFlow.value.exercises.first { it.id == calfId }
        daemonSends("""{"type":"telemetry","weight_enabled":false,"rep_count":0,"accessory":"HANDLES"}""")
        repo.selectFreeExercise(exercise)
        withTimeout(5000) { while (repo.uiStateFlow.value.activeExerciseId != exercise.id) delay(20) }
        repo.logCompletedSet(6)
        withTimeout(5000) { while (repo.uiStateFlow.value.restSecondsRemaining <= 0) delay(20) }
        repo.toggleRestPause()
        withTimeout(5000) { while (!repo.uiStateFlow.value.restPaused) delay(20) }
        val paused = repo.uiStateFlow.value.restSecondsRemaining
        delay(1100)
        assertTrue(repo.uiStateFlow.value.restPaused)
        assertEquals(paused, repo.uiStateFlow.value.restSecondsRemaining)
        repo.toggleRestPause()
        withTimeout(5000) { while (repo.uiStateFlow.value.restPaused) delay(20) }
        assertNotNull(repo.localEngine.getSessionState().restTimerEndsAt)
    }

    @Test
    fun `intervalExpiryWaitsForFreshRelease`() = withRepo {
        startRoutine(targetReps = 1, duration = 1)
        fun frame(on: Boolean, count: Int) {
            daemonSends("""{"type":"telemetry","weight_enabled":$on,"rep_count":$count,"accessory":"HANDLES"}""")
        }
        frame(false,0)
        delay(100)
        frame(true,0)
        delay(100)
        repeat(16) { frame(true,3); delay(100) }
        assertEquals(0,repo.uiStateFlow.value.intervalSeconds)
        assertTrue(loggedReps().isEmpty())
        assertEquals(0,repo.uiStateFlow.value.currentStepIdx)
        val logMutex = SwonalRepository::class.java.getDeclaredField("logSetMutex")
            .apply { isAccessible = true }.get(repo) as kotlinx.coroutines.sync.Mutex
        val busy = AtomicBoolean(false)
        repo.onLogSetBusyForTest = { busy.set(true) }
        assertTrue(logMutex.tryLock())
        try {
            withTimeout(5000) { while (!busy.get()) { frame(false, 0); delay(100) } }
            assertTrue(loggedReps().isEmpty())
        } finally {
            logMutex.unlock()
            repo.onLogSetBusyForTest = null
        }
        withTimeout(5000) {
            while (loggedReps().isEmpty()) { frame(false,0); delay(100) }
        }
        assertEquals(listOf(3),loggedReps())
        withTimeout(5000) { while(repo.uiStateFlow.value.currentStepIdx!=1) delay(20) }
        delay(500)
        assertEquals(listOf(3),loggedReps())
    }

    @Test
    fun `intervalExpiryRetriesWhenWeightReengagesBeforeSave`() = withRepo {
        startRoutine(targetReps = 1, duration = 1)
        fun frame(on: Boolean, count: Int) {
            daemonSends("""{"type":"telemetry","weight_enabled":$on,"rep_count":$count,"accessory":"HANDLES"}""")
        }
        frame(false, 0)
        delay(100)
        frame(true, 0)
        delay(100)
        repeat(16) { frame(true, 3); delay(100) }
        val guardRejected = AtomicBoolean(false)
        repo.beforeConfirmedCountSaveForTest = {
            repo.beforeConfirmedCountSaveForTest = null
            withTimeout(5000) {
                while (!repo.isWeightCurrentlyEngaged()) { frame(true, 3); delay(50) }
            }
            guardRejected.set(true)
        }
        withTimeout(5000) {
            while (!guardRejected.get()) { frame(false, 0); delay(100) }
        }
        repeat(5) { frame(true, 3); delay(100) }
        assertTrue(loggedReps().isEmpty())
        withTimeout(5000) {
            while (loggedReps().isEmpty()) { frame(false, 0); delay(100) }
        }
        assertEquals(listOf(3), loggedReps())
        withTimeout(5000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
        delay(300)
        assertEquals(listOf(3), loggedReps())
    }

    @Test
    fun `intervalExpiryDoesNotRetryAfterACommittedSetFollowUpFails`() = withRepo {
        startRoutine(targetReps = 1, duration = 1)
        fun frame(on: Boolean, count: Int) {
            daemonSends("""{"type":"telemetry","weight_enabled":$on,"rep_count":$count,"accessory":"HANDLES"}""")
        }
        frame(false, 0)
        delay(100)
        frame(true, 0)
        delay(100)
        repeat(16) { frame(true, 3); delay(100) }
        val failed = AtomicBoolean(false)
        repo.localEngine.beforeWorkInRotationForTest = {
            failed.set(true)
            throw IllegalStateException("Injected post-commit failure")
        }
        withTimeout(5000) { while (!failed.get()) { frame(false, 0); delay(100) } }
        repo.localEngine.beforeWorkInRotationForTest = null
        repeat(15) { frame(false, 0); delay(100) }
        assertEquals(listOf(3), loggedReps())
        repo.logCompletedSet()
        delay(300)
        assertEquals(listOf(3), loggedReps())
    }

    @Test
    fun `bodyweight interval never logs again after cancellation following commit`() = withRepo {
        val exercise = repo.localDb.createExercise("Timed bodyweight", "Core", accessory = "BODYWEIGHT")
        repo.refreshAppState()
        repo.startWorkoutTemplate(WorkoutTemplate(id = "", userId = "u-alex", name = "Timed bodyweight",
            blocks = listOf(WorkoutBlock(items = listOf(WorkoutBlockItem(exercise.id, sets = 2,
                targetReps = 1, targetSeconds = 1))))))
        fun off() { daemonSends("""{"type":"telemetry","weight_enabled":false,"rep_count":0,"accessory":"HANDLES"}""") }
        withTimeout(5000) {
            while (repo.uiStateFlow.value.activeExerciseId != exercise.id || repo.uiStateFlow.value.sessionState.activeSessionId == null) {
                off(); delay(50)
            }
        }
        val cancelled = AtomicBoolean(false)
        repo.localEngine.beforeWorkInRotationForTest = {
            cancelled.set(true)
            throw kotlinx.coroutines.CancellationException("Injected cancellation after persistence")
        }
        repo.toggleInterval()
        withTimeout(5000) { while (!cancelled.get()) { off(); delay(100) } }
        repo.localEngine.beforeWorkInRotationForTest = null
        repeat(15) { off(); delay(100) }
        assertEquals(listOf(1), loggedReps())
    }

    @Test
    fun `a delayed program lookup cannot replace a newer exercise selection`() = withRepo {
        val ui = repo.uiStateFlow.value
        val template = WorkoutTemplate(id = "", userId = "u-alex", name = "Late program",
            blocks = listOf(WorkoutBlock(items = listOf(WorkoutBlockItem(calfId, sets = 1)))))
        val generation = repo.exerciseSelectionGeneration()
        repo.selectFreeExercise(ui.exercises.first { it.id == calfId })
        assertTrue(repo.exerciseSelectionGeneration() != generation)
        assertFalse(repo.startWorkoutTemplateIfCurrent(template, generation))
        delay(300)
        assertTrue(repo.uiStateFlow.value.routineSteps.isEmpty())
        assertFalse(repo.uiStateFlow.value.activeTemplateName == "Late program")
    }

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
        // The release log is done: −1 / +1 are no longer held off by it.
        withTimeout(5_000) { while (repo.setRepReleaseLogPendingFlow.value) delay(20) }
    }

    @Test
    fun `a tap while the weight-off auto-log waits for another log is refused, and taps work again after it`() = withRepo {
        startRoutine(targetReps = 5)
        lift(listOf(1, 2, 3, 4, 5))
        // Another log (a partner's phone log, say) holds the set-log lock as the weight goes off:
        // the release's auto-log takes the held 5 and waits for it.
        val logSetMutex = SwonalRepository::class.java.getDeclaredField("logSetMutex")
            .apply { isAccessible = true }.get(repo) as kotlinx.coroutines.sync.Mutex
        val busy = AtomicInteger(0)
        val retried = AtomicBoolean(false)
        repo.onLogSetBusyForTest = { busy.incrementAndGet() }
        repo.afterLogSetBusyRetryForTest = { retried.set(true) }
        try {
            assertTrue(logSetMutex.tryLock())
            try {
                weightOff()
                withTimeout(5_000) { while (busy.get() < 1) delay(10) }
                assertTrue(repo.setRepReleaseLogPendingFlow.value, "the buttons show disabled")
                // Refused, and nothing changes: the log will store the released 5.
                assertFalse(repo.adjustSetReps(+1), "+1 accepted while the release log waits")
                assertFalse(repo.adjustSetReps(-1), "-1 accepted while the release log waits")
                assertNoCorrection(reps = 5)
                delay(200)
                assertEquals(emptyList<Int>(), loggedReps())
            } finally {
                logSetMutex.unlock()
            }
            withTimeout(5_000) { while (!retried.get()) delay(10) }
        } finally {
            repo.onLogSetBusyForTest = null
            repo.afterLogSetBusyRetryForTest = null
        }
        assertEquals(listOf(5), loggedReps())
        assertFalse(repo.setRepReleaseLogPendingFlow.value)

        // The next set: taps work as before.
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
        lift(listOf(1, 2))
        assertTrue(repo.adjustSetReps(+1))
        assertEquals(3, repo.setRepCountFlow.value)
        assertEquals(1, repo.setRepAdjustmentFlow.value)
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
    fun `Reset Reps and a re-grip at another weight clear the correction, a paused set keeps it`() = withRepo {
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
        // Weight on again below the target: the set goes on from its 3 + 1.
        lift(listOf(1))
        assertEquals(5, repo.setRepCountFlow.value)
        assertEquals(1, repo.setRepAdjustmentFlow.value)
        weightOff()
        // At another weight the new engagement's first rep replaces the held count and its +1.
        lift(listOf(1), lb = 40.0)
        assertEquals(1, repo.setRepCountFlow.value)
        assertEquals(0, repo.setRepAdjustmentFlow.value)
    }

    @Test
    fun `a routine set paused before its target goes on, and logs itself with all its reps at the target`() = withRepo {
        startRoutine(targetReps = 8)
        lift(listOf(2, 3, 4, 5))
        weightOff()
        delay(300)
        assertEquals(emptyList<Int>(), loggedReps(), "5 of 8 doesn't log itself")
        assertEquals(5, repo.setRepCountFlow.value)
        lift(listOf(1, 2))
        assertEquals(7, repo.setRepCountFlow.value)
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = 3))
        assertEquals(8, repo.setRepCountFlow.value)
        clearCommands()
        weightOff()
        withTimeout(5_000) { while (loggedReps().isEmpty()) delay(20) }
        assertEquals(listOf(8), loggedReps())
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
        // Set 2 starts at 0.
        lift(listOf(1, 2))
        assertEquals(2, repo.setRepCountFlow.value)
    }

    @Test
    fun `a set paused on Side 1 goes on as Side 1, and Side 2 starts at 0`() = withRepo {
        startRoutine(targetReps = 8, perSide = true)
        assertEquals(listOf(1, 2), repo.uiStateFlow.value.routineSteps.map { it.side })
        lift(listOf(1, 2, 3))
        weightOff()
        lift(listOf(1, 2))
        assertEquals(5, repo.setRepCountFlow.value)
        assertEquals(0, repo.uiStateFlow.value.currentStepIdx, "still Side 1")
        weightOff()
        // The switch to Side 2 waits for a fresh reading from the daemon that the weight is off
        daemonSends("""{"type":"telemetry","weight_enabled":false,"rep_count":0,"accessory":"HANDLES"}""")
        withTimeout(5_000) { while (!repo.weightOffConfirmedForTest()) delay(10) }
        repo.logCompletedSet()
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
        lift(listOf(1, 2))
        assertEquals(2, repo.setRepCountFlow.value, "Side 1's reps are not added to Side 2's")
        weightOff()
        repo.logCompletedSet()
        withTimeout(5_000) { while (loggedReps().size < 2) delay(20) }
        val sets = repo.localEngine.listSessions("u-alex").flatMap { it.setLogs }.sortedBy { it.stepIndex }
        assertEquals(listOf(1 to 5, 2 to 2), sets.map { it.side to it.repsCompleted })
    }

    @Test
    fun `a paused set logged by hand with the weight on takes all its reps`() = withRepo {
        startRoutine(targetReps = 10)
        lift(listOf(1, 2, 3))
        weightOff()
        lift(listOf(1, 2))
        repo.logCompletedSet()
        withTimeout(5_000) { while (loggedReps().isEmpty()) delay(20) }
        assertEquals(listOf(5), loggedReps())
    }

    @Test
    fun `reps a phone logged without ending the set are never added to after a re-grip`() = withRepo {
        startRoutine(targetReps = 10)
        lift(listOf(1, 2, 3))
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        val appliedChange = SwonalRepository::class.java.getDeclaredField("appliedExerciseChangeSeq").apply { isAccessible = true }
        repo.logRemoteSet(sessionId, calfId, "u-alex", setNumber = 1) { lifterId ->
            // A change applied while it saves, back to the same set: the log no longer ends the set shown.
            appliedChange.setLong(repo, appliedChange.getLong(repo) + 1)
            repo.localEngine.logSet(
                sessionId = sessionId, userId = lifterId, exerciseId = calfId, setNumber = 1,
                weightLb = 25.0, repsCompleted = 3, remote = true
            )
        }.getOrThrow()
        assertEquals(3, repo.setRepCountFlow.value, "the set went on")
        weightOff()
        lift(listOf(1))
        assertEquals(1, repo.setRepCountFlow.value, "the 3 logged reps are not counted again")
    }

    @Test
    fun `a rest after rep 1 seen in the cables starts no countdown under load, weight off does`() = withRepo {
        repo.setAutoCompleteTimerSec(60)
        withTimeout(5_000) { while (repo.uiStateFlow.value.autoCompleteTimerSec != 60) delay(20) }
        startRoutine(targetReps = 5)
        var ms = 0L
        repo.assistedRepClockForTest = { ms }
        fun frame(pos: Double, on: Boolean = true) {
            ms += 40
            repo.handleLocalTelemetryFrame(
                TelemetryFrame(weightEnabled = on, leftCable = CableData(position = pos), rightCable = CableData(position = pos))
            )
        }
        frame(200.0, on = false)
        for (i in 0..20) frame(200.0 + 11 * i)
        for (i in 0..20) frame(420.0 - 11 * i)
        // The detector's own stop first, so all of the wait below is with rep 1 counted
        repeat(10) { frame(200.0) }
        assertEquals(1, repo.setRepCountFlow.value)
        // Still at the bottom for longer than the countdown's own settle time
        repeat(15) {
            delay(100)
            frame(200.0)
        }
        assertNull(repo.uiStateFlow.value.autoCompleteCountdown)
        frame(200.0, on = false)
        assertNotNull(repo.uiStateFlow.value.autoCompleteCountdown)
    }

    /** Local frames with both cables at a position, each 40 ms after the last. */
    private class Cables(private val repo: SwonalRepository) {
        private var ms = 0L

        init {
            repo.assistedRepClockForTest = { ms }
        }

        fun frame(pos: Double, on: Boolean = true, linkLost: Boolean = false) {
            ms += 40
            repo.handleLocalTelemetryFrame(
                TelemetryFrame(
                    weightEnabled = on, linkLost = linkLost,
                    leftCable = CableData(position = pos), rightCable = CableData(position = pos)
                )
            )
        }

        /** One rep out and back from 200, then held. */
        fun rep() {
            for (i in 0..20) frame(200.0 + 11 * i)
            for (i in 0..20) frame(420.0 - 11 * i)
            repeat(15) { frame(200.0) }
        }
    }

    @Test
    fun `a lost motor board link reading off starts no new engagement`() = withRepo {
        freeLift(calfId)
        val cables = Cables(repo)
        cables.frame(200.0, on = false)
        cables.frame(200.0)
        cables.frame(200.0, on = false, linkLost = true)
        cables.frame(200.0)
        cables.rep()
        assertEquals(0, repo.setRepCountFlow.value)
        cables.frame(200.0, on = false)
        cables.frame(200.0)
        cables.rep()
        assertEquals(1, repo.setRepCountFlow.value)
    }

    @Test
    fun `rep 1 is seen when the first frame of a new exercise already has the weight on`() = withRepo {
        freeLift(calfId)
        val cables = Cables(repo)
        cables.frame(200.0, on = false)
        freeLift(repo.uiStateFlow.value.exercises.first { it.id != calfId }.id)
        cables.frame(200.0)
        cables.rep()
        assertEquals(1, repo.setRepCountFlow.value)
    }

    private suspend fun Harness.freeLift(id: String) {
        repo.selectFreeExercise(repo.uiStateFlow.value.exercises.first { it.id == id })
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeExerciseId != id) delay(20) }
    }

    @Test
    fun `a Free Lift set goes on across pauses until it is logged`() = withRepo {
        freeLift(calfId)
        lift(listOf(1, 2, 3))
        weightOff()
        lift(listOf(1, 2))
        assertEquals(5, repo.setRepCountFlow.value)
        weightOff()
        repo.adjustSetReps(-1)
        lift(listOf(1, 2, 3))
        assertEquals(7, repo.setRepCountFlow.value)
        weightOff()
        delay(300)
        assertEquals(emptyList<Int>(), loggedReps(), "Free Lift never logs itself at weight off")
        repo.logCompletedSet()
        withTimeout(5_000) { while (loggedReps().isEmpty() || repo.setRepCountFlow.value != 0) delay(20) }
        assertEquals(listOf(7), loggedReps())
        lift(listOf(1, 2))
        assertEquals(2, repo.setRepCountFlow.value, "logged: the next set is its own")
    }

    @Test
    fun `a paused Free Lift set is replaced at another weight, mode or modifier`() = withRepo {
        freeLift(calfId)
        fun engage(lb: Double = 40.0, mode: String = "eccentric", pct: Int = 20) {
            listOf(0, 1, 2).forEach {
                repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it, targetWeightLb = lb, profileMode = mode, modifierPct = pct))
            }
            repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = false, repCount = 0, targetWeightLb = lb, profileMode = mode, modifierPct = pct))
        }
        engage()
        engage()
        assertEquals(4, repo.setRepCountFlow.value)
        engage(lb = 45.0)
        assertEquals(2, repo.setRepCountFlow.value)
        engage(lb = 45.0, mode = "chains")
        assertEquals(2, repo.setRepCountFlow.value)
        engage(lb = 45.0, mode = "chains", pct = 25)
        assertEquals(2, repo.setRepCountFlow.value)
    }

    // --- Reps held when the lifter goes on at another load ---

    private fun Harness.load(on: Boolean, reps: Int, lb: Double, mode: String = "standard", pct: Int = 0) =
        repo.handleLocalTelemetryFrame(
            TelemetryFrame(weightEnabled = on, repCount = reps, targetWeightLb = lb, profileMode = mode, modifierPct = pct)
        )

    /** Weight on at this load, [reps] reps counted; released unless [release] is false. */
    private fun Harness.set(reps: Int, lb: Double, mode: String = "standard", pct: Int = 0, release: Boolean = true) {
        (0..reps).forEach { load(true, it, lb, mode, pct) }
        if (release) load(false, 0, lb, mode, pct)
    }

    private suspend fun Harness.sets() = repo.localEngine.listSessions("u-alex").flatMap { it.setLogs }

    private fun Harness.logMutex() = SwonalRepository::class.java.getDeclaredField("logSetMutex")
        .apply { isAccessible = true }.get(repo) as kotlinx.coroutines.sync.Mutex

    /** Holds the log lock, once a log still finishing has let it go. */
    private suspend fun kotlinx.coroutines.sync.Mutex.take() = withTimeout(5_000) { lock() }

    private fun Harness.messages(scope: CoroutineScope): CopyOnWriteArrayList<String> {
        val seen = CopyOnWriteArrayList<String>()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            repo.effectsFlow.collect { if (it is KioskEffect.ShowMessage) seen += it.message }
        }
        return seen
    }

    @Test
    fun `reps held at 15 lb are saved as their own set when the first rep at 16 lb replaces them`() = withRepo {
        freeLift(calfId)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val messages = messages(scope)
        assertNull(repo.uiStateFlow.value.sessionState.activeSessionId)
        set(3, lb = 15.0)
        delay(200)
        clearCommands()
        set(1, lb = 16.0, release = false)
        withTimeout(5_000) { while ("Saved 3 reps at 15 lb" !in messages) delay(20) }
        assertEquals(listOf(3 to 15.0), sets().map { it.repsCompleted to it.weightLb })
        assertEquals(1, repo.setRepCountFlow.value, "the new count runs on")
        assertNull(repo.localEngine.getSessionState().restTimerEndsAt, "no rest under load")
        assertEquals(emptyList<String>(), motorTraffic(), "nothing goes to the motor")
        load(true, 2, 16.0)
        assertEquals(2, repo.setRepCountFlow.value, "the save did not reset the board's baseline")
        load(false, 0, 16.0)
        repo.logCompletedSet()
        withTimeout(5_000) { while (sets().size < 2 || repo.setRepCountFlow.value != 0) delay(20) }
        assertEquals(listOf(3 to 15.0, 2 to 16.0), sets().map { it.repsCompleted to it.weightLb })
        assertEquals(1, repo.localEngine.listSessions("u-alex").size, "one Free Lift session")
        scope.cancel()
    }

    @Test
    fun `one rep at a new weight, seen only in the cables, saves the held reps and is kept itself`() = withRepo {
        for (takeBack in listOf(false, true)) {
            freeLift(calfId)
            val before = sets().size
            var ms = 0L
            repo.assistedRepClockForTest = { ms }
            fun frame(pos: Double, lb: Double, on: Boolean = true, reps: Int = 0) {
                ms += 40
                repo.handleLocalTelemetryFrame(
                    TelemetryFrame(
                        weightEnabled = on, repCount = reps, targetWeightLb = lb,
                        leftCable = CableData(position = pos), rightCable = CableData(position = pos)
                    )
                )
            }
            frame(200.0, 15.0, on = false)
            for (n in listOf(0, 2, 3)) frame(200.0, 15.0, reps = n)
            frame(200.0, 15.0, on = false)
            assertEquals(3, repo.setRepCountFlow.value)
            frame(200.0, 16.0, on = false)
            // As the V1 board: 0 all through rep 1
            for (i in 0..20) frame(200.0 + 11 * i, 16.0)
            for (i in 0..20) frame(420.0 - 11 * i, 16.0)
            repeat(15) { frame(200.0, 16.0) }
            assertEquals(1, repo.setRepCountFlow.value)
            withTimeout(5_000) { while (sets().size < before + 1) delay(20) }
            if (takeBack) repo.adjustSetReps(-1)
            frame(200.0, 16.0, on = false)
            assertEquals(if (takeBack) 0 else 1, repo.setRepCountFlow.value)
            if (!takeBack) repo.logCompletedSet()
            val expected = listOf(3 to 15.0) + if (takeBack) emptyList() else listOf(1 to 16.0)
            withTimeout(5_000) { while (sets().size < before + expected.size) delay(20) }
            delay(300)
            assertEquals(expected, sets().drop(before).map { it.repsCompleted to it.weightLb }, "take back: $takeBack")
            repo.assistedRepClockForTest = null
        }
    }

    @Test
    fun `a mode or modifier change saves the held reps in the mode they were done in`() = withRepo {
        freeLift(calfId)
        set(3, lb = 40.0, mode = "eccentric", pct = 20)
        set(2, lb = 40.0, mode = "chains", pct = 20)
        withTimeout(5_000) { while (sets().size < 1) delay(20) }
        set(1, lb = 40.0, mode = "chains", pct = 25)
        withTimeout(5_000) { while (sets().size < 2) delay(20) }
        assertEquals(
            listOf(listOf(3, "eccentric", 20), listOf(2, "chains", 20)),
            sets().map { listOf(it.repsCompleted, it.mode, it.modifierPct) }
        )
        assertEquals(1, repo.setRepCountFlow.value)
    }

    @Test
    fun `another weight with no new rep saves nothing, and the held reps still log at 15 lb`() = withRepo {
        freeLift(calfId)
        set(3, lb = 15.0)
        set(0, lb = 16.0)
        delay(400)
        assertTrue(sets().isEmpty())
        assertEquals(3, repo.setRepCountFlow.value)
        repo.logCompletedSet()
        withTimeout(5_000) { while (sets().isEmpty()) delay(20) }
        delay(200)
        assertEquals(listOf(3 to 15.0), sets().map { it.repsCompleted to it.weightLb })
    }

    @Test
    fun `the held reps are saved with their correction, and not at all when corrected to 0`() = withRepo {
        freeLift(calfId)
        set(3, lb = 15.0)
        repo.adjustSetReps(+1)
        set(2, lb = 16.0)
        withTimeout(5_000) { while (sets().isEmpty()) delay(20) }
        repeat(2) { repo.adjustSetReps(-1) }
        set(1, lb = 17.0, release = false)
        delay(400)
        assertEquals(listOf(4), sets().map { it.repsCompleted })
    }

    @Test
    fun `a one-side move saves the held reps only at another load`() = withRepo {
        repo.localEngine.updateExercise("ex-row", sides = "one-side")
        repo.refreshAppState()
        freeLift("ex-row")
        set(3, lb = 15.0)
        set(2, lb = 15.0)
        delay(400)
        assertTrue(sets().isEmpty())
        set(1, lb = 16.0)
        withTimeout(5_000) { while (sets().isEmpty()) delay(20) }
        assertEquals(listOf(2 to 15.0), sets().map { it.repsCompleted to it.weightLb })
    }

    @Test
    fun `reps a phone already logged are not saved again at another load`() = withRepo {
        freeLift(calfId)
        set(3, lb = 15.0, release = false)
        repo.logCompletedSet()
        withTimeout(5_000) { while (sets().isEmpty() || repo.setRepCountFlow.value != 0) delay(20) }
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        load(true, 5, 15.0)
        val appliedChange = SwonalRepository::class.java.getDeclaredField("appliedExerciseChangeSeq").apply { isAccessible = true }
        repo.logRemoteSet(sessionId, calfId, "u-alex", setNumber = 1) { lifterId ->
            // A change applied while it saves: the phone's log doesn't end the set shown.
            appliedChange.setLong(repo, appliedChange.getLong(repo) + 1)
            repo.localEngine.logSet(
                sessionId = sessionId, userId = lifterId, exerciseId = calfId, setNumber = 1,
                weightLb = 15.0, repsCompleted = 2, remote = true
            )
        }.getOrThrow()
        load(false, 0, 15.0)
        set(1, lb = 16.0)
        delay(400)
        assertEquals(listOf(3, 2), sets().map { it.repsCompleted })
    }

    @Test
    fun `a log still saving when the reps are replaced is the only one to save them`() = withRepo {
        freeLift(calfId)
        set(3, lb = 15.0)
        val saving = kotlinx.coroutines.CompletableDeferred<Unit>()
        val go = kotlinx.coroutines.CompletableDeferred<Unit>()
        repo.beforeSetSaveForTest = { saving.complete(Unit); go.await() }
        repo.logCompletedSet()
        withTimeout(5_000) { saving.await() }
        set(1, lb = 16.0, release = false)
        repo.beforeSetSaveForTest = null
        go.complete(Unit)
        withTimeout(5_000) { while (sets().isEmpty()) delay(20) }
        delay(400)
        assertEquals(listOf(3 to 15.0), sets().map { it.repsCompleted to it.weightLb })
    }

    @Test
    fun `a lifter switch before the save keeps the held reps with who lifted them`() = withRepo {
        freeLift(calfId)
        set(3, lb = 15.0)
        val mutex = logMutex()
        mutex.take()
        set(1, lb = 16.0)
        repo.switchUser("u-sam")
        awaitLifter("u-sam")
        mutex.unlock()
        withTimeout(5_000) { while (sets().isEmpty()) delay(20) }
        delay(200)
        assertEquals(listOf(3), sets().map { it.repsCompleted })
        assertTrue(repo.localEngine.listSessions("u-sam").flatMap { it.setLogs }.isEmpty())
        assertEquals("u-sam", repo.localEngine.getSessionState().activeUserId)
        assertEquals("u-sam", repo.localEngine.db.getSetting("active_user_id"))
    }

    @Test
    fun `a workout finished before the save gets the held reps once`() = withRepo {
        freeLift(calfId)
        repo.logCompletedSet(6)
        withTimeout(5_000) { while (sets().isEmpty()) delay(20) }
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        set(3, lb = 15.0)
        val mutex = logMutex()
        mutex.take()
        set(1, lb = 16.0)
        repo.finishWorkout()
        withTimeout(5_000) { while (repo.localEngine.getSessionState().activeSessionId != null) delay(20) }
        mutex.unlock()
        withTimeout(5_000) { while (sets().size < 2) delay(20) }
        delay(200)
        assertEquals(listOf(sessionId to 6, sessionId to 3), sets().map { it.sessionId to it.repsCompleted })
        assertNull(repo.localEngine.getSessionState().activeSessionId)
    }

    @Test
    fun `a routine started before a first held set is saved never takes it`() = withRepo {
        freeLift(calfId)
        set(3, lb = 15.0)
        val mutex = logMutex()
        mutex.take()
        set(1, lb = 16.0)
        startRoutine(targetReps = 10)
        val routineSession = repo.uiStateFlow.value.sessionState.activeSessionId
        mutex.unlock()
        withTimeout(5_000) { while (sets().isEmpty()) delay(20) }
        delay(200)
        assertEquals(listOf(3), sets().map { it.repsCompleted })
        assertFalse(sets().single().sessionId == routineSession)
        assertEquals(routineSession, repo.localEngine.getSessionState().activeSessionId)
    }

    @Test
    fun `a held set that can't be saved is said so`() = withRepo {
        freeLift(calfId)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val messages = messages(scope)
        set(3, lb = 15.0)
        val mutex = logMutex()
        mutex.take()
        set(1, lb = 16.0, release = false)
        assertTrue(repo.localEngine.deleteUser("u-alex"))
        mutex.unlock()
        withTimeout(5_000) { while ("Couldn't save 3 reps at 15 lb" !in messages) delay(20) }
        assertEquals(1, repo.setRepCountFlow.value)
        // The session made for the set goes again.
        assertNull(repo.localEngine.getSessionState().activeSessionId)
        assertNull(repo.uiStateFlow.value.sessionState.activeSessionId)
        assertTrue(repo.localEngine.listSessions(null).isEmpty())
        scope.cancel()
    }

    @Test
    fun `a held set that can't be saved under a routine leaves no empty session`() = withRepo {
        freeLift(calfId)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val messages = messages(scope)
        set(3, lb = 15.0)
        val mutex = logMutex()
        mutex.take()
        set(1, lb = 16.0)
        startRoutine(targetReps = 10)
        val routineSession = repo.uiStateFlow.value.sessionState.activeSessionId
        assertTrue(repo.localEngine.deleteUser("u-alex"))
        // Alex's routine session goes with them; another one is shown when the save runs.
        val sams = repo.localEngine.createSession("u-sam").id
        mutex.unlock()
        withTimeout(5_000) { while ("Couldn't save 3 reps at 15 lb" !in messages) delay(20) }
        assertEquals(listOf(sams), repo.localEngine.listSessions(null).map { it.id }.filter { it != routineSession })
        assertEquals(sams, repo.localEngine.getSessionState().activeSessionId)
        scope.cancel()
    }

    @Test
    fun `a new session that can't be marked for sync still takes the held reps`() = withRepo {
        freeLift(calfId)
        set(3, lb = 15.0)
        val mutex = logMutex()
        mutex.take()
        set(1, lb = 16.0)
        startRoutine(targetReps = 10)
        repo.localEngine.db.beforeMarkSessionDirtyForTest = { throw java.io.IOException("disk full") }
        mutex.unlock()
        withTimeout(5_000) { while (sets().isEmpty()) delay(20) }
        assertEquals(listOf(3), sets().map { it.repsCompleted })
    }

    @Test
    fun `a phone's set for another session does not take the held reps`() = withRepo {
        freeLift(calfId)
        repo.logCompletedSet(6)
        withTimeout(5_000) { while (sets().isEmpty()) delay(20) }
        val shown = repo.uiStateFlow.value.sessionState.activeSessionId!!
        set(3, lb = 15.0)
        val other = phoneLogsElsewhere(calfId)
        set(1, lb = 16.0)
        withTimeout(5_000) { while (sets().size < 3) delay(20) }
        delay(200)
        assertEquals(
            setOf(shown to 6, shown to 3, other to 2), sets().map { it.sessionId to it.repsCompleted }.toSet()
        )
    }

    @Test
    fun `a phone's set for another session before the first one does not take the held reps`() = withRepo {
        freeLift(calfId)
        set(3, lb = 15.0)
        assertNull(repo.uiStateFlow.value.sessionState.activeSessionId)
        val other = phoneLogsElsewhere(calfId)
        set(1, lb = 16.0)
        withTimeout(5_000) { while (sets().size < 2) delay(20) }
        delay(200)
        assertEquals(listOf(3), sets().filter { it.sessionId != other }.map { it.repsCompleted })
    }

    @Test
    fun `a routine step replaced at another weight saves nothing`() = withRepo {
        startRoutine(targetReps = 10)
        set(3, lb = 20.0)
        set(1, lb = 25.0)
        delay(400)
        assertTrue(loggedReps().isEmpty())
        assertEquals(1, repo.setRepCountFlow.value)
    }

    @Test
    fun `a paused Free Lift count never goes on for another exercise or lifter`() = withRepo {
        freeLift(calfId)
        lift(listOf(1, 2, 3))
        weightOff()
        freeLift("ex-row")
        lift(listOf(1))
        assertEquals(1, repo.setRepCountFlow.value)
        weightOff()
        freeLift(calfId)
        lift(listOf(1, 2))
        assertEquals(2, repo.setRepCountFlow.value)
        weightOff()
        repo.switchUser("u-sam")
        awaitLifter("u-sam")
        lift(listOf(1))
        assertEquals(1, repo.setRepCountFlow.value)
    }

    @Test
    fun `on a move done off the Tonal a later engagement still replaces the count`() = withRepo {
        repo.localEngine.updateExercise("ex-row", place = "off-tonal")
        repo.refreshAppState()
        freeLift("ex-row")
        assertEquals("off-tonal", repo.uiStateFlow.value.activeExercise?.place)
        lift(listOf(1, 2, 3))
        weightOff()
        lift(listOf(1, 2))
        assertEquals(2, repo.setRepCountFlow.value)
    }

    @Test
    fun `a phone log on the other side's tag still ends the Free Lift set shown`() = withRepo {
        // The phone's own side tag doesn't follow the kiosk's: its log is of the set just lifted, whatever it is called.
        repo.selectFreeExercise(repo.uiStateFlow.value.exercises.first { it.id == "ex-pallof" })
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeExerciseId != "ex-pallof") delay(20) }
        repo.logCompletedSet(10) // Side 1, on the kiosk: the tag moves to Side 2
        withTimeout(5_000) { while (repo.uiStateFlow.value.freeLiftSideShown != 2) delay(20) }
        lift(listOf(1, 2, 3))
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        repo.logRemoteSet(sessionId, "ex-pallof", "u-alex", setNumber = 1, side = 1) { lifterId ->
            repo.localEngine.logSet(
                sessionId = sessionId, userId = lifterId, exerciseId = "ex-pallof", setNumber = 1,
                weightLb = 20.0, repsCompleted = 3, remote = true, plan = SetPlan(side = 1)
            )
        }.getOrThrow()
        assertEquals(0, repo.setRepCountFlow.value, "not left to be logged a second time")
    }

    @Test
    fun `with the motor's link gone for good the switch to Side 2 waits until the weight reads off again`() = withRepo {
        startRoutine(targetReps = 8, perSide = true)
        lift(listOf(1, 2, 3))
        weightOff()
        daemonSends("""{"type":"telemetry","weight_enabled":false,"rep_count":0,"accessory":"HANDLES"}""")
        withTimeout(5_000) { while (!repo.weightOffConfirmedForTest()) delay(10) }
        repo.localDaemon.stop()
        repo.motorLinkGraceMs = -1L // past the time a motor is still expected without a link
        withTimeout(5_000) { while (repo.uiStateFlow.value.hardwareConnected || repo.localDaemon.connected.value) delay(20) }
        // The row is stored before the log decides whether to advance: wait for the end of it.
        val logDone = java.util.concurrent.atomic.AtomicBoolean(false)
        repo.beforeLogSetFinishForTest = { logDone.set(true) }
        repo.logCompletedSet()
        withTimeout(5_000) { while (!logDone.get()) delay(20) }
        repo.beforeLogSetFinishForTest = null
        assertEquals(1, loggedReps().size)
        assertEquals(0, repo.uiStateFlow.value.currentStepIdx, "the last reading says nothing about the weight now")
        repo.stepRoutine(1)
        delay(300)
        assertEquals(0, repo.uiStateFlow.value.currentStepIdx, "Next waits too")

        repo.localDaemon.start()
        withTimeout(15_000) { while (!repo.localDaemon.connected.value) delay(20) }
        daemonSends("""{"type":"telemetry","weight_enabled":false,"rep_count":0,"accessory":"HANDLES"}""")
        withTimeout(5_000) { while (!repo.weightOffConfirmedForTest()) delay(10) }
        repo.stepRoutine(1)
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
    }

    @Test
    fun `a one-side move in Free Lift starts over at the next engagement, an alternating one goes on`() = withRepo {
        for ((sides, second) in listOf("one-side" to 2, "alternating" to 5)) {
            repo.localEngine.updateExercise("ex-row", sides = sides)
            repo.refreshAppState()
            freeLift("ex-row")
            assertEquals(sides, repo.uiStateFlow.value.activeExercise?.sides)
            repo.resetReps()
            lift(listOf(1, 2, 3))
            weightOff()
            lift(listOf(1, 2))
            assertEquals(second, repo.setRepCountFlow.value, sides)
            weightOff()
        }
    }

    @Test
    fun `a resumed Free Lift set learns its rest point again and its countdown logs every rep`() = withRepo {
        repo.setAutoCompleteTimerSec(3)
        freeLift(calfId)
        fun at(reps: Int, pos: Double) = repo.handleLocalTelemetryFrame(
            TelemetryFrame(weightEnabled = true, repCount = reps, leftCable = CableData(position = pos), rightCable = CableData(position = pos))
        )
        at(0, 0.0)
        repeat(3) { at(it, 50.0); at(it + 1, 0.0) }
        weightOff()
        assertNotNull(repo.uiStateFlow.value.autoCompleteCountdown)
        // Back on, standing still where the bottom was before the pause: not known to be rest any more.
        val until = System.currentTimeMillis() + 1_500
        while (System.currentTimeMillis() < until) {
            at(0, 0.0)
            delay(50)
        }
        assertNull(repo.uiStateFlow.value.autoCompleteCountdown)
        lift(listOf(1, 2))
        weightOff()
        withTimeout(8_000) {
            while (loggedReps().isEmpty()) {
                weightOff()
                delay(50)
            }
        }
        assertEquals(listOf(5), loggedReps())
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
        delay(500)
        assertEquals(emptyList<String>(), motorTraffic(), "taps with the weight on")
        weightOff()
        clearCommands() // the weight-off frame's own traffic is not the taps'
        repo.adjustSetReps(+1)
        repo.adjustSetReps(-1)
        repo.adjustSetReps(+1)
        delay(500)
        assertEquals(emptyList<String>(), motorTraffic(), "taps on the held count")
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

    @Test
    fun `a lifter switch drops the correction, and switching back doesn't bring it back`() = withRepo {
        startRoutine(targetReps = 10)
        lift(listOf(1, 2, 3))
        repo.adjustSetReps(+1)
        weightOff()
        assertEquals(4, repo.setRepCountFlow.value)
        assertEquals(1, repo.setRepAdjustmentFlow.value)

        repo.switchUser("u-sam")
        awaitLifter("u-sam")
        weightOff()
        assertNoCorrection()
        repo.switchUser("u-alex")
        awaitLifter("u-alex")
        weightOff()
        assertNoCorrection()
        assertEquals(emptyList<Int>(), loggedReps())
    }

    @Test
    fun `a phone log of the set shown ends it, correction and all`() = withRepo {
        startRoutine(targetReps = 10)
        lift(listOf(1, 2, 3))
        repo.adjustSetReps(+1)
        repo.adjustSetReps(+1)
        weightOff()
        assertEquals(5, repo.setRepCountFlow.value)

        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        repo.logRemoteSet(sessionId, calfId, "u-alex", setNumber = 1) { lifterId ->
            repo.localEngine.logSet(
                sessionId = sessionId, userId = lifterId, exerciseId = calfId, setNumber = 1,
                weightLb = 20.0, repsCompleted = 3, remote = true
            )
        }.getOrThrow()
        // The phone's own count is what it logged; the kiosk's corrected count went with the set.
        assertEquals(listOf(3), loggedReps())
        assertNoCorrection()
        weightOff()
        assertNoCorrection()
    }

    @Test
    fun `a Work-In rotation starts the next lifter with no correction, from the kiosk or the server`() = withRepo {
        repo.setPartnerMode(true)
        assertTrue(repo.uiStateFlow.value.sessionState.partnerModeEnabled)
        startRoutine(targetReps = 5)
        awaitLifter("u-alex")

        // Alex's set, corrected to the target: the weight-off auto-log logs it and rotates to Sam.
        lift(listOf(1, 2, 3))
        repo.adjustSetReps(+1)
        repo.adjustSetReps(+1)
        weightOff()
        withTimeout(5_000) { while (loggedReps().isEmpty()) delay(20) }
        assertEquals(listOf(5), loggedReps())
        awaitLifter("u-sam")
        // The same log then advances the routine to the next step, a new set: wait for it, or it can land
        // on a later set in this test (Sam's, or Alex's after the server's rotation) and zero its count.
        withTimeoutOrNull(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
        assertEquals(1, repo.uiStateFlow.value.currentStepIdx, "the log never advanced the routine to the next step")
        weightOff()
        assertNoCorrection()

        // Sam's set, corrected but not logged, when the server rotates back to Alex (a phone's log):
        // a tap before any frame is for Alex's set, without Sam's correction.
        lift(listOf(1, 2))
        repo.adjustSetReps(+1)
        weightOff()
        assertEquals(3, repo.setRepCountFlow.value)
        repo.localEngine.setActiveUser("u-alex")
        repo.handleServerMessageForTest(WsInboundMessage.PartnerRotated("u-alex", 20.0, calfId))
        awaitLifter("u-alex")
        repo.adjustSetReps(+1)
        assertEquals(1, repo.setRepCountFlow.value)
        assertEquals(1, repo.setRepAdjustmentFlow.value)
        weightOff()
        assertEquals(1, repo.setRepCountFlow.value)
    }

    @Test
    fun `with Auto-Complete on, a set counted only by hand starts the countdown at weight off and logs itself`() = withRepo {
        repo.setAutoCompleteTimerSec(3)
        // Frames stream before the workout starts, as on the Tonal: the timer sees the start's reset
        // (the set before it ends, and with it the start's own cancel of any countdown).
        weightOff()
        startRoutine(targetReps = 12)

        // Weight on, the board counts nothing (a short move), the lifter taps +1 four times.
        lift(emptyList())
        repeat(4) { repo.adjustSetReps(+1) }
        repeat(5) { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = 0)); delay(20) }
        assertNull(repo.uiStateFlow.value.autoCompleteCountdown, "never under load")
        assertEquals(4, repo.setRepCountFlow.value)

        // Weight off: the countdown starts as for a counted set, and logs the hand count when it runs out.
        weightOff()
        assertNotNull(repo.uiStateFlow.value.autoCompleteCountdown)
        assertEquals(emptyList<Int>(), loggedReps())
        withTimeout(8_000) {
            while (loggedReps().isEmpty()) {
                weightOff()
                delay(50)
            }
        }
        assertEquals(listOf(4), loggedReps())
        withTimeout(5_000) { while (repo.setRepCountFlow.value != 0) delay(20) }
        assertEquals(0, repo.setRepAdjustmentFlow.value)
        assertNull(repo.uiStateFlow.value.autoCompleteCountdown)

        // The next set, again counted only by hand: the last fire doesn't hold it off.
        lift(emptyList())
        repo.adjustSetReps(+1)
        repo.adjustSetReps(+1)
        weightOff()
        assertNotNull(repo.uiStateFlow.value.autoCompleteCountdown)
        // A ✕ holds it off: nothing more is logged.
        repo.cancelAutoComplete()
        repeat(20) { weightOff(); delay(200) }
        assertNull(repo.uiStateFlow.value.autoCompleteCountdown)
        assertEquals(listOf(4), loggedReps())
    }

    @Test
    fun `with Auto-Complete on, a routine started before any frame still starts the countdown for a hand count`() = withRepo {
        repo.setAutoCompleteTimerSec(3)
        // No frame yet: the start's cancel of the countdown lands before the timer has seen a set.
        startRoutine(targetReps = 12)

        lift(emptyList())
        repeat(3) { repo.adjustSetReps(+1) }
        weightOff()
        assertNotNull(repo.uiStateFlow.value.autoCompleteCountdown)
        withTimeout(8_000) {
            while (loggedReps().isEmpty()) {
                weightOff()
                delay(50)
            }
        }
        assertEquals(listOf(3), loggedReps())
    }

    @Test
    fun `Reset Reps after a countdown ran out drops its log, so a +1 on the next set isn't logged by it`() = withRepo {
        repo.setAutoCompleteTimerSec(3)
        weightOff()
        startRoutine(targetReps = 12)
        lift(listOf(1, 2, 3))
        weightOff()
        assertNotNull(repo.uiStateFlow.value.autoCompleteCountdown)

        // Between the fire and its log, before any frame tells the timer: Reset Reps, then a +1.
        val hookRan = AtomicBoolean(false)
        repo.beforeAutoCompleteLogForTest = {
            repo.beforeAutoCompleteLogForTest = null
            repo.resetReps()
            repo.adjustSetReps(+1)
            hookRan.set(true)
        }
        withTimeout(8_000) {
            while (!hookRan.get()) {
                weightOff()
                delay(50)
            }
        }
        delay(500)
        assertEquals(emptyList<Int>(), loggedReps())
        assertEquals(1, repo.setRepCountFlow.value, "the +1 stays on the set shown")
        assertEquals(1, repo.setRepAdjustmentFlow.value)
    }

    @Test
    fun `Reset Reps after a countdown's log took its fire, before it read the count, logs nothing, not the +1 on the next set`() = withRepo {
        repo.setAutoCompleteTimerSec(3)
        weightOff()
        startRoutine(targetReps = 12)
        lift(listOf(1, 2, 3))
        weightOff()
        assertNotNull(repo.uiStateFlow.value.autoCompleteCountdown)

        // The log owns the set-log lock and its guard took the fire; before it reads the count, the
        // phone's Reset Reps and a +1 on the kiosk land (neither takes the set-log lock).
        val hookRan = AtomicBoolean(false)
        repo.afterAutoCompleteGuardForTest = {
            repo.afterAutoCompleteGuardForTest = null
            repo.resetReps()
            repo.adjustSetReps(+1)
            hookRan.set(true)
        }
        withTimeout(8_000) {
            while (!hookRan.get()) {
                weightOff()
                delay(50)
            }
        }
        delay(500)
        assertEquals(emptyList<Int>(), loggedReps())
        assertEquals(1, repo.setRepCountFlow.value, "the +1 stays on the set shown")
        assertEquals(1, repo.setRepAdjustmentFlow.value)
    }

    @Test
    fun `a set taken to 0 just as its countdown ran out logs nothing, and a +1 back gets a countdown that logs it`() = withRepo {
        repo.setAutoCompleteTimerSec(3)
        weightOff()
        startRoutine(targetReps = 12)
        lift(listOf(1, 2, 3))
        weightOff()
        assertNotNull(repo.uiStateFlow.value.autoCompleteCountdown)

        // −3 lands after the log took the fire, before it read the count: nothing to log.
        val hookRan = AtomicBoolean(false)
        repo.afterAutoCompleteGuardForTest = {
            repo.afterAutoCompleteGuardForTest = null
            repeat(3) { repo.adjustSetReps(-1) }
            hookRan.set(true)
        }
        withTimeout(8_000) {
            while (!hookRan.get()) {
                weightOff()
                delay(50)
            }
        }
        repeat(5) { weightOff(); delay(50) }
        assertEquals(emptyList<Int>(), loggedReps())
        assertNull(repo.uiStateFlow.value.autoCompleteCountdown, "nothing to log: no countdown at 0")

        // +1 back: the set has a rep again and gets a fresh countdown, which logs it.
        repo.adjustSetReps(+1)
        weightOff()
        assertNotNull(repo.uiStateFlow.value.autoCompleteCountdown)
        withTimeout(8_000) {
            while (loggedReps().isEmpty()) {
                weightOff()
                delay(50)
            }
        }
        assertEquals(listOf(1), loggedReps())
    }

    @Test
    fun `a cancel after a countdown's log took its fire wins over that log's re-arm when it finds nothing to log`() = withRepo {
        repo.setAutoCompleteTimerSec(3)
        weightOff()
        startRoutine(targetReps = 12)
        lift(listOf(1, 2, 3))
        weightOff()
        assertNotNull(repo.uiStateFlow.value.autoCompleteCountdown)

        // After the log cancelled the countdown, before it read the count: −3 to 0, then a ✕ (a tap
        // in flight as the countdown ran out).
        val hookRan = AtomicBoolean(false)
        repo.afterLogSnapshotForTest = {
            repo.afterLogSnapshotForTest = null
            repeat(3) { repo.adjustSetReps(-1) }
            repo.cancelAutoComplete()
            hookRan.set(true)
        }
        withTimeout(8_000) {
            while (!hookRan.get()) {
                weightOff()
                delay(50)
            }
        }
        delay(300)

        // The ✕ holds: a +1 back gets no countdown, and nothing is logged.
        repo.adjustSetReps(+1)
        repeat(20) { weightOff(); delay(200) }
        assertNull(repo.uiStateFlow.value.autoCompleteCountdown)
        assertEquals(emptyList<Int>(), loggedReps())
        assertEquals(1, repo.setRepCountFlow.value)
    }

    @Test
    fun `a countdown's log that lost its set doesn't hold off the next set counted only by hand`() = withRepo {
        repo.setAutoCompleteTimerSec(3)
        weightOff()
        startRoutine(targetReps = 12)
        lift(listOf(1, 2, 3))
        weightOff()
        assertNotNull(repo.uiStateFlow.value.autoCompleteCountdown)

        // After the log took its fire, before it reads the count: Reset Reps, and a frame that tells
        // the timer the set ended (which lets the next set's countdown run).
        val hookRan = AtomicBoolean(false)
        repo.afterLogSnapshotForTest = {
            repo.afterLogSnapshotForTest = null
            repo.resetReps()
            weightOff()
            hookRan.set(true)
        }
        withTimeout(8_000) {
            while (!hookRan.get()) {
                weightOff()
                delay(50)
            }
        }
        delay(300)
        assertEquals(emptyList<Int>(), loggedReps())

        // The next set, counted only by hand: turning the weight off starts its countdown, which logs it.
        lift(emptyList())
        repo.adjustSetReps(+1)
        repo.adjustSetReps(+1)
        weightOff()
        assertNotNull(repo.uiStateFlow.value.autoCompleteCountdown)
        withTimeout(8_000) {
            while (loggedReps().isEmpty()) {
                weightOff()
                delay(50)
            }
        }
        assertEquals(listOf(2), loggedReps())
    }

    @Test
    fun `a Companion's step load reads the board's count - a tap neither holds it back nor lets it go`() = withRepo {
        startRoutine(targetReps = 12)
        val answers = CopyOnWriteArrayList<StepLoadStatus>()
        /** The board's weight-off frame, from the daemon itself, so the kiosk knows the weight is off now. */
        suspend fun daemonWeightOff() {
            daemonSends("""{"type":"telemetry","weight_enabled":false,"rep_count":0,"accessory":"HANDLES"}""")
            withTimeout(5_000) { while (!repo.weightOffConfirmedForTest()) delay(10) }
        }

        // Counted only by hand: the board counted nothing, so the step's weight goes out now.
        lift(emptyList())
        repeat(2) { repo.adjustSetReps(+1) }
        daemonWeightOff()
        clearCommands()
        repo.applyRemoteStepLoad("s1", null, 30.0, null, null, null) { answers += it }
        assertEquals(StepLoadStatus.SENT, answers.last().state, "${answers.map { it.state + "/" + it.reason }}")
        withTimeout(5_000) { while ("set_weight" !in motorTraffic()) delay(20) }
        assertEquals(2, repo.setRepCountFlow.value, "the hand count stays on the set shown")

        // Board reps taken back to 0 by hand: that set was still lifted at the motor's load, so the next step's
        // weight is owed while it is unlogged, as with no correction.
        repo.resetReps()
        lift(listOf(1, 2, 3))
        repeat(3) { repo.adjustSetReps(-1) }
        daemonWeightOff()
        assertEquals(0, repo.setRepCountFlow.value)
        clearCommands()
        repo.applyRemoteStepLoad("s2", null, 40.0, null, null, null) { answers += it }
        assertEquals(StepLoadStatus.OWED, answers.last().state, "${answers.map { it.state + "/" + it.reason }}")
        assertEquals(StepLoadStatus.REASON_SET_UNLOGGED, answers.last().reason)
        daemonWeightOff()
        delay(300)
        assertTrue("set_weight" !in motorTraffic(), "${motorTraffic()}")
        assertEquals(40.0, repo.owedWeightForTest())
    }
}
