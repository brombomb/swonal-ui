package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import androidx.sqlite.execSQL
import com.swonal.kiosk.engine.LocalWorkoutEngine
import com.swonal.kiosk.model.QueuedWorkoutPayload
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.model.WsInboundMessage
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.PlaintextTestCipher
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * The "No reps counted" prompt (upstream issue #16) as SwonalRepository drives it: with nothing counted,
 * "Complete & Log Set" releases the weight and asks; a confirmed count is logged only for the set that
 * opened the prompt.
 *
 * The mock daemon answers the fail-safe HTTP routes and, for tests that need telemetry, the local
 * WebSocket: it sends [wsFrames] to each socket it accepts.
 */
class RepCountPromptRepositoryTest {

    init {
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val disableCalls = AtomicInteger(0)
    private val effects = CopyOnWriteArrayList<KioskEffect>()
    private val loggedReps = CopyOnWriteArrayList<Int>()
    /** Set once a test's failing-write trigger is installed ([assertInjectedWriteFailure]). */
    private val completionTriggerInstalled = AtomicBoolean(false)
    private val loggedSetLogs = CopyOnWriteArrayList<kotlinx.serialization.json.JsonObject>()
    private lateinit var mockDaemon: NanoWSD
    private lateinit var localDaemon: LocalDaemonFailSafeClient
    private lateinit var repo: SwonalRepository

    /** Telemetry frames the mock daemon sends to each WebSocket it accepts. */
    @Volatile private var wsFrames: List<String> = emptyList()
    /**
     * Held while the mock daemon reads [wsFrames] and sends from it, and while [motorFrame] replaces
     * and sends it: a ping answered with the frame before can't be sent after the new one. Tests
     * that set [wsFrames] directly do so before the daemon's socket opens; one that replaces it
     * mid-test goes through [motorFrame].
     */
    private val wsFramesLock = Any()
    /** Close each WebSocket right after [wsFrames], and refuse later ones (local daemon socket lost). */
    @Volatile private var dropWsAfterFrames = false
    private val wsOpens = AtomicInteger(0)
    /** The mock daemon's open sockets, for frames a test sends mid-test. */
    private val daemonSockets = CopyOnWriteArrayList<NanoWSD.WebSocket>()
    /** HTTP status of the daemon's disable routes; not OK means the local release fails. */
    @Volatile private var disableStatus: NanoHTTPD.Response.Status = NanoHTTPD.Response.Status.OK
    @Volatile private var disableDelayMs = 0L
    /** Set when the prompt was already open while the daemon was still handling the release. */
    private val promptOpenBeforeRelease = AtomicBoolean(false)
    /** Runs once, on the mock daemon's thread, at the next `/api/motor/disable` before it answers ([offFrameOnRelease]). */
    private val beforeDisableAnswered = AtomicReference<(() -> Unit)?>(null)

    @BeforeEach
    fun setUp() {
        mockDaemon = object : NanoWSD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                val upgrade = session.headers["upgrade"]?.equals("websocket", ignoreCase = true) == true
                if (upgrade && dropWsAfterFrames && wsOpens.get() > 0) {
                    return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "gone")
                }
                return super.serve(session)
            }

            override fun serveHttp(session: IHTTPSession): Response {
                if (session.uri == "/api/motor/disable" || session.uri == "/api/mock/ble-event") {
                    if (session.uri == "/api/motor/disable") disableCalls.incrementAndGet()
                    if (disableDelayMs > 0) Thread.sleep(disableDelayMs)
                    if (session.uri == "/api/motor/disable") beforeDisableAnswered.getAndSet(null)?.invoke()
                    if (effects.any { it is KioskEffect.ConfirmReps }) promptOpenBeforeRelease.set(true)
                    return newFixedLengthResponse(disableStatus, "application/json", """{"ok":true}""")
                }
                return newFixedLengthResponse(Response.Status.OK, "application/json", """{"ok":true}""")
            }

            override fun openWebSocket(handshake: IHTTPSession): WebSocket = object : WebSocket(handshake) {
                override fun onOpen() {
                    wsOpens.incrementAndGet()
                    daemonSockets += this
                    synchronized(wsFramesLock) { wsFrames.forEach { send(it) } }
                    if (dropWsAfterFrames) close(WebSocketFrame.CloseCode.GoingAway, "gone", false)
                }
                override fun onClose(code: WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) = Unit
                override fun onMessage(message: WebSocketFrame?) {
                    // Answer the client's keepalive ping with the latest frame, as the daemon's
                    // telemetry stream would, so the socket is not dropped as stalled.
                    if (message?.textPayload?.contains("\"ping\"") == true && !dropWsAfterFrames) {
                        synchronized(wsFramesLock) { wsFrames.lastOrNull()?.let { send(it) } }
                    }
                }
                override fun onPong(pong: WebSocketFrame?) = Unit
                override fun onException(exception: IOException?) = Unit
            }
        }
        mockDaemon.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        localDaemon = newLocalDaemon(scope)
        repo = newRepo(scope, localDaemon)
        val ui = repo.uiStateFlow.value
        assertEquals("u-alex", ui.activeUser?.id)
        assertTrue(ui.activeExercise != null)
    }

    private fun newLocalDaemon(repoScope: CoroutineScope) = LocalDaemonFailSafeClient(
        daemonBaseUrlProvider = { "http://127.0.0.1:${mockDaemon.listeningPort}" },
        scope = repoScope,
        uiAliveCheck = { true }
    )

    /** The local daemon socket is up and its telemetry shows the weight off (what the prompt needs). */
    private fun connectWeightOff(daemon: LocalDaemonFailSafeClient = localDaemon) {
        wsFrames = listOf(telemetry(repCount = 0, weightEnabled = false))
        daemon.start()
        awaitTrue("weight-off telemetry") { daemon.connected.value && daemon.lastLocalTelemetry.value != null }
    }

    /**
     * A repository on [repoScope]; its effects and logged sets are collected on [scope]. With
     * [serverUrl], it is in server sync with that server.
     */
    private fun newRepo(repoScope: CoroutineScope, daemon: LocalDaemonFailSafeClient, serverUrl: String? = null): SwonalRepository {
        val tempDir = Files.createTempDirectory("swonal-rep-prompt-test-").toFile()
        val prefs = SwonalPreferences(testContext(tempDir))
        prefs.localDaemonUrl = "http://127.0.0.1:${mockDaemon.listeningPort}"
        if (serverUrl != null) {
            prefs.syncMode = SyncMode.SERVER_SYNC
            prefs.syncServerUrl = serverUrl
        }
        val r = SwonalRepository(
            prefs = prefs,
            scope = repoScope,
            apiClientOverride = serverUrl?.let { url -> SwonalApiClient(baseUrlProvider = { url }) },
            localDaemonOverride = daemon,
            localDbPath = ":memory:",
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )
        runBlocking {
            r.localEngine.initialize(SEED, includeDemoUsersAndRoutines = false)
            r.refreshAppState()
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { r.effectsFlow.collect { effects += it } }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            r.wsBroadcastFlow.collect { text ->
                val obj = SwonalJson.parseToJsonElement(text).jsonObject
                if (obj["type"]?.jsonPrimitive?.content == "set_logged") {
                    loggedSetLogs += obj["setLog"]!!.jsonObject
                    loggedReps += obj["setLog"]!!.jsonObject["repsCompleted"]!!.jsonPrimitive.int
                }
            }
        }
        return r
    }

    @AfterEach
    fun tearDown() {
        localDaemon.stop()
        scope.cancel()
        mockDaemon.stop()
    }

    @Test
    fun `nothing counted - releases the weight, asks, and logs nothing`() {
        connectWeightOff()
        disableDelayMs = 300L // a slow release: the prompt must still wait for it
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        // The prompt is modal and covers WEIGHT OFF, so resistance is released before it opens.
        assertTrue(disableCalls.get() >= 1, "disable_weight sent to the daemon")
        assertFalse(promptOpenBeforeRelease.get(), "prompt opened before the daemon released the weight")
        Thread.sleep(200)
        assertTrue(loggedReps.isEmpty())
    }

    @Test
    fun `no telemetry yet - no prompt, the default frame is not a confirmed release`() {
        // The daemon answers the disable request, but no telemetry has arrived from it or the server:
        // the repository's initial frame reads "weight off" only because it is the default.
        repo.logCompletedSet()
        awaitTrue("message about the missing telemetry") {
            effects.any { it is KioskEffect.ShowMessage && it.message.contains("no motor telemetry") }
        }
        // Not "Tap WEIGHT OFF": with the weight reading off, that toggle would try to engage it.
        assertTrue(effects.none { it is KioskEffect.ShowMessage && it.message.contains("Tap WEIGHT OFF") })
        assertTrue(disableCalls.get() >= 1, "release attempted")
        assertTrue(effects.none { it is KioskEffect.ConfirmReps }, "prompt opened without weight-off telemetry")
        assertTrue(loggedReps.isEmpty())
    }

    @Test
    fun `server telemetry alone confirms the release`() {
        // The local daemon socket is down; the server's link is up and relays weight-off frames.
        FakeServer().use { server ->
            val daemon = deadLocalDaemon()
            try {
                val r = newRepo(scope, daemon, server.baseUrl)
                r.start()
                awaitLiveServerTelemetry(r, server)
                assertFalse(daemon.connected.value, "the local daemon socket must be down")
                r.logCompletedSet()
                awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
                assertTrue(effects.none { it is KioskEffect.ShowMessage && it.message.contains("no motor telemetry") })
            } finally {
                daemon.stop()
            }
        }
    }

    @Test
    fun `stale server telemetry does not`() {
        FakeServer().use { server ->
            val daemon = deadLocalDaemon()
            try {
                val r = newRepo(scope, daemon, server.baseUrl)
                // A foreground kiosk keeps sending pings even when the daemon's telemetry stalls.
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    while (isActive) {
                        r.markUiHeartbeat(true)
                        delay(500L)
                    }
                }
                r.start()
                awaitLiveServerTelemetry(r, server)
                // The server stops relaying telemetry but keeps its link up (it answers pings).
                server.streamTelemetry.set(false)
                Thread.sleep(3_000L) // past TELEMETRY_LIVE_MS (2.5 s)
                assertTrue(r.uiStateFlow.value.wsConnected, "the server link dropped, so this tests nothing")
                assertTrue(r.uiStateFlow.value.daemonConnected)
                r.logCompletedSet()
                awaitTrue("message about the missing telemetry") {
                    effects.any { it is KioskEffect.ShowMessage && it.message.contains("no motor telemetry") }
                }
                assertTrue(effects.none { it is KioskEffect.ConfirmReps }, "prompt opened on stale server telemetry")
            } finally {
                daemon.stop()
            }
        }
    }

    @Test
    fun `a local frame reading the weight on closes the prompt while the server's frames are shown`() {
        // Both links up: the server relays weight-off frames, so they are the ones shown, and a local
        // frame is only seen by the local telemetry collector (handleTelemetryFrame skips it).
        FakeServer().use { server ->
            wsFrames = listOf(telemetry(repCount = 0, weightEnabled = false))
            val daemon = newLocalDaemon(scope)
            try {
                val r = newRepo(scope, daemon, server.baseUrl)
                r.start()
                awaitTrue("the local daemon socket up") {
                    daemon.connected.value && daemon.lastLocalTelemetry.value != null && daemonSockets.isNotEmpty()
                }
                awaitLiveServerTelemetry(r, server)
                r.logCompletedSet() // nothing counted: asks
                awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
                val promptId = effects.filterIsInstance<KioskEffect.ConfirmReps>().single().promptId
                assertTrue(effects.none { it is KioskEffect.DismissRepPrompt }, "the prompt closed before the weight came on")
                assertTrue(r.uiStateFlow.value.wsConnected && r.uiStateFlow.value.daemonConnected, "the server link is down")
                assertTrue(r.telemetryFlow.value.targetWeightLb >= 100.0, "the server's frames are not the ones shown")

                daemonSockets.forEach { runCatching { it.send(telemetry(repCount = 0, weightEnabled = true)) } }
                awaitTrue("the prompt closed") {
                    effects.any { it is KioskEffect.DismissRepPrompt && it.promptId == promptId }
                }
                // The server's frame is still the one shown: the collector closed the prompt.
                assertFalse(r.telemetryFlow.value.weightEnabled, "the local frame was shown")
                // Its count is no longer logged.
                r.confirmRepCount(8, promptId)
                awaitTrue("the confirm refused") {
                    effects.any { it is KioskEffect.ShowMessage && it.message.contains("Nothing was logged") }
                }
                assertTrue(loggedReps.isEmpty(), "$loggedReps")
            } finally {
                daemon.stop()
            }
        }
    }

    /**
     * Waits until [r]'s server link is up, says the daemon is connected, and has handled a full
     * telemetry frame from [server] since then.
     */
    private fun awaitLiveServerTelemetry(r: SwonalRepository, server: FakeServer) {
        awaitTrue("server frames on the kiosk") { r.uiStateFlow.value.wsConnected && r.telemetryFlow.value.targetWeightLb >= 100.0 }
        // The kiosk's refreshAppState() on connect can overwrite the daemon_status sent on open (it
        // reads daemonConnected before a suspending read and writes it back after), so say it again.
        // A daemon_status clears the telemetry stamp; frames sent after it stamp it again.
        val seq = server.announceDaemon()
        awaitTrue("daemon connected and a frame after it handled") {
            r.uiStateFlow.value.daemonConnected && r.telemetryFlow.value.targetWeightLb >= 100.0 + seq + 2
        }
    }

    /** A local daemon client pointed at a port nothing listens on: its socket never connects. */
    private fun deadLocalDaemon(): LocalDaemonFailSafeClient {
        val port = java.net.ServerSocket(0).use { it.localPort }
        return LocalDaemonFailSafeClient(daemonBaseUrlProvider = { "http://127.0.0.1:$port" }, scope = scope, uiAliveCheck = { true })
    }

    /**
     * A fake Swonal server. Its `/ws` link says the daemon is connected and answers the kiosk's pings
     * (so the link stays up), and while [streamTelemetry] is set it relays a weight-off telemetry
     * frame every 40 ms, as the real server does. Each frame's target weight is 100 + its sequence
     * number, so a test can tell which frames the kiosk has handled. Anything else gets 404.
     */
    private class FakeServer : AutoCloseable {
        val streamTelemetry = AtomicBoolean(true)
        private val seq = AtomicInteger(0)
        private val sockets = CopyOnWriteArrayList<okhttp3.WebSocket>()
        private val running = AtomicBoolean(true)
        private val server = okhttp3.mockwebserver.MockWebServer()
        /** Every message the kiosk sent on `/ws`, in order. */
        val received = CopyOnWriteArrayList<String>()
        /** Held while frames or a daemon_status are sent, so [announceDaemon] knows which frames came before it. */
        private val sendLock = Any()
        private val ticker = Thread {
            while (running.get()) {
                if (streamTelemetry.get()) {
                    synchronized(sendLock) {
                        val n = seq.incrementAndGet()
                        val frame = """{"type":"telemetry","weight_enabled":false,"rep_count":0,"target_weight_lb":${100 + n}}"""
                        sockets.forEach { it.send(frame) }
                    }
                }
                Thread.sleep(40)
            }
        }.apply { isDaemon = true }

        init {
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                    if (!request.getHeader("Upgrade").equals("websocket", ignoreCase = true) ||
                        request.path?.substringBefore('?') != "/ws"
                    ) {
                        return okhttp3.mockwebserver.MockResponse().setResponseCode(404)
                    }
                    return okhttp3.mockwebserver.MockResponse().withWebSocketUpgrade(object : okhttp3.WebSocketListener() {
                        override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) {
                            webSocket.send(DAEMON_CONNECTED)
                            sockets += webSocket
                        }
                        override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
                            received += text
                            if (text.contains("\"ping\"")) webSocket.send("""{"type":"pong"}""")
                        }
                        override fun onClosed(webSocket: okhttp3.WebSocket, code: Int, reason: String) { sockets -= webSocket }
                        override fun onFailure(webSocket: okhttp3.WebSocket, t: Throwable, response: okhttp3.Response?) { sockets -= webSocket }
                    })
                }
            }
            server.start()
            ticker.start()
        }

        val baseUrl: String get() = "http://127.0.0.1:${server.port}"

        /** Sends daemon_status (connected) again; returns the sequence number of the last frame before it. */
        fun announceDaemon(): Int = synchronized(sendLock) {
            sockets.forEach { it.send(DAEMON_CONNECTED) }
            seq.get()
        }

        override fun close() {
            running.set(false)
            ticker.join(2_000)
            sockets.forEach { runCatching { it.close(1000, "done") } }
            runCatching { server.shutdown() }
        }

        private companion object {
            const val DAEMON_CONNECTED = """{"type":"daemon_status","connected":true}"""
        }
    }

    @Test
    fun `release fails - no prompt, so WEIGHT OFF stays reachable`() {
        // The daemon reported the weight on, then its socket dropped and HTTP disable fails.
        wsFrames = listOf(telemetry(repCount = 0, weightEnabled = true))
        dropWsAfterFrames = true
        disableStatus = NanoHTTPD.Response.Status.INTERNAL_ERROR
        localDaemon.start()
        awaitTrue("weight reported on") { repo.isWeightCurrentlyEngaged() }
        awaitTrue("local socket dropped") { wsOpens.get() == 1 && !localDaemon.connected.value }

        repo.logCompletedSet()
        awaitTrue("message about the failed release") {
            effects.any { it is KioskEffect.ShowMessage && it.message.contains("Could not release the weight") }
        }
        assertTrue(disableCalls.get() >= 1, "release attempted")
        assertTrue(effects.none { it is KioskEffect.ConfirmReps }, "blocking prompt opened over WEIGHT OFF")
        assertTrue(loggedReps.isEmpty())
    }

    @Test
    fun `release accepted but telemetry still reports the weight on - no prompt`() {
        // The local socket stays open and takes the disable message, and HTTP disable answers OK,
        // but the daemon keeps reporting the weight on.
        wsFrames = listOf(telemetry(repCount = 0, weightEnabled = true))
        localDaemon.start()
        awaitTrue("weight reported on") { repo.isWeightCurrentlyEngaged() && localDaemon.connected.value }

        repo.logCompletedSet()
        awaitTrue("message about the failed release") {
            effects.any { it is KioskEffect.ShowMessage && it.message.contains("Could not release the weight") }
        }
        assertTrue(effects.none { it is KioskEffect.ConfirmReps }, "blocking prompt opened while the weight is on")
        assertTrue(loggedReps.isEmpty())
    }

    @Test
    fun `motor board link down - no prompt, though the weight reads off`() {
        // The daemon is up and reports the weight off, but its link to the motor board is down:
        // nothing it reports speaks for the motor.
        wsFrames = listOf("""{"type":"telemetry","weight_enabled":false,"rep_count":0,"link_lost":true}""")
        localDaemon.start()
        awaitTrue("board link reported down") {
            localDaemon.connected.value && localDaemon.lastLocalTelemetry.value?.linkLost == true
        }

        repo.logCompletedSet()
        awaitTrue("message that the weight can't be confirmed off") {
            effects.any { it is KioskEffect.ShowMessage && it.message == WEIGHT_STATE_UNKNOWN_NO_PROMPT }
        }
        assertTrue(disableCalls.get() >= 1, "release attempted")
        // The weight reads off here, so the message names what to check, not "once it reads off".
        assertTrue("motor connection" in WEIGHT_STATE_UNKNOWN_NO_PROMPT, WEIGHT_STATE_UNKNOWN_NO_PROMPT)
        assertTrue(effects.none { it is KioskEffect.ConfirmReps }, "blocking prompt opened over WEIGHT OFF")
        assertTrue(loggedReps.isEmpty())
    }

    @Test
    fun `only the server's cached frame and no local link - no prompt until a live frame`() {
        // The server replays its cached frame on connect: it reads off, but can predate a daemon restart.
        repo.handleServerMessageForTest(WsInboundMessage.Telemetry(TelemetryFrame(weightEnabled = false, snapshot = true)))
        assertFalse(localDaemon.connected.value)

        repo.logCompletedSet()
        awaitTrue("message that the weight can't be confirmed off") {
            effects.any { it is KioskEffect.ShowMessage && it.message == WEIGHT_STATE_UNKNOWN_NO_PROMPT }
        }
        assertTrue(effects.none { it is KioskEffect.ConfirmReps }, "blocking prompt opened on a cached frame")

        // A live frame shows it off (here from the local daemon, whose link comes up): the prompt opens.
        connectWeightOff()
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        assertTrue(loggedReps.isEmpty())
    }

    @Test
    fun `reps counted for one user are not logged for the next`() {
        wsFrames = listOf(telemetry(repCount = 3, weightEnabled = false))
        repo.start()
        awaitTrue("3 reps counted for Alex") { repo.setRepCountFlow.value == 3 }

        repo.switchUser("u-sam")
        awaitTrue("Sam active") { repo.uiStateFlow.value.activeUser?.id == "u-sam" }
        // Log at once: no telemetry frame has arrived since the switch, and the count must not wait for one.
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        assertEquals(0, repo.setRepCountFlow.value)
        Thread.sleep(200)
        assertTrue(loggedReps.isEmpty(), "Alex's reps were logged for Sam: $loggedReps")
    }

    @Test
    fun `confirmed count is logged for the set that opened the prompt`() {
        connectWeightOff()
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        repo.confirmRepCount(8)
        awaitTrue("set logged") { loggedReps.isNotEmpty() }
        assertEquals(listOf(8), loggedReps)
        // The kiosk's own log closes nothing: the prompt already closed itself on Log Set.
        assertTrue(effects.none { it is KioskEffect.DismissRepPrompt })
    }

    @Test
    fun `confirmed count is not logged after the exercise changed`() {
        connectWeightOff()
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        val ui = repo.uiStateFlow.value
        val other = ui.exercises.first { it.id != ui.activeExercise?.id }
        repo.selectFreeExercise(other) // e.g. from the companion while the prompt is open
        repo.confirmRepCount(8)
        awaitTrue("message saying nothing was logged") {
            effects.any { it is KioskEffect.ShowMessage && it.message.contains("Nothing was logged") }
        }
        Thread.sleep(200)
        assertTrue(loggedReps.isEmpty())
    }

    @Test
    fun `a replaced prompt's dialog may not stay open, close its successor, or log into its set`() {
        connectWeightOff()
        repo.logCompletedSet()
        awaitTrue("prompt A") { effects.any { it is KioskEffect.ConfirmReps } }
        val a = effects.filterIsInstance<KioskEffect.ConfirmReps>().single().promptId
        // A's set ends (e.g. a phone changes the exercise), then a queued second tap asks about the
        // new set before A's dialog was closed on screen.
        val ui = repo.uiStateFlow.value
        repo.selectFreeExercise(ui.exercises.first { it.id != ui.activeExercise?.id })
        awaitTrue("prompt A closed") { effects.any { it is KioskEffect.DismissRepPrompt } }
        repo.logCompletedSet()
        awaitTrue("prompt B") { effects.filterIsInstance<KioskEffect.ConfirmReps>().size == 2 }
        val b = effects.filterIsInstance<KioskEffect.ConfirmReps>().last().promptId
        assertNotEquals(a, b)

        // A's dialog closes itself; B's stays open, and A's self-close leaves B's prompt alone.
        assertFalse(repo.repPromptMayStayOpen(a), "the old dialog may stay open over the newer prompt")
        assertTrue(repo.repPromptMayStayOpen(b))
        repo.closeRepPrompt(a)
        assertTrue(repo.repPromptMayStayOpen(b), "the old dialog's self-close closed the newer prompt")

        // A count typed into A's dialog is not logged as B's set.
        repo.confirmRepCount(7, a)
        awaitTrue("message saying nothing was logged") {
            effects.any { it is KioskEffect.ShowMessage && it.message.contains("Nothing was logged") }
        }
        Thread.sleep(200)
        assertTrue(loggedReps.isEmpty(), "the old prompt's count was logged to the newer set: $loggedReps")

        // B's own count still is.
        repo.confirmRepCount(9, b)
        awaitTrue("set logged") { loggedReps.isNotEmpty() }
        assertEquals(listOf(9), loggedReps)
    }

    @Test
    fun `confirmed count is not logged after the workout ended`() {
        connectWeightOff()
        repo.logCompletedSet(5) // first set: creates the session
        awaitTrue("first set logged") { loggedReps == listOf(5) }
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId
        assertTrue(sessionId != null)

        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        // The companion finishes the workout while the prompt is open (EmbeddedApiRouter's complete route).
        runBlocking {
            repo.localEngine.completeSession(sessionId!!)
            repo.refreshAppState()
        }
        // The modal prompt is told to close (it covers WEIGHT OFF).
        awaitTrue("prompt dismissed") { effects.any { it is KioskEffect.DismissRepPrompt } }
        repo.confirmRepCount(8)
        awaitTrue("message saying nothing was logged") {
            effects.any { it is KioskEffect.ShowMessage && it.message.contains("Nothing was logged") }
        }
        Thread.sleep(200)
        assertEquals(listOf(5), loggedReps, "the entered reps went into a new session")
    }

    @Test
    fun `confirmed count is not logged after the companion logged the set`() {
        connectWeightOff()
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        // The companion logs this set through the kiosk's engine (EmbeddedApiRouter's sets route).
        runBlocking {
            val exerciseId = repo.uiStateFlow.value.activeExercise!!.id
            val session = repo.localEngine.createSession("u-alex", null)
            repo.localEngine.logSet(
                sessionId = session.id, userId = "u-alex", exerciseId = exerciseId,
                setNumber = 1, weightLb = 25.0, repsCompleted = 6
            )
            repo.refreshAppState()
        }
        awaitTrue("prompt dismissed") { effects.any { it is KioskEffect.DismissRepPrompt } }
        repo.confirmRepCount(8)
        awaitTrue("message saying nothing was logged") {
            effects.any { it is KioskEffect.ShowMessage && it.message.contains("Nothing was logged") }
        }
        Thread.sleep(200)
        assertTrue(loggedReps.isEmpty(), "the set was logged twice: $loggedReps")
    }

    /**
     * One motor frame, live: the mock daemon's socket (up, so the prompt has live telemetry) sends it
     * and from then on answers its keepalive pings with it, and the repository handles it at once.
     *
     * Returns only once the kiosk's local link has the frame. A ping answered with the frame before
     * is sent ahead of it on the same socket ([wsFramesLock]), so it has landed by then too and can't
     * land after the frame to read the weight as it was before (e.g. still on after the release).
     */
    private fun motorFrame(on: Boolean, reps: Int = 0, lb: Double, mode: String = "standard", pct: Int = 0) {
        val frame = """{"type":"telemetry","weight_enabled":$on,"rep_count":$reps,"target_weight_lb":$lb,""" +
            """"profile_mode":"$mode","modifier_pct":$pct}"""
        synchronized(wsFramesLock) {
            wsFrames = listOf(frame)
            daemonSockets.forEach { runCatching { it.send(frame) } }
        }
        if (!localDaemon.connected.value) localDaemon.start()
        awaitTrue("the daemon's frame on the kiosk's local link") {
            val last = localDaemon.lastLocalTelemetry.value
            localDaemon.connected.value && last != null && last.weightEnabled == on && last.repCount == reps &&
                last.targetWeightLb == lb && last.profileMode == mode && last.modifierPct == pct
        }
        repo.handleLocalTelemetryFrame(
            TelemetryFrame(weightEnabled = on, repCount = reps, targetWeightLb = lb, profileMode = mode, modifierPct = pct)
        )
    }

    /**
     * The daemon reports the weight off before it answers the kiosk's next release: [sendOffFrame]
     * (a [motorFrame] reading it off) runs on its thread first. The release only waits briefly for a
     * frame reading the weight off once the daemon has answered, so a frame sent after the answer
     * could miss it on a slow machine and leave the prompt refused.
     */
    private fun offFrameOnRelease(sendOffFrame: () -> Unit) {
        beforeDisableAnswered.set(sendOffFrame)
    }

    private fun savedPref(exerciseId: String): com.swonal.kiosk.model.ExercisePref? =
        runBlocking { repo.localEngine.getExercisePref("u-alex", exerciseId) }

    @Test
    fun `nothing counted mid-lift - the entered count is remembered with the weight that was in hand`() {
        val exerciseId = repo.uiStateFlow.value.activeExercise!!.id
        motorFrame(on = false, reps = 0, lb = 50.0)
        motorFrame(on = true, reps = 0, lb = 60.0)
        // The release for the prompt (0 counted, so the release itself remembers nothing)
        offFrameOnRelease { motorFrame(on = false, reps = 0, lb = 60.0) }
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        repo.confirmRepCount(7)
        awaitTrue("set logged") { loggedReps.isNotEmpty() }
        assertEquals(listOf(7), loggedReps)
        // Free Lift memory has the lift that was in hand, with the entered count
        awaitTrue("lift in hand remembered") { savedPref(exerciseId)?.lastReps == 7 }
        assertEquals(60.0, savedPref(exerciseId)?.weightLb)
    }

    @Test
    fun `the prompt records the lift when it opens - a weight loaded before the confirm is neither logged nor remembered`() {
        val exerciseId = repo.uiStateFlow.value.activeExercise!!.id
        motorFrame(on = false, reps = 0, lb = 50.0)
        motorFrame(on = true, reps = 0, lb = 60.0, mode = "chains", pct = 20)
        offFrameOnRelease { motorFrame(on = false, reps = 0, lb = 60.0, mode = "chains", pct = 20) }
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        // While the prompt is open, another load reaches the motor (e.g. a weight owed after the release)
        motorFrame(on = false, reps = 0, lb = 90.0)
        repo.confirmRepCount(7)
        awaitTrue("set logged") { loggedReps.isNotEmpty() }
        awaitTrue("lift in hand remembered") { savedPref(exerciseId)?.lastReps == 7 }
        val pref = savedPref(exerciseId)
        assertEquals(60.0, pref?.weightLb)
        assertEquals("chains", pref?.mode)
        assertEquals(20, pref?.modifierPct)
        // The set is logged at the same lift: history and memory agree
        val setLog = loggedSetLogs.single()
        assertEquals(60.0, setLog["weightLb"]!!.jsonPrimitive.double)
        assertEquals("chains", setLog["mode"]!!.jsonPrimitive.content)
        assertEquals(20, setLog["modifierPct"]!!.jsonPrimitive.int)
    }

    @Test
    fun `prompt cancelled, Complete Set again - the lift that was in hand is still remembered`() {
        val exerciseId = repo.uiStateFlow.value.activeExercise!!.id
        motorFrame(on = false, reps = 0, lb = 50.0)
        motorFrame(on = true, reps = 0, lb = 60.0)
        offFrameOnRelease { motorFrame(on = false, reps = 0, lb = 60.0) }
        repo.logCompletedSet()
        awaitTrue("first ConfirmReps") { effects.count { it is KioskEffect.ConfirmReps } == 1 }
        // Cancel (the dialog just closes), then tap Complete Set again with the weight off
        repo.logCompletedSet()
        awaitTrue("second ConfirmReps") { effects.count { it is KioskEffect.ConfirmReps } == 2 }
        repo.confirmRepCount(9)
        awaitTrue("set logged") { loggedReps.isNotEmpty() }
        awaitTrue("lift in hand remembered") { savedPref(exerciseId)?.lastReps == 9 }
        assertEquals(60.0, savedPref(exerciseId)?.weightLb)
    }

    @Test
    fun `a released lift's count taken back to 0, then entered after the dial moved - logged at the lift`() {
        motorFrame(on = false, reps = 0, lb = 50.0, mode = "chains", pct = 20)
        motorFrame(on = true, reps = 0, lb = 50.0, mode = "chains", pct = 20)
        motorFrame(on = true, reps = 8, lb = 50.0, mode = "chains", pct = 20)
        motorFrame(on = false, reps = 0, lb = 50.0, mode = "chains", pct = 20)
        // The count taken back by hand, and the dial turned for the next set: Log asks for the count
        repeat(8) { assertTrue(repo.adjustSetReps(-1)) }
        motorFrame(on = false, reps = 0, lb = 70.0)
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        repo.confirmRepCount(6)
        awaitTrue("set logged") { loggedSetLogs.isNotEmpty() }
        val setLog = loggedSetLogs.single()
        assertEquals(6, setLog["repsCompleted"]!!.jsonPrimitive.int)
        assertEquals(50.0, setLog["weightLb"]!!.jsonPrimitive.double)
        assertEquals("chains", setLog["mode"]!!.jsonPrimitive.content)
        assertEquals(20, setLog["modifierPct"]!!.jsonPrimitive.int)
        // Memory has the same lift, with the entered count
        runBlocking { withTimeout(5_000) { repo.awaitRememberedSavesForTest() } }
        val pref = savedPref(repo.uiStateFlow.value.activeExercise!!.id)
        assertEquals(50.0, pref?.weightLb)
        assertEquals("chains", pref?.mode)
        assertEquals(20, pref?.modifierPct)
        assertEquals(6, pref?.lastReps)
    }

    @Test
    fun `nothing counted with the weight off - the entered count is logged but nothing is remembered`() {
        val exerciseId = repo.uiStateFlow.value.activeExercise!!.id
        motorFrame(on = false, reps = 0, lb = 60.0)
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        repo.confirmRepCount(7)
        awaitTrue("set logged") { loggedReps.isNotEmpty() }
        // The log queues any save before it broadcasts set_logged: drained, nothing can still land
        runBlocking { withTimeout(5_000) { repo.awaitRememberedSavesForTest() } }
        // No lift was seen, so there is nothing to remember
        assertNull(savedPref(exerciseId))
    }

    @Test
    fun `a lift released with nothing counted, then a count entered with the weight off - nothing is remembered`() {
        val exerciseId = repo.uiStateFlow.value.activeExercise!!.id
        motorFrame(on = false, reps = 0, lb = 50.0)
        motorFrame(on = true, reps = 0, lb = 60.0)
        // Let go with no rep counted: the release remembers nothing
        motorFrame(on = false, reps = 0, lb = 60.0)
        // Later, Complete Set with the weight already off, and a count entered: logged, but the tap released
        // nothing in hand, so it is not remembered
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        repo.confirmRepCount(7)
        awaitTrue("set logged") { loggedReps.isNotEmpty() }
        assertEquals(listOf(7), loggedReps)
        runBlocking { withTimeout(5_000) { repo.awaitRememberedSavesForTest() } }
        assertNull(savedPref(exerciseId))
    }

    @Test
    fun `auto-logged reps are not logged for a step that changed before the log ran`() {
        // A single-threaded repository scope that the test can hold, so the step changes after the
        // disengage frame queued the auto-log and before it runs.
        val executor = Executors.newSingleThreadExecutor()
        val gatedScope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
        try {
            val r = newRepo(gatedScope, newLocalDaemon(gatedScope))
            r.startWorkoutTemplate(
                WorkoutTemplate(
                    id = "t-test", userId = "u-alex", name = "Test",
                    blocks = listOf(
                        WorkoutBlock(
                            items = listOf(
                                WorkoutBlockItem("ex-bench", sets = 1, targetReps = 3),
                                WorkoutBlockItem("ex-row", sets = 1, targetReps = 3)
                            )
                        )
                    )
                )
            )
            awaitTrue("routine started") { r.uiStateFlow.value.sessionState.activeSessionId != null }
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            gatedScope.launch {
                started.countDown()
                release.await(60, TimeUnit.SECONDS)
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))

            // 3 bench reps (the step's target), weight off: the V1 reads 0 in that frame.
            listOf(0 to true, 2 to true, 3 to true, 0 to false).forEach { (reps, on) ->
                r.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = on, repCount = reps))
            }
            r.stepRoutine(1) // e.g. from the companion, before the queued auto-log runs
            assertEquals("ex-row", r.uiStateFlow.value.activeExerciseId)
            release.countDown()

            awaitTrue("message saying nothing was logged") {
                effects.any { it is KioskEffect.ShowMessage && it.message.contains("before it was auto-logged") }
            }
            Thread.sleep(200)
            assertTrue(loggedReps.isEmpty(), "bench reps were logged for the next step: $loggedReps")
        } finally {
            gatedScope.cancel()
            executor.shutdownNow()
        }
    }

    @Test
    fun `completing the workout elsewhere drops the held count`() {
        repo.logCompletedSet(5) // first set: creates the session
        awaitTrue("first set logged") { loggedReps == listOf(5) }
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        // 4 more reps, weight off: the V1 reads 0 in that frame and the kiosk holds 4.
        listOf(0 to true, 2 to true, 4 to true, 0 to false).forEach { (reps, on) ->
            repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = on, repCount = reps))
        }
        assertEquals(4, repo.setRepCountFlow.value)

        // The companion finishes the workout through the kiosk's engine (EmbeddedApiRouter's complete
        // route). No telemetry frame or app-state refresh follows yet.
        runBlocking { repo.localEngine.completeSession(sessionId) }
        assertEquals(0, repo.setRepCountFlow.value, "the unlogged reps of the finished workout are still held")

        connectWeightOff()
        runBlocking { repo.refreshAppState() }
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        Thread.sleep(200)
        assertEquals(listOf(5), loggedReps, "the finished workout's reps were logged into a new one")
    }

    /** Deletes the active workout, then a completion request for it arrives (e.g. the companion's complete route). */
    private fun deleteThenComplete(sessionId: String) = runBlocking {
        repo.localEngine.db.withDb { c ->
            c.prepare("UPDATE workout_sessions SET deleted_at_ms = 1 WHERE id = ?").useStmt { s -> s.bindText(1, sessionId); s.step() }
        }
        assertEquals(null, repo.localEngine.completeSession(sessionId))
    }

    @Test
    fun `completing a deleted active workout drops the held count`() {
        repo.logCompletedSet(5) // first set: creates the session
        awaitTrue("first set logged") { loggedReps == listOf(5) }
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        listOf(0 to true, 2 to true, 4 to true, 0 to false).forEach { (reps, on) ->
            repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = on, repCount = reps))
        }
        assertEquals(4, repo.setRepCountFlow.value)

        // Not a completion, but the deleted workout's set ends with it.
        deleteThenComplete(sessionId)
        assertEquals(0, repo.setRepCountFlow.value, "the deleted workout's unlogged reps are still held")
    }

    @Test
    fun `completing a deleted active workout closes the rep prompt`() {
        connectWeightOff()
        repo.logCompletedSet(5) // first set: creates the session
        awaitTrue("first set logged") { loggedReps == listOf(5) }
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }

        deleteThenComplete(sessionId)
        // The modal prompt is told to close (it covers WEIGHT OFF).
        awaitTrue("prompt dismissed") { effects.any { it is KioskEffect.DismissRepPrompt } }
    }

    @Test
    fun `a set logged through the engine while the kiosk is locked ends the held set`() {
        repo.logCompletedSet(5) // first set: creates the session
        awaitTrue("first set logged") { loggedReps == listOf(5) }
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        listOf(0 to true, 2 to true, 4 to true, 0 to false).forEach { (reps, on) ->
            repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = on, repCount = reps))
        }
        assertEquals(4, repo.setRepCountFlow.value)
        // Passcode on, localhost not trusted: the kiosk locks.
        runBlocking {
            repo.localEngine.configureAuth(enabled = true, passcode = "2468", trustLocalhost = false)
            repo.bootstrapAndConnect()
        }
        assertTrue(repo.uiStateFlow.value.authRequired)

        // The companion logs this set through the kiosk's engine.
        runBlocking {
            repo.localEngine.logSet(
                sessionId = sessionId, userId = "u-alex", exerciseId = repo.uiStateFlow.value.activeExercise!!.id,
                setNumber = 2, weightLb = 25.0, repsCompleted = 4
            )
        }
        assertEquals(0, repo.setRepCountFlow.value, "the companion's set is still held, so it could be logged again")
    }

    @Test
    fun `companion finishing the workout closes the prompt once the session state is mirrored`() {
        // On the Tonal the repository runs start(), whose collector copies the engine's session state into
        // the UI state. An unconfined scope runs that collector the moment the engine clears the active
        // session, as it can on the device, before the engine's completion hook runs (r5 device check 6).
        val unconfinedScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val daemon = newLocalDaemon(scope)
        try {
            val r = newRepo(unconfinedScope, daemon)
            r.start()
            connectWeightOff(daemon)
            r.logCompletedSet(5) // first set: creates the session
            awaitTrue("first set logged") { loggedReps == listOf(5) }
            val sessionId = r.uiStateFlow.value.sessionState.activeSessionId
            assertTrue(sessionId != null)

            r.logCompletedSet()
            awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
            // The companion finishes the workout (EmbeddedApiRouter's complete route). No app-state refresh.
            runBlocking { r.localEngine.completeSession(sessionId!!) }
            assertEquals(null, r.uiStateFlow.value.sessionState.activeSessionId, "mirror not updated yet")
            awaitTrue("prompt dismissed") { effects.any { it is KioskEffect.DismissRepPrompt } }
        } finally {
            daemon.stop()
            unconfinedScope.cancel()
        }
    }

    @Test
    fun `the kiosk's own finish drops the held count`() {
        connectWeightOff()
        repo.logCompletedSet(5) // first set: creates the session
        awaitTrue("first set logged") { loggedReps == listOf(5) }
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        listOf(0 to true, 3 to true, 0 to false).forEach { (reps, on) ->
            repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = on, repCount = reps))
        }
        assertEquals(3, repo.setRepCountFlow.value)
        // The weight-on frame closed the prompt already; that the finish closes one is checked in
        // `the kiosk's own finish closes an open prompt`.
        awaitTrue("a weight-on frame closed the prompt") { effects.any { it is KioskEffect.DismissRepPrompt } }

        // The finish leaves the session before completing it (#31), so the engine's completion hook sees
        // a session that is no longer active; the finish itself must still end the set.
        repo.finishWorkout()
        awaitTrue("workout summary") {
            effects.any { it is KioskEffect.ShowWorkoutSummary && it.session.id == sessionId }
        }
        assertEquals(0, repo.setRepCountFlow.value, "the finished workout's reps are still held")
        assertEquals(listOf(5), loggedReps)
    }

    @Test
    fun `completing a session that is not the active one keeps the held count`() {
        repo.logCompletedSet(5) // first set: creates the active session
        awaitTrue("first set logged") { loggedReps == listOf(5) }
        listOf(0 to true, 2 to true, 4 to true, 0 to false).forEach { (reps, on) ->
            repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = on, repCount = reps))
        }
        // An older, still-open session (e.g. Sam's) is completed from the companion.
        runBlocking {
            val other = repo.localDb.createSession("u-sam", null)
            repo.localEngine.completeSession(other.id)
        }
        assertEquals(4, repo.setRepCountFlow.value, "another session's completion dropped the current set")
    }

    @Test
    fun `a client's complete route for the shown workout drops the held count`() {
        // Started (as on the Tonal), so the daemon's frames count as fresh for the route's weight check.
        val daemon = newLocalDaemon(scope)
        val r = newRepo(scope, daemon)
        try {
            r.start()
            connectWeightOff(daemon)
            r.logCompletedSet(5) // first set: creates the session
            awaitTrue("first set logged") { loggedReps == listOf(5) }
            val sessionId = r.uiStateFlow.value.sessionState.activeSessionId!!
            r.logCompletedSet()
            awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
            listOf(0 to true, 3 to true, 0 to false).forEach { (reps, on) ->
                r.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = on, repCount = reps))
            }
            assertEquals(3, r.setRepCountFlow.value)
            // The weight-on frame closed the prompt already; that the route closes one is checked in
            // `a client's complete route closes an open prompt`.
            awaitTrue("a weight-on frame closed the prompt") { effects.any { it is KioskEffect.DismissRepPrompt } }

            // A phone's POST /api/sessions/{id}/complete (EmbeddedApiRouter): the route leaves the
            // session before the engine completes it, so the engine's hook sees it as not active. The
            // mock daemon sends a frame only when the kiosk pings (every 2 s) and the route refuses
            // without one under a second old; a refusal changes nothing, so ask until one is fresh.
            var result: SwonalRepository.RemoteFinish? = null
            awaitTrue("the complete route went ahead") {
                assertFalse(r.loadBlockedNow(), "the weight reads on")
                result = runBlocking { r.completeSessionUnlessLoaded(sessionId) }
                if (result is SwonalRepository.RemoteFinish.Refused) {
                    assertEquals(3, r.setRepCountFlow.value, "a refused finish changed the set")
                }
                result !is SwonalRepository.RemoteFinish.Refused
            }
            assertTrue(result is SwonalRepository.RemoteFinish.Completed, "not completed: $result")
            assertEquals(0, r.setRepCountFlow.value, "the finished workout's reps are still held")

            effects.clear()
            runBlocking { r.refreshAppState() }
            r.logCompletedSet()
            awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
            Thread.sleep(200)
            assertEquals(listOf(5), loggedReps, "the finished workout's reps were logged into a new one")
        } finally {
            daemon.stop()
        }
    }

    /**
     * Opens the "No reps counted" prompt on [r] and returns its id. No weight-on frame follows, so the
     * prompt is still open (a weight-on frame would close it on its own) when the caller finishes the
     * workout, and a [KioskEffect.DismissRepPrompt] seen afterwards can only come from the finish.
     */
    private fun openPromptWithoutWeightOn(r: SwonalRepository): String {
        r.logCompletedSet(5) // first set: creates the session
        awaitTrue("first set logged") { loggedReps == listOf(5) }
        r.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        val promptId = effects.filterIsInstance<KioskEffect.ConfirmReps>().last().promptId
        assertTrue(effects.none { it is KioskEffect.DismissRepPrompt }, "the prompt closed before the finish")
        effects.clear()
        return promptId
    }

    @Test
    fun `the kiosk's own finish closes an open prompt`() {
        connectWeightOff()
        val promptId = openPromptWithoutWeightOn(repo)
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!

        repo.finishWorkout()
        awaitTrue("workout summary") {
            effects.any { it is KioskEffect.ShowWorkoutSummary && it.session.id == sessionId }
        }
        awaitTrue("the finish closed the prompt") {
            effects.any { it is KioskEffect.DismissRepPrompt && it.promptId == promptId }
        }
        assertFalse(repo.repPromptMayStayOpen(promptId), "the finished workout's prompt may stay open")
    }

    @Test
    fun `a client's complete route closes an open prompt`() {
        val daemon = newLocalDaemon(scope)
        val r = newRepo(scope, daemon)
        try {
            r.start()
            connectWeightOff(daemon)
            val promptId = openPromptWithoutWeightOn(r)
            val sessionId = r.uiStateFlow.value.sessionState.activeSessionId!!

            // As above: ask until the daemon's ping-driven frame is fresh enough for the route. No
            // weight-on frame is sent to freshen it, as that would close the prompt itself.
            var result: SwonalRepository.RemoteFinish? = null
            awaitTrue("the complete route went ahead") {
                result = runBlocking { r.completeSessionUnlessLoaded(sessionId) }
                result !is SwonalRepository.RemoteFinish.Refused
            }
            assertTrue(result is SwonalRepository.RemoteFinish.Completed, "not completed: $result")
            awaitTrue("the route closed the prompt") {
                effects.any { it is KioskEffect.DismissRepPrompt && it.promptId == promptId }
            }
            assertFalse(r.repPromptMayStayOpen(promptId), "the finished workout's prompt may stay open")
        } finally {
            daemon.stop()
        }
    }

    /**
     * Runs [start] (a routine start for [lifterId]) with its lifter save held at [inSave], the window
     * between the routine being shown and the start's save. Returns once the save is written, plus
     * room for anything the start does after it. [inSave] records; it must not assert (a failure in
     * the save is only logged). A save made before the routine is shown (an earlier Free Lift log's)
     * passes through.
     */
    private fun startWithSaveHeld(r: SwonalRepository, lifterId: String, start: () -> Unit, inSave: suspend () -> Unit) {
        val ran = AtomicBoolean(false)
        r.localEngine.beforePersistActiveUserForTest = hook@{
            if (r.uiStateFlow.value.routineSteps.isEmpty()) return@hook
            r.localEngine.beforePersistActiveUserForTest = null
            try {
                inSave()
            } finally {
                ran.set(true)
            }
        }
        try {
            start()
            awaitTrue("the start's lifter save") { ran.get() }
            awaitTrue("the start's lifter saved") {
                runBlocking { r.localEngine.db.getSetting(LocalWorkoutEngine.SETTING_ACTIVE_USER_ID) } == lifterId
            }
        } finally {
            r.localEngine.beforePersistActiveUserForTest = null
        }
        Thread.sleep(200) // room for whatever the start does after its save
    }

    private fun samRoutine() = twoStepRoutine().copy(userId = "u-sam")

    @Test
    fun `reps counted while a workout start saves its lifter are kept`() {
        startWithSaveHeld(repo, "u-sam", { repo.startWorkoutTemplate(samRoutine()) }) {
            // Sam engages on step 0 as soon as it is shown and does 2 reps.
            listOf(0 to true, 2 to true).forEach { (reps, on) ->
                repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = on, repCount = reps))
            }
        }
        assertEquals("u-sam", repo.uiStateFlow.value.activeUser?.id)
        assertEquals(2, repo.setRepCountFlow.value, "the start's reset cleared the new set's reps")
    }

    @Test
    fun `a workout start whose first step keeps the set key ends the previous held reps as it is shown`() {
        // Free Lift, Alex: 8 reps held, not logged.
        val shown = repo.uiStateFlow.value.activeExerciseId!!
        listOf(0 to true, 8 to true, 0 to false).forEach { (reps, on) ->
            repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = on, repCount = reps))
        }
        assertEquals(8, repo.setRepCountFlow.value)
        // Alex's routine starts on that exercise: same lifter, step index and exercise.
        val routine = twoStepRoutine().copy(
            blocks = listOf(WorkoutBlock(items = listOf(WorkoutBlockItem(shown, sets = 1, targetReps = 3))))
        )
        val heldAtSave = AtomicInteger(-1)
        startWithSaveHeld(repo, "u-alex", { repo.startWorkoutTemplate(routine) }) {
            heldAtSave.set(repo.setRepCountFlow.value)
        }
        assertEquals("Test", repo.uiStateFlow.value.activeTemplateName)
        assertEquals(0, heldAtSave.get(), "the previous workout's reps were still held once the routine was shown")
    }

    @Test
    fun `a rep prompt opened while a workout start saves its lifter stays open`() {
        connectWeightOff()
        val promptId = AtomicReference<String?>(null)
        startWithSaveHeld(repo, "u-sam", { repo.startWorkoutTemplate(samRoutine()) }) {
            // Sam taps Log Set on step 0 with nothing counted: the prompt asks about that set.
            repo.logCompletedSet()
            withTimeoutOrNull(10_000) { while (effects.none { it is KioskEffect.ConfirmReps }) delay(20) }
            promptId.set(effects.filterIsInstance<KioskEffect.ConfirmReps>().lastOrNull()?.promptId)
        }
        val id = promptId.get()
        assertNotNull(id, "no prompt opened")
        assertTrue(effects.none { it is KioskEffect.DismissRepPrompt && it.promptId == id }, "the start closed the new set's prompt")
        assertTrue(repo.repPromptMayStayOpen(id!!))
    }

    @Test
    fun `a workout start closes an open rep prompt in the step that shows it`() {
        connectWeightOff()
        val promptId = openPromptWithoutWeightOn(repo)
        val closedAtSave = AtomicBoolean(false)
        startWithSaveHeld(repo, "u-alex", { repo.startWorkoutTemplate(twoStepRoutine()) }) {
            // The close is emitted in the start's locked step; effects are collected on another thread.
            withTimeoutOrNull(2_000) {
                while (effects.none { it is KioskEffect.DismissRepPrompt && it.promptId == promptId }) delay(10)
            }
            closedAtSave.set(
                effects.any { it is KioskEffect.DismissRepPrompt && it.promptId == promptId } &&
                    !repo.repPromptMayStayOpen(promptId)
            )
        }
        assertTrue(closedAtSave.get(), "the prompt was still open once the routine was shown")
    }

    @Test
    fun `a workout queued while a start saves its lifter stays queued`() {
        val one = QueuedWorkoutPayload(
            userId = "u-sam", templateName = "One", blocks = samRoutine().blocks, queuedAt = "2026-01-01T00:00:00Z"
        )
        val two = one.copy(templateName = "Two", queuedAt = "2026-01-01T00:00:01Z")
        repo.localEngine.queueWorkout(one)
        runBlocking { repo.refreshAppState() }
        assertEquals("One", repo.uiStateFlow.value.sessionState.queuedWorkout?.templateName)
        startWithSaveHeld(repo, "u-sam", { repo.startQueuedWorkout() }) {
            // A phone queues another workout: a routine is shown, so the router only queues it.
            repo.localEngine.queueWorkout(two)
            repo.refreshAppState()
        }
        assertEquals("One", repo.uiStateFlow.value.activeTemplateName)
        assertEquals(two, repo.localEngine.getSessionState().queuedWorkout, "the start cleared the newer queued workout")
        assertEquals(two, repo.uiStateFlow.value.sessionState.queuedWorkout)
    }

    @Test
    fun `a workout queued after a start was asked for and before it applies stays queued`() {
        val one = QueuedWorkoutPayload(
            userId = "u-sam", templateName = "One", blocks = samRoutine().blocks, queuedAt = "2026-01-01T00:00:00Z"
        )
        val two = one.copy(templateName = "Two", queuedAt = "2026-01-01T00:00:01Z")
        repo.localEngine.queueWorkout(one)
        runBlocking { repo.refreshAppState() }
        assertEquals("One", repo.uiStateFlow.value.sessionState.queuedWorkout?.templateName)
        // Between Start Queued and the start applying (its session is made, its step not yet shown),
        // a phone queues another workout.
        val queuedMeanwhile = AtomicBoolean(false)
        repo.afterWorkoutSessionCreatedForTest = {
            repo.afterWorkoutSessionCreatedForTest = null
            repo.localEngine.queueWorkout(two)
            repo.refreshAppState()
            queuedMeanwhile.set(true)
        }
        try {
            repo.startQueuedWorkout()
            awaitTrue("the queued workout started") { repo.uiStateFlow.value.activeTemplateName == "One" }
        } finally {
            repo.afterWorkoutSessionCreatedForTest = null
        }
        Thread.sleep(200) // room for whatever the start does after it applies
        assertTrue(queuedMeanwhile.get(), "the phone's queue never ran during the start")
        assertEquals(two, repo.localEngine.getSessionState().queuedWorkout, "the start cleared the newer queued workout")
        assertEquals(two, repo.uiStateFlow.value.sessionState.queuedWorkout)
    }

    @Test
    fun `a started queued workout is cleared on the server by its queuedAt`() {
        // The server may queue another workout before this clear reaches it: naming the started one
        // lets the server keep the newer one.
        FakeServer().use { server ->
            val daemon = deadLocalDaemon()
            try {
                val r = newRepo(scope, daemon, server.baseUrl)
                r.start()
                awaitLiveServerTelemetry(r, server)
                val one = QueuedWorkoutPayload(
                    userId = "u-sam", templateName = "One", blocks = samRoutine().blocks, queuedAt = "2026-01-01T00:00:00Z"
                )
                r.localEngine.queueWorkout(one)
                runBlocking { r.refreshAppState() }
                assertEquals(one, r.uiStateFlow.value.sessionState.queuedWorkout)
                r.startQueuedWorkout()
                awaitTrue("the start's clear reached the server") {
                    server.received.any { "clear_queued_workout" in it }
                }
                val clear = SwonalJson.parseToJsonElement(server.received.first { "clear_queued_workout" in it }).jsonObject
                assertEquals(one.queuedAt, clear["queuedAt"]?.jsonPrimitive?.content, "clear sent: $clear")

                // A user's dismiss clears whatever is queued, so it names nothing.
                server.received.clear()
                r.localEngine.queueWorkout(one.copy(templateName = "Two", queuedAt = "2026-01-01T00:00:01Z"))
                runBlocking { r.refreshAppState() }
                r.clearQueuedWorkout()
                awaitTrue("the dismiss reached the server") { server.received.any { "clear_queued_workout" in it } }
                val dismiss = SwonalJson.parseToJsonElement(server.received.first { "clear_queued_workout" in it }).jsonObject
                assertNull(dismiss["queuedAt"], "dismiss sent: $dismiss")
            } finally {
                daemon.stop()
            }
        }
    }

    /**
     * Starts [one] (queued) on [r] with [onAdmission] run as the start's session admission is
     * written (before the write, on the database's thread). Returns once that ran, plus room for
     * whatever the start does after it.
     */
    private fun startQueuedWithAdmissionHook(r: SwonalRepository, one: QueuedWorkoutPayload, onAdmission: () -> Unit) {
        r.localEngine.queueWorkout(one)
        runBlocking { r.refreshAppState() }
        assertEquals(one, r.uiStateFlow.value.sessionState.queuedWorkout)
        val ran = AtomicBoolean(false)
        r.localEngine.db.beforeMarkSessionDirtyForTest = hook@{
            if (r.uiStateFlow.value.activeTemplateName != one.templateName) return@hook
            r.localEngine.db.beforeMarkSessionDirtyForTest = null
            try {
                onAdmission()
            } finally {
                ran.set(true)
            }
        }
        try {
            r.startQueuedWorkout()
            awaitTrue("the start's admission") { ran.get() }
        } finally {
            r.localEngine.db.beforeMarkSessionDirtyForTest = null
        }
        Thread.sleep(300) // room for whatever the start does after its admission
    }

    @Test
    fun `a started queued workout leaves the queue only once its session is admitted`() {
        // Cleared before the admission, a kiosk stopping in between would lose both: the server
        // drops the queued request, and the next launch's sweep drops the still-prepared session.
        FakeServer().use { server ->
            val daemon = deadLocalDaemon()
            try {
                val r = newRepo(scope, daemon, server.baseUrl)
                r.start()
                awaitLiveServerTelemetry(r, server)
                val one = QueuedWorkoutPayload(
                    userId = "u-sam", templateName = "One", blocks = samRoutine().blocks, queuedAt = "2026-01-01T00:00:00Z"
                )
                val engineQueued = AtomicReference<QueuedWorkoutPayload?>(null)
                val uiQueued = AtomicReference<QueuedWorkoutPayload?>(null)
                val clearSent = AtomicBoolean(true)
                startQueuedWithAdmissionHook(r, one) {
                    engineQueued.set(r.localEngine.getSessionState().queuedWorkout)
                    uiQueued.set(r.uiStateFlow.value.sessionState.queuedWorkout)
                    Thread.sleep(300) // room for a clear already sent to reach the server
                    clearSent.set(server.received.any { "clear_queued_workout" in it })
                }
                assertEquals(one, engineQueued.get(), "the engine's queued workout was cleared before the admission")
                assertEquals(one, uiQueued.get(), "the kiosk's queued workout was cleared before the admission")
                assertFalse(clearSent.get(), "the server was told to clear the queue before the admission")
                // Once admitted, it leaves the queue everywhere.
                awaitTrue("the start's clear reached the server") { server.received.any { "clear_queued_workout" in it } }
                assertNull(r.localEngine.getSessionState().queuedWorkout)
                assertNull(r.uiStateFlow.value.sessionState.queuedWorkout)
                val sessionId = r.localEngine.getSessionState().activeSessionId
                assertTrue(sessionId in runBlocking { r.localEngine.listSessions("u-sam") }.map { it.id }, "not admitted")
            } finally {
                daemon.stop()
            }
        }
    }

    @Test
    fun `a started queued workout whose admission write fails stays queued`() {
        FakeServer().use { server ->
            val daemon = deadLocalDaemon()
            try {
                val r = newRepo(scope, daemon, server.baseUrl)
                r.start()
                awaitLiveServerTelemetry(r, server)
                val one = QueuedWorkoutPayload(
                    userId = "u-sam", templateName = "One", blocks = samRoutine().blocks, queuedAt = "2026-01-01T00:00:00Z"
                )
                startQueuedWithAdmissionHook(r, one) { throw IOException("disk full") }
                assertEquals("One", r.uiStateFlow.value.activeTemplateName, "the start didn't stay in effect")
                assertEquals(one, r.localEngine.getSessionState().queuedWorkout, "the engine's queued workout was cleared")
                assertEquals(one, r.uiStateFlow.value.sessionState.queuedWorkout, "the kiosk's queued workout was cleared")
                assertFalse(server.received.any { "clear_queued_workout" in it }, "the server was told to clear the queue")
            } finally {
                daemon.stop()
            }
        }
    }

    @Test
    fun `a started queued workout whose session couldn't be prepared stays queued`() {
        // The routine still runs, but nothing durable records it: cleared now, a kiosk stopping
        // before a set would lose the queued workout with nothing in History.
        FakeServer().use { server ->
            val daemon = deadLocalDaemon()
            try {
                val r = newRepo(scope, daemon, server.baseUrl)
                r.start()
                awaitLiveServerTelemetry(r, server)
                val one = QueuedWorkoutPayload(
                    userId = "u-sam", templateName = "One", blocks = samRoutine().blocks, queuedAt = "2026-01-01T00:00:00Z"
                )
                r.localEngine.queueWorkout(one)
                runBlocking { r.refreshAppState() }
                assertEquals(one, r.uiStateFlow.value.sessionState.queuedWorkout)
                val sessionsBefore = runBlocking { r.localEngine.listSessions("u-sam", 100) }.size
                val prepareFailed = AtomicBoolean(false)
                val startEnded = AtomicBoolean(false)
                r.localEngine.beforePrepareSessionForTest = {
                    prepareFailed.set(true)
                    throw IOException("disk full")
                }
                r.afterQueuedStartEndsForTest = { if (it == one) startEnded.set(true) }
                try {
                    r.startQueuedWorkout()
                    awaitTrue("the queued workout started") { r.uiStateFlow.value.activeTemplateName == "One" }
                    // The start ended: a clear it would send has gone out on /ws before this point.
                    awaitTrue("the queued start ended") { startEnded.get() }
                } finally {
                    r.localEngine.beforePrepareSessionForTest = null
                    r.afterQueuedStartEndsForTest = null
                }
                assertTrue(prepareFailed.get(), "the session preparation never ran (and so never failed)")
                // /ws is ordered: once a marker sent after the start ended reaches the server, any
                // clear the start sent has too.
                assertTrue(r.sendWsForTest(buildJsonObject { put("type", "test_marker") }), "the marker wasn't sent")
                awaitTrue("the marker reached the server") { server.received.any { "test_marker" in it } }
                assertEquals(sessionsBefore, runBlocking { r.localEngine.listSessions("u-sam", 100) }.size, "a session was made")
                assertEquals(one, r.localEngine.getSessionState().queuedWorkout, "the engine's queued workout was cleared")
                assertEquals(one, r.uiStateFlow.value.sessionState.queuedWorkout, "the kiosk's queued workout was cleared")
                assertFalse(server.received.any { "clear_queued_workout" in it }, "the server was told to clear the queue")
            } finally {
                daemon.stop()
            }
        }
    }

    @Test
    fun `Start Queued tapped again while the started queued workout is being admitted doesn't start it twice`() {
        val one = QueuedWorkoutPayload(
            userId = "u-sam", templateName = "One", blocks = samRoutine().blocks, queuedAt = "2026-01-01T00:00:00Z"
        )
        val sessionsBefore = runBlocking { repo.localEngine.listSessions("u-sam", 100) }.size
        val firstSession = AtomicReference<String?>(null)
        val seqBeforeSecond = AtomicLong(-1L)
        val seqAfterSecond = AtomicLong(-2L)
        startQueuedWithAdmissionHook(repo, one) {
            firstSession.set(repo.localEngine.getSessionState().activeSessionId)
            // The banner may still show the workout: the lifter taps Start again.
            seqBeforeSecond.set(repo.exerciseChangeSeqForTest())
            repo.startQueuedWorkout()
            seqAfterSecond.set(repo.exerciseChangeSeqForTest())
        }
        // A start claims its request before it launches: a refused tap launched nothing that
        // could still prepare a session or apply.
        assertEquals(seqBeforeSecond.get(), seqAfterSecond.get(), "the second start claimed a request")
        assertEquals(firstSession.get(), repo.localEngine.getSessionState().activeSessionId, "a second start replaced the first")
        assertEquals(sessionsBefore + 1, runBlocking { repo.localEngine.listSessions("u-sam", 100) }.size, "started twice")
        assertNull(repo.localEngine.getSessionState().queuedWorkout)
        assertNull(repo.uiStateFlow.value.sessionState.queuedWorkout)
    }

    /**
     * A server-synced repository that started a queued workout ("One") whose session admission
     * write failed: the workout runs and stays queued. [body] gets the repository, the server, the
     * queued workout and the started session.
     */
    private fun withFailedQueuedAdmission(
        body: (r: SwonalRepository, server: FakeServer, one: QueuedWorkoutPayload, sessionId: String) -> Unit
    ) {
        FakeServer().use { server ->
            val daemon = deadLocalDaemon()
            try {
                val r = newRepo(scope, daemon, server.baseUrl)
                r.start()
                awaitLiveServerTelemetry(r, server)
                val one = QueuedWorkoutPayload(
                    userId = "u-sam", templateName = "One", blocks = samRoutine().blocks, queuedAt = "2026-01-01T00:00:00Z"
                )
                startQueuedWithAdmissionHook(r, one) { throw IOException("disk full") }
                assertEquals("One", r.uiStateFlow.value.activeTemplateName, "the start didn't stay in effect")
                assertEquals(one, r.localEngine.getSessionState().queuedWorkout, "the engine's queued workout was cleared")
                assertEquals(one, r.uiStateFlow.value.sessionState.queuedWorkout, "the kiosk's queued workout was cleared")
                assertFalse(server.received.any { "clear_queued_workout" in it }, "the server was told to clear the queue")
                val sessionId = r.localEngine.getSessionState().activeSessionId!!
                assertFalse(sessionId in runBlocking { r.localEngine.listSessions("u-sam") }.map { it.id }, "admitted")
                body(r, server, one, sessionId)
            } finally {
                daemon.stop()
            }
        }
    }

    /** Waits for the clear of [one] to reach [server], and checks it left the queue on the kiosk too. */
    private fun assertQueuedStartCleared(r: SwonalRepository, server: FakeServer, one: QueuedWorkoutPayload) {
        awaitTrue("the start's clear reached the server") { server.received.any { "clear_queued_workout" in it } }
        val clear = SwonalJson.parseToJsonElement(server.received.first { "clear_queued_workout" in it }).jsonObject
        assertEquals(one.queuedAt, clear["queuedAt"]?.jsonPrimitive?.content, "clear sent: $clear")
        assertNull(r.localEngine.getSessionState().queuedWorkout, "the engine's queued workout stayed")
        assertNull(r.uiStateFlow.value.sessionState.queuedWorkout, "the kiosk's queued workout stayed")
    }

    @Test
    fun `a started queued workout whose admission failed leaves the queue once a set admits its session`() {
        // Left queued, the banner and the server would offer it through the workout and after it,
        // and a tap after Finish would start it again.
        withFailedQueuedAdmission { r, server, one, sessionId ->
            runBlocking {
                r.localEngine.logSet(
                    sessionId = sessionId, userId = "u-sam", exerciseId = r.uiStateFlow.value.activeExerciseId!!,
                    setNumber = 1, weightLb = 25.0, repsCompleted = 6
                )
            }
            assertQueuedStartCleared(r, server, one)
            assertTrue(sessionId in runBlocking { r.localEngine.listSessions("u-sam") }.map { it.id }, "not admitted")
        }
    }

    @Test
    fun `a started queued workout whose admission failed leaves the queue once its Finish admits its session`() {
        withFailedQueuedAdmission { r, server, one, sessionId ->
            r.finishWorkout()
            assertQueuedStartCleared(r, server, one)
            assertTrue(sessionId in runBlocking { r.localEngine.listSessions("u-sam") }.map { it.id }, "not admitted")
        }
    }

    @Test
    fun `a workout queued after a started one's admission failed stays queued once a set admits that session`() {
        withFailedQueuedAdmission { r, server, one, sessionId ->
            val two = one.copy(templateName = "Two", queuedAt = "2026-01-01T00:00:01Z")
            r.localEngine.queueWorkout(two)
            runBlocking { r.refreshAppState() }
            assertEquals(two, r.uiStateFlow.value.sessionState.queuedWorkout)
            runBlocking {
                r.localEngine.logSet(
                    sessionId = sessionId, userId = "u-sam", exerciseId = r.uiStateFlow.value.activeExerciseId!!,
                    setNumber = 1, weightLb = 25.0, repsCompleted = 6
                )
            }
            awaitTrue("the set admitted the session") {
                sessionId in runBlocking { r.localEngine.listSessions("u-sam") }.map { it.id }
            }
            Thread.sleep(300) // room for a clear to reach the server
            assertEquals(two, r.localEngine.getSessionState().queuedWorkout, "the newer queued workout was cleared")
            assertEquals(two, r.uiStateFlow.value.sessionState.queuedWorkout, "the newer queued workout was cleared")
            assertFalse(server.received.any { "clear_queued_workout" in it }, "the server was told to clear the queue")
        }
    }

    @Test
    fun `a Start Queued tap that reaches its start after the first start was admitted and cleared starts nothing`() {
        // The second tap passed Start Queued's check before the first start applied, and goes on
        // once the first one's admission has cleared both the queue and the admitting guard: the
        // queued workout it would start is no longer queued. It is refused before it claims a
        // request (so it supersedes nothing) or prepares a session.
        val one = QueuedWorkoutPayload(
            userId = "u-sam", templateName = "One", blocks = samRoutine().blocks, queuedAt = "2026-01-01T00:00:00Z"
        )
        repo.localEngine.queueWorkout(one)
        runBlocking { repo.refreshAppState() }
        val sessionsBefore = runBlocking { repo.localEngine.listSessions("u-sam", 100) }.size
        val firstSession = AtomicReference<String?>(null)
        val reachedLockedStep = AtomicBoolean(false)
        val seqBeforeSecond = AtomicLong(-1L)
        repo.afterStartQueuedCheckForTest = {
            repo.afterStartQueuedCheckForTest = null
            // The first tap starts the workout, and its session is admitted, before this one goes on.
            repo.startQueuedWorkout()
            awaitTrue("the first start applied") { repo.uiStateFlow.value.activeTemplateName == "One" }
            awaitTrue("the first start was admitted") { repo.uiStateFlow.value.sessionState.queuedWorkout == null }
            firstSession.set(repo.localEngine.getSessionState().activeSessionId)
            repo.afterWorkoutSessionCreatedForTest = {
                repo.afterWorkoutSessionCreatedForTest = null
                reachedLockedStep.set(true)
            }
            seqBeforeSecond.set(repo.exerciseChangeSeqForTest())
        }
        val messagesBefore = AtomicInteger(0)
        try {
            messagesBefore.set(effects.count { it is KioskEffect.ShowMessage })
            repo.startQueuedWorkout()
            // A start claims its request before it launches: refused before claiming one, the
            // second tap launched nothing that could still prepare a session or apply.
            assertEquals(seqBeforeSecond.get(), repo.exerciseChangeSeqForTest(), "the second start claimed a request")
        } finally {
            repo.afterStartQueuedCheckForTest = null
            repo.afterWorkoutSessionCreatedForTest = null
        }
        assertFalse(reachedLockedStep.get(), "the second start prepared a session")
        assertEquals(firstSession.get(), repo.localEngine.getSessionState().activeSessionId, "a second start replaced the first")
        assertEquals(firstSession.get(), repo.uiStateFlow.value.sessionState.activeSessionId, "a second start replaced the first")
        assertEquals(sessionsBefore + 1, runBlocking { repo.localEngine.listSessions("u-sam", 100) }.size, "started twice")
        assertEquals(
            messagesBefore.get(), effects.count { it is KioskEffect.ShowMessage },
            "the refused second start showed a message: $effects"
        )
    }

    @Test
    fun `a late repeat Start Queued tap doesn't supersede another queued workout's start in flight`() {
        // The repeat tap of One passed Start Queued's check before One's first start applied, and
        // goes on only once One was admitted and Two, queued next, is starting. Refused as a
        // repeat, it must not claim the change sequence first: Two's start would then be
        // superseded and dropped, with neither applying.
        val one = QueuedWorkoutPayload(
            userId = "u-sam", templateName = "One", blocks = samRoutine().blocks, queuedAt = "2026-01-01T00:00:00Z"
        )
        val two = one.copy(templateName = "Two", queuedAt = "2026-01-01T00:00:01Z")
        repo.localEngine.queueWorkout(one)
        runBlocking { repo.refreshAppState() }
        val twoPrepared = AtomicBoolean(false)
        val releaseTwo = AtomicBoolean(false)
        val twoGateExpired = AtomicBoolean(false)
        repo.afterStartQueuedCheckForTest = {
            repo.afterStartQueuedCheckForTest = null
            repo.startQueuedWorkout()
            awaitTrue("One started and was admitted") {
                repo.uiStateFlow.value.activeTemplateName == "One" && repo.uiStateFlow.value.sessionState.queuedWorkout == null
            }
            // Two is queued, and its start is on its way (its session prepared, not yet applied).
            repo.handleServerMessageForTest(WsInboundMessage.WorkoutQueued(two))
            repo.afterWorkoutSessionCreatedForTest = {
                repo.afterWorkoutSessionCreatedForTest = null
                twoPrepared.set(true)
                val deadline = System.currentTimeMillis() + 10_000
                while (!releaseTwo.get() && System.currentTimeMillis() < deadline) delay(10)
                if (!releaseTwo.get()) {
                    // Gone on without the repeat tap having run, Two would prove nothing: it stops.
                    twoGateExpired.set(true)
                    throw CancellationException("Two's start was never released")
                }
            }
            repo.startQueuedWorkout()
            awaitTrue("Two's start prepared its session") { twoPrepared.get() }
        }
        try {
            repo.startQueuedWorkout() // the repeat tap of One goes on from here
        } finally {
            releaseTwo.set(true)
            repo.afterStartQueuedCheckForTest = null
        }
        assertFalse(twoGateExpired.get(), "Two's start went on before the repeat tap ran")
        awaitTrue("Two started") { repo.uiStateFlow.value.activeTemplateName == "Two" }
        awaitTrue("Two was admitted") { repo.uiStateFlow.value.sessionState.queuedWorkout == null }
    }

    /**
     * On a server-synced repository, starts [one] (queued) with its session admission failing, and
     * runs [during] with the started session while that failing admission is still in flight: the
     * session's mark has failed, and the start is saving its lifter. Returns once the start ended.
     */
    private fun withQueuedAdmissionFailingWhile(
        during: suspend (r: SwonalRepository, sessionId: String) -> Unit,
        body: (r: SwonalRepository, server: FakeServer, one: QueuedWorkoutPayload, sessionId: String) -> Unit
    ) {
        FakeServer().use { server ->
            val daemon = deadLocalDaemon()
            try {
                val r = newRepo(scope, daemon, server.baseUrl)
                r.start()
                awaitLiveServerTelemetry(r, server)
                val one = QueuedWorkoutPayload(
                    userId = "u-sam", templateName = "One", blocks = samRoutine().blocks, queuedAt = "2026-01-01T00:00:00Z"
                )
                val markFailed = AtomicBoolean(false)
                val sessionId = AtomicReference<String?>(null)
                val ran = AtomicBoolean(false)
                r.localEngine.beforePersistActiveUserForTest = hook@{
                    if (!markFailed.get()) return@hook
                    r.localEngine.beforePersistActiveUserForTest = null
                    try {
                        during(r, sessionId.get()!!)
                    } finally {
                        ran.set(true)
                    }
                }
                try {
                    startQueuedWithAdmissionHook(r, one) {
                        sessionId.set(r.localEngine.getSessionState().activeSessionId)
                        markFailed.set(true)
                        throw IOException("disk full")
                    }
                    awaitTrue("the set or Finish ran during the failing admission") { ran.get() }
                } finally {
                    r.localEngine.beforePersistActiveUserForTest = null
                }
                Thread.sleep(300) // room for whatever the start does after its admission
                body(r, server, one, sessionId.get()!!)
            } finally {
                daemon.stop()
            }
        }
    }

    @Test
    fun `a set that admits a started queued workout's session while its failing admission is in flight clears the queue`() {
        // The set found no failed start to clear yet (its admission was still being written), and
        // the start, once its admission failed, must not then wait for a set that already came.
        withQueuedAdmissionFailingWhile(
            during = { r, sessionId ->
                r.localEngine.logSet(
                    sessionId = sessionId, userId = "u-sam", exerciseId = r.uiStateFlow.value.activeExerciseId!!,
                    setNumber = 1, weightLb = 25.0, repsCompleted = 6
                )
            }
        ) { r, server, one, sessionId ->
            assertQueuedStartCleared(r, server, one)
            assertTrue(sessionId in runBlocking { r.localEngine.listSessions("u-sam") }.map { it.id }, "not admitted")
        }
    }

    @Test
    fun `a set that admits a started queued workout's session clears the queue even if another workout starts before its failing admission ends`() {
        // The set already put that workout in History: another start before the failed write
        // returns must not make the kiosk forget it, or Start Queued would run it a second time.
        // The other workout's session is checked once the helper returns: [during] runs inside
        // the lifter save, which only logs a failure, so an assertion there couldn't fail the test.
        val otherSession = AtomicReference<String?>(null)
        withQueuedAdmissionFailingWhile(
            during = { r, sessionId ->
                r.localEngine.logSet(
                    sessionId = sessionId, userId = "u-sam", exerciseId = r.uiStateFlow.value.activeExerciseId!!,
                    setNumber = 1, weightLb = 25.0, repsCompleted = 6
                )
                r.startWorkoutTemplate(samRoutine())
                val deadline = System.currentTimeMillis() + 10_000
                while (System.currentTimeMillis() < deadline &&
                    r.localEngine.getSessionState().activeSessionId.let { it == null || it == sessionId }
                ) delay(10)
                otherSession.set(r.localEngine.getSessionState().activeSessionId)
            }
        ) { r, server, one, sessionId ->
            assertNotNull(otherSession.get(), "the other workout didn't start")
            assertNotEquals(sessionId, otherSession.get(), "the other workout didn't start before the failing admission ended")
            assertQueuedStartCleared(r, server, one)
            assertTrue(sessionId in runBlocking { r.localEngine.listSessions("u-sam") }.map { it.id }, "not admitted")
        }
    }

    @Test
    fun `a Finish that admits a started queued workout's session while its failing admission is in flight clears the queue`() {
        // Once finished, the session is no longer active as the start ends: it must still leave the
        // queue, or the banner and the server would offer the finished workout again.
        withQueuedAdmissionFailingWhile(
            during = { r, sessionId ->
                val finished = AtomicBoolean(false)
                r.afterFinishWorkoutForTest = { finished.set(true) }
                try {
                    r.finishWorkout()
                    val deadline = System.currentTimeMillis() + 10_000
                    while (!finished.get() && System.currentTimeMillis() < deadline) delay(10)
                } finally {
                    r.afterFinishWorkoutForTest = null
                }
                assertTrue(finished.get(), "the Finish didn't end")
                assertNull(r.localEngine.getSessionState().activeSessionId, "the Finish didn't go ahead ($sessionId)")
            }
        ) { r, server, one, sessionId ->
            assertQueuedStartCleared(r, server, one)
            assertTrue(sessionId in runBlocking { r.localEngine.listSessions("u-sam") }.map { it.id }, "not admitted")
        }
    }

    @Test
    fun `a set of a failed queued start's session logged after another workout started leaves the queue alone`() {
        // The other workout put that session away unadmitted: the queued workout stays queued, to
        // be started again, and a late set of the old session (a phone's) doesn't clear it.
        withFailedQueuedAdmission { r, server, one, sessionId ->
            r.startWorkoutTemplate(samRoutine())
            awaitTrue("the other workout started") {
                r.localEngine.getSessionState().activeSessionId.let { it != null && it != sessionId }
            }
            Thread.sleep(300) // room for that start's admission
            runBlocking {
                r.localEngine.logSet(
                    sessionId = sessionId, userId = "u-sam", exerciseId = samRoutine().blocks[0].items[0].exerciseId,
                    setNumber = 1, weightLb = 25.0, repsCompleted = 6
                )
            }
            Thread.sleep(300) // room for a clear to reach the server
            assertEquals(one, r.localEngine.getSessionState().queuedWorkout, "the engine's queued workout was cleared")
            assertEquals(one, r.uiStateFlow.value.sessionState.queuedWorkout, "the kiosk's queued workout was cleared")
            assertFalse(server.received.any { "clear_queued_workout" in it }, "the server was told to clear the queue")
        }
    }

    @Test
    fun `Start Queued for a started workout the server queues again clears it again instead of doing nothing`() {
        // Its clear never reached the server (its socket was down), so the server keeps the workout
        // queued and shows it again on reconnect: a tap must not be a dead button, nor start it twice.
        FakeServer().use { server ->
            val daemon = deadLocalDaemon()
            try {
                val r = newRepo(scope, daemon, server.baseUrl)
                r.start()
                awaitLiveServerTelemetry(r, server)
                val one = QueuedWorkoutPayload(
                    userId = "u-sam", templateName = "One", blocks = samRoutine().blocks, queuedAt = "2026-01-01T00:00:00Z"
                )
                r.localEngine.queueWorkout(one)
                runBlocking { r.refreshAppState() }
                r.startQueuedWorkout()
                awaitTrue("the start was admitted and cleared") {
                    r.uiStateFlow.value.sessionState.queuedWorkout == null &&
                        server.received.count { "clear_queued_workout" in it } == 1
                }
                val firstSession = r.localEngine.getSessionState().activeSessionId
                val sessionsBefore = runBlocking { r.localEngine.listSessions("u-sam", 100) }.size
                r.handleServerMessageForTest(WsInboundMessage.WorkoutQueued(one))
                assertEquals(one, r.uiStateFlow.value.sessionState.queuedWorkout)
                val seqBeforeSecond = r.exerciseChangeSeqForTest()
                r.startQueuedWorkout()
                awaitTrue("the clear was sent again") { server.received.count { "clear_queued_workout" in it } == 2 }
                val clear = SwonalJson.parseToJsonElement(server.received.last { "clear_queued_workout" in it }).jsonObject
                assertEquals(one.queuedAt, clear["queuedAt"]?.jsonPrimitive?.content, "clear sent: $clear")
                assertNull(r.uiStateFlow.value.sessionState.queuedWorkout, "the kiosk's queued workout stayed")
                // A start claims its request before it launches: none claimed, none can still apply.
                assertEquals(seqBeforeSecond, r.exerciseChangeSeqForTest(), "the second start claimed a request")
                assertEquals(firstSession, r.localEngine.getSessionState().activeSessionId, "a second start replaced the first")
                assertEquals(sessionsBefore, runBlocking { r.localEngine.listSessions("u-sam", 100) }.size, "started twice")
            } finally {
                daemon.stop()
            }
        }
    }

    @Test
    fun `an older queued start that ends after a newer one was admitted keeps the newer one from starting twice`() {
        // One's start is admitted but ends only after Two (queued meanwhile) started and was
        // admitted. If Two's clear never reached the server, the server offers Two again: a tap
        // must not start it a second time.
        val one = QueuedWorkoutPayload(
            userId = "u-sam", templateName = "One", blocks = samRoutine().blocks, queuedAt = "2026-01-01T00:00:00Z"
        )
        val two = one.copy(templateName = "Two", queuedAt = "2026-01-01T00:00:01Z")
        repo.localEngine.queueWorkout(one)
        runBlocking { repo.refreshAppState() }
        val twoAdmitted = AtomicBoolean(false)
        val oneEnded = AtomicBoolean(false)
        repo.afterQueuedStartEndsForTest = { if (it == one) oneEnded.set(true) }
        repo.beforeQueuedStartEndsForTest = {
            repo.beforeQueuedStartEndsForTest = null
            repo.handleServerMessageForTest(WsInboundMessage.WorkoutQueued(two))
            repo.startQueuedWorkout()
            val deadline = System.currentTimeMillis() + 10_000
            while (System.currentTimeMillis() < deadline && !(
                    repo.uiStateFlow.value.activeTemplateName == "Two" &&
                        repo.uiStateFlow.value.sessionState.queuedWorkout == null
                    )
            ) delay(10)
            twoAdmitted.set(repo.uiStateFlow.value.sessionState.queuedWorkout == null)
        }
        try {
            repo.startQueuedWorkout()
            // Past One's finishQueuedStart: its admitted marker is noted before Two is offered again.
            awaitTrue("One's start ended") { oneEnded.get() }
        } finally {
            repo.beforeQueuedStartEndsForTest = null
            repo.afterQueuedStartEndsForTest = null
        }
        assertTrue(twoAdmitted.get(), "Two wasn't started and admitted while One's start was ending")
        assertEquals("Two", repo.uiStateFlow.value.activeTemplateName)
        val twoSession = repo.localEngine.getSessionState().activeSessionId
        val sessionsBefore = runBlocking { repo.localEngine.listSessions("u-sam", 100) }.size
        // The server offers Two again (its clear never reached it), and the lifter taps Start Queued.
        repo.handleServerMessageForTest(WsInboundMessage.WorkoutQueued(two))
        val seqBeforeSecond = repo.exerciseChangeSeqForTest()
        repo.startQueuedWorkout()
        // A start claims its request before it launches: none claimed, none can still apply.
        assertEquals(seqBeforeSecond, repo.exerciseChangeSeqForTest(), "a second start of Two claimed a request")
        assertEquals(twoSession, repo.localEngine.getSessionState().activeSessionId, "a second start of Two replaced the first")
        assertEquals(sessionsBefore, runBlocking { repo.localEngine.listSessions("u-sam", 100) }.size, "Two started twice")
        assertNull(repo.uiStateFlow.value.sessionState.queuedWorkout, "Two stayed queued")
    }

    @Test
    fun `a lifter switch closes an open rep prompt`() {
        connectWeightOff()
        val promptId = openPromptWithoutWeightOn(repo)
        repo.switchUser("u-sam")
        awaitTrue("Sam active") { repo.uiStateFlow.value.activeUser?.id == "u-sam" }
        awaitTrue("the switch closed the prompt") {
            effects.any { it is KioskEffect.DismissRepPrompt && it.promptId == promptId }
        }
        assertFalse(repo.repPromptMayStayOpen(promptId), "Alex's prompt may stay open over Sam")
    }

    /** A started repository whose prompt for Alex's Free Lift set (no session yet) is open: its id. */
    private fun openFreeLiftPromptBeforeAnySession(r: SwonalRepository, daemon: LocalDaemonFailSafeClient): String {
        r.start()
        connectWeightOff(daemon)
        assertNull(r.uiStateFlow.value.sessionState.activeSessionId)
        r.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        val promptId = effects.filterIsInstance<KioskEffect.ConfirmReps>().last().promptId
        effects.clear()
        return promptId
    }

    /** A client's start, asked until the daemon's ping-driven frame is fresh enough for its weight check. */
    private fun remoteStart(r: SwonalRepository, userId: String, templateId: String?): SwonalRepository.RemoteStart {
        var result: SwonalRepository.RemoteStart? = null
        awaitTrue("the start went ahead") {
            result = runBlocking { r.createSessionUnlessLoaded(userId, templateId) }
            result !is SwonalRepository.RemoteStart.Refused
        }
        return result!!
    }

    @Test
    fun `a client's workout start closes an open rep prompt and its count isn't logged into it`() {
        val daemon = newLocalDaemon(scope)
        val r = newRepo(scope, daemon)
        try {
            val promptId = openFreeLiftPromptBeforeAnySession(r, daemon)
            val tpl = runBlocking { r.localEngine.createTemplate("u-alex", "Bench", null, twoStepRoutine().blocks) }
            val start = remoteStart(r, "u-alex", tpl.id)
            assertTrue(start is SwonalRepository.RemoteStart.Created, "not created: $start")
            awaitTrue("the start closed the prompt") {
                effects.any { it is KioskEffect.DismissRepPrompt && it.promptId == promptId }
            }
            assertFalse(r.repPromptMayStayOpen(promptId))
            r.confirmRepCount(8, promptId)
            Thread.sleep(300) // room for a log that must not happen
            assertTrue(loggedReps.isEmpty(), "the prompt's count was logged into the client's session: $loggedReps")
        } finally {
            daemon.stop()
        }
    }

    @Test
    fun `a client's first Free Lift session closes an open rep prompt`() {
        val daemon = newLocalDaemon(scope)
        val r = newRepo(scope, daemon)
        try {
            val promptId = openFreeLiftPromptBeforeAnySession(r, daemon)
            val start = remoteStart(r, "u-alex", null)
            assertTrue(start is SwonalRepository.RemoteStart.Created, "not created: $start")
            awaitTrue("the session closed the prompt") {
                effects.any { it is KioskEffect.DismissRepPrompt && it.promptId == promptId }
            }
            assertFalse(r.repPromptMayStayOpen(promptId))
        } finally {
            daemon.stop()
        }
    }

    /**
     * Work-In (Alex and Sam, Alex lifting) on a started repository whose session A holds one set of
     * Alex's (5 reps), with a "No reps counted" prompt open for Alex's next set. [body] gets the
     * repository, the prompt's id, session A's id and a routine a client can start for Alex. Partner
     * mode is turned on only after the first set, so that set rotates no one and the prompt is Alex's.
     */
    private fun withWorkInPrompt(body: (r: SwonalRepository, promptId: String, sessionA: String, templateId: String) -> Unit) {
        val daemon = newLocalDaemon(scope)
        val r = newRepo(scope, daemon)
        try {
            r.start()
            connectWeightOff(daemon)
            val promptId = openPromptWithoutWeightOn(r)
            val sessionA = r.localEngine.getSessionState().activeSessionId!!
            r.localEngine.setPartnerMode(true, listOf("u-alex", "u-sam"))
            val s = r.localEngine.getSessionState()
            assertTrue(s.partnerModeEnabled)
            assertEquals("u-alex", s.activeUserId)
            assertEquals(0, s.activePartnerIndex)
            val tpl = runBlocking { r.localEngine.createTemplate("u-alex", "Bench", null, twoStepRoutine().blocks) }
            body(r, promptId, sessionA, tpl.id)
        } finally {
            r.localEngine.beforeWorkInRotationForTest = null
            r.beforeConfirmedCountSaveForTest = null
            r.beforeSetWeightForTest = null
            r.beforeLogSetFinishForTest = null
            daemon.stop()
        }
    }

    /**
     * As [remoteStart], from inside a hook of a running log, where an assertion would only be caught
     * as a failed log: null if the start never went ahead.
     */
    private suspend fun remoteStartInHook(r: SwonalRepository, userId: String, templateId: String?): SwonalRepository.RemoteStart? {
        val deadline = System.currentTimeMillis() + 15_000L
        while (System.currentTimeMillis() < deadline) {
            val result = r.createSessionUnlessLoaded(userId, templateId)
            if (result !is SwonalRepository.RemoteStart.Refused) return result
            delay(20)
        }
        return null
    }

    private fun logSetMutexOf(r: SwonalRepository): Mutex =
        SwonalRepository::class.java.getDeclaredField("logSetMutex").apply { isAccessible = true }.get(r) as Mutex

    private fun repsIn(r: SwonalRepository, sessionId: String): List<Int> =
        runBlocking { r.localEngine.db.getSessionWithLogs(sessionId) }!!.setLogs.map { it.repsCompleted }

    @Test
    fun `with Work-In, a client's workout start before a confirmed count's last check saves nothing and rotates no one`() =
        withWorkInPrompt { r, promptId, sessionA, templateId ->
            val started = AtomicReference<SwonalRepository.RemoteStart?>(null)
            val startRan = CountDownLatch(1)
            val rotationReached = AtomicBoolean(false)
            val weightSends = AtomicInteger(0)
            r.localEngine.beforeWorkInRotationForTest = { rotationReached.set(true) }
            r.beforeSetWeightForTest = { weightSends.incrementAndGet() }
            // The confirmed count's log holds the set-log lock and its session (A) is ready; its last
            // check (stillValidAtSave, under telemetryLock) has not run yet. A phone starts a workout
            // for Alex now (session B): same lifter, so only the session tells the two sets apart.
            // The start ends the set shown, which both the last check and the claim check after it
            // then refuse.
            r.beforeConfirmedCountSaveForTest = {
                r.beforeConfirmedCountSaveForTest = null
                try {
                    started.set(remoteStartInHook(r, "u-alex", templateId))
                } finally {
                    startRan.countDown()
                }
            }
            r.confirmRepCount(8, promptId)
            assertTrue(startRan.await(20, TimeUnit.SECONDS), "the log never reached its last check")
            val mutex = logSetMutexOf(r)
            awaitTrue("the log finished") { !mutex.isLocked }

            val start = started.get()
            assertTrue(start is SwonalRepository.RemoteStart.Created, "the start did not go ahead: $start")
            val sessionB = (start as SwonalRepository.RemoteStart.Created).session.id
            assertNotEquals(sessionA, sessionB)
            assertEquals(listOf(5), repsIn(r, sessionA), "Alex's prompted count was saved into session A")
            assertEquals(emptyList<Int>(), repsIn(r, sessionB), "Alex's prompted count was saved into the new session")
            assertEquals(listOf(5), loggedReps.toList())
            assertFalse(rotationReached.get(), "a set was saved")
            val s = r.localEngine.getSessionState()
            assertEquals(sessionB, s.activeSessionId)
            assertEquals("u-alex", s.activeUserId, "the Work-In turn rotated")
            assertEquals(0, s.activePartnerIndex, "the Work-In turn rotated")
            assertEquals(0, weightSends.get(), "a weight was sent")
            awaitTrue("the kiosk saying nothing was logged") {
                effects.any { it is KioskEffect.ShowMessage && it.message.contains("Nothing was logged") }
            }
        }

    @Test
    fun `with Work-In, a client's workout start while a confirmed count saves keeps the set in its session and rotates no one`() =
        withWorkInPrompt { r, promptId, sessionA, templateId ->
            val started = AtomicReference<SwonalRepository.RemoteStart?>(null)
            val startRan = CountDownLatch(1)
            val logFinishing = CountDownLatch(1)
            val weightSends = AtomicInteger(0)
            r.beforeSetWeightForTest = { weightSends.incrementAndGet() }
            r.beforeLogSetFinishForTest = { logFinishing.countDown() }
            // The confirmed count passed its last check and its set is saved in session A; the
            // engine's Work-In rotation is next. A phone starts a workout for Alex now (session B).
            r.localEngine.beforeWorkInRotationForTest = {
                r.localEngine.beforeWorkInRotationForTest = null
                try {
                    started.set(remoteStartInHook(r, "u-alex", templateId))
                } finally {
                    startRan.countDown()
                }
            }
            r.confirmRepCount(8, promptId)
            assertTrue(startRan.await(20, TimeUnit.SECONDS), "the log never reached the Work-In rotation")
            assertTrue(logFinishing.await(20, TimeUnit.SECONDS), "the log did not finish with its set saved")
            val mutex = logSetMutexOf(r)
            awaitTrue("the log finished") { !mutex.isLocked }

            val start = started.get()
            assertTrue(start is SwonalRepository.RemoteStart.Created, "the start did not go ahead: $start")
            val sessionB = (start as SwonalRepository.RemoteStart.Created).session.id
            assertNotEquals(sessionA, sessionB)
            assertEquals(listOf(5, 8), repsIn(r, sessionA), "Alex's prompted count is not in session A")
            assertEquals(emptyList<Int>(), repsIn(r, sessionB), "Alex's prompted count went into the new session")
            awaitTrue("the set's broadcast") { loggedReps.toList() == listOf(5, 8) }
            val s = r.localEngine.getSessionState()
            assertEquals(sessionB, s.activeSessionId)
            assertEquals("u-alex", s.activeUserId, "session A's set rotated session B's lifter")
            assertEquals(0, s.activePartnerIndex, "session A's set rotated session B's lifter")
            assertEquals(0, weightSends.get(), "a weight was sent for session A's set")
        }

    @Test
    fun `a Log Set tap between a client's complete route and the engine's completion logs nothing`() {
        // Started (as on the Tonal), so the daemon's frames count as fresh for the route's weight check.
        val daemon = newLocalDaemon(scope)
        val r = newRepo(scope, daemon)
        try {
            r.start()
            connectWeightOff(daemon)
            r.logCompletedSet(5) // first set: creates the session
            awaitTrue("first set logged") { loggedReps == listOf(5) }
            val sessionId = r.uiStateFlow.value.sessionState.activeSessionId!!
            listOf(0 to true, 3 to true, 0 to false).forEach { (reps, on) ->
                r.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = on, repCount = reps))
            }
            assertEquals(3, r.setRepCountFlow.value)
            effects.clear()

            // The route has left the session (no active session, in the UI or the engine) but the
            // engine has not completed it yet: the lifter taps Log Set right then, and it is handled
            // before the engine goes on.
            val tapHandled = AtomicBoolean(false)
            val heldAtTap = AtomicInteger(-1)
            r.afterRemoteFinishCommitForTest = {
                heldAtTap.set(r.setRepCountFlow.value)
                r.logCompletedSet()
                awaitTrue("the tap was handled") {
                    loggedReps.size > 1 || effects.any { it is KioskEffect.ConfirmReps }
                }
                tapHandled.set(true)
            }
            var result: SwonalRepository.RemoteFinish? = null
            awaitTrue("the complete route went ahead") {
                result = runBlocking { r.completeSessionUnlessLoaded(sessionId) }
                result !is SwonalRepository.RemoteFinish.Refused
            }
            assertTrue(result is SwonalRepository.RemoteFinish.Completed, "not completed: $result")
            assertTrue(tapHandled.get(), "the tap did not land between the commit and the completion")
            Thread.sleep(200)
            assertEquals(listOf(5), loggedReps, "the finished workout's reps were logged into a new session")
            assertEquals(0, heldAtTap.get(), "the finished workout's reps were still held when the tap landed")
            assertEquals(0, r.setRepCountFlow.value)
        } finally {
            daemon.stop()
        }
    }

    @Test
    fun `a client's complete route whose completion write fails leaves the workout active`() {
        val daemon = newLocalDaemon(scope)
        val r = newRepo(scope, daemon)
        try {
            r.start()
            connectWeightOff(daemon)
            r.logCompletedSet(5) // first set: creates the session
            awaitTrue("first set logged") { loggedReps == listOf(5) }
            val sessionId = r.uiStateFlow.value.sessionState.activeSessionId!!
            // The workout has an exercise and a rest countdown running.
            val restEndsAt = System.currentTimeMillis() + 60_000L
            r.localEngine.setActiveSession(sessionId, "ex-1")
            r.localEngine.setRestTimer(restEndsAt)
            awaitTrue("the rest timer reached the kiosk") { r.uiStateFlow.value.sessionState.restTimerEndsAt == restEndsAt }

            // After the route has left the session, the completion write fails (a SQLite error).
            r.afterRemoteFinishCommitForTest = {
                r.localDb.withTx {
                    it.execSQL(
                        "CREATE TRIGGER IF NOT EXISTS fail_complete BEFORE UPDATE ON workout_sessions " +
                            "BEGIN SELECT RAISE(ABORT, 'disk I/O error'); END"
                    )
                }
                completionTriggerInstalled.set(true)
            }
            var thrown: Throwable? = null
            awaitTrue("the complete route went ahead") {
                val result = try {
                    runBlocking { r.completeSessionUnlessLoaded(sessionId) }
                } catch (e: Exception) {
                    thrown = e
                    null
                }
                result !is SwonalRepository.RemoteFinish.Refused
            }
            assertInjectedWriteFailure(thrown)
            assertEquals(sessionId, r.localEngine.getSessionState().activeSessionId, "the engine dropped the unfinished workout")
            assertEquals(sessionId, r.uiStateFlow.value.sessionState.activeSessionId, "the kiosk stopped showing the unfinished workout")
            val engine = r.localEngine.getSessionState()
            assertEquals("ex-1", engine.activeExerciseId, "the engine dropped the unfinished workout's exercise")
            assertEquals(restEndsAt, engine.restTimerEndsAt, "the engine dropped the unfinished workout's rest timer")
            awaitTrue("the kiosk shows the workout's exercise and rest timer again") {
                val shown = r.uiStateFlow.value.sessionState
                shown.activeSessionId == sessionId && shown.activeExerciseId == "ex-1" && shown.restTimerEndsAt == restEndsAt
            }
        } finally {
            daemon.stop()
        }
    }

    @Test
    fun `a client's complete route cancelled after leaving the session still saves the completion`() {
        val daemon = newLocalDaemon(scope)
        val r = newRepo(scope, daemon)
        try {
            r.start()
            connectWeightOff(daemon)
            r.logCompletedSet(5) // first set: creates the session
            awaitTrue("first set logged") { loggedReps == listOf(5) }
            val sessionId = r.uiStateFlow.value.sessionState.activeSessionId!!
            val restEndsAt = System.currentTimeMillis() + 60_000L
            r.localEngine.setActiveSession(sessionId, "ex-1")
            r.localEngine.setRestTimer(restEndsAt)
            awaitTrue("the rest timer reached the kiosk") { r.uiStateFlow.value.sessionState.restTimerEndsAt == restEndsAt }

            // After the route has left the session, its caller is cancelled before the completion write.
            val hookRan = AtomicBoolean(false)
            r.afterRemoteFinishCommitForTest = {
                hookRan.set(true)
                currentCoroutineContext().job.cancel()
            }
            var cancelled: kotlinx.coroutines.CancellationException? = null
            awaitTrue("the complete route went ahead") {
                val result = try {
                    runBlocking { r.completeSessionUnlessLoaded(sessionId) }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    cancelled = e // the cancellation reaching the caller
                    null
                }
                result !is SwonalRepository.RemoteFinish.Refused
            }
            assertTrue(hookRan.get(), "the route never reached its post-take step, so nothing was cancelled there")
            assertNotNull(cancelled, "the caller's cancellation did not reach it")
            // The kiosk and the DB agree the workout is finished: the write was not cancelled.
            val stored = runBlocking { r.localDb.getSessionWithLogs(sessionId) }!!
            assertNotNull(stored.completedAt, "the cancelled route left the workout unfinished in the DB")
            assertNull(r.localEngine.getSessionState().activeSessionId, "the engine still holds the finished workout")
            assertNull(r.uiStateFlow.value.sessionState.activeSessionId, "the kiosk still shows the finished workout")
        } finally {
            daemon.stop()
        }
    }

    @Test
    fun `a client's complete route whose write fails leaves a session started meanwhile as it is`() {
        val daemon = newLocalDaemon(scope)
        val r = newRepo(scope, daemon)
        try {
            r.start()
            connectWeightOff(daemon)
            r.logCompletedSet(5) // first set: creates the session
            awaitTrue("first set logged") { loggedReps == listOf(5) }
            val sessionId = r.uiStateFlow.value.sessionState.activeSessionId!!
            r.localEngine.setActiveSession(sessionId, "ex-1")
            r.localEngine.setRestTimer(System.currentTimeMillis() + 60_000L)

            // After the route has left the session, another session starts (no rest timer yet), then
            // the completion write fails.
            r.afterRemoteFinishCommitForTest = {
                r.localEngine.setActiveSession("S2", "ex-2")
                r.localDb.withTx {
                    it.execSQL(
                        "CREATE TRIGGER IF NOT EXISTS fail_complete BEFORE UPDATE ON workout_sessions " +
                            "BEGIN SELECT RAISE(ABORT, 'disk I/O error'); END"
                    )
                }
                completionTriggerInstalled.set(true)
            }
            val putBackRan = AtomicBoolean(false)
            r.beforePutBackUiForTest = { putBackRan.set(true) }
            var thrown: Throwable? = null
            awaitTrue("the complete route went ahead") {
                val result = try {
                    runBlocking { r.completeSessionUnlessLoaded(sessionId) }
                } catch (e: Exception) {
                    thrown = e
                    null
                }
                result !is SwonalRepository.RemoteFinish.Refused
            }
            assertInjectedWriteFailure(thrown)
            assertTrue(putBackRan.get(), "the failed finish never put its session back")
            val engine = r.localEngine.getSessionState()
            assertEquals("S2", engine.activeSessionId, "the failed finish overwrote the newer session")
            assertEquals("ex-2", engine.activeExerciseId)
            assertEquals(null, engine.restTimerEndsAt, "the failed finish gave the newer session its rest timer")
        } finally {
            daemon.stop()
        }
    }

    @Test
    fun `a client's complete route whose write fails never shows the old workout over one started meanwhile`() {
        val daemon = newLocalDaemon(scope)
        val r = newRepo(scope, daemon)
        try {
            r.start()
            connectWeightOff(daemon)
            r.logCompletedSet(5) // first set: creates the session
            awaitTrue("first set logged") { loggedReps == listOf(5) }
            val sessionId = r.uiStateFlow.value.sessionState.activeSessionId!!

            // The engine-to-kiosk session mirror is held once armed, so the kiosk's copy shows exactly
            // what the failed finish leaves it, before the mirror brings the newer session.
            val armed = AtomicBoolean(false)
            val release = CountDownLatch(1)
            r.sessionMirrorForTest = { apply ->
                if (armed.get()) release.await(5, TimeUnit.SECONDS)
                apply()
            }
            // After the route has left the session, another session starts in the engine only, then
            // the completion write fails.
            r.afterRemoteFinishCommitForTest = {
                armed.set(true)
                r.localEngine.setActiveSession("S2", "ex-2")
                r.localDb.withTx {
                    it.execSQL(
                        "CREATE TRIGGER IF NOT EXISTS fail_complete BEFORE UPDATE ON workout_sessions " +
                            "BEGIN SELECT RAISE(ABORT, 'disk I/O error'); END"
                    )
                }
                completionTriggerInstalled.set(true)
            }
            val putBackRan = AtomicBoolean(false)
            r.beforePutBackUiForTest = { putBackRan.set(true) }
            var thrown: Throwable? = null
            awaitTrue("the complete route went ahead") {
                val result = try {
                    runBlocking { r.completeSessionUnlessLoaded(sessionId) }
                } catch (e: Exception) {
                    thrown = e
                    null
                }
                result !is SwonalRepository.RemoteFinish.Refused
            }
            assertInjectedWriteFailure(thrown)
            assertTrue(putBackRan.get(), "the failed finish never put its session back")
            assertNotEquals(
                sessionId,
                r.uiStateFlow.value.sessionState.activeSessionId,
                "the failed finish showed the old workout over the newer one"
            )
            assertEquals("S2", r.localEngine.getSessionState().activeSessionId)

            armed.set(false)
            release.countDown()
            awaitTrue("the mirror shows the newer session") {
                r.uiStateFlow.value.sessionState.activeSessionId == "S2"
            }
        } finally {
            r.beforePutBackUiForTest = null
            r.sessionMirrorForTest = null
            daemon.stop()
        }
    }

    /**
     * [thrown] is the completion write's failure the test's trigger injects, not any other error: a
     * SQLite error, once the trigger was installed (the hook ran to its end). Its message can't be
     * checked: android.database.SQLException is a stub in unit tests.
     */
    private fun assertInjectedWriteFailure(thrown: Throwable?) {
        assertTrue(completionTriggerInstalled.get(), "the failing-write trigger was never installed: $thrown")
        assertTrue(thrown is androidx.sqlite.SQLiteException, "not the injected write failure: $thrown")
    }

    @Test
    fun `a client's failed finish never shows the old workout over one activated before its put-back is decided`() {
        val daemon = newLocalDaemon(scope)
        val r = newRepo(scope, daemon)
        try {
            r.start()
            connectWeightOff(daemon)
            r.logCompletedSet(5) // first set: creates the session
            awaitTrue("first set logged") { loggedReps == listOf(5) }
            val sessionId = r.uiStateFlow.value.sessionState.activeSessionId!!

            // The engine-to-kiosk session mirror is held once armed, so the kiosk's copy shows exactly
            // what the failed finish leaves it.
            val armed = AtomicBoolean(false)
            val release = CountDownLatch(1)
            r.sessionMirrorForTest = { apply ->
                if (armed.get()) release.await(5, TimeUnit.SECONDS)
                apply()
            }
            r.afterRemoteFinishCommitForTest = {
                armed.set(true)
                r.localDb.withTx {
                    it.execSQL(
                        "CREATE TRIGGER IF NOT EXISTS fail_complete BEFORE UPDATE ON workout_sessions " +
                            "BEGIN SELECT RAISE(ABORT, 'disk I/O error'); END"
                    )
                }
                completionTriggerInstalled.set(true)
            }
            // After the engine has the old session back, another session is activated (as a Free Lift
            // first set's new session is, without telemetryLock) before the kiosk's copy is put back.
            r.beforePutBackUiForTest = { r.localEngine.setActiveSession("S2", "ex-2") }
            var thrown: Throwable? = null
            awaitTrue("the complete route went ahead") {
                val result = try {
                    runBlocking { r.completeSessionUnlessLoaded(sessionId) }
                } catch (e: Exception) {
                    thrown = e
                    null
                }
                result !is SwonalRepository.RemoteFinish.Refused
            }
            assertInjectedWriteFailure(thrown)
            assertNotEquals(
                sessionId,
                r.uiStateFlow.value.sessionState.activeSessionId,
                "the failed finish showed the old workout over one activated before its put-back"
            )
            assertEquals("S2", r.localEngine.getSessionState().activeSessionId)

            armed.set(false)
            release.countDown()
            awaitTrue("the mirror shows the newer session") {
                r.uiStateFlow.value.sessionState.activeSessionId == "S2"
            }
        } finally {
            r.beforePutBackUiForTest = null
            r.sessionMirrorForTest = null
            daemon.stop()
        }
    }

    @Test
    fun `an activation racing a client's failed finish waits until its put-back has written the kiosk's copy`() {
        val daemon = newLocalDaemon(scope)
        val r = newRepo(scope, daemon)
        try {
            r.start()
            connectWeightOff(daemon)
            r.logCompletedSet(5) // first set: creates the session
            awaitTrue("first set logged") { loggedReps == listOf(5) }
            val sessionId = r.uiStateFlow.value.sessionState.activeSessionId!!

            // The engine-to-kiosk session mirror is held once armed, so the kiosk's copy shows exactly
            // what the put-back wrote until the mirror is released.
            val armed = AtomicBoolean(false)
            val release = CountDownLatch(1)
            r.sessionMirrorForTest = { apply ->
                if (armed.get()) release.await(5, TimeUnit.SECONDS)
                apply()
            }
            r.afterRemoteFinishCommitForTest = {
                armed.set(true)
                r.localDb.withTx {
                    it.execSQL(
                        "CREATE TRIGGER IF NOT EXISTS fail_complete BEFORE UPDATE ON workout_sessions " +
                            "BEGIN SELECT RAISE(ABORT, 'disk I/O error'); END"
                    )
                }
                completionTriggerInstalled.set(true)
            }
            // Inside the put-back's engine-locked step (the engine has the old session back, so it is
            // kept): an activation starts on another thread, as a Free Lift first set's new session
            // does without telemetryLock. It must wait on the engine's state lock until the kiosk's
            // copy is written.
            var activation: Thread? = null
            val hookRan = AtomicBoolean(false)
            val activationBlockedThroughHook = AtomicBoolean(false)
            val uiWhenActivationReturned = AtomicReference<String?>(null)
            r.insidePutBackLockedForTest = {
                if (hookRan.compareAndSet(false, true)) {
                    val t = Thread {
                        r.localEngine.setActiveSession("S2", "ex-2")
                        uiWhenActivationReturned.set(r.uiStateFlow.value.sessionState.activeSessionId)
                    }
                    activation = t
                    t.start()
                    // setActiveSession enters no monitor but the engine's state lock, which this hook
                    // holds: BLOCKED means the activation is waiting on it. Still waiting when the
                    // put-back goes on to its UI write.
                    val deadline = System.currentTimeMillis() + 5_000L
                    while (t.state != Thread.State.BLOCKED && System.currentTimeMillis() < deadline) Thread.sleep(5)
                    activationBlockedThroughHook.set(t.state == Thread.State.BLOCKED)
                }
            }
            var thrown: Throwable? = null
            awaitTrue("the complete route went ahead") {
                val result = try {
                    runBlocking { r.completeSessionUnlessLoaded(sessionId) }
                } catch (e: Exception) {
                    thrown = e
                    null
                }
                result !is SwonalRepository.RemoteFinish.Refused
            }
            assertInjectedWriteFailure(thrown)
            assertTrue(hookRan.get(), "the put-back did not reach its engine-locked UI write")
            val t = activation!!
            t.join(5_000)
            assertFalse(t.isAlive, "the activation never returned")
            assertTrue(activationBlockedThroughHook.get(), "the activation did not wait for the put-back's lock")
            // The put-back's write (the old session, which the engine had when it decided) was in place
            // before the activation returned; the held mirror has not replaced it since.
            assertEquals(sessionId, uiWhenActivationReturned.get(), "the activation returned before the put-back's UI write")
            assertEquals("S2", r.localEngine.getSessionState().activeSessionId)

            armed.set(false)
            release.countDown()
            awaitTrue("the mirror shows the newer session") {
                r.uiStateFlow.value.sessionState.activeSessionId == "S2"
            }
        } finally {
            r.insidePutBackLockedForTest = null
            r.sessionMirrorForTest = null
            daemon.stop()
        }
    }

    @Test
    fun `a client's complete route for a deleted workout does not bring it back as active`() {
        val daemon = newLocalDaemon(scope)
        val r = newRepo(scope, daemon)
        try {
            val sessionId = activeWorkout(r, daemon)
            // Deleted (a sync pull, an edit on another device) while still the shown workout.
            runBlocking {
                r.localDb.withDb { c ->
                    c.prepare("UPDATE workout_sessions SET deleted_at_ms = 1 WHERE id = ?").useStmt { s ->
                        s.bindText(1, sessionId)
                        s.step()
                    }
                }
            }
            var result: SwonalRepository.RemoteFinish? = null
            awaitTrue("the complete route went ahead") {
                result = runBlocking { r.completeSessionUnlessLoaded(sessionId) }
                result !is SwonalRepository.RemoteFinish.Refused
            }
            assertEquals(SwonalRepository.RemoteFinish.NotFound, result)
            assertNull(r.localEngine.getSessionState().activeSessionId, "the deleted workout came back in the engine")
            assertNull(r.uiStateFlow.value.sessionState.activeSessionId, "the deleted workout came back on the kiosk")
        } finally {
            daemon.stop()
        }
    }

    private suspend fun failCompletionWrites(r: SwonalRepository) = r.localDb.withTx {
        it.execSQL(
            "CREATE TRIGGER IF NOT EXISTS fail_complete BEFORE UPDATE ON workout_sessions " +
                "BEGIN SELECT RAISE(ABORT, 'disk I/O error'); END"
        )
    }

    private suspend fun allowCompletionWrites(r: SwonalRepository) = r.localDb.withTx {
        it.execSQL("DROP TRIGGER IF EXISTS fail_complete")
    }

    /** Runs [sessionId]'s client finish (expected to fail its write) and returns what it threw. */
    private fun failedRemoteFinish(r: SwonalRepository, sessionId: String): Exception {
        var thrown: Exception? = null
        awaitTrue("the complete route went ahead") {
            val result = try {
                runBlocking { r.completeSessionUnlessLoaded(sessionId) }
            } catch (e: androidx.sqlite.SQLiteException) {
                thrown = e
                null
            }
            result !is SwonalRepository.RemoteFinish.Refused
        }
        return thrown ?: throw AssertionError("the failed write did not reach the route")
    }

    /** A Free Lift workout with an exercise and a rest countdown, shown on the kiosk. */
    private fun activeWorkout(r: SwonalRepository, daemon: LocalDaemonFailSafeClient): String {
        r.start()
        connectWeightOff(daemon)
        r.logCompletedSet(5) // first set: creates the session
        awaitTrue("first set logged") { loggedReps == listOf(5) }
        val sessionId = r.uiStateFlow.value.sessionState.activeSessionId!!
        val restEndsAt = System.currentTimeMillis() + 60_000L
        r.localEngine.setActiveSession(sessionId, "ex-1")
        r.localEngine.setRestTimer(restEndsAt)
        awaitTrue("the rest timer reached the kiosk") { r.uiStateFlow.value.sessionState.restTimerEndsAt == restEndsAt }
        return sessionId
    }

    @Test
    fun `a client's failed finish never brings back a workout another finish completed meanwhile`() {
        val daemon = newLocalDaemon(scope)
        val r = newRepo(scope, daemon)
        try {
            val sessionId = activeWorkout(r, daemon)
            r.afterRemoteFinishCommitForTest = {
                r.afterRemoteFinishCommitForTest = null
                failCompletionWrites(r)
            }
            // A's write has failed; before A puts the session back, a second finish of the same
            // session (a phone retrying) completes it.
            var second: SwonalRepository.RemoteFinish? = null
            r.beforePutBackForTest = {
                r.beforePutBackForTest = null
                allowCompletionWrites(r)
                second = r.completeSessionUnlessLoaded(sessionId)
            }
            failedRemoteFinish(r, sessionId)
            assertTrue(second is SwonalRepository.RemoteFinish.Completed, "the second finish did not complete: $second")
            assertNotNull(runBlocking { r.localDb.getSessionWithLogs(sessionId) }!!.completedAt)
            val engine = r.localEngine.getSessionState()
            assertNull(engine.activeSessionId, "the engine made the finished workout active again")
            assertNull(engine.restTimerEndsAt, "the engine brought back the finished workout's rest timer")
            assertNull(r.uiStateFlow.value.sessionState.activeSessionId, "the kiosk shows the finished workout again")
        } finally {
            r.beforePutBackForTest = null
            daemon.stop()
        }
    }

    @Test
    fun `a client's failed finish never brings back a workout only the kiosk showed once another finish completed it`() {
        val daemon = newLocalDaemon(scope)
        val r = newRepo(scope, daemon)
        try {
            val sessionId = activeWorkout(r, daemon)
            // Only the kiosk's copy has the session: the engine left it and the mirror is held.
            val dropMirror = AtomicBoolean(true)
            r.sessionMirrorForTest = { apply -> if (!dropMirror.get()) apply() }
            r.localEngine.clearActiveSessionIf(sessionId)
            assertEquals(sessionId, r.uiStateFlow.value.sessionState.activeSessionId)
            r.afterRemoteFinishCommitForTest = {
                r.afterRemoteFinishCommitForTest = null
                failCompletionWrites(r)
            }
            var second: SwonalRepository.RemoteFinish? = null
            r.beforePutBackForTest = {
                r.beforePutBackForTest = null
                allowCompletionWrites(r)
                second = r.completeSessionUnlessLoaded(sessionId)
            }
            failedRemoteFinish(r, sessionId)
            assertTrue(second is SwonalRepository.RemoteFinish.Completed, "the second finish did not complete: $second")
            assertNull(r.localEngine.getSessionState().activeSessionId)
            assertNull(r.uiStateFlow.value.sessionState.activeSessionId, "the kiosk shows the finished workout again")
        } finally {
            r.sessionMirrorForTest = null
            r.beforePutBackForTest = null
            daemon.stop()
        }
    }

    @Test
    fun `a client's failed finish still puts its workout back when another session is finished meanwhile`() {
        val daemon = newLocalDaemon(scope)
        val r = newRepo(scope, daemon)
        try {
            val sessionId = activeWorkout(r, daemon)
            // Another lifter's open session, not the active one.
            val otherId = runBlocking { r.localDb.createSession("u-sam", null) }.id
            assertNotEquals(otherId, r.localEngine.getSessionState().activeSessionId)
            r.afterRemoteFinishCommitForTest = {
                r.afterRemoteFinishCommitForTest = null
                failCompletionWrites(r)
            }
            // A's write has failed; before A puts the session back, another phone finishes that
            // other session: it has nothing to do with this workout.
            var other: SwonalRepository.RemoteFinish? = null
            r.beforePutBackForTest = {
                r.beforePutBackForTest = null
                allowCompletionWrites(r)
                other = r.completeSessionUnlessLoaded(otherId)
            }
            failedRemoteFinish(r, sessionId)
            assertTrue(other is SwonalRepository.RemoteFinish.Completed, "the other session's finish did not complete: $other")
            assertNotNull(runBlocking { r.localDb.getSessionWithLogs(otherId) }!!.completedAt)
            assertNull(runBlocking { r.localDb.getSessionWithLogs(sessionId) }!!.completedAt)
            assertEquals(sessionId, r.localEngine.getSessionState().activeSessionId, "the open workout was not put back")
            assertEquals(sessionId, r.uiStateFlow.value.sessionState.activeSessionId, "the kiosk no longer shows the open workout")
        } finally {
            r.beforePutBackForTest = null
            daemon.stop()
        }
    }

    @Test
    fun `a client's failed finish keeps a Skip Rest made while it was saving`() {
        val daemon = newLocalDaemon(scope)
        val r = newRepo(scope, daemon)
        try {
            val sessionId = activeWorkout(r, daemon)
            // The route has taken the session; the lifter skips rest, then the write fails.
            r.afterRemoteFinishCommitForTest = {
                r.afterRemoteFinishCommitForTest = null
                r.skipRestTimer()
                failCompletionWrites(r)
            }
            failedRemoteFinish(r, sessionId)
            val engine = r.localEngine.getSessionState()
            assertEquals(sessionId, engine.activeSessionId, "the open workout was not put back")
            assertNull(engine.restTimerEndsAt, "the put-back brought back the rest timer the lifter skipped")
            val ui = r.uiStateFlow.value
            assertEquals(sessionId, ui.sessionState.activeSessionId, "the kiosk no longer shows the open workout")
            assertNull(ui.sessionState.restTimerEndsAt, "the kiosk shows the skipped rest timer again")
            Thread.sleep(600) // a few rest-loop ticks: a timer brought back would count down again
            assertEquals(0, r.uiStateFlow.value.restSecondsRemaining, "the skipped countdown is running again")
        } finally {
            daemon.stop()
        }
    }

    /**
     * Two client finishes of the same workout (a phone retrying) whose writes both fail: the first
     * took the session, the second found nothing left to take. Whichever fails first, the workout
     * ends up active again with its exercise and rest timer. [secondFailsFirst] picks the order.
     */
    private fun overlappingFailedFinishes(secondFailsFirst: Boolean) {
        val daemon = newLocalDaemon(scope)
        val r = newRepo(scope, daemon)
        try {
            val sessionId = activeWorkout(r, daemon)
            val restEndsAt = r.localEngine.getSessionState().restTimerEndsAt
            runBlocking { failCompletionWrites(r) }
            val firstTook = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            r.afterRemoteFinishCommitForTest = {
                r.afterRemoteFinishCommitForTest = null
                firstTook.countDown()
                releaseFirst.await(10, TimeUnit.SECONDS)
            }
            val firstThrew = AtomicReference<Throwable?>()
            val first = Thread { firstThrew.set(failedRemoteFinish(r, sessionId)) }.apply { start() }
            assertTrue(firstTook.await(10, TimeUnit.SECONDS), "the first finish did not take the session")
            if (secondFailsFirst) {
                // Not shown any more, so the second finish is never refused: it goes ahead at once.
                failedRemoteFinish(r, sessionId)
                releaseFirst.countDown()
                first.join(10_000)
            } else {
                // The second finish waits before its put-back until the first has failed and finished.
                r.beforePutBackForTest = {
                    r.beforePutBackForTest = null
                    releaseFirst.countDown()
                    first.join(10_000)
                }
                failedRemoteFinish(r, sessionId)
            }
            assertNotNull(firstThrew.get(), "the first finish did not fail")
            assertNull(runBlocking { r.localDb.getSessionWithLogs(sessionId) }!!.completedAt)
            val engine = r.localEngine.getSessionState()
            assertEquals(sessionId, engine.activeSessionId, "the open workout was not put back")
            assertEquals("ex-1", engine.activeExerciseId)
            assertEquals(restEndsAt, engine.restTimerEndsAt, "the workout lost its rest timer")
            assertEquals(sessionId, r.uiStateFlow.value.sessionState.activeSessionId, "the kiosk no longer shows the open workout")
        } finally {
            r.afterRemoteFinishCommitForTest = null
            r.beforePutBackForTest = null
            daemon.stop()
        }
    }

    @Test
    fun `two failed client finishes of one workout put it back when the later one fails first`() =
        overlappingFailedFinishes(secondFailsFirst = true)

    @Test
    fun `two failed client finishes of one workout put it back when the earlier one fails first`() =
        overlappingFailedFinishes(secondFailsFirst = false)

    @Test
    fun `a client's failed finish yields to the kiosk's Finish tapped meanwhile`() {
        val daemon = newLocalDaemon(scope)
        val r = newRepo(scope, daemon)
        try {
            val sessionId = activeWorkout(r, daemon)
            val finished = CountDownLatch(1)
            r.afterFinishWorkoutForTest = { finished.countDown() }
            // After the route has left the session, the lifter taps Finish; then the write fails.
            r.afterRemoteFinishCommitForTest = {
                r.finishWorkout()
                assertTrue(finished.await(10, TimeUnit.SECONDS), "the kiosk's Finish did not run")
                failCompletionWrites(r)
            }
            failedRemoteFinish(r, sessionId)
            assertEquals(0L, finished.count)
            val engine = r.localEngine.getSessionState()
            assertNull(engine.activeSessionId, "the failed finish undid the lifter's Finish")
            assertNull(engine.restTimerEndsAt, "the failed finish brought back the rest timer the Finish ended")
            assertNull(r.uiStateFlow.value.sessionState.activeSessionId, "the kiosk shows the workout the lifter finished")
        } finally {
            r.afterFinishWorkoutForTest = null
            daemon.stop()
        }
    }

    @Test
    fun `a client's failed finish leaves a workout whose row was completed meanwhile finished`() {
        val daemon = newLocalDaemon(scope)
        val r = newRepo(scope, daemon)
        try {
            val sessionId = activeWorkout(r, daemon)
            // After the route has left the session, its row is completed by another path (as a sync
            // pull merges a completion), then this route's write fails.
            val hookRan = AtomicBoolean(false)
            r.afterRemoteFinishCommitForTest = {
                r.localDb.markSessionCompleted(sessionId)
                failCompletionWrites(r)
                hookRan.set(true)
            }
            failedRemoteFinish(r, sessionId)
            assertTrue(hookRan.get())
            assertNull(r.localEngine.getSessionState().activeSessionId, "the engine made the completed workout active again")
            assertNull(r.uiStateFlow.value.sessionState.activeSessionId, "the kiosk shows the completed workout again")
        } finally {
            daemon.stop()
        }
    }

    @Test
    fun `a client's complete route that fails after the completion is saved leaves the workout finished`() {
        val daemon = newLocalDaemon(scope)
        val r = newRepo(scope, daemon)
        try {
            r.start()
            connectWeightOff(daemon)
            r.logCompletedSet(5) // first set: creates the session
            awaitTrue("first set logged") { loggedReps == listOf(5) }
            val sessionId = r.uiStateFlow.value.sessionState.activeSessionId!!

            // The completion is saved, then a listener after it fails.
            r.sessionCompletedListener = { throw IllegalStateException("listener failed") }
            var thrown: Throwable? = null
            awaitTrue("the complete route went ahead") {
                val result = try {
                    runBlocking { r.completeSessionUnlessLoaded(sessionId) }
                } catch (e: Exception) {
                    thrown = e
                    null
                }
                result !is SwonalRepository.RemoteFinish.Refused
            }
            assertTrue(thrown is IllegalStateException, "the listener's failure did not reach the route: $thrown")
            assertEquals(null, r.localEngine.getSessionState().activeSessionId, "a finished workout was made active again")
            assertEquals(null, r.uiStateFlow.value.sessionState.activeSessionId, "a finished workout is shown as active again")
        } finally {
            daemon.stop()
        }
    }

    @Test
    fun `confirmation queued before the set was logged elsewhere logs nothing`() {
        val executor = Executors.newSingleThreadExecutor()
        val gatedScope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
        val daemon = newLocalDaemon(gatedScope)
        try {
            val r = newRepo(gatedScope, daemon)
            connectWeightOff(daemon)
            r.logCompletedSet()
            awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
            val release = holdThread(gatedScope)

            r.confirmRepCount(8) // queued behind the held thread
            // Before it runs, the companion logs this set through the kiosk's engine.
            runBlocking {
                val exerciseId = r.uiStateFlow.value.activeExercise!!.id
                val session = r.localEngine.createSession("u-alex", null)
                r.localEngine.logSet(
                    sessionId = session.id, userId = "u-alex", exerciseId = exerciseId,
                    setNumber = 1, weightLb = 25.0, repsCompleted = 6
                )
            }
            release.countDown()

            awaitTrue("message saying nothing was logged") {
                effects.any { it is KioskEffect.ShowMessage && it.message.contains("Nothing was logged") }
            }
            Thread.sleep(200)
            assertTrue(loggedReps.isEmpty(), "the set was logged twice: $loggedReps")
        } finally {
            daemon.stop()
            gatedScope.cancel()
            executor.shutdownNow()
        }
    }

    @Test
    fun `auto-logged reps are not logged into a workout that replaced theirs`() {
        val executor = Executors.newSingleThreadExecutor()
        val gatedScope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
        try {
            val r = newRepo(gatedScope, newLocalDaemon(gatedScope))
            r.startWorkoutTemplate(twoStepRoutine())
            awaitTrue("routine started") { r.uiStateFlow.value.sessionState.activeSessionId != null }
            val first = r.uiStateFlow.value.sessionState.activeSessionId
            val release = holdThread(gatedScope)

            // 3 bench reps (the step's target), weight off: queues the auto-log.
            listOf(0 to true, 2 to true, 3 to true, 0 to false).forEach { (reps, on) ->
                r.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = on, repCount = reps))
            }
            // Before it runs, another workout replaces this one (e.g. started from the companion).
            // Same user, step and exercise, so the set key alone cannot tell.
            runBlocking {
                r.localEngine.createSession("u-alex", null)
                r.refreshAppState()
            }
            assertTrue(r.uiStateFlow.value.sessionState.activeSessionId != first)
            assertEquals("ex-bench", r.uiStateFlow.value.activeExerciseId)
            release.countDown()

            awaitTrue("message saying nothing was logged") {
                effects.any { it is KioskEffect.ShowMessage && it.message.contains("before it was auto-logged") }
            }
            Thread.sleep(200)
            assertTrue(loggedReps.isEmpty(), "reps were logged into the replacement workout: $loggedReps")
        } finally {
            gatedScope.cancel()
            executor.shutdownNow()
        }
    }

    /** Blocks [gatedScope]'s only thread until the returned latch is released. */
    private fun holdThread(gatedScope: CoroutineScope): CountDownLatch {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        gatedScope.launch {
            started.countDown()
            release.await(60, TimeUnit.SECONDS)
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        return release
    }

    private fun twoStepRoutine() = WorkoutTemplate(
        id = "t-test", userId = "u-alex", name = "Test",
        blocks = listOf(
            WorkoutBlock(
                items = listOf(
                    WorkoutBlockItem("ex-bench", sets = 1, targetReps = 3),
                    WorkoutBlockItem("ex-row", sets = 1, targetReps = 3)
                )
            )
        )
    )

    @Test
    fun `auto-logged reps waiting on a busy log are not logged into a new workout of the same routine`() {
        val template = WorkoutTemplate(
            id = "t-test", userId = "u-alex", name = "Test",
            blocks = listOf(WorkoutBlock(items = listOf(WorkoutBlockItem("ex-bench", sets = 2, targetReps = 3))))
        )
        repo.startWorkoutTemplate(template)
        awaitTrue("routine started") { repo.uiStateFlow.value.sessionState.activeSessionId != null }
        val firstSession = repo.uiStateFlow.value.sessionState.activeSessionId
        // Another log holds the set-log lock (e.g. a phone's set): the release's auto-log waits.
        val logSetMutex = SwonalRepository::class.java.getDeclaredField("logSetMutex")
            .apply { isAccessible = true }.get(repo) as Mutex
        assertTrue(logSetMutex.tryLock())
        val busy = CountDownLatch(1)
        repo.onLogSetBusyForTest = { busy.countDown() }
        try {
            listOf(0 to true, 2 to true, 3 to true, 0 to false).forEach { (reps, on) ->
                repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = on, repCount = reps))
            }
            // The auto-log found the lock busy and its retry waits for it.
            assertTrue(busy.await(15, TimeUnit.SECONDS), "the auto-log never found the set-log lock busy")
            // Meanwhile the workout ends and the same routine starts again: same lifter, step 0, exercise.
            repo.finishWorkout()
            awaitTrue("workout finished") { repo.uiStateFlow.value.sessionState.activeSessionId == null }
            repo.startWorkoutTemplate(template)
            awaitTrue("the routine started again") {
                repo.uiStateFlow.value.sessionState.activeSessionId.let { it != null && it != firstSession }
            }
            assertEquals("ex-bench", repo.uiStateFlow.value.activeExerciseId)
            assertEquals(0, repo.uiStateFlow.value.currentStepIdx)
        } finally {
            repo.onLogSetBusyForTest = null
            logSetMutex.unlock()
        }
        awaitTrue("message saying nothing was logged") {
            effects.any { it is KioskEffect.ShowMessage && it.message.contains("before it was auto-logged") }
        }
        Thread.sleep(200)
        assertTrue(loggedReps.isEmpty(), "the old workout's reps were logged into the new one: $loggedReps")
    }

    private fun telemetry(repCount: Int, weightEnabled: Boolean): String =
        """{"type":"telemetry","weight_enabled":$weightEnabled,"rep_count":$repCount}"""

    // 15 s, not 5: under a loaded machine (parallel Gradle runs) the user switch in "reps counted for one
    // user are not logged for the next" took over 5 s and failed the full suite. Passing waits return at once.
    private fun awaitTrue(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000L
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
              "users": [
                { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" },
                { "id": "u-sam", "name": "Sam", "avatarColor": "#F97316", "weightUnit": "LB" }
              ],
              "exercises": [
                { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" },
                { "id": "ex-row", "name": "Seated Row", "muscleGroup": "Back", "accessory": "HANDLES", "defaultWeight": 40, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "LOW" }
              ]
            }
        """.trimIndent()
    }
}
