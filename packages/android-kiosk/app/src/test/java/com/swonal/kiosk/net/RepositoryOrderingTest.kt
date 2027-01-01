package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Orderings that span the whole repository: a real [SwonalRepository] in server sync, with a fake
 * Swonal server and a fake local daemon (MockWebServer WebSockets).
 */
class RepositoryOrderingTest {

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

    private fun testContext(dir: File): Context {
        val prefs = MemoryPrefs()
        return object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getApplicationContext(): Context = this
        }
    }

    /** One WebSocket a fake endpoint accepted, and every text message it received, in order. */
    private class Conn(val ws: WebSocket) {
        val received = CopyOnWriteArrayList<String>()
        @Volatile var open = true
        fun sentTypes(): List<String> = received.map { typeOf(it) }
        fun accessoriesSet(): List<String> = received.filter { typeOf(it) == "set_accessory" }.map { accessoryOf(it) }
    }

    /**
     * A MockWebServer that upgrades WebSocket requests to `/ws` (the server's and the daemon's live
     * link) and answers anything else with 404. Other sockets, such as cloud sync's `/ws/sync`, are
     * refused, so [latest] is always the kiosk's live link.
     */
    private class FakeEndpoint(private val onOpen: (Conn) -> Unit = {}, private val onText: (Conn, String) -> Unit = { _, _ -> }) {
        val server = MockWebServer()
        val conns = CopyOnWriteArrayList<Conn>()

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (!request.getHeader("Upgrade").equals("websocket", ignoreCase = true) ||
                        request.path?.substringBefore('?') != "/ws"
                    ) {
                        return MockResponse().setResponseCode(404)
                    }
                    return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        private var conn: Conn? = null
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            val c = Conn(webSocket)
                            conn = c
                            conns += c
                            onOpen(c)
                        }
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            conn?.let { it.received += text; onText(it, text) }
                        }
                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { conn?.open = false }
                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { conn?.open = false }
                    })
                }
            }
            server.start()
        }

        val baseUrl: String get() = "http://127.0.0.1:${server.port}"
        fun latest(): Conn? = conns.lastOrNull()
        fun shutdown() {
            conns.forEach { runCatching { it.ws.close(1000, "done") } }
            runCatching { server.shutdown() }
        }
    }

    companion object {
        private val TYPE = Regex("\"type\"\\s*:\\s*\"([a-z_]+)\"")
        private val ACCESSORY = Regex("\"accessory\"\\s*:\\s*\"([A-Z_]+)\"")
        fun typeOf(json: String) = TYPE.find(json)?.groupValues?.get(1).orEmpty()
        fun accessoryOf(json: String) = ACCESSORY.find(json)?.groupValues?.get(1).orEmpty()
        fun frame(accessory: String) =
            """{"type":"telemetry","weight_enabled":false,"target_weight_lb":30,"accessory":"$accessory"}"""

        private const val SEED = """
            {
              "users": [ { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" } ],
              "exercises": [
                { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
              ]
            }
        """
    }

    /** What the current test's wait is about, printed with a timeout (CI shows only the trace). */
    @Volatile private var describeState: () -> String = { "" }

    /**
     * Polls [condition] for up to [timeoutMs]. Returns false on a timeout (printing [describeState]),
     * so each call site asserts it: CI's short test output names the call site's line.
     */
    private fun waitUntil(what: String, timeoutMs: Long = 15_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) {
                System.err.println("timed out waiting for $what; ${describeState()}")
                return false
            }
            Thread.sleep(10)
        }
        return true
    }


    private val cleanup = mutableListOf<() -> Unit>()

    @AfterEach
    fun tearDown() {
        cleanup.asReversed().forEach { runCatching { it() } }
    }

    private class Rig(
        val scope: CoroutineScope,
        val repo: SwonalRepository,
        val localClient: LocalDaemonFailSafeClient,
        val daemon: FakeEndpoint,
        val server: FakeEndpoint
    )

    /** A started repository in server sync, connected to [server] and to the local [daemon]. */
    private fun startRig(daemon: FakeEndpoint, server: FakeEndpoint): Rig {
        val tempDir = Files.createTempDirectory("swonal-ordering-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefs = SwonalPreferences(testContext(tempDir)).also {
            it.syncMode = SyncMode.SERVER_SYNC
            it.syncServerUrl = server.baseUrl
        }
        val localClient = LocalDaemonFailSafeClient(daemonBaseUrlProvider = { daemon.baseUrl }, scope = scope, uiAliveCheck = { true })
        val repo = SwonalRepository(
            prefs = prefs,
            scope = scope,
            apiClientOverride = SwonalApiClient(baseUrlProvider = { server.baseUrl }),
            localDaemonOverride = localClient,
            localDbPath = ":memory:",
            seedCatalogJson = SEED.trimIndent(),
            secretCipherOverride = PlaintextTestCipher
        )
        cleanup += { tempDir.deleteRecursively() }
        cleanup += { scope.cancel() }
        cleanup += { runCatching { repo.stop() } }
        repo.start()
        return Rig(scope, repo, localClient, daemon, server)
    }

    @Test
    fun `an engage whose local connection reopened after the admission check waits for BAR to be restored`() {
        // The daemon reports what it was last told; a new connection is a restart, on HANDLES.
        val daemonAccessory = AtomicReference("HANDLES")
        val daemonFrames = AtomicBoolean(true)
        // What the server's frames say. While it hasn't noticed a daemon restart, it keeps saying BAR.
        val serverMirrorsDaemon = AtomicBoolean(true)
        val serverAccessory = AtomicReference("HANDLES")

        val daemon = FakeEndpoint(
            onOpen = { daemonAccessory.set("HANDLES") },
            onText = { _, text -> if (typeOf(text) == "set_accessory") daemonAccessory.set(accessoryOf(text)) }
        )
        val server = FakeEndpoint(onOpen = { it.ws.send("""{"type":"daemon_status","connected":true}""") })
        cleanup += { daemon.shutdown() }
        cleanup += { server.shutdown() }

        // Both links stream weight-off frames every 40 ms, like the real daemon and server.
        val ticking = AtomicBoolean(true)
        val ticker = Thread {
            while (ticking.get()) {
                if (serverMirrorsDaemon.get()) serverAccessory.set(daemonAccessory.get())
                daemon.latest()?.takeIf { it.open && daemonFrames.get() }?.let { runCatching { it.ws.send(frame(daemonAccessory.get())) } }
                server.latest()?.takeIf { it.open }?.let { runCatching { it.ws.send(frame(serverAccessory.get())) } }
                Thread.sleep(40)
            }
        }.apply { isDaemon = true; start() }
        cleanup += { ticking.set(false); ticker.join(2_000) }

        val rig = startRig(daemon, server)
        val repo = rig.repo
        val messages = CopyOnWriteArrayList<String>()
        val effectsJob = rig.scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            repo.effectsFlow.collect { if (it is KioskEffect.ShowMessage) messages += it.message }
        }
        cleanup += { effectsJob.cancel() }
        describeState = {
            val ui = repo.uiStateFlow.value
            "ws=${ui.wsConnected} daemon=${ui.daemonConnected} localReconciled=${rig.localClient.hasReconciledCurrentConnection()} " +
                "auth=${ui.authRequired} loaded=${ui.exercisesLoaded} daemonAcc=${daemonAccessory.get()} serverAcc=${serverAccessory.get()} " +
                "daemonConns=${daemon.conns.map { it.received }} serverConns=${server.conns.map { it.sentTypes() }}"
        }

        // Connected on both links, unlocked, and the lifter has picked BAR; the daemon shows it.
        assertTrue(waitUntil("both links up") {
            repo.uiStateFlow.value.wsConnected && repo.uiStateFlow.value.daemonConnected &&
                rig.localClient.hasReconciledCurrentConnection() && repo.uiStateFlow.value.exercisesLoaded &&
                !repo.uiStateFlow.value.authRequired
        }, "timed out waiting for both links up")
        // Let startup finish first (its first attachment send is automatic, and a late one would race
        // the pick below on a slow machine).
        assertTrue(waitUntil("startup settled") { repo.uiStateFlow.value.activeAccessory != null }, "timed out waiting for startup settled")
        Thread.sleep(500)
        repo.setAccessory("BAR")
        assertTrue(waitUntil("BAR on the daemon") { daemonAccessory.get() == "BAR" && serverAccessory.get() == "BAR" }, "timed out waiting for BAR on the daemon")
        // And the kiosk itself has handled frames showing BAR (so the change counts as arrived), not
        // just the fake daemon: the local client's frame counter advances only after each frame's
        // attachment report has been handled. Otherwise, on a slow machine, the restart below would
        // strand an unconfirmed change, which by design blocks engaging until the lifter re-picks.
        assertTrue(waitUntil("the kiosk seeing BAR") {
            rig.localClient.lastLocalTelemetry.value?.accessory == "BAR" && repo.telemetryFlow.value.accessory == "BAR"
        }, "timed out waiting for the kiosk seeing BAR")
        val framesAtBar = rig.localClient.telemetrySnapshot().frames
        assertTrue(waitUntil("BAR frames handled") { rig.localClient.telemetrySnapshot().frames >= framesAtBar + 5 }, "timed out waiting for BAR frames handled")
        // BAR is the last attachment the daemon was told, and stays: no later change is in flight
        // when the restart below closes this connection.
        fun commandsSent() = daemon.latest()!!.received.count { typeOf(it) != "ping" }
        val sentBeforeRestart = commandsSent()
        Thread.sleep(500)
        assertEquals(sentBeforeRestart, commandsSent(), "the kiosk was still sending: ${daemon.latest()!!.received}")
        assertEquals("BAR", daemonAccessory.get(), "an attachment change after the BAR pick")

        // The daemon restarts between the engage's admission check and its handoff. The server
        // hasn't noticed yet, so its frames stay fresh and still say BAR.
        val oldConn = daemon.latest()!!
        var newConn: Conn? = null
        repo.afterEngageAdmissionCheckForTest = {
            repo.afterEngageAdmissionCheckForTest = null
            serverMirrorsDaemon.set(false)
            daemonFrames.set(false)
            oldConn.ws.close(1001, "daemon restart")
            assertTrue(waitUntil("the new local connection") {
                val c = daemon.latest()
                c != null && c !== oldConn && rig.localClient.currentSocket() != null
            }, "timed out waiting for the new local connection")
            newConn = daemon.latest()
        }
        repo.toggleWeight()
        assertNotNull(newConn, "the admission hook must have run")
        val reopened = newConn!!

        // No enable on the new connection (or anywhere) before its first frame is reconciled.
        Thread.sleep(300)
        assertFalse("enable_weight" in reopened.sentTypes(), "enable before reconciliation: ${reopened.received}")
        assertFalse(server.conns.any { "enable_weight" in it.sentTypes() }, "enable sent via the server")
        assertFalse(rig.localClient.hasReconciledCurrentConnection())

        // The daemon's first frames on the new connection show its HANDLES boot default; the server
        // notices the restart and follows the daemon again.
        daemonFrames.set(true)
        serverMirrorsDaemon.set(true)
        server.latest()!!.ws.send("""{"type":"daemon_status","connected":true}""")
        assertTrue(waitUntil("the new connection reconciled") { rig.localClient.hasReconciledCurrentConnection() }, "timed out waiting for the new connection reconciled")
        // Past the engage debounce and settle window, with fresh frames since.
        Thread.sleep(1_200)

        // Tapped again until it engages, as a lifter would after a "waiting for the motor" message;
        // a refusal that never clears would be a bug and fails here.
        var taps = 0
        while ("enable_weight" !in reopened.sentTypes() && taps < 10) {
            repo.toggleWeight()
            taps++
            waitUntil("enable after tap $taps", timeoutMs = 800) { "enable_weight" in reopened.sentTypes() }
        }
        // If it never engaged, say why at a line of its own (CI's short output shows only the line).
        if ("enable_weight" !in reopened.sentTypes()) {
            // Diagnostics, one cause per line (CI's short output shows only the line number).
            assertEquals(2, daemon.conns.size, "the local daemon link reconnected again: ${daemon.conns.size}")
            assertEquals(1, server.conns.size, "the server link reconnected: ${server.conns.size}")
            assertFalse(messages.any { "The bar change may not have reached" in it }, "a stranded BAR change: $messages")
            assertFalse(messages.any { "The handles change may not have reached" in it }, "a stranded HANDLES change: $messages")
            assertFalse(messages.any { "may not have reached the motor" in it }, "a stranded change blocked engaging: $messages")
            assertFalse(messages.any { "Waiting for the motor" in it }, "weight-off never confirmed: $messages")
            assertFalse(messages.any { "Unable to reach the motor" in it }, "no socket for the handoff: $messages")
        }
        assertTrue("enable_weight" in reopened.sentTypes(), "no engage after $taps taps; $messages; ${describeState()}")

        // BAR was restored on that same connection before the enable.
        val types = reopened.received.toList()
        val enableAt = types.indexOfFirst { typeOf(it) == "enable_weight" }
        val barAt = types.indexOfFirst { typeOf(it) == "set_accessory" && accessoryOf(it) == "BAR" }
        assertTrue(barAt in 0 until enableAt, "BAR must precede enable on the same connection: $types")
        assertFalse(server.conns.any { "enable_weight" in it.sentTypes() }, "enable sent via the server")
    }

    /**
     * A home server that can't reach the daemon itself (it listens on loopback only) shows the kiosk's own frames,
     * sent back a moment later. Their change to the boot default is the restart the kiosk is already restoring from,
     * not another client's pick.
     */
    @Test
    fun `a daemon restart echoed by the server while the motor board reconnects still gets BAR back`() {
        val daemonAccessory = AtomicReference("HANDLES")
        val boardLost = AtomicBoolean(false)
        val daemon = FakeEndpoint(
            onOpen = { daemonAccessory.set("HANDLES") },
            onText = { _, text -> if (typeOf(text) == "set_accessory") daemonAccessory.set(accessoryOf(text)) }
        )
        val server = FakeEndpoint(onOpen = { it.ws.send("""{"type":"daemon_status","connected":false}""") })
        cleanup += { daemon.shutdown() }
        cleanup += { server.shutdown() }
        fun live(accessory: String, lost: Boolean, extra: String = "") =
            """{"type":"telemetry","weight_enabled":false,"target_weight_lb":30,"accessory":"$accessory","link_lost":$lost$extra}"""
        val ticking = AtomicBoolean(true)
        val echoes = java.util.ArrayDeque<String>()
        val ticker = Thread {
            while (ticking.get()) {
                daemon.latest()?.takeIf { it.open }?.let {
                    val accessory = daemonAccessory.get()
                    val lost = boardLost.get()
                    runCatching { it.ws.send(live(accessory, lost)) }
                    echoes += live(accessory, lost, ""","source":"kiosk"""")
                }
                // About 200 ms behind the kiosk's own frames.
                if (echoes.size > 5) server.latest()?.takeIf { it.open }?.let { runCatching { it.ws.send(echoes.poll()!!) } }
                Thread.sleep(40)
            }
        }.apply { isDaemon = true; start() }
        cleanup += { ticking.set(false); ticker.join(2_000) }

        val rig = startRig(daemon, server)
        val repo = rig.repo
        describeState = { "daemonAcc=${daemonAccessory.get()} conns=${daemon.conns.map { it.received }}" }
        assertTrue(waitUntil("both links up") {
            repo.uiStateFlow.value.wsConnected && rig.localClient.hasReconciledCurrentConnection() &&
                repo.uiStateFlow.value.exercisesLoaded && !repo.uiStateFlow.value.authRequired
        }, "timed out waiting for both links up")
        Thread.sleep(500)
        repo.setAccessory("BAR")
        assertTrue(waitUntil("the kiosk seeing BAR") {
            daemonAccessory.get() == "BAR" && rig.localClient.lastLocalTelemetry.value?.accessory == "BAR"
        }, "timed out waiting for the kiosk seeing BAR")
        // Long enough for the echoes to show BAR too, and for the pick to have settled.
        Thread.sleep(MotorAccessoryGate.SEND_RESOLVE_MS + 500)

        // The daemon restarts and takes a while to reach the motor board: no automatic change may go out yet.
        val oldConn = daemon.latest()!!
        boardLost.set(true)
        oldConn.ws.close(1001, "daemon restart")
        assertTrue(waitUntil("the new connection reconciled") {
            daemon.latest() !== oldConn && rig.localClient.hasReconciledCurrentConnection()
        }, "timed out waiting for the new connection reconciled")
        Thread.sleep(1_000)
        assertFalse("set_accessory" in daemon.latest()!!.sentTypes(), "a change sent while the board link was down")
        assertEquals("BAR", repo.heldAttachmentForTest(), "the bar owed after the restart was dropped")
        boardLost.set(false)
        assertTrue(waitUntil("BAR back on the daemon", timeoutMs = 5_000) { daemonAccessory.get() == "BAR" }, "BAR wasn't restored")
    }

    @Test
    fun `a stale session mirror cannot clear a routine's session`() {
        val daemon = FakeEndpoint()
        val server = FakeEndpoint()
        cleanup += { daemon.shutdown() }
        cleanup += { server.shutdown() }
        val rig = startRig(daemon, server)
        val repo = rig.repo
        assertTrue(waitUntil("hydrated") { repo.uiStateFlow.value.exercisesLoaded && !repo.uiStateFlow.value.authRequired }, "timed out waiting for hydrated")
        val alexId = repo.uiStateFlow.value.users.first { it.name == "Alex" }.id

        // The mirror is handed a state from before the routine and pauses before applying it.
        val paused = CountDownLatch(1)
        val release = CountDownLatch(1)
        val afterApply = AtomicReference<String?>("unset")
        val armed = AtomicBoolean(true)
        repo.sessionMirrorForTest = { apply ->
            if (armed.compareAndSet(true, false)) {
                paused.countDown()
                release.await(5, TimeUnit.SECONDS)
                apply()
                afterApply.set(repo.uiStateFlow.value.sessionState.activeSessionId)
            } else {
                apply()
            }
        }
        // A real change (a StateFlow skips equal values), with no session active yet.
        assertEquals(null, repo.localEngine.getSessionState().activeSessionId)
        repo.localEngine.setRestTimer(System.currentTimeMillis() + 60_000L)
        assertTrue(paused.await(5, TimeUnit.SECONDS), "the mirror must pick up the update")

        // A routine starts meanwhile and publishes its session.
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "",
                userId = alexId,
                name = "Bench day",
                blocks = listOf(
                    WorkoutBlock(
                        blockType = "STRAIGHT_SET",
                        restSeconds = 60,
                        items = listOf(WorkoutBlockItem(exerciseId = "ex-bench", sets = 2, targetReps = 10, targetWeightLb = 30.0))
                    )
                )
            )
        )
        assertTrue(waitUntil("routine started") {
            val ui = repo.uiStateFlow.value
            ui.routineSteps.isNotEmpty() && ui.sessionState.activeSessionId != null
        }, "timed out waiting for routine started")
        val routineSession = repo.uiStateFlow.value.sessionState.activeSessionId

        // The paused mirror resumes: right after its update, the routine's session is still active.
        release.countDown()
        assertTrue(waitUntil("mirror applied") { afterApply.get() != "unset" }, "timed out waiting for mirror applied")
        assertEquals(routineSession, afterApply.get())
        assertEquals(routineSession, repo.uiStateFlow.value.sessionState.activeSessionId)
        repo.sessionMirrorForTest = null
    }

    @Test
    fun `a cached telemetry replay does not become the set's held rep count`() {
        // The server's cache holds an old frame (rep_count 6, e.g. from before it lost the daemon)
        // and replays it, tagged snapshot, as the first frame when the kiosk connects. It describes
        // no current set. After it, live frames stream as usual: weight off, the board at 0 reps.
        val server = FakeEndpoint(onOpen = {
            it.ws.send("""{"type":"daemon_status","connected":true}""")
            it.ws.send("""{"type":"telemetry","weight_enabled":false,"rep_count":6,"target_weight_lb":30,"accessory":"HANDLES","snapshot":true}""")
        })
        val daemon = FakeEndpoint()
        cleanup += { daemon.shutdown() }
        cleanup += { server.shutdown() }
        val ticking = AtomicBoolean(true)
        val ticker = Thread {
            while (ticking.get()) {
                // To every open connection, like the server's broadcast (the kiosk may hold more than one).
                server.conns.filter { it.open }.forEach {
                    runCatching { it.ws.send("""{"type":"telemetry","weight_enabled":false,"rep_count":0,"target_weight_lb":33,"accessory":"HANDLES"}""") }
                }
                Thread.sleep(40)
            }
        }.apply { isDaemon = true; start() }
        cleanup += { ticking.set(false); ticker.join(2_000) }

        val rig = startRig(daemon, server)
        val repo = rig.repo
        assertTrue(waitUntil("live frames after the replay") {
            repo.uiStateFlow.value.wsConnected && repo.telemetryFlow.value.targetWeightLb == 33.0
        }, "timed out waiting for live frames after the replay; telemetry=${repo.telemetryFlow.value} serverConns=${server.conns.size}")
        Thread.sleep(200)

        // No reps were counted for any current set: the held count must be 0, so "Complete & Log
        // Set" asks how many reps instead of logging the cached 6.
        assertEquals(0, repo.setRepCountFlow.value)
    }
}
