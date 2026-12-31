package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.LOAD_REFUSED_ENGAGED
import com.swonal.kiosk.model.REQUIRE_DISENGAGED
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
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Loads held or refused over the server link (no local daemon link), as [LoadRefusalServerPathTest]
 * but on their own harness, so their timing never touches that class's: a Smart Handle press the
 * server relays, an attachment owed after a Weight On tap, and the server's own refusal of an
 * unflagged weight.
 */
class ServerPathLoadHoldTest {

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

    /**
     * A Swonal server with its daemon behind it: it reports the daemon connected, streams the
     * daemon's frames (weight off, the attachment and weight it took last), and, while [refuse] is
     * set, answers a flagged load with the daemon's refusal instead of taking it.
     */
    private class FakeServer {
        val server = MockWebServer()
        val received = CopyOnWriteArrayList<JsonObject>()
        val refuse = AtomicReference<String?>(null)
        /**
         * While set, the server's own engaged pre-check refuses an unflagged set_weight (one it
         * doesn't leave to the daemon): an error with code ENGAGED naming the command, to the
         * sender only.
         */
        val refuseUnflaggedWeight = AtomicBoolean(false)
        /**
         * While set, an unflagged set_weight is refused as `server-app` relays the daemon's refusal of
         * it (it forwards every client set_weight flagged) with the board link down: LINK_LOST,
         * unmarked, to the sender only.
         */
        val refuseUnflaggedWeightLinkLost = AtomicBoolean(false)
        val accessory = AtomicReference("HANDLES")
        val weightLb = AtomicReference(25.0)
        /** While set, the server turns away new sockets (the kiosk's reconnects). */
        val rejectSockets = AtomicBoolean(false)
        /** While set, a new socket gets no daemon_status when it opens (the server is slow to send it). */
        val holdDaemonStatus = AtomicBoolean(false)
        /** How many sockets the server has opened. */
        val opens = java.util.concurrent.atomic.AtomicInteger(0)
        @Volatile var socket: WebSocket? = null

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (!request.getHeader("Upgrade").equals("websocket", ignoreCase = true) ||
                        request.path?.substringBefore('?') != "/ws" || rejectSockets.get()
                    ) {
                        return MockResponse().setResponseCode(404)
                    }
                    return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            socket = webSocket
                            opens.incrementAndGet()
                            if (!holdDaemonStatus.get()) webSocket.send("""{"type":"daemon_status","connected":true}""")
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val obj = SwonalJson.parseToJsonElement(text).jsonObject
                            received += obj
                            val type = obj["type"]?.jsonPrimitive?.content
                            if (type != "set_accessory" && type != "set_weight") return
                            if (type == "set_weight" && !obj.flagged() && refuseUnflaggedWeight.get()) {
                                webSocket.send("""{"type":"error","code":"ENGAGED","command":"set_weight","message":"$SERVER_ENGAGED_MESSAGE"}""")
                                return
                            }
                            if (type == "set_weight" && !obj.flagged() && refuseUnflaggedWeightLinkLost.get()) {
                                webSocket.send("""{"type":"error","code":"LINK_LOST","command":"set_weight","message":"Refused: motor board link lost (reconnecting)"}""")
                                return
                            }
                            val code = refuse.get()
                            if (code != null && obj.flagged()) {
                                webSocket.send("""{"type":"error","code":"$code","command":"$type","message":"Refused: weight is engaged"}""")
                            } else if (type == "set_accessory") {
                                accessory.set(obj["accessory"]!!.jsonPrimitive.content)
                            } else {
                                weightLb.set(obj["weight_lb"]!!.jsonPrimitive.content.toDouble())
                            }
                        }
                    })
                }
            }
            server.start()
        }

        val baseUrl: String get() = "http://127.0.0.1:${server.port}"
        fun frame() =
            """{"type":"telemetry","weight_enabled":false,"target_weight_lb":${weightLb.get()},"accessory":"${accessory.get()}"}"""
        fun loads(type: String): List<JsonObject> = received.filter { it["type"]?.jsonPrimitive?.content == type }
    }

    companion object {
        /** The server link comes up in well under a second; a cold or busy JVM can take far longer. */
        private const val LINK_UP_TIMEOUT_MS = 30_000L

        private const val SERVER_ENGAGED_MESSAGE = "Cannot change weight from remote WebSocket while resistance is engaged"

        private fun JsonObject.flagged(): Boolean = this[REQUIRE_DISENGAGED]?.jsonPrimitive?.booleanOrNull == true

        private val SEED = """
            {
              "users": [ { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" } ],
              "exercises": [
                { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" },
                { "id": "ex-squat", "name": "Front Squat", "muscleGroup": "Legs", "accessory": "BAR", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
              ]
            }
        """.trimIndent()
    }

    private val cleanup = mutableListOf<() -> Unit>()

    @AfterEach
    fun tearDown() {
        cleanup.asReversed().forEach { runCatching { it() } }
    }

    private fun waitUntil(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) =
        waitUntil({ what }, timeoutMs, condition)

    private fun waitUntil(what: () -> String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() >= deadline) assertTrue(condition(), "timed out waiting for ${what()}")
            Thread.sleep(10)
        }
    }

    @Test
    fun `a Smart Handle press the server relays holds a flagged attachment until a frame shows it`() {
        val fake = FakeServer()
        // No local daemon link: the press and the frames reach the kiosk through the server only.
        val noDaemon = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(404)
            }
            start()
        }
        cleanup += { runCatching { fake.socket?.close(1000, "done") }; runCatching { fake.server.shutdown() } }
        cleanup += { runCatching { noDaemon.shutdown() } }
        val ticking = AtomicBoolean(true)
        val ticker = Thread {
            while (ticking.get()) {
                // The daemon's status too: the kiosk may have reset it after the one sent on open.
                fake.socket?.let { runCatching { it.send("""{"type":"daemon_status","connected":true}""") } }
                fake.socket?.let { runCatching { it.send(fake.frame()) } }
                Thread.sleep(40)
            }
        }.apply { isDaemon = true; start() }
        cleanup += { ticking.set(false); ticker.join(2_000) }

        val tempDir = Files.createTempDirectory("swonal-handle-server-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefsStore = MemoryPrefs()
        val context = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefsStore
            override fun getApplicationContext(): Context = this
        }
        val prefs = SwonalPreferences(context).also {
            it.syncMode = SyncMode.SERVER_SYNC
            it.syncServerUrl = fake.baseUrl
        }
        val repo = SwonalRepository(
            prefs = prefs,
            scope = scope,
            apiClientOverride = SwonalApiClient(baseUrlProvider = { fake.baseUrl }),
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:${noDaemon.port}" },
                scope = scope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )
        repo.useLegacyWeightRangeForTest()
        cleanup += { tempDir.deleteRecursively() }
        cleanup += { scope.cancel() }
        cleanup += { runCatching { repo.stop() } }
        repo.start()
        waitUntil("the server link up", timeoutMs = LINK_UP_TIMEOUT_MS) {
            val ui = repo.uiStateFlow.value
            ui.wsConnected && ui.daemonConnected && ui.exercisesLoaded && !ui.authRequired && ui.activeAccessory != null
        }
        Thread.sleep(500) // startup's own attachment sends are done
        assertTrue(!repo.loadBlockedNow(), "nothing holds loads before the press")

        fake.socket!!.send("""{"type":"handle_event","action":"toggle_weight","source":"ble"}""")
        waitUntil("the press held loads", timeoutMs = 5_000) { repo.loadBlockedNow() }
        fake.received.clear()
        assertEquals(MotorSend.REFUSED, repo.setAccessory("BAR", allowWhileEngaged = false))
        assertEquals(emptyList<JsonObject>(), fake.loads("set_accessory"))
        // Frames since the press, past the settle window, show the weight off: nothing holds loads now.
        waitUntil("the press resolved", timeoutMs = 5_000) { !repo.loadBlockedNow() }
    }

    @Test
    fun `an attachment owed after a Weight On tap is resent from a server frame once the tap resolves`() {
        val fake = FakeServer()
        // No local daemon link: frames and loads go through the server only.
        val noDaemon = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(404)
            }
            start()
        }
        cleanup += { runCatching { fake.socket?.close(1000, "done") }; runCatching { fake.server.shutdown() } }
        cleanup += { runCatching { noDaemon.shutdown() } }
        val ticking = AtomicBoolean(true)
        val linking = AtomicBoolean(true)
        val ticker = Thread {
            while (ticking.get()) {
                // The daemon's status too, until the link is up: the kiosk may have reset it after
                // the one sent on open. Not after: each one restarts the server link's freshness.
                if (linking.get()) fake.socket?.let { runCatching { it.send("""{"type":"daemon_status","connected":true}""") } }
                fake.socket?.let { runCatching { it.send(fake.frame()) } }
                Thread.sleep(40)
            }
        }.apply { isDaemon = true; start() }
        cleanup += { ticking.set(false); ticker.join(2_000) }

        val tempDir = Files.createTempDirectory("swonal-tap-resend-server-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefsStore = MemoryPrefs()
        val context = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefsStore
            override fun getApplicationContext(): Context = this
        }
        val prefs = SwonalPreferences(context).also {
            it.syncMode = SyncMode.SERVER_SYNC
            it.syncServerUrl = fake.baseUrl
        }
        val repo = SwonalRepository(
            prefs = prefs,
            scope = scope,
            apiClientOverride = SwonalApiClient(baseUrlProvider = { fake.baseUrl }),
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:${noDaemon.port}" },
                scope = scope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )
        repo.useLegacyWeightRangeForTest()
        cleanup += { tempDir.deleteRecursively() }
        cleanup += { scope.cancel() }
        cleanup += { runCatching { repo.stop() } }
        val shown = CopyOnWriteArrayList<String>()
        scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { repo.effectsFlow.collect { if (it is KioskEffect.ShowMessage) shown += it.message } }
        repo.start()
        waitUntil("the server link up", timeoutMs = LINK_UP_TIMEOUT_MS) {
            val ui = repo.uiStateFlow.value
            ui.wsConnected && ui.daemonConnected && ui.exercisesLoaded && !ui.authRequired && ui.activeAccessory != null
        }
        linking.set(false)
        Thread.sleep(500) // startup's own attachment sends are done

        val ex = repo.uiStateFlow.value.exercises
        val items = listOf("Bench Press" to 30.0, "Front Squat" to 40.0).map { (name, lb) ->
            WorkoutBlockItem(exerciseId = ex.first { it.name == name }.id, sets = 1, targetReps = 10, targetWeightLb = lb)
        }
        val mixed = WorkoutTemplate(
            id = "",
            userId = "u-alex",
            name = "Mixed",
            blocks = items.map { WorkoutBlock(blockType = "STRAIGHT_SET", restSeconds = 60, items = listOf(it)) }
        )
        // A start that can't apply (startup still settling on a loaded machine) changes nothing and
        // says why, like a refused tap: try again, as the tap below does.
        val startDeadline = System.currentTimeMillis() + 20_000
        while (repo.uiStateFlow.value.routineSteps.isEmpty()) {
            assertTrue(System.currentTimeMillis() < startDeadline, "the routine never started: $shown")
            repo.startWorkoutTemplate(mixed)
            val tried = System.currentTimeMillis() + 3_000
            while (repo.uiStateFlow.value.routineSteps.isEmpty() && System.currentTimeMillis() < tried) Thread.sleep(20)
        }
        waitUntil({
            "the routine started (steps ${repo.uiStateFlow.value.routineSteps.size}, " +
                "weights ${fake.loads("set_weight")}, owed ${repo.pendingAttachmentResendForTest()}, " +
                "blocked ${repo.loadBlockedNow()}, shown $shown, ui ${repo.uiStateFlow.value.let { listOf(it.wsConnected, it.daemonConnected, it.authRequired, it.activeUser?.id) }}, received ${fake.received})"
        }) {
            repo.uiStateFlow.value.routineSteps.size == 2 && fake.loads("set_weight").isNotEmpty() &&
                repo.pendingAttachmentResendForTest() == null
        }

        // A Weight On tap the motor never acts on (the frames keep showing the weight off). A tap
        // that finds the motor's state unknown turns the weight off instead: try again.
        val tapDeadline = System.currentTimeMillis() + 5_000
        while (fake.loads("enable_weight").isEmpty()) {
            assertTrue(System.currentTimeMillis() < tapDeadline, "no enable went out: ${fake.received}")
            repo.toggleWeight()
            Thread.sleep(400) // past the tap's bounce filter
        }
        waitUntil("the tap resolved", timeoutMs = 5_000) { !repo.loadBlockedNow() }

        // A frame owing the bar sends it from its resend (through beforeSetAccessoryForTest) or, when the backoff ends
        // between the two, from the gate's flush later in the frame, which skips that hook. So a frame owing it waits
        // until the refusal is lifted and the backoff is over. The wait holds the socket's reader thread, which also
        // reads pongs, so all the holds together stay under 1.5 s, inside the client's 2 s ping interval.
        val resendArmed = AtomicBoolean(false)
        val holdUntilMs = AtomicLong(0L)
        repo.afterFrameArrivedForTest = {
            while (repo.pendingAttachmentResendForTest() == "BAR" && (!resendArmed.get() || repo.loadRefusalBackoffForTest())) {
                val now = System.currentTimeMillis()
                holdUntilMs.compareAndSet(0L, now + 1_500)
                if (now >= holdUntilMs.get()) break
                Thread.sleep(5)
            }
        }
        cleanup += { repo.afterFrameArrivedForTest = null }
        // The squat step's bar is refused, so it is owed. Only a server frame resends it, from
        // inside that frame's reconcile: the tap, resolved by earlier frames, must not hold it there.
        fake.refuse.set(LOAD_REFUSED_ENGAGED)
        repo.stepRoutine(1)
        waitUntil("the bar owed") { repo.pendingAttachmentResendForTest() == "BAR" }
        assertEquals("HANDLES", fake.accessory.get())
        val blockedAtResend = CopyOnWriteArrayList<Boolean>()
        repo.beforeSetAccessoryForTest = { blockedAtResend += repo.loadBlockedNow() }
        fake.refuse.set(null)
        resendArmed.set(true)
        waitUntil("the bar sent again") { fake.accessory.get() == "BAR" && repo.pendingAttachmentResendForTest() == null }
        repo.beforeSetAccessoryForTest = null
        repo.afterFrameArrivedForTest = null
        assertTrue(blockedAtResend.isNotEmpty(), "a frame tried the resend")
        assertEquals(List(blockedAtResend.size) { false }, blockedAtResend.toList())
        assertTrue(fake.loads("set_accessory").all { it.flagged() }, "${fake.received}")
    }

    @Test
    fun `a tap goes from the motor's load once a frame after the server's daemon link changed shows it`() {
        val fake = FakeServer()
        // No local daemon link: the lifter's weight goes through the server only.
        val noDaemon = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(404)
            }
            start()
        }
        cleanup += { runCatching { fake.socket?.close(1000, "done") }; runCatching { fake.server.shutdown() } }
        cleanup += { runCatching { noDaemon.shutdown() } }
        val ticking = AtomicBoolean(true)
        val linking = AtomicBoolean(true)
        // While set, the daemon sends no frames: the test sends its own. Each loop counts once it sent all it would.
        val quiet = AtomicBoolean(false)
        val loops = AtomicInteger(0)
        val ticker = Thread {
            while (ticking.get()) {
                // The daemon's status until the link is up only: each one is a daemon link change.
                if (linking.get()) fake.socket?.let { runCatching { it.send("""{"type":"daemon_status","connected":true}""") } }
                if (!quiet.get()) fake.socket?.let { runCatching { it.send(fake.frame()) } }
                loops.incrementAndGet()
                Thread.sleep(40)
            }
        }.apply { isDaemon = true; start() }
        cleanup += { ticking.set(false); ticker.join(2_000) }

        val tempDir = Files.createTempDirectory("swonal-tap-daemon-change-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefsStore = MemoryPrefs()
        val context = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefsStore
            override fun getApplicationContext(): Context = this
        }
        val prefs = SwonalPreferences(context).also {
            it.syncMode = SyncMode.SERVER_SYNC
            it.syncServerUrl = fake.baseUrl
        }
        val repo = SwonalRepository(
            prefs = prefs,
            scope = scope,
            apiClientOverride = SwonalApiClient(baseUrlProvider = { fake.baseUrl }),
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:${noDaemon.port}" },
                scope = scope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )
        repo.useLegacyWeightRangeForTest()
        cleanup += { tempDir.deleteRecursively() }
        cleanup += { scope.cancel() }
        cleanup += { runCatching { repo.stop() } }
        repo.start()
        waitUntil("the server link up", timeoutMs = LINK_UP_TIMEOUT_MS) {
            val ui = repo.uiStateFlow.value
            ui.wsConnected && ui.daemonConnected && ui.exercisesLoaded && !ui.authRequired && ui.activeAccessory != null
        }
        linking.set(false)
        Thread.sleep(500) // startup's own sends are done
        // No frame settles a tap by its arrival time alone here.
        repo.tapBaseSettleMs = 60_000L
        val weights = { fake.loads("set_weight").map { it["weight_lb"]!!.jsonPrimitive.content.toDouble() } }
        // Each tap's own set_weight: the first one the server received after it was tapped.
        fun tapSends(delta: Double): Double {
            val before = weights().size
            repo.stepWeight(delta)
            waitUntil({ "the tap sent: ${weights()}" }) { weights().size > before }
            return weights()[before]
        }
        assertEquals(20.0, tapSends(-5.0))

        // A frame built before that tap (25 lb), then the server's daemon link drops and comes back, behind the same
        // socket, with no frame since: +5 still goes from the lighter of the 20 sent and the 25 shown (25, not 30).
        quiet.set(true)
        // Two whole loops since: none sends a frame any more.
        val loopsAtQuiet = loops.get()
        waitUntil("the daemon's frames paused") { loops.get() >= loopsAtQuiet + 2 }
        fake.socket!!.send("""{"type":"telemetry","weight_enabled":false,"target_weight_lb":25.0,"accessory":"${fake.accessory.get()}"}""")
        waitUntil("the earlier frame shown") { repo.latestTelemetryFrame().targetWeightLb == 25.0 }
        fake.socket!!.send("""{"type":"daemon_status","connected":false}""")
        waitUntil("the daemon link shown down") { !repo.uiStateFlow.value.daemonConnected }
        fake.socket!!.send("""{"type":"daemon_status","connected":true}""")
        waitUntil("the daemon link shown up") { repo.uiStateFlow.value.daemonConnected }
        // A frame on the local link isn't ordered with the server's: it never settles the server's send.
        repo.handleLocalTelemetryFrame(TelemetryFrame(targetWeightLb = 25.0, accessory = fake.accessory.get()))
        assertEquals(25.0, tapSends(5.0))

        // The link changes again after that tap, and the new daemon's first frame shows 50 lb: the next tap goes from
        // it, never from the 25 sent before the change.
        // The fake takes the tap's weight just after it records it: then it becomes the new daemon, at 50 lb.
        waitUntil("the fake took the tap") { fake.weightLb.get() == 25.0 }
        fake.socket!!.send("""{"type":"daemon_status","connected":false}""")
        waitUntil("the daemon link shown down again") { !repo.uiStateFlow.value.daemonConnected }
        fake.weightLb.set(50.0)
        fake.socket!!.send("""{"type":"daemon_status","connected":true}""")
        waitUntil("the daemon link shown up again") { repo.uiStateFlow.value.daemonConnected }
        quiet.set(false)
        waitUntil("the new daemon's load shown") { repo.latestTelemetryFrame().targetWeightLb == 50.0 }
        // The frame that showed it settles the send under the same lock, just after: once the lock is free, it has.
        repo.withTelemetryLockForTest { }
        assertEquals(55.0, tapSends(5.0))
    }

    @Test
    fun `a weight the server refuses after it was sent isn't kept for the next set`() {
        val fake = FakeServer()
        // No local daemon link: the lifter's weight goes through the server only.
        val noDaemon = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(404)
            }
            start()
        }
        cleanup += { runCatching { fake.socket?.close(1000, "done") }; runCatching { fake.server.shutdown() } }
        cleanup += { runCatching { noDaemon.shutdown() } }
        val ticking = AtomicBoolean(true)
        val ticker = Thread {
            while (ticking.get()) {
                fake.socket?.let { runCatching { it.send("""{"type":"daemon_status","connected":true}""") } }
                fake.socket?.let { runCatching { it.send(fake.frame()) } }
                Thread.sleep(40)
            }
        }.apply { isDaemon = true; start() }
        cleanup += { ticking.set(false); ticker.join(2_000) }

        val tempDir = Files.createTempDirectory("swonal-refused-carry-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefsStore = MemoryPrefs()
        val context = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefsStore
            override fun getApplicationContext(): Context = this
        }
        val prefs = SwonalPreferences(context).also {
            it.syncMode = SyncMode.SERVER_SYNC
            it.syncServerUrl = fake.baseUrl
        }
        val repo = SwonalRepository(
            prefs = prefs,
            scope = scope,
            apiClientOverride = SwonalApiClient(baseUrlProvider = { fake.baseUrl }),
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:${noDaemon.port}" },
                scope = scope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )
        repo.useLegacyWeightRangeForTest()
        cleanup += { tempDir.deleteRecursively() }
        cleanup += { scope.cancel() }
        cleanup += { runCatching { repo.stop() } }
        val messages = CopyOnWriteArrayList<String>()
        scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            repo.effectsFlow.collect { if (it is KioskEffect.ShowMessage) messages += it.message }
        }
        repo.start()
        waitUntil("the server link up", timeoutMs = LINK_UP_TIMEOUT_MS) {
            val ui = repo.uiStateFlow.value
            ui.wsConnected && ui.daemonConnected && ui.exercisesLoaded && !ui.authRequired && ui.activeAccessory != null
        }
        Thread.sleep(500) // startup's own sends are done
        assertTrue(repo.setKeepWeightChanges(true, "u-alex"))
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "t-refused", userId = "u-alex", name = "Refused",
                blocks = listOf(WorkoutBlock(items = listOf(WorkoutBlockItem("ex-bench", sets = 3, targetReps = 10, targetWeightLb = 50.0))))
            )
        )
        waitUntil("set 1 at 50 lb") { repo.uiStateFlow.value.routineSteps.size == 3 && fake.weightLb.get() == 50.0 }

        // 45 lb is taken, then 60 lb is refused: the motor keeps 45 lb, and so does set 2.
        assertTrue(repo.enterWeight(45.0))
        waitUntil("45 lb shown by a frame") { fake.weightLb.get() == 45.0 && repo.latestTelemetryFrame().targetWeightLb == 45.0 }
        fake.refuseUnflaggedWeight.set(true)
        assertTrue(repo.enterWeight(60.0))
        waitUntil("the lifter told") { SERVER_ENGAGED_MESSAGE in messages }
        // The refusal's own work under the lock is done once it is free
        repo.withTelemetryLockForTest { }
        fake.refuseUnflaggedWeight.set(false)
        fake.received.clear()
        repo.stepRoutine(1)
        waitUntil("set 2 shown") { repo.uiStateFlow.value.currentStepIdx == 1 }
        waitUntil("set 2 at 45 lb") { repo.latestTelemetryFrame().targetWeightLb == 45.0 }
        assertTrue(fake.loads("set_weight").all { it["weight_lb"]!!.jsonPrimitive.content.toDouble() == 45.0 }, "${fake.received}")
    }

    @Test
    fun `the server's own refusal of an unflagged weight starts no backoff and owes nothing`() {
        val fake = FakeServer()
        // No local daemon link: the lifter's weight goes through the server only.
        val noDaemon = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(404)
            }
            start()
        }
        cleanup += { runCatching { fake.socket?.close(1000, "done") }; runCatching { fake.server.shutdown() } }
        cleanup += { runCatching { noDaemon.shutdown() } }
        val ticking = AtomicBoolean(true)
        val ticker = Thread {
            while (ticking.get()) {
                fake.socket?.let { runCatching { it.send("""{"type":"daemon_status","connected":true}""") } }
                fake.socket?.let { runCatching { it.send(fake.frame()) } }
                Thread.sleep(40)
            }
        }.apply { isDaemon = true; start() }
        cleanup += { ticking.set(false); ticker.join(2_000) }

        val tempDir = Files.createTempDirectory("swonal-unflagged-refusal-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefsStore = MemoryPrefs()
        val context = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefsStore
            override fun getApplicationContext(): Context = this
        }
        val prefs = SwonalPreferences(context).also {
            it.syncMode = SyncMode.SERVER_SYNC
            it.syncServerUrl = fake.baseUrl
        }
        val repo = SwonalRepository(
            prefs = prefs,
            scope = scope,
            apiClientOverride = SwonalApiClient(baseUrlProvider = { fake.baseUrl }),
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:${noDaemon.port}" },
                scope = scope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )
        repo.useLegacyWeightRangeForTest()
        cleanup += { tempDir.deleteRecursively() }
        cleanup += { scope.cancel() }
        cleanup += { runCatching { repo.stop() } }
        val messages = CopyOnWriteArrayList<String>()
        scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            repo.effectsFlow.collect { if (it is KioskEffect.ShowMessage) messages += it.message }
        }
        repo.start()
        waitUntil("the server link up", timeoutMs = LINK_UP_TIMEOUT_MS) {
            val ui = repo.uiStateFlow.value
            ui.wsConnected && ui.daemonConnected && ui.exercisesLoaded && !ui.authRequired && ui.activeAccessory != null
        }
        Thread.sleep(500) // startup's own sends are done
        assertTrue(!repo.loadRefusalBackoffForTest(), "no backoff before the refusal")

        // The lifter's +5 (unflagged) reaches the server, whose own pre-check refuses it.
        fake.refuseUnflaggedWeight.set(true)
        fake.received.clear()
        messages.clear()
        repo.stepWeight(5.0)
        waitUntil("the lifter told") { SERVER_ENGAGED_MESSAGE in messages }
        assertTrue(fake.loads("set_weight").none { it.flagged() }, "${fake.received}")
        Thread.sleep(200)
        assertTrue(!repo.loadRefusalBackoffForTest(), "an unflagged refusal started the refusal backoff")
        assertEquals(listOf(SERVER_ENGAGED_MESSAGE), messages.toList())
        assertNull(repo.owedWeightForTest())
    }

    @Test
    fun `the lifter's own weight refused with LINK_LOST through the server is told, starts no backoff and owes nothing`() {
        val fake = FakeServer()
        // No local daemon link: the lifter's weight goes through the server only.
        val noDaemon = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(404)
            }
            start()
        }
        cleanup += { runCatching { fake.socket?.close(1000, "done") }; runCatching { fake.server.shutdown() } }
        cleanup += { runCatching { noDaemon.shutdown() } }
        val ticking = AtomicBoolean(true)
        val ticker = Thread {
            while (ticking.get()) {
                fake.socket?.let { runCatching { it.send("""{"type":"daemon_status","connected":true}""") } }
                fake.socket?.let { runCatching { it.send(fake.frame()) } }
                Thread.sleep(40)
            }
        }.apply { isDaemon = true; start() }
        cleanup += { ticking.set(false); ticker.join(2_000) }

        val tempDir = Files.createTempDirectory("swonal-unflagged-link-lost-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefsStore = MemoryPrefs()
        val context = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefsStore
            override fun getApplicationContext(): Context = this
        }
        val prefs = SwonalPreferences(context).also {
            it.syncMode = SyncMode.SERVER_SYNC
            it.syncServerUrl = fake.baseUrl
        }
        val repo = SwonalRepository(
            prefs = prefs,
            scope = scope,
            apiClientOverride = SwonalApiClient(baseUrlProvider = { fake.baseUrl }),
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:${noDaemon.port}" },
                scope = scope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )
        repo.useLegacyWeightRangeForTest()
        cleanup += { tempDir.deleteRecursively() }
        cleanup += { scope.cancel() }
        cleanup += { runCatching { repo.stop() } }
        val messages = CopyOnWriteArrayList<String>()
        scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            repo.effectsFlow.collect { if (it is KioskEffect.ShowMessage) messages += it.message }
        }
        repo.start()
        waitUntil("the server link up", timeoutMs = LINK_UP_TIMEOUT_MS) {
            val ui = repo.uiStateFlow.value
            ui.wsConnected && ui.daemonConnected && ui.exercisesLoaded && !ui.authRequired && ui.activeAccessory != null
        }
        Thread.sleep(500) // startup's own sends are done
        assertTrue(!repo.loadRefusalBackoffForTest(), "no backoff before the refusal")

        // The lifter's +5 (unflagged) reaches the server, which forwards it flagged; the daemon,
        // its board link down, refuses it.
        fake.refuseUnflaggedWeightLinkLost.set(true)
        fake.received.clear()
        messages.clear()
        repo.stepWeight(5.0)
        waitUntil({ "the lifter told (shown $messages)" }) { LIFTER_WEIGHT_MOTOR_LINK in messages }
        assertTrue(fake.loads("set_weight").none { it.flagged() }, "${fake.received}")
        assertTrue(!repo.loadRefusalBackoffForTest(), "the lifter's own refused weight started the refusal backoff")
        assertNull(repo.owedWeightForTest())
        Thread.sleep(200) // room for a further (unexpected) message
        assertEquals(listOf(LIFTER_WEIGHT_MOTOR_LINK), messages.toList())
    }

    @Test
    fun `a server frame no longer vouches for the weight once the server socket has closed`() {
        val fake = FakeServer()
        // No local daemon link: the server's frames are the only ones.
        val noDaemon = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(404)
            }
            start()
        }
        cleanup += { runCatching { fake.socket?.close(1000, "done") }; runCatching { fake.server.shutdown() } }
        cleanup += { runCatching { noDaemon.shutdown() } }
        val ticking = AtomicBoolean(true)
        val linking = AtomicBoolean(true)
        val lastFrameSentNs = java.util.concurrent.atomic.AtomicLong(0L)
        val ticker = Thread {
            while (ticking.get()) {
                // The daemon's status only until the link is up: each one resets the frames' freshness.
                if (linking.get()) fake.socket?.let { runCatching { it.send("""{"type":"daemon_status","connected":true}""") } }
                fake.socket?.let { if (runCatching { it.send(fake.frame()) }.getOrDefault(false)) lastFrameSentNs.set(System.nanoTime()) }
                Thread.sleep(40)
            }
        }.apply { isDaemon = true; start() }
        cleanup += { ticking.set(false); ticker.join(2_000) }

        val tempDir = Files.createTempDirectory("swonal-closed-socket-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefsStore = MemoryPrefs()
        val context = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefsStore
            override fun getApplicationContext(): Context = this
        }
        val prefs = SwonalPreferences(context).also {
            it.syncMode = SyncMode.SERVER_SYNC
            it.syncServerUrl = fake.baseUrl
        }
        val repo = SwonalRepository(
            prefs = prefs,
            scope = scope,
            apiClientOverride = SwonalApiClient(baseUrlProvider = { fake.baseUrl }),
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:${noDaemon.port}" },
                scope = scope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )
        repo.useLegacyWeightRangeForTest()
        cleanup += { tempDir.deleteRecursively() }
        cleanup += { scope.cancel() }
        cleanup += { runCatching { repo.stop() } }
        repo.start()
        waitUntil("the server link up", timeoutMs = LINK_UP_TIMEOUT_MS) {
            val ui = repo.uiStateFlow.value
            ui.wsConnected && ui.daemonConnected && ui.exercisesLoaded && !ui.authRequired && ui.activeUser != null
        }
        linking.set(false)
        // A Free Lift session for the lifter shown: the workout a phone will try to finish.
        val created = kotlinx.coroutines.runBlocking { repo.createSessionUnlessLoaded(repo.uiStateFlow.value.activeUser!!.id, null) }
        assertTrue(created is SwonalRepository.RemoteStart.Created, "$created")
        val sessionId = (created as SwonalRepository.RemoteStart.Created).session.id
        waitUntil("the session shown") { repo.uiStateFlow.value.sessionState.activeSessionId == sessionId }
        // Live frames after the last daemon_status read the weight off.
        waitUntil("a fresh frame reads the weight off") { repo.weightOffConfirmedForTest() }

        // The server socket closes (and stays closed). Its last frame, well under 1 s old, reads off,
        // but no newer frame could show the weight coming on now.
        fake.rejectSockets.set(true)
        fake.socket!!.close(1000, "gone")
        waitUntil("the server link down") { !repo.uiStateFlow.value.wsConnected }
        val finish = kotlinx.coroutines.runBlocking { repo.completeSessionUnlessLoaded(sessionId) }
        val sinceLastFrameMs = (System.nanoTime() - lastFrameSentNs.get()) / 1_000_000L
        assertTrue(sinceLastFrameMs < MotorAccessoryGate.TELEMETRY_FRESH_MS, "too slow to test: the last frame is $sinceLastFrameMs ms old")
        assertEquals(SwonalRepository.RemoteFinish.Refused(SwonalRepository.RemoteRefusal.WEIGHT_STATE_UNKNOWN), finish)
        assertEquals(sessionId, repo.uiStateFlow.value.sessionState.activeSessionId)
    }

    @Test
    fun `a server frame no longer vouches for the weight once the kiosk reconnects for new settings`() {
        val fake = FakeServer()
        // No local daemon link: the server's frames are the only ones.
        val noDaemon = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(404)
            }
            start()
        }
        cleanup += { runCatching { fake.socket?.close(1000, "done") }; runCatching { fake.server.shutdown() } }
        cleanup += { runCatching { noDaemon.shutdown() } }
        val ticking = AtomicBoolean(true)
        val linking = AtomicBoolean(true)
        val ticker = Thread {
            while (ticking.get()) {
                // The daemon's status only until the link is up: each one resets the frames' freshness.
                if (linking.get()) fake.socket?.let { runCatching { it.send("""{"type":"daemon_status","connected":true}""") } }
                fake.socket?.let { runCatching { it.send(fake.frame()) } }
                Thread.sleep(40)
            }
        }.apply { isDaemon = true; start() }
        cleanup += { ticking.set(false); ticker.join(2_000) }

        val tempDir = Files.createTempDirectory("swonal-reconfigure-socket-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefsStore = MemoryPrefs()
        val context = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefsStore
            override fun getApplicationContext(): Context = this
        }
        val prefs = SwonalPreferences(context).also {
            it.syncMode = SyncMode.SERVER_SYNC
            it.syncServerUrl = fake.baseUrl
        }
        val repo = SwonalRepository(
            prefs = prefs,
            scope = scope,
            apiClientOverride = SwonalApiClient(baseUrlProvider = { fake.baseUrl }),
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:${noDaemon.port}" },
                scope = scope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )
        repo.useLegacyWeightRangeForTest()
        cleanup += { tempDir.deleteRecursively() }
        cleanup += { scope.cancel() }
        cleanup += { runCatching { repo.stop() } }
        repo.start()
        waitUntil("the server link up", timeoutMs = LINK_UP_TIMEOUT_MS) {
            val ui = repo.uiStateFlow.value
            ui.wsConnected && ui.daemonConnected && ui.exercisesLoaded && !ui.authRequired && ui.activeUser != null
        }
        linking.set(false)
        waitUntil("a fresh frame reads the weight off") { repo.weightOffConfirmedForTest() }

        // The lifter saves the server settings again: the kiosk drops its socket and opens a new one.
        // That server is slow to send its daemon_status, and no frame has come on the new socket.
        ticking.set(false)
        ticker.join(2_000)
        val opensBefore = fake.opens.get()
        fake.holdDaemonStatus.set(true)
        repo.updateSyncConfiguration(SyncMode.SERVER_SYNC, fake.baseUrl, "http://127.0.0.1:${noDaemon.port}")
        waitUntil("the new socket open") { fake.opens.get() > opensBefore && repo.uiStateFlow.value.wsConnected }
        // Read 1 ms after the latest frame that counts, so the old socket's frame would still be
        // fresh however long the reconnect took; it speaks for nothing now.
        val confirmed = repo.weightOffConfirmedRightAfterLastFrameForTest()
        assertTrue(repo.uiStateFlow.value.daemonConnected, "the old server's daemon status was cleared")
        assertTrue(!confirmed, "the old socket's frame still confirms the weight off on the new socket")
    }

    @Test
    fun `another client's exercise held under load is shown only once a live server frame finds the weight off`() {
        val fake = FakeServer()
        // No local daemon link: the frames reach the kiosk through the server only.
        val noDaemon = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(404)
            }
            start()
        }
        cleanup += { runCatching { fake.socket?.close(1000, "done") }; runCatching { fake.server.shutdown() } }
        cleanup += { runCatching { noDaemon.shutdown() } }
        // Streams until the link is up; then each frame comes from the test, on its own thread.
        val linking = AtomicBoolean(true)
        val ticker = Thread {
            while (linking.get()) {
                fake.socket?.let { runCatching { it.send("""{"type":"daemon_status","connected":true}""") } }
                fake.socket?.let { runCatching { it.send(fake.frame()) } }
                Thread.sleep(40)
            }
        }.apply { isDaemon = true; start() }
        cleanup += { linking.set(false); ticker.join(2_000) }

        val tempDir = Files.createTempDirectory("swonal-held-exercise-server-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefsStore = MemoryPrefs()
        val context = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefsStore
            override fun getApplicationContext(): Context = this
        }
        val prefs = SwonalPreferences(context).also {
            it.syncMode = SyncMode.SERVER_SYNC
            it.syncServerUrl = fake.baseUrl
        }
        val repo = SwonalRepository(
            prefs = prefs,
            scope = scope,
            apiClientOverride = SwonalApiClient(baseUrlProvider = { fake.baseUrl }),
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:${noDaemon.port}" },
                scope = scope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )
        repo.useLegacyWeightRangeForTest()
        cleanup += { tempDir.deleteRecursively() }
        cleanup += { scope.cancel() }
        cleanup += { runCatching { repo.stop() } }
        repo.start()
        waitUntil("the server link up", timeoutMs = LINK_UP_TIMEOUT_MS) {
            val ui = repo.uiStateFlow.value
            ui.wsConnected && ui.daemonConnected && ui.exercisesLoaded && !ui.authRequired && ui.activeAccessory != null
        }
        linking.set(false)
        ticker.join(2_000)
        Thread.sleep(500) // startup's own attachment sends are done

        val exercises = repo.uiStateFlow.value.exercises
        val bench = exercises.first { it.name == "Bench Press" }.id
        val squat = exercises.first { it.name == "Front Squat" }.id
        // Each call is handled on this thread, as the server socket's reader does.
        fun serverFrame(weightOn: Boolean, linkLost: Boolean = false, snapshot: Boolean = false) =
            repo.handleServerMessageForTest(
                WsInboundMessage.Telemetry(
                    TelemetryFrame(
                        weightEnabled = weightOn,
                        targetWeightLb = fake.weightLb.get(),
                        accessory = fake.accessory.get(),
                        linkLost = linkLost,
                        snapshot = snapshot
                    )
                )
            )
        fun serverShows(exerciseId: String) = repo.handleServerMessageForTest(
            WsInboundMessage.SessionStateUpdate(repo.uiStateFlow.value.sessionState.copy(activeExerciseId = exerciseId))
        )
        fun shown() = repo.uiStateFlow.value.activeExerciseId
        fun held() = repo.heldServerExerciseForTest()

        // Free Lift on Bench Press, from the server while fresh live frames read the weight off.
        serverFrame(weightOn = false)
        serverFrame(weightOn = false)
        serverShows(bench)
        assertEquals(bench, shown())
        assertNull(held())

        // The weight is on: the server's Front Squat is held.
        serverFrame(weightOn = true)
        serverShows(squat)
        assertEquals(squat, held())
        assertEquals(bench, shown())

        // A frame the server replays from its cache never shows it, even reading the weight off.
        serverFrame(weightOn = false, snapshot = true)
        assertEquals(squat, held(), "a cached frame released the held exercise")
        assertEquals(bench, shown())

        // A daemon_status leaves no fresh frame: the first live frame after it, reading off, keeps
        // the exercise held (its own timestamp is stamped after it applies); the next shows it.
        repo.handleServerMessageForTest(WsInboundMessage.DaemonStatus(connected = true))
        serverFrame(weightOn = false)
        assertEquals(squat, held(), "the first frame after a daemon_status released the held exercise")
        assertEquals(bench, shown())
        serverFrame(weightOn = false)
        assertNull(held())
        assertEquals(squat, shown())

        // A stalled stream: the last frame reads off but is stale, so another change is held, and
        // the first live frame after the stall keeps it held; the next shows it.
        serverFrame(weightOn = false)
        Thread.sleep(MotorAccessoryGate.TELEMETRY_FRESH_MS + 300L)
        serverShows(bench)
        assertEquals(bench, held(), "a stale frame's off let the change through")
        assertEquals(squat, shown())
        serverFrame(weightOn = false)
        assertEquals(bench, held(), "the first frame after a stall released the held exercise")
        serverFrame(weightOn = false)
        assertNull(held())
        assertEquals(bench, shown())

        // The board link is down: frames reading off with link_lost hold it. The first with the link
        // back keeps it (the reading before it vouches for nothing); the next shows it.
        serverFrame(weightOn = false, linkLost = true)
        serverShows(squat)
        assertEquals(squat, held())
        serverFrame(weightOn = false, linkLost = true)
        assertEquals(squat, held(), "a link_lost frame released the held exercise")
        assertEquals(bench, shown())
        serverFrame(weightOn = false)
        assertEquals(squat, held(), "the first frame with the link back released the held exercise")
        serverFrame(weightOn = false)
        assertNull(held())
        assertEquals(squat, shown())
    }

    /**
     * A kiosk linked to [fake] through the server only (no local daemon link), up and settled, its frames then
     * coming from the test. With [cachedFramesOnly], the server only ever sends frames replayed from its cache.
     * [daemon]: answers the kiosk's direct daemon link (by default it never comes up).
     */
    private fun serverOnlyRepo(
        fake: FakeServer,
        cachedFramesOnly: Boolean = false,
        daemon: Dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(404)
        },
    ): SwonalRepository {
        // No local daemon link: frames and loads go through the server only.
        val noDaemon = MockWebServer().apply {
            dispatcher = daemon
            start()
        }
        cleanup += { runCatching { fake.socket?.close(1000, "done") }; runCatching { fake.server.shutdown() } }
        cleanup += { runCatching { noDaemon.shutdown() } }
        // Streams until the link is up; then each frame comes from the test, on its own thread.
        val linking = AtomicBoolean(true)
        val ticker = Thread {
            while (linking.get()) {
                fake.socket?.let { runCatching { it.send("""{"type":"daemon_status","connected":true}""") } }
                fake.socket?.let { f ->
                    val frame = fake.frame()
                    runCatching { f.send(if (cachedFramesOnly) frame.replace("{", "{\"snapshot\":true,") else frame) }
                }
                Thread.sleep(40)
            }
        }.apply { isDaemon = true; start() }
        cleanup += { linking.set(false); ticker.join(2_000) }

        val tempDir = Files.createTempDirectory("swonal-step-load-server-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefsStore = MemoryPrefs()
        val context = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefsStore
            override fun getApplicationContext(): Context = this
        }
        val prefs = SwonalPreferences(context).also {
            it.syncMode = SyncMode.SERVER_SYNC
            it.syncServerUrl = fake.baseUrl
        }
        val repo = SwonalRepository(
            prefs = prefs,
            scope = scope,
            apiClientOverride = SwonalApiClient(baseUrlProvider = { fake.baseUrl }),
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:${noDaemon.port}" },
                scope = scope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )
        repo.useLegacyWeightRangeForTest()
        cleanup += { tempDir.deleteRecursively() }
        cleanup += { scope.cancel() }
        cleanup += { runCatching { repo.stop() } }
        repo.start()
        waitUntil("the server link up", timeoutMs = LINK_UP_TIMEOUT_MS) {
            val ui = repo.uiStateFlow.value
            ui.wsConnected && ui.daemonConnected && ui.exercisesLoaded && !ui.authRequired && ui.activeAccessory != null
        }
        linking.set(false)
        ticker.join(2_000)
        Thread.sleep(500) // startup's own attachment sends are done

        return repo
    }

    /**
     * A kiosk whose direct daemon link is down (until [daemonUp]) and whose server link is up, with a Companion's step
     * weight (60 lb) held for reps counted on the set shown, then logged and sent through the server. The daemon hasn't
     * taken it yet (server-app forwards it on its own connection): its frames, on either link, show [motorLb].
     */
    private inner class HeldStepSentThroughServer(
        landMs: Long,
        profile: String? = null,
        holdSupport: Boolean = true,
        /** Experimental modes turned off while the step weight is owed, before the set is logged. */
        optOutWhileOwed: Boolean = false,
        weightLb: Double = 60.0,
        modifierPct: Int? = null,
    ) {
        /** The direct daemon's `/health` fields besides the hold's (its weight range, say). */
        val healthExtra = AtomicReference("")
        val fake = FakeServer()
        val motorLb = AtomicReference(25.0)
        val daemonUp = AtomicBoolean(false)
        val daemonGot = CopyOnWriteArrayList<JsonObject>()
        val daemonSocket = AtomicReference<WebSocket?>(null)
        val statuses = CopyOnWriteArrayList<StepLoadStatus>()
        val repo = serverOnlyRepo(fake, daemon = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (daemonUp.get() && request.path == "/health") {
                    // A daemon with the hold reports it (#238); an older one has no such field.
                    val fields = listOfNotNull(""""step_load_hold":false""".takeIf { holdSupport }, healthExtra.get().ifEmpty { null })
                    return MockResponse().setResponseCode(200).setBody(fields.joinToString(",", "{", "}"))
                }
                if (!daemonUp.get() || !request.getHeader("Upgrade").equals("websocket", ignoreCase = true)) {
                    return MockResponse().setResponseCode(404)
                }
                return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) = daemonSocket.set(webSocket)
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val msg = SwonalJson.parseToJsonElement(text).jsonObject
                        daemonGot += msg
                        // As tonal-daemon: each ping answered in order, after everything read before it.
                        if (msg["type"]?.jsonPrimitive?.content == "ping") webSocket.send("""{"type":"pong"}""")
                    }
                })
            }
        })

        init {
            // The server link stays up (its watchdog wants a message now and then); frames come from the test.
            val alive = AtomicBoolean(true)
            val keepalive = Thread {
                while (alive.get()) {
                    fake.socket?.let { runCatching { it.send("""{"type":"pong"}""") } }
                    Thread.sleep(300)
                }
            }.apply { isDaemon = true; start() }
            cleanup += { alive.set(false); keepalive.join(2_000) }
            repo.heldWeightLandMsForTest = landMs

            // The launch restore (startup's own attachment and weight, sent through the server on a weight-off frame) has
            // gone out before anything here is counted: on a slow run it otherwise lands after the clear below, as a
            // second set_weight.
            waitUntil("the launch restore settled") {
                serverFrame()
                Thread.sleep(40)
                repo.launchRestoreSettledForTest()
            }
            // ...and received: its commands are only queued on the server socket then. A reset_reps (nothing is counted
            // yet) goes out behind them on that socket, in order, so once the server has it, it has theirs too.
            val resetsBefore = fake.received.count { it["type"]?.jsonPrimitive?.content == "reset_reps" }
            repo.resetReps()
            waitUntil("the server socket flushed") {
                fake.received.count { it["type"]?.jsonPrimitive?.content == "reset_reps" } > resetsBefore
            }

            // Reps counted on the set shown, the weight back off.
            listOf(0, 1, 2, 3).forEach { serverFrame(weightOn = true, reps = it) }
            serverFrame()
            serverFrame()
            assertEquals(3, repo.setRepCountFlow.value, "reps counted from the server's frames")

            // A Companion's step weight waits for that set: it holds the button (kept for the direct link, which is down).
            if (profile != null) assertTrue(repo.setExperimentalModesEnabled(true))
            repo.applyRemoteStepLoad("s1", null, weightLb, profile, modifierPct, null) { statuses += it }
            assertEquals(StepLoadStatus.OWED, statuses.last().state)
            if (optOutWhileOwed) assertTrue(repo.setExperimentalModesEnabled(false))

            // Logged: a weight-off frame sends it through the server, the only link up.
            repo.resetReps()
            fake.received.clear()
            waitUntil({ "the step weight sent through the server (${fake.received}, ${statuses.map { it.state }})" }) {
                serverFrame()
                Thread.sleep(40)
                fake.loads("set_weight").isNotEmpty()
            }
            serverFrame()
            assertEquals(StepLoadStatus.SENT, statuses.last().state)
        }

        fun serverFrame(weightOn: Boolean = false, reps: Int = 0) = repo.handleServerMessageForTest(
            WsInboundMessage.Telemetry(
                TelemetryFrame(weightEnabled = weightOn, targetWeightLb = motorLb.get(), accessory = "HANDLES", repCount = reps)
            )
        )

        /** A frame on both links, as the daemon streams it, with the load it has. */
        fun daemonFrame() {
            serverFrame()
            daemonSocket.get()?.let { ws ->
                runCatching { ws.send("""{"type":"telemetry","weight_enabled":false,"target_weight_lb":${motorLb.get()},"accessory":"HANDLES"}""") }
            }
        }

        fun ofType(type: String) = daemonGot.filter { it["type"]?.jsonPrimitive?.content == type }
        fun holds() = ofType("hold_button_engage").map { it["held"]?.jsonPrimitive?.booleanOrNull }

        /** The direct link comes up, and its new socket has the hold's current value. */
        fun directLinkUp() {
            daemonUp.set(true)
            repo.localDaemon.reconnectNow()
            waitUntil({ "the direct link up with the hold sent (${daemonGot})" }, timeoutMs = 15_000) { holds().isNotEmpty() }
        }

        /** Everything the kiosk sent on its direct socket before this is in (a reset_reps after it arrived, in order). */
        fun directSocketFlushed() {
            val before = ofType("reset_reps").size
            assertTrue(repo.localDaemon.resetRepsDirect(), "no direct daemon socket")
            waitUntil("the direct socket flushed", timeoutMs = 5_000) { ofType("reset_reps").size > before }
        }

        /**
         * The next resend goes out (at once if [now]) and is the last: the hook stops further ones before the next frame,
         * so the acknowledgement the release waits for is that send's, however long it takes to come in.
         */
        fun resendOnce(now: Boolean = true) {
            repo.afterHeldWeightResendForTest = { repo.heldWeightLandMsForTest = 60_000L }
            if (now) repo.heldWeightLandMsForTest = 0L
        }

        /** The daemon takes the weight ([lb]): frames show it, and the button is released. */
        fun daemonTakesTheWeight(lb: Double = 60.0) {
            motorLb.set(lb)
            waitUntil({ "the hold released (${holds()})" }) {
                daemonFrame()
                Thread.sleep(40)
                holds().lastOrNull() == false
            }
        }
    }

    @Test
    fun `a held step weight sent through the server keeps the button held on a new direct socket until the daemon acknowledges it there`() {
        val held = HeldStepSentThroughServer(landMs = 60_000L) // the test's own pauses never start a resend
        // The direct link comes back first: its new socket still holds the button.
        held.directLinkUp()
        repeat(5) { held.daemonFrame() }
        held.directSocketFlushed()
        assertEquals(listOf<Boolean?>(true), held.holds(), "released ahead of the weight server-app forwards")

        // The Companion moves to a step with only an attachment, the motor's: it carries the hold on, waiting for the
        // weight still on its way.
        held.repo.applyRemoteStepLoad("s2", "HANDLES", null, null, null, null) { held.statuses += it }
        repeat(5) { held.daemonFrame() }
        held.directSocketFlushed()
        assertEquals(listOf<Boolean?>(true), held.holds(), "released by a step load with no weight of its own")

        // The daemon takes the weight: frames show it, but nothing orders them after the send through the server (one
        // built before it can show the same weight), so the button stays held.
        held.motorLb.set(60.0)
        repeat(5) { held.daemonFrame() }
        held.directSocketFlushed()
        assertEquals(listOf<Boolean?>(true), held.holds(), "released on a frame nothing orders after the send")
        assertTrue(held.ofType("set_weight").isEmpty(), "sent again before the wait for it was up: ${held.daemonGot}")

        // Once the wait is up it goes out again on the direct socket, and a frame after the daemon acknowledged it there
        // releases the button.
        held.resendOnce()
        held.daemonTakesTheWeight()
        assertEquals(listOf<Boolean?>(true, false), held.holds())
        assertEquals(listOf(60.0), held.ofType("set_weight").map { it["weight_lb"]?.jsonPrimitive?.content?.toDouble() })
    }

    @Test
    fun `a frame from before a replacement send never shows its weight on the motor`() {
        val held = HeldStepSentThroughServer(landMs = 60_000L) // the test's own pauses never start a resend
        // The Companion moves to a step at the motor's load (25 lb) while the 60 lb is still on its way: the 25 lb goes
        // out too (the motor may be at 60 lb by the time it runs), through the server.
        held.fake.received.clear()
        held.repo.applyRemoteStepLoad("s2", null, 25.0, null, null, null) { held.statuses += it }
        assertEquals(StepLoadStatus.SENT, held.statuses.last().state)
        waitUntil({ "the 25 lb sent through the server (${held.fake.received})" }) { held.fake.loads("set_weight").isNotEmpty() }
        assertEquals(listOf(25.0), held.fake.loads("set_weight").map { it["weight_lb"]?.jsonPrimitive?.content?.toDouble() })

        // Frames still show 25 lb, as they did before the 60 lb went out: none says the motor runs the 25 lb.
        repeat(5) { held.serverFrame() }
        held.directLinkUp()
        repeat(5) { held.daemonFrame() }
        held.directSocketFlushed()
        assertEquals(listOf<Boolean?>(true), held.holds(), "released on a frame from before the replacement send")

        // It goes out again on the direct socket once the wait is up; a frame after its acknowledgement releases.
        held.resendOnce()
        held.daemonTakesTheWeight(lb = 25.0)
        assertEquals(listOf<Boolean?>(true, false), held.holds())
        assertEquals(listOf(25.0), held.ofType("set_weight").map { it["weight_lb"]?.jsonPrimitive?.content?.toDouble() })
    }

    @Test
    fun `a held step weight sent again after experimental modes were turned off goes out in standard`() {
        val held = HeldStepSentThroughServer(landMs = 60_000L, profile = "bell_eccentric")
        assertEquals("bell_eccentric", held.fake.loads("set_weight").last()["profile"]?.jsonPrimitive?.content)
        // Turned off on the kiosk (the daemon may not have it yet): a resend never asks for the experimental profile.
        assertTrue(held.repo.setExperimentalModesEnabled(false))
        held.directLinkUp()
        held.resendOnce()
        held.daemonTakesTheWeight()
        val resent = held.ofType("set_weight").single()
        assertEquals(60.0, resent["weight_lb"]?.jsonPrimitive?.content?.toDouble())
        assertEquals("standard", resent["profile"]?.jsonPrimitive?.content)
        assertEquals(true, resent[REQUIRE_DISENGAGED]?.jsonPrimitive?.booleanOrNull)
        assertEquals(listOf<Boolean?>(true, false), held.holds())
    }

    @Test
    fun `a held experimental step weight sent again in standard is capped for standard, not for the experimental mode`() {
        // 100 lb in bell_eccentric at +60% (160 lb at the peak) fits a 200 lb daemon; it went through the server as is.
        val held = HeldStepSentThroughServer(landMs = 60_000L, profile = "bell_eccentric", weightLb = 100.0, modifierPct = 60)
        val sent = held.fake.loads("set_weight").single()
        assertEquals(100.0, sent["weight_lb"]?.jsonPrimitive?.content?.toDouble())
        assertEquals("bell_eccentric", sent["profile"]?.jsonPrimitive?.content)
        // Experimental modes off, and the daemon's range now tops out at 100 lb: capped for bell_eccentric at +60% that is
        // 62.5 lb, but the resend goes out in standard, which takes the full 100.
        assertTrue(held.repo.setExperimentalModesEnabled(false))
        held.healthExtra.set(""""minimum_resistance_lb":5,"maximum_resistance_lb":100""")
        held.directLinkUp()
        waitUntil("the daemon's new range read", timeoutMs = 5_000) { held.repo.uiStateFlow.value.weightLimits.maxLb == 100.0 }
        held.resendOnce()
        held.daemonTakesTheWeight(100.0)
        val resent = held.ofType("set_weight").single()
        assertEquals(100.0, resent["weight_lb"]?.jsonPrimitive?.content?.toDouble())
        assertEquals("standard", resent["profile"]?.jsonPrimitive?.content)
        assertEquals(true, resent[REQUIRE_DISENGAGED]?.jsonPrimitive?.booleanOrNull)
    }

    @Test
    fun `a held step weight owed in an experimental mode goes out in standard once experimental modes are turned off`() {
        // Owed for reps counted, in an experimental mode; turned off before the log. The log still sends it, in standard
        // (as the opt-out puts the motor's own weight in standard), flagged, rather than having it refused for good.
        val held = HeldStepSentThroughServer(landMs = 60_000L, profile = "bell_eccentric", optOutWhileOwed = true)
        val sent = held.fake.loads("set_weight").single()
        assertEquals(60.0, sent["weight_lb"]?.jsonPrimitive?.content?.toDouble())
        assertEquals("standard", sent["profile"]?.jsonPrimitive?.content)
        assertEquals(true, sent[REQUIRE_DISENGAGED]?.jsonPrimitive?.booleanOrNull)
        // The hold still waits for the daemon to acknowledge it on the direct socket.
        held.directLinkUp()
        assertEquals(listOf<Boolean?>(true), held.holds())
        held.resendOnce()
        held.daemonTakesTheWeight()
        assertEquals("standard", held.ofType("set_weight").single()["profile"]?.jsonPrimitive?.content)
        assertEquals(listOf<Boolean?>(true, false), held.holds())
    }

    @Test
    fun `a held step weight still not settled is sent again on the direct socket while it is up, and the hold waits for an acknowledgement`() {
        val held = HeldStepSentThroughServer(landMs = 300L)
        // The wait for it runs out with the direct link down: nothing can carry it again, so the button stays held.
        val until = System.currentTimeMillis() + 800L
        while (System.currentTimeMillis() < until) {
            held.serverFrame()
            Thread.sleep(40)
        }
        held.directLinkUp()
        assertEquals(true, held.holds().first(), "the hold was dropped while the direct link was down")

        // With the direct link up, a frame that still doesn't show it sends it again there, flagged, and again each
        // time the wait is up while no frame after an acknowledgement shows it; the button stays held until one does.
        val resendingFrom = System.currentTimeMillis()
        waitUntil({ "the weight sent again on the direct socket, twice (${held.daemonGot})" }) {
            held.daemonFrame()
            Thread.sleep(40)
            held.ofType("set_weight").size >= 2
        }
        held.directSocketFlushed()
        // At most one per wait (300 ms here), not one per frame.
        val most = (System.currentTimeMillis() - resendingFrom) / 300L + 2
        assertTrue(held.ofType("set_weight").size <= most, "more than one resend per wait: ${held.ofType("set_weight").size} > $most")
        for (resent in held.ofType("set_weight")) {
            assertEquals(60.0, resent["weight_lb"]?.jsonPrimitive?.content?.toDouble())
            assertEquals(true, resent[REQUIRE_DISENGAGED]?.jsonPrimitive?.booleanOrNull)
        }
        assertEquals(listOf<Boolean?>(true), held.holds(), "released on a weight no frame showed")

        // The next resend is the last, so the acknowledgement the release waits for is that one's.
        held.resendOnce(now = false)
        held.daemonTakesTheWeight()
        val order = held.daemonGot.mapNotNull { it["type"]?.jsonPrimitive?.content }
            .filter { it == "set_weight" || it == "hold_button_engage" }
        assertEquals("hold_button_engage", order.first(), "$order")
        assertEquals("hold_button_engage", order.last(), "$order")
        assertTrue(order.subList(1, order.size - 1).all { it == "set_weight" }, "$order")
        assertEquals(listOf<Boolean?>(true, false), held.holds())
    }

    @Test
    fun `a held step weight is never sent again for a daemon without the button-engage hold`() {
        val held = HeldStepSentThroughServer(landMs = 300L, holdSupport = false)
        // The direct link comes up with the weight still not shown, long past the wait for it: a daemon without the
        // command ignores the hold, so the weight went out once (through the server), as on main, and stays so.
        held.directLinkUp()
        val until = System.currentTimeMillis() + 1_500L
        while (System.currentTimeMillis() < until) {
            held.daemonFrame()
            Thread.sleep(40)
        }
        held.directSocketFlushed()
        assertTrue(held.ofType("set_weight").isEmpty(), "sent again for a daemon without the hold: ${held.daemonGot}")
        assertEquals(1, held.fake.loads("set_weight").size, "${held.fake.received}")
    }

    @Test
    fun `a Companion's owed step attachment goes out from a server frame reading the weight off`() {
        val fake = FakeServer()
        val repo = serverOnlyRepo(fake)
        fun serverFrame(weightOn: Boolean) = repo.handleServerMessageForTest(
            WsInboundMessage.Telemetry(
                TelemetryFrame(weightEnabled = weightOn, targetWeightLb = fake.weightLb.get(), accessory = fake.accessory.get())
            )
        )
        // Under load: the Companion's bar step is owed.
        serverFrame(weightOn = true)
        val statuses = CopyOnWriteArrayList<StepLoadStatus>()
        repo.applyRemoteStepLoad("s1", "BAR", null, null, null, null) { statuses += it }
        assertEquals(StepLoadStatus.OWED, statuses.last().state)
        assertEquals("HANDLES", fake.accessory.get())

        // Weight off: server frames are all there is, and one of them sends it.
        fake.received.clear()
        waitUntil({ "the bar sent (${fake.received}, ${statuses.map { it.state }})" }) {
            serverFrame(weightOn = false)
            Thread.sleep(40)
            fake.accessory.get() == "BAR"
        }
        serverFrame(weightOn = false)
        assertTrue(fake.loads("set_accessory").all { it.flagged() }, "${fake.received}")
        assertEquals(StepLoadStatus.SENT, statuses.last().state)
    }

    @Test
    fun `a server frame held up past freshness sends no owed step attachment on its reconciliation stamp`() {
        val fake = FakeServer()
        val repo = serverOnlyRepo(fake)
        fun serverFrame(weightOn: Boolean) = repo.handleServerMessageForTest(
            WsInboundMessage.Telemetry(
                TelemetryFrame(weightEnabled = weightOn, targetWeightLb = fake.weightLb.get(), accessory = fake.accessory.get())
            )
        )
        serverFrame(weightOn = true)
        val statuses = CopyOnWriteArrayList<StepLoadStatus>()
        repo.applyRemoteStepLoad("s1", "BAR", null, null, null, null) { statuses += it }
        assertEquals(StepLoadStatus.OWED, statuses.last().state)

        // A frame reading the weight off that waits past freshness before it is reconciled: stamped late, it must
        // not pass as fresh, so the bar stays owed.
        fake.received.clear()
        repo.afterFrameArrivedForTest = { Thread.sleep(MotorAccessoryGate.TELEMETRY_FRESH_MS + 300L) }
        try {
            serverFrame(weightOn = false)
        } finally {
            repo.afterFrameArrivedForTest = null
        }
        Thread.sleep(200)
        assertTrue(fake.loads("set_accessory").none { it["accessory"]?.jsonPrimitive?.content == "BAR" }, "${fake.received}")
        assertEquals("HANDLES", fake.accessory.get())
        assertEquals(StepLoadStatus.OWED, statuses.last().state)

        // Prompt frames then send it, flagged.
        waitUntil({ "the bar sent (${fake.received}, ${statuses.map { it.state }})" }) {
            serverFrame(weightOn = false)
            Thread.sleep(40)
            fake.accessory.get() == "BAR"
        }
        assertTrue(fake.loads("set_accessory").all { it.flagged() }, "${fake.received}")
    }

    @Test
    fun `a server frame held up past freshness sends no owed step weight`() {
        val fake = FakeServer()
        val repo = serverOnlyRepo(fake)
        fun serverFrame(weightOn: Boolean) = repo.handleServerMessageForTest(
            WsInboundMessage.Telemetry(
                TelemetryFrame(weightEnabled = weightOn, targetWeightLb = fake.weightLb.get(), accessory = fake.accessory.get())
            )
        )
        // Under load: the Companion's step weight (no attachment) is owed.
        serverFrame(weightOn = true)
        val statuses = CopyOnWriteArrayList<StepLoadStatus>()
        repo.applyRemoteStepLoad("s1", null, 60.0, null, null, null) { statuses += it }
        assertEquals(StepLoadStatus.OWED, statuses.last().state)

        // A frame reading the weight off that waits past freshness before it is reconciled no longer says the weight
        // is off now, so the weight stays owed.
        fake.received.clear()
        repo.afterFrameArrivedForTest = { Thread.sleep(MotorAccessoryGate.TELEMETRY_FRESH_MS + 300L) }
        try {
            serverFrame(weightOn = false)
        } finally {
            repo.afterFrameArrivedForTest = null
        }
        Thread.sleep(200)
        assertTrue(fake.loads("set_weight").isEmpty(), "${fake.received}")
        assertEquals(25.0, fake.weightLb.get())
        assertEquals(StepLoadStatus.OWED, statuses.last().state)

        // Prompt frames then send it, flagged.
        waitUntil({ "the weight sent (${fake.received}, ${statuses.map { it.state }})" }) {
            serverFrame(weightOn = false)
            Thread.sleep(40)
            fake.weightLb.get() == 60.0
        }
        assertTrue(fake.loads("set_weight").all { it.flagged() }, "${fake.received}")
    }

    @Test
    fun `a server frame that goes stale waiting for the telemetry lock sends no owed step attachment`() {
        val fake = FakeServer()
        val repo = serverOnlyRepo(fake)
        fun serverFrame(weightOn: Boolean) = repo.handleServerMessageForTest(
            WsInboundMessage.Telemetry(
                TelemetryFrame(weightEnabled = weightOn, targetWeightLb = fake.weightLb.get(), accessory = fake.accessory.get())
            )
        )
        serverFrame(weightOn = true)
        val statuses = CopyOnWriteArrayList<StepLoadStatus>()
        repo.applyRemoteStepLoad("s1", "BAR", null, null, null, null) { statuses += it }
        assertEquals(StepLoadStatus.OWED, statuses.last().state)

        // A frame reading the weight off is held up before it is reconciled (still fresh at the check), then waits for
        // the telemetry lock until it is past freshness. Its reconciliation stamp is still fresh then, but the frame
        // no longer says the weight is off now, so the bar stays owed.
        val heldMs = MotorAccessoryGate.TELEMETRY_FRESH_MS * 6 / 10
        val lockWaitMs = MotorAccessoryGate.TELEMETRY_FRESH_MS * 7 / 10
        fake.received.clear()
        repo.afterFrameArrivedForTest = { Thread.sleep(heldMs) }
        repo.beforeOwedStepRetryLockForTest = { Thread.sleep(lockWaitMs) }
        try {
            serverFrame(weightOn = false)
        } finally {
            repo.afterFrameArrivedForTest = null
            repo.beforeOwedStepRetryLockForTest = null
        }
        Thread.sleep(200)
        assertTrue(fake.loads("set_accessory").none { it["accessory"]?.jsonPrimitive?.content == "BAR" }, "${fake.received}")
        assertEquals("HANDLES", fake.accessory.get())
        assertEquals(StepLoadStatus.OWED, statuses.last().state)

        // Prompt frames then send it, flagged.
        waitUntil({ "the bar sent (${fake.received}, ${statuses.map { it.state }})" }) {
            serverFrame(weightOn = false)
            Thread.sleep(40)
            fake.accessory.get() == "BAR"
        }
        assertTrue(fake.loads("set_accessory").all { it.flagged() }, "${fake.received}")
    }

    @Test
    fun `a frame the server replays from its cache never shows a Companion's step attachment already fitted`() {
        val fake = FakeServer()
        // Only replayed frames so far: no live frame has said what the motor has.
        val repo = serverOnlyRepo(fake, cachedFramesOnly = true)
        repo.handleServerMessageForTest(
            WsInboundMessage.Telemetry(
                TelemetryFrame(weightEnabled = false, targetWeightLb = fake.weightLb.get(), accessory = "HANDLES", snapshot = true)
            )
        )
        val statuses = CopyOnWriteArrayList<StepLoadStatus>()
        repo.applyRemoteStepLoad("s1", "HANDLES", null, null, null, null) { statuses += it }
        assertEquals(StepLoadStatus.OWED, statuses.last().state, "a replayed frame counted as the motor's attachment")

        // A live frame from the motor showing it settles the step.
        waitUntil({ "the step settled (${fake.received}, ${statuses.map { it.state }})" }) {
            repo.handleServerMessageForTest(
                WsInboundMessage.Telemetry(
                    TelemetryFrame(weightEnabled = false, targetWeightLb = fake.weightLb.get(), accessory = fake.accessory.get())
                )
            )
            Thread.sleep(40)
            statuses.last().state == StepLoadStatus.SENT
        }
        assertTrue(fake.loads("set_accessory").all { it.flagged() }, "${fake.received}")
    }

    @Test
    fun `a live server frame from before a reconnect never shows a Companion's step attachment already fitted`() {
        val fake = FakeServer()
        val repo = serverOnlyRepo(fake)
        // The motor's last live frame on this socket: handles.
        repo.handleServerMessageForTest(
            WsInboundMessage.Telemetry(TelemetryFrame(weightEnabled = false, targetWeightLb = fake.weightLb.get(), accessory = "HANDLES"))
        )
        // The kiosk opens a new socket (new settings); meanwhile another client put the bar on. The server is slow
        // with its daemon_status, and no live frame has come on the new socket.
        val opensBefore = fake.opens.get()
        fake.holdDaemonStatus.set(true)
        fake.accessory.set("BAR")
        repo.updateSyncConfiguration(SyncMode.SERVER_SYNC, fake.baseUrl, repo.uiStateFlow.value.localDaemonUrl)
        waitUntil("the new socket open") { fake.opens.get() > opensBefore && repo.uiStateFlow.value.wsConnected }
        assertTrue(repo.uiStateFlow.value.daemonConnected)
        fake.received.clear()

        val statuses = CopyOnWriteArrayList<StepLoadStatus>()
        repo.applyRemoteStepLoad("s1", "HANDLES", null, null, null, null) { statuses += it }
        assertEquals(StepLoadStatus.OWED, statuses.last().state, "the old socket's frame counted as the motor's attachment")

        // A live frame on the new socket, reading off, sends it, flagged.
        waitUntil({ "the handles sent (${fake.received}, ${statuses.map { it.state }})" }) {
            repo.handleServerMessageForTest(
                WsInboundMessage.Telemetry(
                    TelemetryFrame(weightEnabled = false, targetWeightLb = fake.weightLb.get(), accessory = fake.accessory.get())
                )
            )
            Thread.sleep(40)
            fake.accessory.get() == "HANDLES"
        }
        assertTrue(fake.loads("set_accessory").all { it.flagged() }, "${fake.received}")
    }

    @Test
    fun `a live server frame from before the daemon's daemon_status never shows a Companion's step attachment already fitted`() {
        val fake = FakeServer()
        val repo = serverOnlyRepo(fake)
        repo.handleServerMessageForTest(
            WsInboundMessage.Telemetry(TelemetryFrame(weightEnabled = false, targetWeightLb = fake.weightLb.get(), accessory = "HANDLES"))
        )
        // The server's daemon comes back (it may have restarted, or another client changed the attachment) and its
        // cached frame is replayed; no live frame from it yet.
        fake.accessory.set("BAR")
        repo.handleServerMessageForTest(WsInboundMessage.DaemonStatus(connected = true))
        repo.handleServerMessageForTest(
            WsInboundMessage.Telemetry(
                TelemetryFrame(weightEnabled = false, targetWeightLb = fake.weightLb.get(), accessory = "BAR", snapshot = true)
            )
        )
        val statuses = CopyOnWriteArrayList<StepLoadStatus>()
        repo.applyRemoteStepLoad("s1", "HANDLES", null, null, null, null) { statuses += it }
        assertEquals(StepLoadStatus.OWED, statuses.last().state, "a frame from before the daemon_status counted as the motor's attachment")
    }
}
