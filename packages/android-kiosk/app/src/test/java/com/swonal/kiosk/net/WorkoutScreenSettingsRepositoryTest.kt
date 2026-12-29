package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.WeightOffGate
import com.swonal.kiosk.ui.dialogs.CoachRowSync
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.PlaintextTestCipher
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The repository side of the Workout Screen settings: when the workout screen may change under the
 * lifter ([SwonalRepository.workoutScreenMayChange]: a held layout is applied, the audio popup
 * opens), and a saved AI coach reaching the state the coach bar and its Settings row read.
 */
class WorkoutScreenSettingsRepositoryTest {

    init {
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sockets = CopyOnWriteArrayList<NanoWSD.WebSocket>()
    private lateinit var tempDir: File
    private lateinit var mockDaemon: NanoWSD
    private lateinit var localDaemon: LocalDaemonFailSafeClient
    private lateinit var repo: SwonalRepository

    @BeforeEach
    fun setUp() {
        mockDaemon = object : NanoWSD("127.0.0.1", 0) {
            override fun serveHttp(session: IHTTPSession): Response =
                newFixedLengthResponse(Response.Status.OK, "application/json", """{"ok":true}""")

            override fun openWebSocket(handshake: IHTTPSession): WebSocket = object : WebSocket(handshake) {
                override fun onOpen() { sockets += this }
                override fun onClose(code: WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) {
                    sockets -= this
                }
                override fun onMessage(message: WebSocketFrame?) = Unit
                override fun onPong(pong: WebSocketFrame?) = Unit
                override fun onException(exception: IOException?) = Unit
            }
        }
        mockDaemon.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        localDaemon = LocalDaemonFailSafeClient(
            daemonBaseUrlProvider = { "http://127.0.0.1:${mockDaemon.listeningPort}" },
            scope = scope,
            uiAliveCheck = { true }
        )
        tempDir = Files.createTempDirectory("swonal-workout-screen-test-").toFile()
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
        runBlocking { repo.localEngine.initialize(SEED, includeDemoUsersAndRoutines = false) }
    }

    @AfterEach
    fun tearDown() {
        localDaemon.stop()
        scope.cancel()
        mockDaemon.stop()
        tempDir.deleteRecursively()
    }

    @Test
    fun `before any telemetry the screen may not change, though nothing reads the weight on`() {
        // A kiosk starting mid-set: the default frame reads "off" but says nothing about the motor.
        assertFalse(repo.isWeightCurrentlyEngaged())
        assertFalse(repo.workoutScreenMayChange(), "a saved layout would apply before the motor's state is known")
    }

    @Test
    fun `a local frame's receipt time is taken before the frame is published`() {
        // A pause between publishing the frame and writing its stamp (a Weight On tap landing there)
        // must not date the frame after that tap: the stamp is the time before publication.
        localDaemon.start()
        awaitTrue("the daemon socket open") { sockets.isNotEmpty() && localDaemon.connected.value }
        val publishedAt = CopyOnWriteArrayList<Long>()
        localDaemon.betweenTelemetryWritesForTest = { frame ->
            if (frame.targetWeightLb == 61.0) {
                publishedAt += System.nanoTime()
                Thread.sleep(50)
            }
        }
        try {
            sendFrame(weightEnabled = false, targetLb = 61.0)
            awaitTrue("the frame stamped") {
                publishedAt.isNotEmpty() && localDaemon.lastLocalTelemetry.value?.targetWeightLb == 61.0 &&
                    (localDaemon.lastTelemetryReceivedNanoTime() ?: Long.MIN_VALUE) > Long.MIN_VALUE &&
                    localDaemon.isLastTelemetryFresh(500L)
            }
        } finally {
            localDaemon.betweenTelemetryWritesForTest = null
        }
        val stamp = localDaemon.lastTelemetryReceivedNanoTime()!!
        assertTrue(stamp <= publishedAt.first(), "the receipt stamp was taken after the frame was published")
    }

    @Test
    fun `live frames reading the weight off let it change, and the weight on or a dropped link stop it`() {
        localDaemon.start()
        awaitTrue("the daemon socket open") { sockets.isNotEmpty() && localDaemon.connected.value }
        assertFalse(repo.workoutScreenMayChange(), "the link is up but no frame has come yet")

        sendFrame(weightEnabled = false)
        awaitTrue("live weight-off telemetry") {
            localDaemon.hasReconciledCurrentConnection() && localDaemon.isLastTelemetryFresh(200L)
        }
        assertTrue(repo.workoutScreenMayChange())

        sendFrame(weightEnabled = true)
        awaitTrue("the weight-on frame in") { localDaemon.lastLocalTelemetry.value?.weightEnabled == true }
        assertFalse(repo.workoutScreenMayChange(), "the screen may change with the weight on")

        sendFrame(weightEnabled = false)
        awaitTrue("off again") { repo.workoutScreenMayChange() }

        // The daemon goes away: its last "off" no longer speaks for the motor.
        sockets.forEach { runCatching { it.close(NanoWSD.WebSocketFrame.CloseCode.GoingAway, "restart", false) } }
        awaitTrue("the local link down") { !localDaemon.connected.value }
        assertFalse(repo.workoutScreenMayChange(), "the screen may change with no live telemetry")
    }

    @Test
    fun `after the local link reconnects, the old connection's off frame doesn't let it change`() {
        localDaemon.start()
        awaitTrue("the daemon socket open") { sockets.isNotEmpty() && localDaemon.connected.value }
        sendFrame(weightEnabled = false)
        awaitTrue("live weight-off telemetry") { repo.workoutScreenMayChange() }

        // The daemon drops the link and the client reconnects (a daemon restart): no frame yet on
        // the new connection, so the kept "off" frame is from a socket that closed.
        val oldSockets = sockets.toList()
        oldSockets.forEach { runCatching { it.close(NanoWSD.WebSocketFrame.CloseCode.GoingAway, "restart", false) } }
        awaitTrue("the old link down") { !localDaemon.connected.value }
        awaitTrue("a new connection open") {
            localDaemon.connected.value && sockets.any { it !in oldSockets } && localDaemon.currentSocket() != null
        }
        assertEquals(false, localDaemon.lastLocalTelemetry.value?.weightEnabled, "the old off frame is still held")
        assertFalse(localDaemon.hasReconciledCurrentConnection())
        assertFalse(repo.workoutScreenMayChange(), "the old connection's off frame let the screen change")

        // A fresh off frame on the new connection confirms it again.
        sendFrame(weightEnabled = false)
        awaitTrue("a fresh off frame on the new connection") { repo.workoutScreenMayChange() }
        assertTrue(localDaemon.hasReconciledCurrentConnection())
    }

    @Test
    fun `a local frame its collector handles late doesn't count as fresh`() {
        repo.start()
        try {
            awaitTrue("the daemon socket open") { sockets.isNotEmpty() && localDaemon.connected.value }
            awaitTrue("live weight-off telemetry") {
                sendFrame(weightEnabled = false, targetLb = 80.0)
                Thread.sleep(50)
                repo.workoutScreenMayChange()
            }
            // The repository's collector stalls on a frame for longer than the freshness window, and
            // the daemon's next (and, for now, last) frame waits behind it: the collector stamps that
            // frame when it gets to it, long after it came in.
            val seenOnLateFrame = CopyOnWriteArrayList<Pair<Boolean, Boolean>>()
            repo.afterFrameArrivedForTest = { frame ->
                when (frame.targetWeightLb) {
                    81.0 -> Thread.sleep(MotorAccessoryGate.TELEMETRY_FRESH_MS + 300L)
                    82.0 -> seenOnLateFrame += repo.weightOffConfirmedForTest() to repo.workoutScreenMayChange()
                }
            }
            sendFrame(weightEnabled = false, targetLb = 81.0)
            sendFrame(weightEnabled = false, targetLb = 82.0)
            awaitTrue("the late frame handled") { seenOnLateFrame.isNotEmpty() }
            val (stampFresh, mayChange) = seenOnLateFrame.single()
            assertFalse(stampFresh, "a frame as old as its arrival confirmed the weight off")
            assertFalse(mayChange, "a frame that came in over the freshness window ago let the screen change")

            // A frame that is fresh when it comes in still does.
            repo.afterFrameArrivedForTest = null
            sendFrame(weightEnabled = false, targetLb = 83.0)
            awaitTrue("a fresh frame lets it change again") { repo.workoutScreenMayChange() }
        } finally {
            repo.afterFrameArrivedForTest = null
            runCatching { repo.stop() }
        }
    }

    @Test
    fun `with a daemon on this Tonal, a relayed server frame alone doesn't let it change`() {
        // The server relays any synced tablet's telemetry: with this Tonal's own link down, a fresh
        // server frame reading the weight off may be another Tonal's.
        val daemon = LocalDaemonFailSafeClient(
            daemonBaseUrlProvider = { "http://127.0.0.1:${mockDaemon.listeningPort}" }, scope = scope, uiAliveCheck = { true }
        )
        try {
            withServerRepo(daemon) { r, server ->
                awaitTrue("the daemon socket open") { sockets.isNotEmpty() && daemon.connected.value }
                // Both links live and reading the weight off: this Tonal's own fresh frames let it change.
                awaitTrue("fresh off frames on both links") {
                    sendFrame(weightEnabled = false)
                    server.send(SERVER_OFF)
                    Thread.sleep(50)
                    r.workoutScreenMayChange()
                }

                // This Tonal's weight comes on, then its daemon link goes down and that "on" goes stale.
                sendFrame(weightEnabled = true)
                awaitTrue("the weight-on frame in") { daemon.lastLocalTelemetry.value?.weightEnabled == true }
                mockDaemon.stop()
                awaitTrue("the local link down") { !daemon.connected.value }
                Thread.sleep(MotorAccessoryGate.TELEMETRY_FRESH_MS + 200L)

                // Relayed frames reading the weight off don't speak for this Tonal: its "on" stands.
                awaitTrue("a relayed off frame shown") {
                    server.send(SERVER_OFF)
                    Thread.sleep(50)
                    !r.telemetryFlow.value.weightEnabled
                }
                assertTrue(r.isWeightCurrentlyEngaged(), "a relayed server frame cleared this Tonal's weight on")
                assertFalse(r.isWeightConfirmedOff() || r.weightOffConfirmedForTest(), "a relayed server frame confirmed off")
                assertFalse(r.workoutScreenMayChange(), "a relayed server frame let the screen change")
                assertFalse(r.themeStyleMayChange(), "a relayed server frame let a theme font/corners change")
            }
        } finally {
            daemon.stop()
        }
    }

    @Test
    fun `with a daemon on this Tonal, a relayed server frame doesn't resolve an engage request`() {
        // loadBlockedNow resolves an engage request on the later of the local and server stamps. A
        // relayed server frame (maybe another Tonal's) after the request must not stand in for this
        // Tonal's own frame: its last local frame came before the request, and its stream stalled.
        val daemon = LocalDaemonFailSafeClient(
            daemonBaseUrlProvider = { "http://127.0.0.1:${mockDaemon.listeningPort}" }, scope = scope, uiAliveCheck = { true }
        )
        try {
            withServerRepo(daemon) { r, server ->
                awaitTrue("the daemon socket open") { sockets.isNotEmpty() && daemon.connected.value }
                awaitTrue("fresh off frames on both links") {
                    sendFrame(weightEnabled = false)
                    server.send(SERVER_OFF)
                    Thread.sleep(50)
                    r.workoutScreenMayChange()
                }

                // This Tonal's last off frame, then a Smart Handle press (an engage request) on the
                // same socket, then nothing more from its daemon: the stream stalls, the socket stays open.
                sendFrame(weightEnabled = false)
                awaitTrue("the last local frame in") { daemon.isLastTelemetryFresh(50L) }
                sendLocal("""{"type":"handle_event","action":"toggle_weight","source":"ble"}""")
                awaitTrue("the engage request noted") { !r.workoutScreenMayChange() }

                // Relayed off frames after the request, past the settle window, while this Tonal's
                // pre-request frame is still inside the freshness window: the request stays unresolved.
                val settled = System.currentTimeMillis() + MotorAccessoryGate.ENGAGE_SETTLE_MS + 100L
                while (System.currentTimeMillis() < settled) {
                    server.send(SERVER_OFF)
                    Thread.sleep(20)
                }
                assertTrue(r.loadBlockedNow(), "a relayed server frame resolved the engage request")
                val mayChange = r.workoutScreenMayChange()
                val styleMayChange = r.themeStyleMayChange()
                // The case needs the pre-request local frame still inside its freshness window (about a
                // 250 ms slot after the settle window). A machine too slow to land in it can't test it:
                // skip rather than fail, since a stale frame blocks the change anyway.
                assumeTrue(
                    daemon.connected.value && daemon.isLastTelemetryFresh(MotorAccessoryGate.TELEMETRY_FRESH_MS),
                    "too slow to keep the local frame fresh past the settle window; case not reached"
                )
                assertFalse(mayChange, "a relayed server frame resolved an engage request this Tonal's frames never answered")
                assertFalse(styleMayChange, "a relayed server frame let a theme font/corners change after an unanswered engage request")

                // This Tonal's own off frame after the request lets it change.
                sendFrame(weightEnabled = false)
                awaitTrue("a local off frame after the request lets it change") { r.workoutScreenMayChange() }
            }
        } finally {
            daemon.stop()
        }
    }

    @Test
    fun `saving AI coach settings publishes them at once`() = runBlocking {
        assertFalse(repo.uiStateFlow.value.coachConfigured)
        repo.updateCoachConfig(provider = "openai", model = "gpt-4o-mini", apiKey = "sk-test", baseUrl = "")
        assertTrue(repo.uiStateFlow.value.coachConfigured, "the coach row stays dimmed until a refresh")

        repo.updateCoachConfig(provider = "local", clearApiKey = true, baseUrl = "")
        assertFalse(repo.uiStateFlow.value.coachConfigured, "back to the built-in coach still reads as configured")
    }

    @Test
    fun `an open Settings Coach row follows a coach saved elsewhere`() = runBlocking {
        // As AppSettingsDialog wires it: drawn from the state at hand, then kept in step by the
        // dialog's uiStateFlow collector while the Profiles tab stays open.
        val shown = CopyOnWriteArrayList<Boolean>()
        val row = CoachRowSync { shown += it }
        row.sync(repo.uiStateFlow.value.coachConfigured)
        val collector = scope.launch { repo.uiStateFlow.collect { row.sync(it.coachConfigured) } }
        try {
            // The embedded API's POST /api/coach/config saves through updateCoachConfig.
            repo.updateCoachConfig(provider = "openai", model = "gpt-4o-mini", apiKey = "sk-test", baseUrl = "")
            awaitTrue("the row to undim") { shown.lastOrNull() == true }
            repo.updateCoachConfig(provider = "local", clearApiKey = true, baseUrl = "")
            awaitTrue("the row to dim again") { shown.lastOrNull() == false }
            assertEquals(listOf(false, true, false), shown.toList(), "the row redrew without a change")
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun `a change held for the weight to go off applies once a server frame is reconciled`() = withServerOnlyRepo { r, server ->
        // Server telemetry only (no local link). telemetryFlow publishes a server frame before its
        // timestamp is stamped, so a check made as it arrives can't count it yet; the same frame
        // again doesn't emit, so the held change is checked again on serverFrameReconciledFlow.

        // MainActivity's coach bar gate: a coach was set up mid-set, so the bar waits.
        val gate = WeightOffGate(false)
        gate.offer(true, weightEngaged = true)
        val seenOnFrame = CopyOnWriteArrayList<Boolean>()
        val appliedOnSignal = CopyOnWriteArrayList<Boolean>()
        fun recheck(): Boolean = synchronized(gate) {
            if (gate.pending == null || !r.workoutScreenMayChange()) return false
            gate.offer(true, weightEngaged = false)
        }
        // Unconfined: each runs on the socket's thread as the frame is handled, like the
        // Activity's collectors at their earliest.
        val frames = scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            r.telemetryFlow.collect { frame ->
                if (frame.targetWeightLb == 77.0) seenOnFrame += r.workoutScreenMayChange()
                recheck()
            }
        }
        val signals = scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            r.serverFrameReconciledFlow.collect { if (recheck()) appliedOnSignal += true }
        }
        try {
            server.send("""{"type":"telemetry","weight_enabled":false,"target_weight_lb":77}""")
            awaitTrue("the frame in") { seenOnFrame.isNotEmpty() }
            assertEquals(listOf(false), seenOnFrame.toList(), "the frame counted before it was reconciled")
            awaitTrue("the held change applied") { gate.applied }
            // recheck() marks the gate applied before the collector records it: wait for the record too.
            awaitTrue("the reconciled signal recorded") { appliedOnSignal.isNotEmpty() }
            assertEquals(listOf(true), appliedOnSignal.toList(), "applied, but not on the reconciled signal")
            assertTrue(r.workoutScreenMayChange())
        } finally {
            frames.cancel()
            signals.cancel()
        }
    }

    @Test
    fun `a server frame held up past the freshness window doesn't signal a recheck`() = withServerOnlyRepo { r, server ->
        // The frame's reconciliation stamp is fresh, but it came in more than TELEMETRY_FRESH_MS
        // before (held up before the admission lock): a newer frame reading the weight on could still
        // be waiting behind it, so a held screen change isn't checked again on it.
        val signals = java.util.concurrent.atomic.AtomicInteger()
        val reconciled = scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            r.serverFrameReconciledFlow.collect { signals.incrementAndGet() }
        }
        r.afterFrameArrivedForTest = { frame ->
            if (frame.targetWeightLb == 78.0) Thread.sleep(MotorAccessoryGate.TELEMETRY_FRESH_MS + 300L)
        }
        try {
            server.send("""{"type":"telemetry","weight_enabled":false,"target_weight_lb":78}""")
            awaitTrue("the late frame shown") { r.telemetryFlow.value.targetWeightLb == 78.0 }
            Thread.sleep(200)
            assertEquals(0, signals.get(), "a late frame signalled a recheck")
            assertFalse(r.workoutScreenMayChange(), "a late frame let the screen change")

            // A fresh frame after it still signals.
            r.afterFrameArrivedForTest = null
            server.send("""{"type":"telemetry","weight_enabled":false,"target_weight_lb":79}""")
            awaitTrue("the fresh frame signalled") { signals.get() > 0 }
        } finally {
            r.afterFrameArrivedForTest = null
            reconciled.cancel()
        }
    }

    @Test
    fun `a server frame held up past the freshness window doesn't let a pack's font or corners change`() = withServerOnlyRepo { r, server ->
        // CodeRabbit on #367: the reconcile stamp of a frame held up before the admission lock is
        // fresh, though the frame came in over TELEMETRY_FRESH_MS before and a newer frame, maybe
        // reading the weight on, could be waiting behind it. themeStyleMayChange() goes by when it came in.
        server.send("""{"type":"telemetry","weight_enabled":false,"target_weight_lb":77}""")
        awaitTrue("a fresh frame lets the style change") { r.themeStyleMayChange() }
        r.afterFrameArrivedForTest = { frame ->
            if (frame.targetWeightLb == 78.0) Thread.sleep(MotorAccessoryGate.TELEMETRY_FRESH_MS + 300L)
        }
        try {
            server.send("""{"type":"telemetry","weight_enabled":false,"target_weight_lb":78}""")
            awaitTrue("the late frame shown") { r.telemetryFlow.value.targetWeightLb == 78.0 }
            Thread.sleep(200)
            assertFalse(r.workoutScreenMayChange(), "a late frame let the screen change")
            assertFalse(r.themeStyleMayChange(), "a frame that came in over the freshness window ago let the style change")

            // A frame that is fresh when it comes in still does.
            r.afterFrameArrivedForTest = null
            server.send("""{"type":"telemetry","weight_enabled":false,"target_weight_lb":79}""")
            awaitTrue("a fresh frame lets it change again") { r.themeStyleMayChange() }
        } finally {
            r.afterFrameArrivedForTest = null
        }
    }

    @Test
    fun `a paired kiosk's frame doesn't let a pack's font or corners change`() = withServerOnlyRepo { r, server ->
        // CodeRabbit on #367: the server shows a paired kiosk's frames in place of its daemon's, but this
        // kiosk's commands go to the daemon, whose weight those frames say nothing about.
        server.send("""{"type":"telemetry","source":"daemon","weight_enabled":false,"target_weight_lb":81}""")
        awaitTrue("the daemon's own frame lets the style change") { r.themeStyleMayChange() }
        server.send("""{"type":"telemetry","source":"kiosk","weight_enabled":false,"target_weight_lb":82}""")
        awaitTrue("the paired kiosk's frame shown") { r.telemetryFlow.value.targetWeightLb == 82.0 }
        Thread.sleep(200)
        assertFalse(r.workoutScreenMayChange(), "a paired kiosk's frame let the screen change")
        assertFalse(r.themeStyleMayChange(), "a paired kiosk's frame let the style change")

        // The daemon's next frame, once that kiosk stops streaming, lets it change again.
        server.send("""{"type":"telemetry","source":"daemon","weight_enabled":false,"target_weight_lb":83}""")
        awaitTrue("the daemon's next frame lets it change") { r.themeStyleMayChange() }
    }

    @Test
    fun `one server frame, with its board link up, answers whether a pack's font and corners may change`() = withServerOnlyRepo { r, server ->
        // CodeRabbit on #367: the frame before one being taken in must not vouch for it, nor (Neon review)
        // the one before a frame taken in while the gate was reading.
        val src = java.io.File("src/main/java/com/swonal/kiosk/net/SwonalRepository.kt").readText()
        val gate = src.substringAfter("private fun serverFrameConfirmsOff(").substringBefore("\n    }\n")
        assertTrue(gate.trimEnd().endsWith("!reconcilingServerFrame && lastReconciledServerFrame === last"), "read last: $gate")
        assertFalse("_telemetryFlow" in gate || "isWeightCurrentlyEngaged" in gate, "one frame answers it all: $gate")

        server.send("""{"type":"telemetry","weight_enabled":false,"target_weight_lb":83}""")
        awaitTrue("a fresh frame lets the style change") { r.themeStyleMayChange() }
        server.send("""{"type":"telemetry","weight_enabled":false,"link_lost":true,"target_weight_lb":84}""")
        awaitTrue("the frame without its board link shown") { r.telemetryFlow.value.targetWeightLb == 84.0 }
        Thread.sleep(200)
        assertFalse(r.weightOffConfirmedForTest(), "an off reading without the motor board link confirmed off")
        assertFalse(r.themeStyleMayChange(), "an off reading without the motor board link let the style change")
    }

    /**
     * A repository on server telemetry only (no local link: its daemon port is closed), with the
     * server link up and its daemon reported connected, and no frame stamped since.
     */
    private fun withServerOnlyRepo(block: (SwonalRepository, FakeSwonalServer) -> Unit) {
        val deadPort = java.net.ServerSocket(0).use { it.localPort }
        val deadDaemon = LocalDaemonFailSafeClient(
            daemonBaseUrlProvider = { "http://127.0.0.1:$deadPort" }, scope = scope, uiAliveCheck = { true }
        )
        try {
            withServerRepo(deadDaemon, block)
        } finally {
            deadDaemon.stop()
        }
    }

    /**
     * A repository in server sync mode on [daemon] as its local link, with the server link up and its
     * daemon reported connected, and no frame stamped since.
     */
    private fun withServerRepo(daemon: LocalDaemonFailSafeClient, block: (SwonalRepository, FakeSwonalServer) -> Unit) {
        val server = FakeSwonalServer()
        val dir = Files.createTempDirectory("swonal-workout-screen-server-test-").toFile()
        val prefs = SwonalPreferences(testContext(dir)).also {
            it.syncMode = SyncMode.SERVER_SYNC
            it.syncServerUrl = server.baseUrl
        }
        val r = SwonalRepository(
            prefs = prefs,
            scope = scope,
            apiClientOverride = SwonalApiClient(baseUrlProvider = { server.baseUrl }),
            localDaemonOverride = daemon,
            localDbPath = ":memory:",
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )
        try {
            runBlocking { r.localEngine.initialize(SEED, includeDemoUsersAndRoutines = false) }
            r.start()
            awaitTrue("the server link up") { r.uiStateFlow.value.wsConnected }
            // The kiosk's state refresh on connect can write back an older daemonConnected: say it
            // again until it holds. A daemon_status also clears the server frame stamp.
            awaitTrue("the server's daemon connected") {
                server.send(FakeSwonalServer.DAEMON_CONNECTED)
                Thread.sleep(300)
                r.uiStateFlow.value.daemonConnected
            }
            assertFalse(r.workoutScreenMayChange(), "no frame since the daemon_status")
            block(r, server)
        } finally {
            runCatching { r.stop() }
            server.close()
            dir.deleteRecursively()
        }
    }

    /** A Swonal server's `/ws` link that answers pings and sends what the test tells it to. Anything else gets 404. */
    private class FakeSwonalServer : AutoCloseable {
        private val sockets = CopyOnWriteArrayList<okhttp3.WebSocket>()
        private val server = okhttp3.mockwebserver.MockWebServer()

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
                            sockets += webSocket
                        }
                        override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
                            if (text.contains("\"ping\"")) webSocket.send("""{"type":"pong"}""")
                        }
                        override fun onClosed(webSocket: okhttp3.WebSocket, code: Int, reason: String) { sockets -= webSocket }
                        override fun onFailure(webSocket: okhttp3.WebSocket, t: Throwable, response: okhttp3.Response?) { sockets -= webSocket }
                    })
                }
            }
            server.start()
        }

        val baseUrl: String get() = "http://127.0.0.1:${server.port}"

        fun send(text: String) = sockets.forEach { it.send(text) }

        override fun close() {
            sockets.forEach { runCatching { it.close(1000, "done") } }
            runCatching { server.shutdown() }
        }

        companion object {
            const val DAEMON_CONNECTED = """{"type":"daemon_status","connected":true}"""
        }
    }

    private fun sendFrame(weightEnabled: Boolean, targetLb: Double? = null) {
        val target = targetLb?.let { ""","target_weight_lb":$it""" } ?: ""
        sendLocal("""{"type":"telemetry","weight_enabled":$weightEnabled$target}""")
    }

    private fun sendLocal(text: String) = sockets.forEach { runCatching { it.send(text) } }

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

    private fun testContext(dir: File): Context {
        val prefs = InMemorySharedPreferences()
        return object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getApplicationContext(): Context = this
        }
    }

    private companion object {
        const val SERVER_OFF = """{"type":"telemetry","weight_enabled":false}"""

        val SEED = """
            {
              "users": [ { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" } ],
              "exercises": [
                { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
              ]
            }
        """.trimIndent()
    }
}
