package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.SafetyEvent
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.model.WsInboundMessage
import com.swonal.kiosk.receiver.DaemonPresence
import com.swonal.kiosk.receiver.MotorBootOutcome
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * The motor software stops answering (the daemon dies, hangs, or stops streaming while its socket
 * stays open on `pong` replies): the kiosk says so ([SwonalRepository.isMotorSoftwareUnreachable]).
 * WEIGHT OFF still goes out and says it may not have worked, a dial tap never engages, and Next /
 * Log Set say the motor can't be reached instead of asking for the weight to be turned off.
 */
class MotorUnreachableTest {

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
            { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" },
            { "id": "ex-squat", "name": "Front Squat", "muscleGroup": "Legs", "accessory": "BAR", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
          ]
        }
    """.trimIndent()

    private class Harness(
        val repo: SwonalRepository,
        val prefs: SwonalPreferences,
        val messages: MutableList<String>,
        private val wsCommands: MutableList<JsonObject>,
        private val daemonPaths: List<String>,
        /** What the daemon streams at ~30 Hz: null streams nothing (its socket still answers pings). */
        val streaming: AtomicReference<Boolean?>,
        /** While set, the daemon answers nothing but errors: its socket and HTTP disengage are gone. */
        val gone: AtomicBoolean,
        /** While set, the socket stays up and takes commands, but every HTTP disengage fails. */
        val disableUnacknowledged: AtomicBoolean,
        private val daemonSocket: AtomicReference<WebSocket?>,
        /** The `motor_state` in the frames the daemon streams; null leaves it out. */
        val motorState: AtomicReference<String?>,
        /** How long the daemon takes to answer an HTTP disengage (waking a sleeping motor first). */
        val disableTakesMs: AtomicLong
    ) {
        fun sendFromDaemon(text: String) {
            daemonSocket.get()?.send(text)
        }

        fun commandTypes(): List<String> = synchronized(wsCommands) {
            wsCommands.mapNotNull { it["type"]?.jsonPrimitive?.content }.filter { it != "ping" }
        }

        fun clearCommands() = synchronized(wsCommands) { wsCommands.clear() }

        /** How many emergency disengages reached the daemon's HTTP fallback so far. */
        fun disableRequests(): Int = synchronized(daemonPaths) { daemonPaths.count { it == "/api/motor/disable" } }

        /** The daemon closes the kiosk's socket (it exited). */
        fun closeSocket() {
            daemonSocket.get()?.close(1001, "daemon exited")
        }
    }

    private fun frameJson(weightOn: Boolean, motorState: String?) =
        """{"type":"telemetry",${motorState?.let { "\"motor_state\":\"$it\"," }.orEmpty()}"weight_enabled":$weightOn,"target_weight_lb":100.0,""" +
            """"applied_resistance_lb":${if (weightOn) 100.0 else 0.0},"accessory":"HANDLES"}"""

    private fun withRepo(body: suspend Harness.() -> Unit) {
        val tempDir = Files.createTempDirectory("swonal-motor-unreachable-test-").toFile()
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
        val streaming = AtomicReference<Boolean?>(null)
        val gone = AtomicBoolean(false)
        val disableUnacknowledged = AtomicBoolean(false)
        val motorState = AtomicReference<String?>(null)
        val disableTakesMs = AtomicLong(0L)
        val daemonSocket = AtomicReference<WebSocket?>(null)
        val openSockets = AtomicInteger(0)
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
                // The daemon answers the kiosk's keepalive whether or not it streams frames: that
                // alone keeps the kiosk's socket from looking stalled.
                if (obj["type"]?.jsonPrimitive?.content == "ping") webSocket.send("""{"type":"pong"}""")
            }
        }
        daemon.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (gone.get()) return MockResponse().setResponseCode(503)
                if (path == "/ws") return MockResponse().withWebSocketUpgrade(socketListener)
                synchronized(paths) { paths += path }
                if (disableUnacknowledged.get() && (path == "/api/motor/disable" || path == "/api/mock/ble-event")) {
                    return MockResponse().setResponseCode(503)
                }
                // Outside --mock the daemon refuses its mock endpoints, the WEIGHT OFF fallback included.
                if (path == "/api/mock/ble-event") return MockResponse().setResponseCode(403)
                val answer = MockResponse().setResponseCode(200).setBody("{}")
                if (path == "/api/motor/disable") answer.setHeadersDelay(disableTakesMs.get(), TimeUnit.MILLISECONDS)
                return answer
            }
        }
        daemon.start()
        // The daemon's telemetry loop: ~30 Hz while streaming is set, on the socket the kiosk has open.
        scope.launch {
            while (true) {
                val on = streaming.get()
                if (on != null) daemonSocket.get()?.send(frameJson(on, motorState.get()))
                delay(33)
            }
        }
        val prefs = SwonalPreferences(context)
        val repo = SwonalRepository(
            prefs = prefs,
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
        val messages = Collections.synchronizedList(mutableListOf<String>())
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            repo.effectsFlow.collect { if (it is KioskEffect.ShowMessage) messages += it.message }
        }
        try {
            runBlocking {
                repo.localEngine.initialize(seedJson, includeDemoUsersAndRoutines = false)
                repo.refreshAppState()
                // The repository's own watchers too: local frames reach the screen as in the app.
                repo.start()
                // Generous: a loaded CI runner has taken over 5 s to open the mock daemon's socket.
                withTimeout(15_000) { while (!repo.uiStateFlow.value.hardwareConnected) delay(20) }
                // The mock daemon's end too: it can open later than the kiosk's, and closing or streaming before then does nothing.
                withTimeout(15_000) { while (daemonSocket.get() == null) delay(20) }
                Harness(repo, prefs, messages, wsCommands, paths, streaming, gone, disableUnacknowledged, daemonSocket, motorState, disableTakesMs).body()
            }
        } finally {
            streaming.set(null)
            repo.localDaemon.stop()
            runBlocking { withTimeout(5_000) { while (openSockets.get() > 0) delay(20) } }
            scope.cancel()
            runCatching { daemon.shutdown() }
            tempDir.deleteRecursively()
        }
    }

    /** Runs [action] and returns the kiosk messages it shows (they arrive on another thread). */
    private suspend fun Harness.messagesFrom(expected: Int, action: () -> Unit): List<String> {
        messages.clear()
        action()
        withTimeout(5_000) { while (messages.size < expected) delay(10) }
        delay(300) // room for a further (unexpected) message to show up
        return messages.toList()
    }

    private suspend fun Harness.awaitUnreachable(expected: Boolean) {
        // Past the 2.5 s window, plus the 250 ms check that feeds the screen.
        withTimeout(6_000) {
            while (repo.isMotorSoftwareUnreachable() != expected || repo.motorUnreachableFlow.value != expected) delay(20)
        }
    }

    /** Daemon streams [weightOn] frames until the screen shows a fresh one. */
    private suspend fun Harness.streamFrames(weightOn: Boolean) {
        streaming.set(weightOn)
        // Fresh too: the screen reads "off" before any frame, and a daemon is only expected once one came.
        withTimeout(5_000) {
            while (repo.telemetryFlow.value.weightEnabled != weightOn || !repo.localDaemon.isLastTelemetryFresh(500L)) delay(20)
        }
        awaitUnreachable(false)
    }

    /** Bench (handles) -> Front Squat (bar), one set each. */
    private fun Harness.mixedRoutine(): WorkoutTemplate {
        val ui = repo.uiStateFlow.value
        val items = listOf("Bench Press", "Front Squat").map { name ->
            WorkoutBlockItem(exerciseId = ui.exercises.first { it.name == name }.id, sets = 1, targetReps = 10, targetWeightLb = 30.0)
        }
        return WorkoutTemplate(
            id = "",
            userId = ui.users.first { it.name == "Alex" }.id,
            name = "Mixed",
            blocks = items.map { WorkoutBlock(blockType = "STRAIGHT_SET", restSeconds = 60, items = listOf(it)) }
        )
    }

    /** Runs [body] while the server relays live weight-off frames at ~10 Hz (from whichever tablet). */
    private suspend fun Harness.whileServerRelays(body: suspend () -> Unit) = coroutineScope {
        val relay = launch {
            while (isActive) {
                repo.handleServerMessageForTest(WsInboundMessage.Telemetry(TelemetryFrame(weightEnabled = false)))
                delay(100)
            }
        }
        try {
            body()
        } finally {
            relay.cancel()
        }
    }

    /** [mixedRoutine], started with the weight off. */
    private suspend fun Harness.startRoutine() {
        repo.startWorkoutTemplate(mixedRoutine())
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.sessionState.activeSessionId == null || repo.uiStateFlow.value.routineSteps.size != 2) delay(20)
        }
        assertEquals(0, repo.uiStateFlow.value.currentStepIdx)
    }

    @Test
    fun `a socket that only answers pings reads as not answering once the startup grace is over`() = withRepo {
        // The last boot handed the motor to the daemon, so one is expected here though no frame came yet.
        prefs.recordBootMotorOutcome(MotorBootOutcome.TAKEN_OVER, DaemonPresence.INSTALLED)
        // No frame yet, inside the startup grace (the daemon may still be coming up): nothing said.
        repo.motorUnansweredStartupGraceMs = 60_000L
        assertFalse(repo.isMotorSoftwareUnreachable())
        // Its pong replies keep the socket open well past the kiosk's 2.5 s stall watchdog.
        delay(3_000)
        assertTrue(repo.localDaemon.connected.value)
        assertFalse(repo.isMotorSoftwareUnreachable())

        // Grace over, still no frame: the motor software isn't answering, though the socket is open.
        repo.motorUnansweredStartupGraceMs = 0L
        awaitUnreachable(true)
        assertTrue(repo.localDaemon.connected.value)

        // WEIGHT OFF still goes out on both routes, and says it may not have worked.
        clearCommands()
        val disablesBefore = disableRequests()
        assertEquals(listOf(WEIGHT_OFF_UNANSWERED), messagesFrom(1) { repo.disableWeight(reportIfUnanswered = true) })
        assertTrue("disable_weight" in commandTypes())
        assertTrue(disableRequests() > disablesBefore)
        // An internal disengage (a step change, sleep) says nothing of its own.
        assertEquals(emptyList<String>(), messagesFrom(0) { repo.disableWeight() })

        // Frames again: answering.
        streamFrames(weightOn = false)
        assertEquals(emptyList<String>(), messagesFrom(0) { repo.disableWeight(reportIfUnanswered = true) })
    }

    @Test
    fun `frames stopping mid-load turn Next, Log Set and WEIGHT OFF messages into motor-unreachable ones`() = withRepo {
        repo.motorUnansweredStartupGraceMs = 0L
        streamFrames(weightOn = false)
        startRoutine()
        streamFrames(weightOn = true)

        // The daemon's telemetry stops; its socket stays open on pongs and the screen keeps the
        // last frame, weight on.
        streaming.set(null)
        awaitUnreachable(true)
        assertTrue(repo.localDaemon.connected.value)
        assertTrue(repo.telemetryFlow.value.weightEnabled)

        // A dial tap is WEIGHT OFF and says it may not have worked.
        clearCommands()
        assertEquals(listOf(WEIGHT_OFF_UNANSWERED), messagesFrom(1) { repo.toggleWeight() })
        assertTrue("disable_weight" in commandTypes())
        assertFalse("enable_weight" in commandTypes())

        // Next is still refused (the last frame read the weight on), but not with "turn the weight off".
        assertEquals(listOf(MOTOR_UNREACHABLE_NOT_CHANGED), messagesFrom(1) { repo.stepRoutine(1) })
        assertEquals(0, repo.uiStateFlow.value.currentStepIdx)
        // Log Set logs and holds the step, saying the motor can't be reached; so does a second tap.
        assertEquals(listOf(SET_LOGGED_MOTOR_UNREACHABLE), messagesFrom(1) { repo.logCompletedSet(10) })
        assertEquals(0, repo.uiStateFlow.value.currentStepIdx)
        assertEquals(listOf(SET_LOGGED_MOTOR_UNREACHABLE), messagesFrom(1) { repo.logCompletedSet(10) })

        // Frames are back and still read the weight on: the usual "turn it off" messages.
        streamFrames(weightOn = true)
        assertEquals(listOf(WEIGHT_ON_NOT_CHANGED), messagesFrom(1) { repo.stepRoutine(1) })
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })
        assertEquals(0, repo.uiStateFlow.value.currentStepIdx)
        // And WEIGHT OFF says nothing more.
        assertEquals(emptyList<String>(), messagesFrom(0) { repo.toggleWeight() })
    }

    @Test
    fun `a dial tap on a stale off frame says WEIGHT OFF may not have worked`() = withRepo {
        repo.motorUnansweredStartupGraceMs = 0L
        streamFrames(weightOn = false)
        streaming.set(null)
        awaitUnreachable(true)
        assertFalse(repo.telemetryFlow.value.weightEnabled)

        clearCommands()
        assertEquals(listOf(WEIGHT_OFF_UNANSWERED), messagesFrom(1) { repo.toggleWeight() })
        assertTrue("disable_weight" in commandTypes())
        assertFalse("enable_weight" in commandTypes())
    }

    @Test
    fun `WEIGHT OFF that no route took says so before the motor reads as not answering`() = withRepo {
        // Held inside the startup grace, so the check can't hold yet: only "no route took it" can say so.
        repo.motorUnansweredStartupGraceMs = 60_000L
        streamFrames(weightOn = true)
        // The daemon exits: its socket closes and nothing answers on the port.
        gone.set(true)
        streaming.set(null)
        closeSocket()
        withTimeout(5_000) { while (repo.localDaemon.connected.value) delay(20) }
        // Not yet "not answering" (the startup grace holds)...
        assertFalse(repo.isMotorSoftwareUnreachable())
        // ...but WEIGHT OFF reached nothing, so it says it may not have worked.
        assertEquals(listOf(WEIGHT_OFF_UNANSWERED), messagesFrom(1) { repo.disableWeight(reportIfUnanswered = true) })

        // Once the grace is lifted and the 2.5 s window has run out, the banner shows.
        repo.motorUnansweredStartupGraceMs = 0L
        awaitUnreachable(true)
    }

    @Test
    fun `no banner or message when no motor software is expected`() = withRepo {
        // No frame this run, and the last boot left the motor to stock Tonal ("Take over motor on
        // boot" off), though the daemon is installed: nobody expects it to answer, so nothing is said.
        prefs.recordBootMotorOutcome(MotorBootOutcome.RETURNED_TO_STOCK, DaemonPresence.INSTALLED)
        repo.motorUnansweredStartupGraceMs = 0L
        delay(3_500) // past the 2.5 s window and a few 250 ms checks
        assertFalse(repo.isMotorSoftwareUnreachable())
        assertFalse(repo.motorUnreachableFlow.value)
        // The daemon's HTTP disengage answered, so WEIGHT OFF says nothing either.
        assertEquals(emptyList<String>(), messagesFrom(0) { repo.disableWeight(reportIfUnanswered = true) })
    }

    @Test
    fun `a Companion engage while the motor isn't answering is refused and sends nothing`() = withRepo {
        repo.motorUnansweredStartupGraceMs = 0L
        streamFrames(weightOn = true)
        streaming.set(null)
        awaitUnreachable(true)

        clearCommands()
        val disablesBefore = disableRequests()
        // It asked for weight: refused, and not turned into WEIGHT OFF under someone who may be lifting.
        assertEquals(listOf(ENGAGE_REFUSED_MOTOR_UNANSWERED), messagesFrom(1) { repo.setWeightEnabled(true) })
        assertFalse("enable_weight" in commandTypes())
        assertFalse("disable_weight" in commandTypes())
        assertEquals(disablesBefore, disableRequests())
    }

    @Test
    fun `a Companion engage whose frames go stale after its check is never taken as a WEIGHT OFF press`() = withRepo {
        repo.motorUnansweredStartupGraceMs = 0L
        streamFrames(weightOn = false)
        streaming.set(null)
        repo.markUiHeartbeat(isForeground = true)
        assertFalse(repo.isMotorSoftwareUnreachable())
        // The last frame ages past the 2.5 s window between the engage's check and the engage itself.
        repo.afterEngageUnreachableCheckForTest = { Thread.sleep(2_900L) }
        clearCommands()
        val shown = try {
            messagesFrom(1) { repo.setWeightEnabled(true) }
        } finally {
            repo.afterEngageUnreachableCheckForTest = null
        }
        assertTrue(repo.isMotorSoftwareUnreachable())
        // Not a WEIGHT OFF press (whose message this would be): the usual engage checks keep the
        // weight off on stale telemetry, as they did before, and nothing engages.
        assertFalse(WEIGHT_OFF_UNANSWERED in shown, "$shown")
        assertTrue(shown.single().startsWith("Waiting for the motor's status"), "$shown")
        assertFalse("enable_weight" in commandTypes())
    }

    @Test
    fun `a disengage the socket took but the daemon never acknowledged is not confirmed`() = withRepo {
        streamFrames(weightOn = true)
        disableUnacknowledged.set(true)
        clearCommands()
        // What the "Switch to Stock" buttons gate on: the weight still reads on, so not safe.
        assertFalse(repo.disableWeightAndAwait())
        assertTrue("disable_weight" in commandTypes())
        assertEquals(listOf(WEIGHT_OFF_UNANSWERED), messagesFrom(1) { repo.disableWeight(reportIfUnanswered = true) })

        disableUnacknowledged.set(false)
        assertTrue(repo.disableWeightAndAwait())
    }

    @Test
    fun `WEIGHT OFF that reached no motor says so without blaming a daemon none was expected`() = withRepo {
        // No boot record and no frame this run (stock Tonal, or a kiosk without the daemon), and
        // nothing answers on the daemon's port.
        repo.motorUnansweredStartupGraceMs = 0L
        gone.set(true)
        closeSocket()
        withTimeout(5_000) { while (repo.localDaemon.connected.value) delay(20) }
        assertFalse(repo.isMotorSoftwareUnreachable())
        assertEquals(listOf(WEIGHT_OFF_NO_MOTOR_LINK), messagesFrom(1) { repo.disableWeight(reportIfUnanswered = true) })
    }

    @Test
    fun `a workout start after the daemon exited under load says the motor can't be reached`() = withRepo {
        repo.motorUnansweredStartupGraceMs = 0L
        streamFrames(weightOn = true)
        // The daemon exits with the weight on: the screen keeps that last frame.
        gone.set(true)
        streaming.set(null)
        closeSocket()
        withTimeout(5_000) { while (repo.localDaemon.connected.value) delay(20) }
        // Past the motor link's own grace too: no link is expected any more.
        repo.motorLinkGraceMs = 0L
        awaitUnreachable(true)
        assertTrue(repo.telemetryFlow.value.weightEnabled)

        // Refused (the last frame read the weight on), with neither "turn the weight off" nor an
        // attachment change that no workout start asked for.
        assertEquals(listOf(MOTOR_UNREACHABLE_NOT_CHANGED), messagesFrom(1) { repo.startWorkoutTemplate(mixedRoutine()) })
        assertEquals(null, repo.uiStateFlow.value.sessionState.activeSessionId)
        assertTrue(repo.uiStateFlow.value.routineSteps.isEmpty())
    }

    @Test
    fun `relayed server frames don't hide a local daemon that stopped answering`() = withRepo {
        repo.motorUnansweredStartupGraceMs = 0L
        streamFrames(weightOn = false)
        // This Tonal's daemon stops streaming while the server keeps relaying frames, which may be
        // another synced tablet's: they say nothing about this motor.
        streaming.set(null)
        whileServerRelays {
            awaitUnreachable(true)
            assertEquals(listOf(WEIGHT_OFF_UNANSWERED), messagesFrom(1) { repo.toggleWeight() })
        }
    }

    @Test
    fun `with no local daemon expected the server's frames say whether the motor answers`() = withRepo {
        // No boot record and no local frame: the kiosk reaches a motor only through the server.
        repo.motorUnansweredStartupGraceMs = 0L
        whileServerRelays {
            delay(3_500) // past the 2.5 s window and a few 250 ms checks
            assertFalse(repo.isMotorSoftwareUnreachable())
            assertFalse(repo.motorUnreachableFlow.value)
        }
        // The server's frames stop: now it isn't answering.
        awaitUnreachable(true)
    }

    @Test
    fun `while the motor is in deep sleep an engage is refused and sends nothing that would wake it`() = withRepo {
        repo.motorUnansweredStartupGraceMs = 0L
        repo.markUiHeartbeat(true)
        streamFrames(weightOn = false)
        assertTrue(repo.isWeightConfirmedOff())
        motorState.set("SLEEPING")
        withTimeout(5_000) { while (!repo.isMotorAsleep()) delay(10) }
        clearCommands()
        val disablesBefore = disableRequests()

        // The dial, and a Companion with the kiosk's screen off.
        assertEquals(listOf(MOTOR_ASLEEP_MESSAGE), messagesFrom(1) { repo.toggleWeight() })
        repo.markUiHeartbeat(false)
        assertEquals(listOf(MOTOR_ASLEEP_MESSAGE), messagesFrom(1) { repo.setWeightEnabled(true) })
        assertFalse(commandTypes().any { it in setOf("enable_weight", "toggle_weight", "disable_weight") })
        assertEquals(disablesBefore, disableRequests())

        // Nobody reads the board, so its frames confirm nothing.
        assertFalse(repo.isWeightConfirmedOff())
        assertFalse(repo.awaitFreshWeightOff(timeoutMs = 300L))
        assertFalse(repo.isMotorSoftwareUnreachable())

        // WEIGHT OFF still goes out (the daemon wakes the motor for it).
        repo.disableWeight()
        withTimeout(5_000) { while (disableRequests() == disablesBefore) delay(10) }

        motorState.set("IDLE_WEIGHT_OFF")
        withTimeout(5_000) { while (repo.isMotorAsleep()) delay(10) }
        assertTrue(repo.awaitFreshWeightOff())
    }

    @Test
    fun `a wake isn't confirmed by off readings from before the board link was lost`() = withRepo {
        streamFrames(weightOn = false)
        withTimeout(5_000) { while (!repo.isWeightConfirmedOff()) delay(10) }
        streaming.set(null)
        delay(200)
        val off = """{"type":"telemetry","weight_enabled":false,"target_weight_lb":5.0,"applied_resistance_lb":0.0}"""
        val lost = off.dropLast(1) + ""","link_lost":true}"""
        // Undispatched: it has counted the frames so far before any of these is sent.
        val scope = CoroutineScope(Dispatchers.Default)
        val confirmed = scope.async(start = CoroutineStart.UNDISPATCHED) { repo.awaitFreshWeightOff(timeoutMs = 1_000L) }
        listOf(off, off, lost, off).forEach { sendFromDaemon(it) }
        assertFalse(confirmed.await())
        val again = scope.async(start = CoroutineStart.UNDISPATCHED) { repo.awaitFreshWeightOff(timeoutMs = 2_000L) }
        repeat(3) { sendFromDaemon(off) }
        assertTrue(again.await())
    }

    @Test
    fun `a WEIGHT OFF that wakes a sleeping motor is acknowledged when the daemon answers`() = withRepo {
        streamFrames(weightOn = false)
        motorState.set("SLEEPING")
        withTimeout(5_000) { while (!repo.isMotorAsleep()) delay(10) }
        disableTakesMs.set(2_000L) // longer than a WEIGHT OFF waits for an awake motor
        assertTrue(repo.localDaemon.disableWeightAcknowledged())

        // Awake, the short wait stands: a hung daemon is reported at once.
        motorState.set("IDLE_WEIGHT_OFF")
        withTimeout(5_000) { while (repo.isMotorAsleep()) delay(10) }
        assertFalse(repo.localDaemon.disableWeightAcknowledged())
    }

    @Test
    fun `a lost link is a real one once the daemon is on the board again, screen still off`() = withRepo {
        val lost = """{"type":"safety_event","reason":"MOTOR_LINK_LOST"}"""
        streamFrames(weightOn = false)
        motorState.set("SLEEPING")
        withTimeout(5_000) { while (!repo.isMotorAsleep()) delay(10) }
        // Woken by the daemon on its own: the kiosk is stopped and still counts the motor as asleep.
        repo.setMotorAsleep(true, linkLossPlanned = true)
        motorState.set("IDLE_WEIGHT_OFF")
        delay(300)
        sendFromDaemon(lost)
        withTimeout(5_000) { while (repo.uiStateFlow.value.safetyEvent?.reason != "MOTOR_LINK_LOST") delay(10) }
    }

    @Test
    fun `a wake the daemon starts itself counts its lost link from the start`() = withRepo {
        streamFrames(weightOn = false)
        motorState.set("SLEEPING")
        withTimeout(5_000) { while (!repo.isMotorAsleep()) delay(10) }
        repo.setMotorAsleep(true, linkLossPlanned = true)
        sendFromDaemon("""{"type":"motor_sleep","status":"waking"}""")
        sendFromDaemon("""{"type":"safety_event","reason":"MOTOR_LINK_LOST"}""")
        withTimeout(5_000) { while (repo.uiStateFlow.value.safetyEvent?.reason != "MOTOR_LINK_LOST") delay(10) }
    }

    @Test
    fun `a wake the daemon starts before the kiosk counts the motor as asleep keeps its lost link real`() = withRepo {
        val lost = """{"type":"safety_event","reason":"MOTOR_LINK_LOST"}"""
        streamFrames(weightOn = false)
        motorState.set("SLEEPING")
        withTimeout(5_000) { while (!repo.isMotorAsleep()) delay(10) }
        repo.setMotorAsleep(true, linkLossPlanned = false) // going to sleep, the screen not off yet
        sendFromDaemon("""{"type":"motor_sleep","status":"waking"}""")
        delay(300)
        repo.setMotorAsleep(true, linkLossPlanned = true)
        sendFromDaemon(lost)
        withTimeout(5_000) { while (repo.uiStateFlow.value.safetyEvent?.reason != "MOTOR_LINK_LOST") delay(10) }

        // The next sleep starts afresh.
        repo.acknowledgeSafetyEvent()
        repo.setMotorAsleep(false, linkLossPlanned = false)
        repo.setMotorAsleep(true, linkLossPlanned = false)
        repo.setMotorAsleep(true, linkLossPlanned = true)
        sendFromDaemon(lost)
        delay(500)
        assertEquals(null, repo.uiStateFlow.value.safetyEvent)
    }

    @Test
    fun `a lost motor link raises no cutout while this kiosk has the motor asleep, and does otherwise`() = withRepo {
        val lost = """{"type":"safety_event","reason":"MOTOR_LINK_LOST"}"""
        streamFrames(weightOn = false)
        motorState.set("SLEEPING")
        withTimeout(5_000) { while (!repo.isMotorAsleep()) delay(10) }
        repo.setMotorAsleep(true, linkLossPlanned = true)
        sendFromDaemon(lost)
        delay(500)
        assertEquals(null, repo.uiStateFlow.value.safetyEvent)
        // Going to sleep or waking: a real loss.
        repo.setMotorAsleep(true, linkLossPlanned = false)
        sendFromDaemon(lost)
        withTimeout(5_000) { while (repo.uiStateFlow.value.safetyEvent?.reason != "MOTOR_LINK_LOST") delay(10) }
    }

    @Test
    fun `a lost motor link relayed by the server raises no cutout during planned sleep, anything else does`() = withRepo {
        fun relay(reason: String) =
            repo.handleServerMessageForTest(WsInboundMessage.Safety(SafetyEvent(reason = reason)))
        streamFrames(weightOn = false)
        // First, or a frame of the awake motor ends the planned loss.
        motorState.set("SLEEPING")
        withTimeout(5_000) { while (!repo.isMotorAsleep()) delay(10) }
        repo.setMotorAsleep(true, linkLossPlanned = true)
        relay("MOTOR_LINK_LOST")
        assertEquals(null, repo.uiStateFlow.value.safetyEvent)
        // Only that reason is skipped.
        relay("UNCOMMANDED_HARDWARE_ENGAGE")
        assertEquals("UNCOMMANDED_HARDWARE_ENGAGE", repo.uiStateFlow.value.safetyEvent?.reason)
        // Going to sleep or waking: a real loss.
        repo.setMotorAsleep(true, linkLossPlanned = false)
        relay("MOTOR_LINK_LOST")
        assertEquals("MOTOR_LINK_LOST", repo.uiStateFlow.value.safetyEvent?.reason)
    }
}
