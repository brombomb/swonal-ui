package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.HandleEvent
import com.swonal.kiosk.model.SafetyEvent
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.WsInboundMessage
import com.swonal.kiosk.ui.dialogs.guardRepPrompt
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.PlaintextTestCipher
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The "No reps counted" prompt covers WEIGHT OFF, so it never opens while a Weight On tap may still
 * be landing (no frame has resolved it yet), and it closes ([KioskEffect.DismissRepPrompt]) when a
 * frame reads the weight on while it is open; a count entered in it is then not logged.
 *
 * The mock daemon answers the fail-safe HTTP routes and the local WebSocket: it sends [wsFrames] to
 * each socket it accepts, [sendFrame] sends more on demand, and it records what the kiosk sends.
 */
class RepCountPromptWeightOnTest {

    init {
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val effects = CopyOnWriteArrayList<KioskEffect>()
    private val loggedReps = CopyOnWriteArrayList<Int>()
    private val sockets = CopyOnWriteArrayList<NanoWSD.WebSocket>()
    private val received = CopyOnWriteArrayList<String>()
    private lateinit var mockDaemon: NanoWSD
    private lateinit var localDaemon: LocalDaemonFailSafeClient
    private lateinit var repo: SwonalRepository

    /** Telemetry frames the mock daemon sends to each WebSocket it accepts. */
    @Volatile private var wsFrames: List<String> = emptyList()

    /**
     * While set, the mock daemon streams a weight-off frame to each open socket every 100 ms, as a
     * real daemon streams telemetry: the prompt needs live telemetry reading the weight off (#95),
     * and with the daemon's link up, a fresh frame ([connectStreamingOff]).
     */
    @Volatile private var streamOff = false

    /** Whether the mock daemon's fail-safe HTTP routes (the WEIGHT OFF the kiosk sends) fail. */
    @Volatile private var httpFails = false

    @BeforeEach
    fun setUp() {
        mockDaemon = object : NanoWSD("127.0.0.1", 0) {
            override fun serveHttp(session: IHTTPSession): Response =
                if (httpFails) {
                    newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", """{"ok":false}""")
                } else {
                    newFixedLengthResponse(Response.Status.OK, "application/json", """{"ok":true}""")
                }

            override fun openWebSocket(handshake: IHTTPSession): WebSocket = object : WebSocket(handshake) {
                override fun onOpen() {
                    sockets += this
                    wsFrames.forEach { send(it) }
                }
                override fun onClose(code: WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) {
                    sockets -= this
                }
                override fun onMessage(message: WebSocketFrame?) {
                    message?.textPayload?.let { received += it }
                }
                override fun onPong(pong: WebSocketFrame?) = Unit
                override fun onException(exception: IOException?) = Unit
            }
        }
        mockDaemon.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        scope.launch {
            while (true) {
                if (streamOff) sockets.forEach { runCatching { it.send(telemetry(weightEnabled = false)) } }
                delay(100L)
            }
        }
        localDaemon = newLocalDaemon(scope)
        repo = newRepo(scope, localDaemon)
        assertEquals("u-alex", repo.uiStateFlow.value.activeUser?.id)
    }

    @AfterEach
    fun tearDown() {
        localDaemon.stop()
        scope.cancel()
        mockDaemon.stop()
    }

    @Test
    fun `a Weight On tap no frame has answered yet - no prompt until a frame shows the weight off`() {
        wsFrames = listOf(telemetry(weightEnabled = false))
        repo.start()
        awaitTrue("local link up and reconciled, and the kiosk confirms the weight off") {
            localDaemon.connected.value && localDaemon.hasReconciledCurrentConnection() &&
                localDaemon.lastLocalTelemetry.value != null && repo.weightOffConfirmedForTest()
        }
        repo.toggleWeight()
        awaitTrue("enable_weight sent to the daemon") { received.any { "enable_weight" in it } }
        assertTrue(
            effects.none { it is KioskEffect.ShowMessage && it.message.startsWith("Waiting for the motor") },
            "Weight On tap refused: $effects"
        )
        assertTrue(repo.loadBlockedNow(), "the tap reads as resolved")

        // No frame since the tap: the motor may be engaging as the prompt would cover WEIGHT OFF.
        repo.logCompletedSet()
        awaitTrue("message that the weight can't be confirmed off") {
            effects.any { it is KioskEffect.ShowMessage && it.message == WEIGHT_STATE_UNKNOWN_NO_PROMPT }
        }
        assertTrue(effects.none { it is KioskEffect.ConfirmReps }, "prompt opened over an unresolved engage")

        // Past the settle window, a frame shows the weight off: the prompt opens.
        sendFrame(telemetry(weightEnabled = false))
        awaitTrue("the tap resolved by that frame") { !repo.loadBlockedNow() }
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        assertTrue(loggedReps.isEmpty())
    }

    @Test
    fun `the set changes while the log waits for the weight to go off - no prompt for the old set`() {
        logWhileWeightOnTapUnresolved {
            // A phone's log of the set shown uses its reps up while the log waits.
            repo.resetReps()
        }
        awaitTrue("message that the set changed") {
            effects.any { it is KioskEffect.ShowMessage && it.message.contains("Nothing was logged") }
        }
        Thread.sleep(200)
        assertTrue(effects.none { it is KioskEffect.ConfirmReps }, "prompt opened for a set that ended: $effects")
        assertTrue(loggedReps.isEmpty())
    }

    @Test
    fun `the set stays the same while the log waits for the weight to go off - the prompt opens`() {
        logWhileWeightOnTapUnresolved {}
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        assertEquals(0, nothingLoggedMessages(), "unexpected message: $effects")
        assertTrue(loggedReps.isEmpty())
    }

    @Test
    fun `the weight comes on while the prompt is open - it closes and its count is not logged`() {
        connectStreamingOff()
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }

        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true))
        awaitTrue("DismissRepPrompt effect") { effects.any { it is KioskEffect.DismissRepPrompt } }
        assertTrue(
            effects.indexOfFirst { it is KioskEffect.ConfirmReps } < effects.indexOfFirst { it is KioskEffect.DismissRepPrompt }
        )

        repo.confirmRepCount(8) // a tap that reached the dialog as it closed
        awaitTrue("message saying nothing was logged") {
            effects.any { it is KioskEffect.ShowMessage && it.message.contains("Nothing was logged") }
        }
        Thread.sleep(200)
        assertTrue(loggedReps.isEmpty(), "a count entered for a set that started again was logged: $loggedReps")
    }

    @Test
    fun `the weight comes on while a confirmed count waits to be logged - nothing is logged`() {
        // A single-threaded repository scope that the test can hold, so the frame lands after the
        // confirm and before its log runs.
        val executor = Executors.newSingleThreadExecutor()
        val gatedScope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
        try {
            val daemon = newLocalDaemon(gatedScope)
            val r = newRepo(gatedScope, daemon)
            connectStreamingOff(daemon)
            r.logCompletedSet()
            awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            gatedScope.launch {
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))

            r.confirmRepCount(8)
            r.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true))
            awaitTrue("DismissRepPrompt effect") { effects.any { it is KioskEffect.DismissRepPrompt } }
            release.countDown()

            awaitTrue("message saying nothing was logged") {
                effects.any { it is KioskEffect.ShowMessage && it.message.contains("Nothing was logged") }
            }
            Thread.sleep(200)
            assertTrue(loggedReps.isEmpty(), "the count was logged after the prompt closed: $loggedReps")
        } finally {
            gatedScope.cancel()
            executor.shutdownNow()
        }
    }

    @Test
    fun `another client using up the prompt's set closes it, and a confirmed count is not logged`() {
        connectStreamingOff()
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }

        // A phone's or the web's log of the set shown uses its reps up (logRemoteSet resets them),
        // which ends what the prompt asks about: it closes at once (#95), before any weight change.
        repo.resetReps()
        awaitTrue("DismissRepPrompt effect") { effects.any { it is KioskEffect.DismissRepPrompt } }

        repo.confirmRepCount(8) // a tap that reached the dialog as it closed
        awaitTrue("message saying nothing was logged") {
            effects.any { it is KioskEffect.ShowMessage && it.message.contains("Nothing was logged") }
        }
        Thread.sleep(200)
        assertTrue(loggedReps.isEmpty(), "a count entered for a set used up elsewhere was logged: $loggedReps")
    }

    @Test
    fun `a confirmed count on its way to be logged is dropped when the set is used up elsewhere`() {
        connectStreamingOff()
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        // Another log holds the set-log lock: the confirmed count waits for it.
        val logSetMutex = SwonalRepository::class.java.getDeclaredField("logSetMutex")
            .apply { isAccessible = true }.get(repo) as kotlinx.coroutines.sync.Mutex
        assertTrue(logSetMutex.tryLock())
        try {
            repo.confirmRepCount(8)
            Thread.sleep(200)
            // Meanwhile a phone's log uses the set up, then the weight comes on for the next one.
            repo.resetReps()
            repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true))
        } finally {
            logSetMutex.unlock()
        }
        awaitTrue("message saying nothing was logged") {
            effects.any { it is KioskEffect.ShowMessage && it.message.contains("Nothing was logged") }
        }
        Thread.sleep(200)
        assertTrue(loggedReps.isEmpty(), "a count confirmed for a set used up elsewhere was logged: $loggedReps")
    }

    @Test
    fun `a frame with the weight off leaves the prompt open`() {
        connectStreamingOff()
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = false))
        Thread.sleep(100)
        assertTrue(effects.none { it is KioskEffect.DismissRepPrompt })
        repo.confirmRepCount(8)
        awaitTrue("set logged") { loggedReps.isNotEmpty() }
        assertEquals(listOf(8), loggedReps)
    }

    @Test
    fun `the local stream stalls on a frame reading off - no prompt until a fresh frame reads it off`() {
        wsFrames = listOf(telemetry(weightEnabled = false))
        repo.start()
        awaitTrue("local link up and reconciled") {
            localDaemon.connected.value && localDaemon.hasReconciledCurrentConnection() &&
                localDaemon.lastLocalTelemetry.value != null
        }
        // No engage request this run, the socket stays open, and the last frame read off, but no
        // frame has come for over a second: another client may have engaged the weight since.
        Thread.sleep(1_300L)
        assertTrue(localDaemon.connected.value, "the stall watchdog dropped the link before the check")
        repo.logCompletedSet()
        awaitTrue("message that the weight can't be confirmed off") {
            effects.any { it is KioskEffect.ShowMessage && it.message == WEIGHT_STATE_UNKNOWN_NO_PROMPT }
        }
        assertTrue(effects.none { it is KioskEffect.ConfirmReps }, "prompt opened over a stale 'off': $effects")

        // A fresh frame reads the weight off: the prompt opens.
        sendFrame(telemetry(weightEnabled = false))
        awaitTrue("the fresh frame in") { localDaemon.isLastTelemetryFresh(200L) }
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        assertTrue(loggedReps.isEmpty())
    }

    @Test
    fun `the dialog's own check closes it while the weight reads on, and stays out of the way while off`() {
        connectStreamingOff()
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        assertTrue(repo.repPromptMayStayOpen(), "live frames read the weight off: the prompt may stay open")

        val closes = AtomicInteger()
        val guard = scope.launch {
            guardRepPrompt(
                mayStayOpen = { repo.repPromptMayStayOpen() },
                frames = listOf(repo.telemetryFlow, localDaemon.localTelemetry),
                close = { closes.incrementAndGet(); repo.closeRepPrompt() }
            )
        }
        try {
            Thread.sleep(600L)
            assertEquals(0, closes.get(), "the guard closed a prompt that may stay open")
            repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true))
            assertFalse(repo.repPromptMayStayOpen(), "the weight reads on")
            awaitTrue("the guard closed the dialog") { closes.get() == 1 }
        } finally {
            guard.cancel()
        }
    }

    @Test
    fun `a close the Activity missed while stopped - the dialog closes itself when it starts again`() {
        connectStreamingOff()
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        // The weight came on and went off again while nothing collected effects: the
        // DismissRepPrompt it emitted was dropped, and the dialog would be restored on resume.
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true))
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = false))
        assertFalse(repo.repPromptMayStayOpen(), "the kiosk closed this prompt")

        // The restored dialog's onStart check.
        val closes = AtomicInteger()
        runBlocking {
            withTimeout(2_000L) {
                guardRepPrompt(
                    mayStayOpen = { repo.repPromptMayStayOpen() },
                    frames = emptyList(),
                    close = { closes.incrementAndGet(); repo.closeRepPrompt() }
                )
            }
        }
        assertEquals(1, closes.get())
        val nothingLoggedBefore = nothingLoggedMessages()
        repo.confirmRepCount(8) // a tap on the restored dialog as it closed
        // Refused at once (the prompt is closed): its message marks the end of the attempt.
        awaitTrue("message saying nothing was logged") { nothingLoggedMessages() > nothingLoggedBefore }
        assertTrue(loggedReps.isEmpty(), "a count entered in a closed prompt was logged: $loggedReps")
    }

    @Test
    fun `the local stream stalls while the prompt is open - the dialog closes itself`() {
        wsFrames = listOf(telemetry(weightEnabled = false))
        repo.start()
        awaitTrue("local link up and reconciled, and the kiosk confirms the weight off") {
            localDaemon.connected.value && localDaemon.hasReconciledCurrentConnection() &&
                localDaemon.lastLocalTelemetry.value != null && repo.weightOffConfirmedForTest()
        }
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }

        val closes = AtomicInteger()
        val guard = scope.launch {
            guardRepPrompt(
                mayStayOpen = { repo.repPromptMayStayOpen() },
                frames = listOf(repo.telemetryFlow, localDaemon.localTelemetry),
                close = { closes.incrementAndGet(); repo.closeRepPrompt() }
            )
        }
        try {
            // No frame for over a second with the socket still open: the "off" shown is stale.
            awaitTrue("the guard closed the dialog") { closes.get() == 1 }
            assertTrue(localDaemon.connected.value, "the stall watchdog dropped the link first")
            assertFalse(repo.repPromptMayStayOpen())
            awaitTrue("DismissRepPrompt effect") { effects.any { it is KioskEffect.DismissRepPrompt } }
        } finally {
            guard.cancel()
        }
    }

    @Test
    fun `a daemon link with no frame yet this run - no prompt over the default off`() {
        // The daemon's socket opens but sends no frame, and its WEIGHT OFF fails: the "off" shown is
        // only the startup default, which says nothing about the motor. (A prompt restored over it
        // can't happen since #95: the prompt never opens without live telemetry.)
        httpFails = true
        wsFrames = emptyList()
        repo.start()
        awaitTrue("local daemon socket open") { localDaemon.connected.value && sockets.isNotEmpty() }
        assertTrue(localDaemon.lastLocalTelemetry.value == null, "the mock daemon sent a frame")

        repo.logCompletedSet()
        awaitTrue("message that the weight can't be confirmed off") {
            effects.any { it is KioskEffect.ShowMessage && it.message.startsWith("Can't confirm the weight is off") }
        }
        assertTrue(effects.none { it is KioskEffect.ConfirmReps }, "prompt opened over no frame at all: $effects")
        assertFalse(repo.repPromptMayStayOpen(), "a prompt may stay open with a motor expected and no frame")
        assertTrue(localDaemon.connected.value, "the link dropped before the check")
        assertTrue(loggedReps.isEmpty())
    }

    @Test
    fun `a Smart Handle press while the prompt is open closes it before any frame reads the weight on`() {
        openPromptOverFreshOffFrames()

        // The daemon toggled the motor and broadcast the press; its frames still read off.
        sendFrame("""{"type":"handle_event","action":"toggle_weight","source":"ble"}""")
        sendFrame(telemetry(weightEnabled = false))
        awaitTrue("DismissRepPrompt effect") { effects.any { it is KioskEffect.DismissRepPrompt } }
        assertFalse(repo.repPromptMayStayOpen(), "the dialog may stay open over an unresolved engage")
        assertFalse(repo.isWeightCurrentlyEngaged())

        val nothingLoggedBefore = nothingLoggedMessages()
        repo.confirmRepCount(8) // a tap that reached the dialog as it closed
        // Refused at once (the prompt is closed): its message marks the end of the attempt.
        awaitTrue("message saying nothing was logged") { nothingLoggedMessages() > nothingLoggedBefore }
        assertTrue(loggedReps.isEmpty(), "a count entered as the weight came on was logged: $loggedReps")
    }

    @Test
    fun `a Smart Handle press the daemon held leaves the prompt open`() {
        openPromptOverFreshOffFrames()

        // The daemon held the press (a Companion's step load waits for the set to be logged): it says so, then
        // broadcasts the press as for any other. Nothing was engaged, so the count can still be entered.
        sendFrame("""{"type":"safety_event","reason":"STEP_LOAD_PENDING","source":"button","message":"Refused","timestamp":1.0}""")
        sendFrame("""{"type":"handle_event","action":"toggle_weight","source":"ble"}""")
        sendFrame(telemetry(weightEnabled = false))
        // No reps counted (that is what the prompt asks about): the kiosk says the next step's load is on its way.
        awaitTrue("the held press's message") {
            effects.any { it is KioskEffect.ShowMessage && it.message == STEP_LOAD_SENDING_MESSAGE }
        }
        Thread.sleep(300L) // room for the handle event's collector to (wrongly) close the prompt
        assertTrue(effects.none { it is KioskEffect.DismissRepPrompt }, "a held press closed the prompt: $effects")
        assertTrue(repo.repPromptMayStayOpen(), "a held press counted as an engage request")

        // A press the daemon didn't hold still closes it.
        sendFrame("""{"type":"handle_event","action":"toggle_weight","source":"ble"}""")
        awaitTrue("DismissRepPrompt effect") { effects.any { it is KioskEffect.DismissRepPrompt } }
    }

    @Test
    fun `a Smart Handle press the daemon held, relayed by the server, leaves the prompt open`() {
        openPromptOverFreshOffFrames()

        // The same pair as the daemon sends it, through the server link (handled in order, on its thread).
        repo.handleServerMessageForTest(WsInboundMessage.Safety(SafetyEvent(reason = SwonalRepository.STEP_LOAD_PENDING)))
        repo.handleServerMessageForTest(WsInboundMessage.Handle(HandleEvent(action = "toggle_weight")))
        assertTrue(effects.none { it is KioskEffect.DismissRepPrompt }, "a held press closed the prompt: $effects")
        assertTrue(repo.repPromptMayStayOpen(), "a held press counted as an engage request")

        // A press the daemon didn't hold still closes it.
        repo.handleServerMessageForTest(WsInboundMessage.Handle(HandleEvent(action = "toggle_weight")))
        awaitTrue("DismissRepPrompt effect") { effects.any { it is KioskEffect.DismissRepPrompt } }
    }

    @Test
    fun `a held press on a server socket that closed never keeps its replacement's press from closing the prompt`() {
        openPromptOverFreshOffFrames()
        val closed = idleServerSocket()
        val replacement = idleServerSocket()
        try {
            // The old socket brings a held press's safety_event, then closes before its handle_event.
            repo.setServerSocketForTest(closed)
            repo.handleServerMessageForTest(WsInboundMessage.Safety(SafetyEvent(reason = SwonalRepository.STEP_LOAD_PENDING)), closed)
            // Its replacement is current within a second and brings a real press.
            repo.setServerSocketForTest(replacement)
            repo.handleServerMessageForTest(WsInboundMessage.Handle(HandleEvent(action = "toggle_weight")), replacement)
            awaitTrue("DismissRepPrompt effect") { effects.any { it is KioskEffect.DismissRepPrompt } }
            assertFalse(repo.repPromptMayStayOpen(), "the replacement socket's press was taken for the held one")
        } finally {
            repo.setServerSocketForTest(null)
        }
    }

    @Test
    fun `a Smart Handle press the daemon held on the current server socket leaves the prompt open`() {
        openPromptOverFreshOffFrames()
        val socket = idleServerSocket()
        try {
            repo.setServerSocketForTest(socket)
            repo.handleServerMessageForTest(WsInboundMessage.Safety(SafetyEvent(reason = SwonalRepository.STEP_LOAD_PENDING)), socket)
            repo.handleServerMessageForTest(WsInboundMessage.Handle(HandleEvent(action = "toggle_weight")), socket)
            assertTrue(effects.none { it is KioskEffect.DismissRepPrompt }, "a held press closed the prompt: $effects")
            assertTrue(repo.repPromptMayStayOpen(), "a held press counted as an engage request")

            // The socket's next press, not held, still closes it.
            repo.handleServerMessageForTest(WsInboundMessage.Handle(HandleEvent(action = "toggle_weight")), socket)
            awaitTrue("DismissRepPrompt effect") { effects.any { it is KioskEffect.DismissRepPrompt } }
        } finally {
            repo.setServerSocketForTest(null)
        }
    }

    /** A server socket that never connects: only its identity matters. */
    private fun idleServerSocket(): WebSocket = object : WebSocket {
        override fun request(): Request = Request.Builder().url("http://127.0.0.1:9/ws").build()
        override fun queueSize(): Long = 0L
        override fun send(text: String): Boolean = false
        override fun send(bytes: ByteString): Boolean = false
        override fun close(code: Int, reason: String?): Boolean = true
        override fun cancel() = Unit
    }

    @Test
    fun `a Weight On while the prompt is open closes it before any frame reads the weight on`() {
        openPromptOverFreshOffFrames()
        Thread.sleep(400L) // past the tap debounce of the prompt's own WEIGHT OFF
        sendFrame(telemetry(weightEnabled = false))
        awaitTrue("the weight confirmed off") { repo.weightOffConfirmedForTest() }

        // A remote engage needs a UI heartbeat under 1.6 s old, and the only one so far came when the
        // repository was built: a slow setUp and prompt could outlast it.
        repo.markUiHeartbeat(isForeground = true)
        repo.setWeightEnabled(true) // a remote enable_weight
        awaitTrue("enable_weight sent to the daemon") { received.any { "enable_weight" in it } }
        awaitTrue("DismissRepPrompt effect") { effects.any { it is KioskEffect.DismissRepPrompt } }
        assertFalse(repo.repPromptMayStayOpen(), "the dialog may stay open over an unresolved engage")
    }

    @Test
    fun `the weight comes on while a confirmed count's Free Lift session is made - nothing is saved and the session is dropped`() {
        assertEquals(null, repo.uiStateFlow.value.sessionState.activeSessionId, "a session before the first set")
        connectStreamingOff()
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        // The guard passed with the set-log lock held; the weight comes on while the log makes the
        // Free Lift session, before the save.
        repo.beforeConfirmedCountSaveForTest = {
            repo.beforeConfirmedCountSaveForTest = null
            repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true))
        }
        repo.confirmRepCount(8)
        awaitTrue("message saying nothing was logged") {
            effects.any { it is KioskEffect.ShowMessage && it.message.startsWith("The set changed while the rep prompt was open") }
        }
        Thread.sleep(200)
        assertTrue(loggedReps.isEmpty(), "the count was saved after the weight came on: $loggedReps")
        assertEquals(null, repo.uiStateFlow.value.sessionState.activeSessionId, "the session stayed shown")
        assertEquals(null, repo.localEngine.getSessionState().activeSessionId, "the session stayed active")
        assertTrue(runBlocking { repo.localEngine.listSessions("u-alex") }.isEmpty(), "the empty session stayed")
    }

    @Test
    fun `a Finish while a confirmed count's Free Lift session is made keeps the finished session`() {
        connectStreamingOff()
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        // The log has made its Free Lift session; the lifter taps Finish before the save. The Finish
        // completes that session and ends the set (closing the prompt), so the log then rolls back.
        val sessionId = AtomicReference<String?>(null)
        val finished = CountDownLatch(1)
        repo.afterFinishWorkoutForTest = { finished.countDown() }
        repo.beforeConfirmedCountSaveForTest = {
            repo.beforeConfirmedCountSaveForTest = null
            sessionId.set(repo.uiStateFlow.value.sessionState.activeSessionId)
            repo.finishWorkout()
            finished.await(10, TimeUnit.SECONDS)
        }
        try {
            repo.confirmRepCount(8)
            awaitTrue("message saying nothing was logged") {
                effects.any { it is KioskEffect.ShowMessage && it.message.startsWith("The set changed while the rep prompt was open") }
            }
            assertEquals(0L, finished.count, "the Finish did not run inside the log")
            val id = sessionId.get()
            assertNotNull(id, "the log made no session")
            assertTrue(
                effects.any { it is KioskEffect.ShowWorkoutSummary && it.session.id == id },
                "the Finish showed no summary for the session"
            )
            assertTrue(loggedReps.isEmpty(), "the count was saved after the Finish: $loggedReps")
            val stored = runBlocking { repo.localEngine.listSessions("u-alex") }.singleOrNull { it.id == id }
            assertNotNull(stored, "the finished session was dropped")
            assertNotNull(stored!!.completedAt)
        } finally {
            repo.afterFinishWorkoutForTest = null
        }
    }

    @Test
    fun `a confirmed count is not logged once frames went stale while the prompt was open`() {
        openPromptOverFreshOffFrames()
        // No frame for over a second with the socket still open: the "off" the prompt opened on is stale.
        Thread.sleep(MotorAccessoryGate.TELEMETRY_FRESH_MS + 300L)
        assertTrue(localDaemon.connected.value, "the stall watchdog dropped the link first")
        repo.confirmRepCount(8) // between two of the dialog's own checks
        awaitTrue("message saying nothing was logged") {
            effects.any { it is KioskEffect.ShowMessage && it.message.startsWith("The set changed while the rep prompt was open") }
        }
        Thread.sleep(200)
        assertTrue(loggedReps.isEmpty(), "a count was logged on a stale 'off': $loggedReps")
    }

    @Test
    fun `a frame reading on that ends a stall never leaves its stamp vouching for the stale off before it`() {
        openPromptOverFreshOffFrames()
        // No frame for over a second with the socket still open: only a fresh frame lets the prompt stay.
        Thread.sleep(MotorAccessoryGate.TELEMETRY_FRESH_MS + 300L)
        assertTrue(localDaemon.connected.value, "the stall watchdog dropped the link first")
        assertFalse(repo.repPromptMayStayOpen(), "the stalled 'off' still let the prompt stay")

        // Inside the daemon client, between the engaged frame's two writes (frame and stamp): what a
        // check running there (the save's last check) would see. Records only: the hook runs on the
        // socket's reader thread. Both readings go in as one pair, so the test never sees one without
        // the other.
        // (may the prompt stay open there, is the stamp ahead of the frame)
        val seen = CopyOnWriteArrayList<Pair<Boolean, Boolean>>()
        localDaemon.betweenTelemetryWritesForTest = { frame ->
            if (frame.weightEnabled) {
                val mayStay = repo.repPromptMayStayOpen()
                val stampAhead = localDaemon.isLastTelemetryFresh(200L) && localDaemon.lastLocalTelemetry.value !== frame
                seen += (mayStay to stampAhead)
            }
        }
        try {
            sendFrame(telemetry(weightEnabled = true))
            awaitTrue("the hook ran with the engaged frame") { seen.isNotEmpty() }
        } finally {
            localDaemon.betweenTelemetryWritesForTest = null
        }
        assertEquals(listOf(false), seen.map { it.second }, "a fresh stamp vouched for the frame before it")
        assertEquals(listOf(false), seen.map { it.first }, "the prompt could stay open on the stale 'off' while the engaged frame came in")
    }

    /**
     * The local daemon socket is up and streams frames reading the weight off (the repository isn't
     * started: its own collector doesn't handle them, as in RepCountPromptRepositoryTest).
     */
    private fun connectStreamingOff(daemon: LocalDaemonFailSafeClient = localDaemon) {
        streamOff = true
        daemon.start()
        awaitTrue("live weight-off telemetry") {
            daemon.connected.value && daemon.hasReconciledCurrentConnection() && daemon.isLastTelemetryFresh(200L)
        }
    }

    /** Streams off frames from the local daemon and opens the "No reps counted" prompt over them. */
    private fun openPromptOverFreshOffFrames() {
        wsFrames = listOf(telemetry(weightEnabled = false))
        repo.start()
        awaitTrue("local link up and reconciled, and the kiosk confirms the weight off") {
            localDaemon.connected.value && localDaemon.hasReconciledCurrentConnection() &&
                localDaemon.lastLocalTelemetry.value != null && repo.weightOffConfirmedForTest()
        }
        repo.logCompletedSet()
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        sendFrame(telemetry(weightEnabled = false))
        awaitTrue("the fresh frame in") { localDaemon.isLastTelemetryFresh(200L) }
        assertTrue(repo.repPromptMayStayOpen(), "fresh frames read the weight off: the prompt may stay open")
        assertTrue(effects.none { it is KioskEffect.DismissRepPrompt })
    }

    /**
     * Taps Log Set with nothing counted right after a Weight On tap no frame has answered: the log
     * waits for a frame past the engage settle window (disableWeightForChange). [meanwhile] runs
     * during that wait, then a frame reading the weight off ends it.
     */
    private fun logWhileWeightOnTapUnresolved(meanwhile: () -> Unit) {
        wsFrames = listOf(telemetry(weightEnabled = false))
        repo.start()
        awaitTrue("local link up and reconciled, and the kiosk confirms the weight off") {
            localDaemon.connected.value && localDaemon.hasReconciledCurrentConnection() &&
                localDaemon.lastLocalTelemetry.value != null && repo.weightOffConfirmedForTest()
        }
        repo.toggleWeight()
        awaitTrue("enable_weight sent to the daemon") { received.any { "enable_weight" in it } }
        val tappedAt = System.currentTimeMillis()
        repo.logCompletedSet()
        awaitTrue("disable_weight sent by the log") { received.any { "disable_weight" in it } }
        Thread.sleep(150)
        assertTrue(effects.isEmpty(), "the log did not wait for the engage to resolve: $effects")
        meanwhile()
        // Past the settle window, inside the log's wait: a frame reads the weight off.
        Thread.sleep((MotorAccessoryGate.ENGAGE_SETTLE_MS + 150L - (System.currentTimeMillis() - tappedAt)).coerceAtLeast(0L))
        sendFrame(telemetry(weightEnabled = false))
    }

    private fun sendFrame(frame: String) {
        awaitTrue("a daemon socket open") { sockets.isNotEmpty() }
        sockets.forEach { runCatching { it.send(frame) } }
    }

    private fun newLocalDaemon(repoScope: CoroutineScope) = LocalDaemonFailSafeClient(
        daemonBaseUrlProvider = { "http://127.0.0.1:${mockDaemon.listeningPort}" },
        scope = repoScope,
        uiAliveCheck = { true }
    )

    /** A repository on [repoScope]; its effects and logged sets are collected on [scope]. */
    private fun newRepo(repoScope: CoroutineScope, daemon: LocalDaemonFailSafeClient): SwonalRepository {
        val tempDir = Files.createTempDirectory("swonal-rep-prompt-weight-on-test-").toFile()
        val prefs = SwonalPreferences(testContext(tempDir))
        prefs.localDaemonUrl = "http://127.0.0.1:${mockDaemon.listeningPort}"
        val r = SwonalRepository(
            prefs = prefs,
            scope = repoScope,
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
                    loggedReps += obj["setLog"]!!.jsonObject["repsCompleted"]!!.jsonPrimitive.int
                }
            }
        }
        return r
    }

    private fun telemetry(weightEnabled: Boolean, repCount: Int = 0): String =
        """{"type":"telemetry","weight_enabled":$weightEnabled,"rep_count":$repCount}"""

    /** How many "Nothing was logged" messages the kiosk has shown so far. */
    private fun nothingLoggedMessages(): Int =
        effects.count { it is KioskEffect.ShowMessage && it.message.contains("Nothing was logged") }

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
