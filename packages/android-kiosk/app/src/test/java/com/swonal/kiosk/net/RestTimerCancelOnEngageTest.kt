package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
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
import java.util.concurrent.atomic.AtomicReference

/**
 * Verifies that engaging weight (via hardware/daemon telemetry or dial tap) or starting a new
 * session cancels an active or paused rest timer, broadcasts the cleared session_state to embedded
 * LAN clients, ignores refused handle-press latches, and leaves idle state unaffected.
 */
class RestTimerCancelOnEngageTest {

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
            { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" }
          ],
          "exercises": [
            { "id": "ex-row", "name": "Seated Row", "muscleGroup": "Back", "accessory": "HANDLES", "defaultWeight": 20, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
          ]
        }
    """.trimIndent()

    private class Harness(
        val repo: SwonalRepository,
        private val daemonSocket: AtomicReference<WebSocket?>,
        val wsBroadcasts: CopyOnWriteArrayList<JsonObject>,
        val daemonCommands: CopyOnWriteArrayList<JsonObject>
    ) {
        fun daemonSends(json: String) {
            assertTrue(daemonSocket.get()?.send(json) == true, "no daemon socket to send on")
        }
    }

    private fun withRepo(body: suspend Harness.() -> Unit) {
        val tempDir = Files.createTempDirectory("swonal-rest-cancel-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefsStore = MemoryPrefs()
        val context = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefsStore
            override fun getApplicationContext(): Context = this
        }
        val daemon = MockWebServer()
        val daemonSocket = AtomicReference<WebSocket?>(null)
        val daemonCommands = CopyOnWriteArrayList<JsonObject>()
        val socketListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                daemonSocket.set(webSocket)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val obj = SwonalJson.parseToJsonElement(text).jsonObject
                daemonCommands.add(obj)
                if (obj["type"]?.jsonPrimitive?.content == "ping") webSocket.send("""{"type":"pong"}""")
            }
        }
        daemon.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/ws") return MockResponse().withWebSocketUpgrade(socketListener)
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
        val broadcasts = CopyOnWriteArrayList<JsonObject>()
        val collectJob = scope.launch {
            repo.wsBroadcastFlow.collect { raw ->
                runCatching { SwonalJson.parseToJsonElement(raw).jsonObject }.onSuccess { broadcasts.add(it) }
            }
        }
        try {
            runBlocking {
                repo.localEngine.initialize(seedJson, includeDemoUsersAndRoutines = false)
                repo.refreshAppState()
                repo.localDaemon.start()
                withTimeout(15_000) { while (!repo.localDaemon.connected.value) delay(20) }
                repo.start()
                withTimeout(5_000) { while (repo.uiStateFlow.value.exercises.isEmpty()) delay(20) }
                Harness(repo, daemonSocket, broadcasts, daemonCommands).body()
            }
        } finally {
            collectJob.cancel()
            repo.stop()
            repo.localDaemon.stop()
            scope.cancel()
            runCatching { daemon.shutdown() }
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `telemetry weight engage cancels active rest timer and broadcasts cleared session_state`() = withRepo {
        daemonSends("""{"type":"telemetry","weight_enabled":false,"rep_count":0,"accessory":"HANDLES"}""")
        withTimeout(5_000) { while (!repo.uiStateFlow.value.hardwareConnected) delay(20) }

        repo.addRestSeconds(60)
        withTimeout(5_000) { while (repo.uiStateFlow.value.restSecondsRemaining <= 0) delay(20) }
        assertNotNull(repo.localEngine.getSessionState().restTimerEndsAt)
        wsBroadcasts.clear()

        daemonSends("""{"type":"telemetry","weight_enabled":true,"rep_count":0,"accessory":"HANDLES"}""")
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.sessionState.restTimerEndsAt != null ||
                repo.uiStateFlow.value.restSecondsRemaining != 0
            ) {
                delay(20)
            }
        }
        assertNull(repo.localEngine.getSessionState().restTimerEndsAt)
        assertEquals(0, repo.uiStateFlow.value.restSecondsRemaining)
        assertFalse(repo.uiStateFlow.value.restPaused)

        withTimeout(5_000) {
            while (wsBroadcasts.none { msg ->
                    msg["type"]?.jsonPrimitive?.content == "session_state" &&
                        (msg["state"]?.jsonObject?.get("restTimerEndsAt") == null ||
                            msg["state"]?.jsonObject?.get("restTimerEndsAt") is JsonNull)
                }
            ) {
                delay(20)
            }
        }
    }

    @Test
    fun `telemetry weight engage cancels paused rest timer`() = withRepo {
        val exercise = repo.uiStateFlow.value.exercises.first { it.id == "ex-row" }
        daemonSends("""{"type":"telemetry","weight_enabled":false,"rep_count":0,"accessory":"HANDLES"}""")
        repo.selectFreeExercise(exercise)
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeExerciseId != exercise.id) delay(20) }
        repo.logCompletedSet(5)
        withTimeout(5_000) { while (repo.uiStateFlow.value.restSecondsRemaining <= 0) delay(20) }

        repo.toggleRestPause()
        withTimeout(5_000) { while (!repo.uiStateFlow.value.restPaused) delay(20) }

        daemonSends("""{"type":"telemetry","weight_enabled":true,"rep_count":0,"accessory":"HANDLES"}""")
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.restPaused || repo.uiStateFlow.value.restSecondsRemaining != 0) delay(20)
        }
        assertFalse(repo.uiStateFlow.value.restPaused)
        assertEquals(0, repo.uiStateFlow.value.restSecondsRemaining)
        assertNull(repo.localEngine.getSessionState().restTimerEndsAt)
    }

    @Test
    fun `held press confirming latch does not cancel active rest timer`() = withRepo {
        repo.handleLocalTelemetryFrame(
            TelemetryFrame(weightEnabled = false, repCount = 0, heldPressConfirming = false)
        )

        repo.addRestSeconds(60)
        withTimeout(5_000) { while (repo.uiStateFlow.value.restSecondsRemaining <= 0) delay(20) }
        val endsAt = repo.localEngine.getSessionState().restTimerEndsAt
        assertNotNull(endsAt)

        repo.handleLocalTelemetryFrame(
            TelemetryFrame(weightEnabled = true, repCount = 0, heldPressConfirming = true)
        )
        assertEquals(endsAt, repo.localEngine.getSessionState().restTimerEndsAt)
    }

    @Test
    fun `held press confirming transitioning into confirmed engagement cancels active rest timer`() = withRepo {
        repo.handleLocalTelemetryFrame(
            TelemetryFrame(weightEnabled = false, repCount = 0, heldPressConfirming = false)
        )

        repo.addRestSeconds(60)
        withTimeout(5_000) { while (repo.uiStateFlow.value.restSecondsRemaining <= 0) delay(20) }
        val endsAt = repo.localEngine.getSessionState().restTimerEndsAt
        assertNotNull(endsAt)

        // Refused latch arrives first: rest timer stays active.
        repo.handleLocalTelemetryFrame(
            TelemetryFrame(weightEnabled = true, repCount = 0, heldPressConfirming = true)
        )
        assertEquals(endsAt, repo.localEngine.getSessionState().restTimerEndsAt)

        // Subsequent frame confirms engagement (heldPressConfirming = false): rest timer cancels.
        repo.handleLocalTelemetryFrame(
            TelemetryFrame(weightEnabled = true, repCount = 0, heldPressConfirming = false)
        )
        assertNull(repo.localEngine.getSessionState().restTimerEndsAt)
        assertEquals(0, repo.uiStateFlow.value.restSecondsRemaining)
    }

    @Test
    fun `rest timer started while weight is already engaged survives subsequent engaged frames`() = withRepo {
        // Drive all frames synchronously via handleLocalTelemetryFrame so no async daemon
        // weight_enabled=false frame can interleave and reset prevConfirmedWeightEnabled.
        repo.handleLocalTelemetryFrame(
            TelemetryFrame(weightEnabled = false, repCount = 0, heldPressConfirming = false)
        )

        // Engage weight first (confirmed).
        repo.handleLocalTelemetryFrame(
            TelemetryFrame(weightEnabled = true, repCount = 0, heldPressConfirming = false)
        )
        assertTrue(repo.telemetryFlow.value.weightEnabled)

        // Start a rest timer while weight is still engaged (e.g. logging a set before release).
        repo.addRestSeconds(60)
        val endsAt = repo.localEngine.getSessionState().restTimerEndsAt
        assertNotNull(endsAt)
        withTimeout(5_000) { while (repo.uiStateFlow.value.restSecondsRemaining <= 0) delay(20) }

        // Subsequent already-engaged frames must not cancel or hide the preserved rest timer.
        repo.handleLocalTelemetryFrame(
            TelemetryFrame(weightEnabled = true, repCount = 1, heldPressConfirming = false)
        )
        repo.handleLocalTelemetryFrame(
            TelemetryFrame(weightEnabled = true, repCount = 2, heldPressConfirming = false)
        )
        delay(350)
        assertEquals(endsAt, repo.localEngine.getSessionState().restTimerEndsAt)
        assertTrue(
            repo.uiStateFlow.value.restSecondsRemaining > 0,
            "rest timer started while engaged must stay visible (restSecondsRemaining > 0)"
        )
    }

    @Test
    fun `dial tap engage cancels active rest timer once confirmed by telemetry`() = withRepo {
        withTimeout(5_000) { while (!repo.uiStateFlow.value.hardwareConnected) delay(20) }
        // Wait until a live disengaged frame has actually been processed by SwonalRepository
        // (target_weight_lb differs from the 25.0 default) so weightOffConfirmed() is true.
        withTimeout(5_000) {
            while (repo.telemetryFlow.value.targetWeightLb != 20.0) {
                daemonSends("""{"type":"telemetry","weight_enabled":false,"target_weight_lb":20.0,"rep_count":0,"accessory":"HANDLES"}""")
                delay(20)
            }
        }

        repo.addRestSeconds(60)
        withTimeout(5_000) { while (repo.uiStateFlow.value.restSecondsRemaining <= 0) delay(20) }
        val endsAt = repo.localEngine.getSessionState().restTimerEndsAt
        assertNotNull(endsAt)

        // Command alone defers cancellation until confirmed non-held telemetry arrives.
        daemonCommands.clear()
        repo.toggleWeight()
        withTimeout(5_000) {
            while (daemonCommands.none { it["type"]?.jsonPrimitive?.content == "enable_weight" }) {
                delay(20)
            }
        }
        assertEquals(endsAt, repo.localEngine.getSessionState().restTimerEndsAt)

        daemonSends("""{"type":"telemetry","weight_enabled":true,"rep_count":0,"accessory":"HANDLES"}""")
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.sessionState.restTimerEndsAt != null ||
                repo.uiStateFlow.value.restSecondsRemaining != 0
            ) {
                delay(20)
            }
        }
        assertNull(repo.localEngine.getSessionState().restTimerEndsAt)
        assertEquals(0, repo.uiStateFlow.value.restSecondsRemaining)
    }

    @Test
    fun `starting a new workout session clears leftover rest timer and idle engage is a no-op`() = withRepo {
        val first = repo.localEngine.createSession("u-alex")
        assertEquals(first.id, repo.localEngine.getSessionState().activeSessionId)

        repo.addRestSeconds(60)
        withTimeout(5_000) { while (repo.uiStateFlow.value.restSecondsRemaining <= 0) delay(20) }
        assertNotNull(repo.localEngine.getSessionState().restTimerEndsAt)

        val second = repo.localEngine.createSession("u-alex")
        assertEquals(second.id, repo.localEngine.getSessionState().activeSessionId)
        assertNull(repo.localEngine.getSessionState().restTimerEndsAt)

        // Engaging weight while already idle emits no spurious session_state broadcast.
        delay(50)
        wsBroadcasts.clear()
        daemonSends("""{"type":"telemetry","weight_enabled":false,"rep_count":0,"accessory":"HANDLES"}""")
        daemonSends("""{"type":"telemetry","weight_enabled":true,"rep_count":0,"accessory":"HANDLES"}""")
        withTimeout(5_000) { while (!repo.telemetryFlow.value.weightEnabled) delay(20) }
        delay(100)
        assertTrue(wsBroadcasts.none { it["type"]?.jsonPrimitive?.content == "session_state" })
    }
}
