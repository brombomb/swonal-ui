package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.receiver.DaemonPresence
import com.swonal.kiosk.receiver.MotorBootOutcome
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Which telemetry may say the weight is off: with a daemon on this Tonal only its own frames, never a
 * frame the server relays; without one, the server's daemon's frames, never a paired kiosk's; and a
 * frame is as old as its arrival, however late it is handled. A frame reading the weight on still blocks.
 */
class StaleTelemetryGatesTest {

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

    /** A daemon or a Swonal server: one WebSocket, keeping the type of every command it got. */
    private class Peer(private val greeting: String? = null) {
        val server = MockWebServer()
        private val commands = CopyOnWriteArrayList<String>()
        val reject = AtomicBoolean(false)
        val barSent = AtomicBoolean(false)
        @Volatile var socket: WebSocket? = null

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path?.substringBefore('?')
                    if (path != "/ws") return MockResponse().setResponseCode(200).setBody("{}")
                    if (reject.get()) return MockResponse().setResponseCode(503)
                    return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            socket = webSocket
                            greeting?.let { webSocket.send(it) }
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val type = SwonalJson.parseToJsonElement(text).jsonObject["type"]?.jsonPrimitive?.content ?: return
                            if (type == "ping") webSocket.send("""{"type":"pong"}""") else commands += type
                            if (type == "set_accessory" && "\"BAR\"" in text) barSent.set(true)
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(1000, null)
                        }
                    })
                }
            }
            server.start()
        }

        val url: String get() = "http://127.0.0.1:${server.port}"
        fun got(type: String) = type in commands
        fun send(json: String) {
            socket?.send(json)
        }

        fun frame(weightOn: Boolean = false, lb: Double = 45.0, source: String? = null, accessory: String = "HANDLES") = send(
            """{"type":"telemetry","weight_enabled":$weightOn,"target_weight_lb":$lb,"accessory":"$accessory"""" +
                (source?.let { ""","source":"$it"""" } ?: "") + "}"
        )

        fun drop() {
            reject.set(true)
            socket?.close(1001, "gone")
        }
    }

    private val cleanup = mutableListOf<() -> Unit>()
    private lateinit var daemon: Peer
    private lateinit var server: Peer
    private lateinit var repo: SwonalRepository

    @AfterEach
    fun tearDown() {
        cleanup.asReversed().forEach { runCatching { it() } }
        cleanup.clear()
    }

    /** A synced kiosk, with a daemon on this Tonal ([localDaemon]) or reaching the motor only through the server. */
    private fun startKiosk(localDaemon: Boolean) {
        daemon = Peer()
        if (!localDaemon) daemon.reject.set(true)
        server = Peer(greeting = """{"type":"daemon_status","connected":true}""")
        val tempDir = Files.createTempDirectory("swonal-stale-gates-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = MemoryPrefs()
        val context = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = store
            override fun getApplicationContext(): Context = this
        }
        val prefs = SwonalPreferences(context).also {
            it.syncMode = SyncMode.SERVER_SYNC
            it.syncServerUrl = server.url
            if (localDaemon) it.recordBootMotorOutcome(MotorBootOutcome.TAKEN_OVER, DaemonPresence.INSTALLED)
        }
        repo = SwonalRepository(
            prefs = prefs,
            scope = scope,
            apiClientOverride = SwonalApiClient(baseUrlProvider = { server.url }),
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { daemon.url },
                scope = scope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )
        cleanup += { tempDir.deleteRecursively() }
        cleanup += { daemon.server.shutdown() }
        cleanup += { server.server.shutdown() }
        cleanup += { server.socket?.close(1000, "done"); daemon.socket?.close(1000, "done") }
        cleanup += { scope.cancel() }
        cleanup += { repo.stop() }
        repo.start()
        await("the server link up") {
            val ui = repo.uiStateFlow.value
            ui.wsConnected && ui.daemonConnected && ui.activeUser != null && !ui.authRequired
        }
        if (localDaemon) await("the local link up") { repo.localDaemon.connected.value }
    }

    private fun await(what: String, tick: () -> Unit = {}, condition: () -> Boolean) {
        val until = System.currentTimeMillis() + 15_000
        while (!condition()) {
            check(System.currentTimeMillis() < until) { "timed out: $what" }
            tick()
            Thread.sleep(25)
        }
    }

    /** Streams from [send] for long enough that the kiosk has handled several frames. */
    private fun stream(ms: Long = 500, send: () -> Unit) {
        val until = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < until) {
            send()
            Thread.sleep(40)
        }
    }

    private fun serverSettle() = Thread.sleep(300)

    private fun assertRefusesEngageAndChange(why: String) {
        assertFalse(repo.weightOffConfirmedForTest(), why)
        assertFalse(repo.workoutScreenMayChange(), why)
        assertEquals(MotorSend.REFUSED, repo.setAccessory("BAR", allowWhileEngaged = false), why)
        repo.toggleWeight()
        serverSettle()
        assertFalse(server.got("enable_weight") || daemon.got("enable_weight"), why)
        assertFalse(server.barSent.get() || daemon.barSent.get(), why)
    }

    @Test
    fun `with a daemon here, its own fresh frames permit engaging, on its link`() {
        startKiosk(localDaemon = true)
        await("local off", tick = { daemon.frame() }) { repo.weightOffConfirmedForTest() }
        assertFalse(repo.loadBlockedNow())
        daemon.frame()
        repo.toggleWeight()
        await("the engage") { daemon.got("enable_weight") }
        assertFalse(server.got("enable_weight"))
    }

    @Test
    fun `with the daemon's link down, relayed off frames permit nothing until it reconnects`() {
        startKiosk(localDaemon = true)
        await("local off", tick = { daemon.frame() }) { repo.weightOffConfirmedForTest() }
        daemon.drop()
        await("the local link down") { !repo.localDaemon.connected.value }
        stream { server.frame(lb = 46.0, source = "kiosk"); server.frame(lb = 46.0, source = "daemon") }
        awaitRelayedShown(46.0)
        assertTrue(repo.loadBlockedNow(), "a step change went ahead on a relayed frame")
        assertRefusesEngageAndChange("a relayed frame vouched for this motor")

        // WEIGHT OFF still goes out.
        repo.disableWeight()
        await("WEIGHT OFF") { server.got("disable_weight") }

        daemon.reject.set(false)
        await("its own frames again", tick = { daemon.frame() }) { repo.weightOffConfirmedForTest() }
        assertFalse(repo.loadBlockedNow())
    }

    @Test
    fun `with the daemon's stream stalled, relayed off frames permit nothing`() {
        startKiosk(localDaemon = true)
        await("local off", tick = { daemon.frame() }) { repo.weightOffConfirmedForTest() }
        Thread.sleep(MotorAccessoryGate.TELEMETRY_FRESH_MS + 200)
        stream { server.frame(lb = 46.0, source = "daemon") }
        awaitRelayedShown(46.0)
        assertTrue(repo.localDaemon.connected.value)
        assertTrue(repo.loadBlockedNow())
        assertRefusesEngageAndChange("a relayed frame vouched for a stalled local stream")
    }

    @Test
    fun `the daemon's last frame reading the weight on keeps blocking after its link drops`() {
        startKiosk(localDaemon = true)
        await("local on", tick = { daemon.frame(weightOn = true) }) { repo.isWeightCurrentlyEngaged() }
        daemon.drop()
        await("the local link down") { !repo.localDaemon.connected.value }
        stream(MotorAccessoryGate.TELEMETRY_FRESH_MS + 300) { server.frame(lb = 46.0, source = "kiosk") }
        awaitRelayedShown(46.0)
        assertTrue(repo.isWeightCurrentlyEngaged(), "a relayed frame cleared the daemon's weight on")
    }

    @Test
    fun `a local frame received before an engage request and handled after it doesn't resolve it`() {
        startKiosk(localDaemon = true)
        await("local off", tick = { daemon.frame() }) { repo.weightOffConfirmedForTest() }
        Thread.sleep(100)
        val stalled = CountDownLatch(1)
        val release = CountDownLatch(1)
        val handled = CountDownLatch(1)
        repo.afterFrameArrivedForTest = { frame ->
            if (frame.targetWeightLb == 81.0) {
                stalled.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
            if (frame.targetWeightLb == 82.0) handled.countDown()
        }
        daemon.frame(lb = 81.0)
        daemon.frame(lb = 82.0)
        assertTrue(stalled.await(5, TimeUnit.SECONDS))
        await("both received") { repo.localDaemon.lastLocalTelemetry.value?.targetWeightLb == 82.0 }
        Thread.sleep(5) // the press is later than frame 82 by the millisecond clock
        // A Smart Handle press: an engage request made after both frames came in.
        val pressedAt = System.nanoTime()
        repo.handleServerMessageForTest(handlePress())
        fun sincePressMs() = (System.nanoTime() - pressedAt) / 1_000_000L
        while (sincePressMs() <= MotorAccessoryGate.ENGAGE_SETTLE_MS + 50) Thread.sleep(5)
        release.countDown()
        assertTrue(handled.await(5, TimeUnit.SECONDS))
        // Past the settle window before the check, and the pre-press frame still fresh after it: neither is why it blocks.
        assertTrue(sincePressMs() > MotorAccessoryGate.ENGAGE_SETTLE_MS)
        val blocked = repo.loadBlockedNow()
        assertTrue(repo.localDaemon.isLastTelemetryFresh(MotorAccessoryGate.TELEMETRY_FRESH_MS), "too slow to test")
        assertTrue(blocked, "a frame from before the press resolved it")

        await("a later frame resolves it", tick = { daemon.frame() }) { !repo.loadBlockedNow() }
    }

    @Test
    fun `a relayed frame's attachment doesn't cancel a change held for this motor`() {
        startKiosk(localDaemon = true)
        await("local on", tick = { daemon.frame(weightOn = true) }) { repo.isWeightCurrentlyEngaged() }
        stream(MotorAccessoryGate.SEND_RESOLVE_MS + 300) { daemon.frame(weightOn = true) }
        repo.setAccessory("BAR")
        // Another tablet's attachment changes, relayed while BAR waits for the weight to go off.
        stream { daemon.frame(weightOn = true); server.frame(source = "kiosk", accessory = "HANDLES") }
        stream { daemon.frame(weightOn = true); server.frame(source = "kiosk", accessory = "ROPE") }
        await("the held change goes out once off", tick = { daemon.frame() }) { daemon.barSent.get() }
    }

    @Test
    fun `server only, the server daemon's fresh frames permit engaging`() {
        startKiosk(localDaemon = false)
        await("server off", tick = { server.frame(source = "daemon") }) { repo.weightOffConfirmedForTest() }
        assertFalse(repo.loadBlockedNow())
        server.frame(source = "daemon")
        repo.toggleWeight()
        await("the engage") { server.got("enable_weight") }
    }

    @Test
    fun `server only, a paired kiosk's frames permit nothing, even right after the daemon's`() {
        startKiosk(localDaemon = false)
        await("server off", tick = { server.frame(source = "daemon") }) { repo.weightOffConfirmedForTest() }
        stream(200) { server.frame(lb = 46.0, source = "kiosk") }
        assertTrue(repo.loadBlockedNow())
        assertRefusesEngageAndChange("another tablet's frame vouched for the motor")

        // Its weight on still blocks, and the daemon's own frames restore the path.
        server.frame(weightOn = true, source = "kiosk")
        await("their weight on") { repo.isWeightCurrentlyEngaged() }
        await("the daemon's frames again", tick = { server.frame(source = "daemon") }) { repo.weightOffConfirmedForTest() }
        assertFalse(repo.loadBlockedNow())
    }

    @Test
    fun `server only, a frame held up before it is handled is as old as its arrival`() {
        startKiosk(localDaemon = false)
        await("server off", tick = { server.frame(source = "daemon") }) { repo.weightOffConfirmedForTest() }
        var vouched: Boolean? = null
        val handled = CountDownLatch(1)
        repo.afterFrameArrivedForTest = { frame ->
            if (frame.targetWeightLb == 81.0) Thread.sleep(MotorAccessoryGate.TELEMETRY_FRESH_MS + 300)
        }
        kotlin.concurrent.thread {
            repo.handleServerMessageForTest(serverOff(81.0))
            vouched = repo.weightOffConfirmedForTest()
            handled.countDown()
        }
        assertTrue(handled.await(10, TimeUnit.SECONDS))
        assertEquals(81.0, repo.latestTelemetryFrame().targetWeightLb)
        assertEquals(false, vouched, "a frame that old confirmed the weight off")
    }

    /** A relayed frame at [lb], sent reading the weight off, reached the screen. */
    private fun awaitRelayedShown(lb: Double) = await("a relayed frame shown") {
        repo.latestTelemetryFrame().let { it.targetWeightLb == lb && !it.weightEnabled }
    }

    private fun relayed(lb: Double, weightOn: Boolean = false, paired: Boolean = false, linkLost: Boolean = false) =
        com.swonal.kiosk.model.WsInboundMessage.Telemetry(
            com.swonal.kiosk.model.TelemetryFrame(weightEnabled = weightOn, targetWeightLb = lb, linkLost = linkLost),
            fromPairedKiosk = paired
        )

    /** Server only: the daemon read the weight on, then a paired kiosk's "off" took its place on screen. */
    private fun showPairedOff() {
        startKiosk(localDaemon = false)
        repo.handleServerMessageForTest(relayed(45.0, weightOn = true))
        repo.handleServerMessageForTest(relayed(46.0, paired = true))
        assertFalse(repo.isWeightCurrentlyEngaged())
        assertTrue(repo.loadBlockedNow())
    }

    @Test
    fun `server only, a paired kiosk's frame still holds changes after a daemon_status`() {
        showPairedOff()
        repo.handleServerMessageForTest(com.swonal.kiosk.model.WsInboundMessage.DaemonStatus(connected = true))
        assertTrue(repo.loadBlockedNow(), "the status unblocked a change on a paired kiosk's off")
        repo.handleServerMessageForTest(relayed(47.0))
        assertFalse(repo.loadBlockedNow())
    }

    @Test
    fun `server only, a paired kiosk's frame still holds changes across a reconnect`() {
        showPairedOff()
        server.drop()
        await("the server link down") { !repo.uiStateFlow.value.wsConnected }
        assertTrue(repo.loadBlockedNow(), "the disconnect unblocked a change on a paired kiosk's off")
        server.reject.set(false)
        await("the server link back") { repo.uiStateFlow.value.let { it.wsConnected && it.daemonConnected } }
        assertEquals(46.0, repo.latestTelemetryFrame().targetWeightLb, "its frame is still the one shown")
        assertTrue(repo.loadBlockedNow(), "the reconnect unblocked a change on a paired kiosk's off")
        await("the daemon's frame frees it", tick = { server.frame(source = "daemon") }) { !repo.loadBlockedNow() }
    }

    @Test
    fun `server only, a daemon frame with its board link down neither confirms off nor resolves a press`() {
        startKiosk(localDaemon = false)
        repo.handleServerMessageForTest(relayed(45.0))
        assertTrue(repo.weightOffConfirmedForTest())
        repo.handleServerMessageForTest(handlePress())
        Thread.sleep(MotorAccessoryGate.ENGAGE_SETTLE_MS + 50)
        repo.handleServerMessageForTest(relayed(46.0, linkLost = true))
        assertTrue(repo.loadBlockedNow(), "a link-lost frame resolved the press")
        assertFalse(repo.weightOffConfirmedForTest())
        assertFalse(repo.isWeightConfirmedOff())
        repo.toggleWeight()
        serverSettle()
        assertFalse(server.got("enable_weight"))

        repo.handleServerMessageForTest(relayed(47.0))
        assertFalse(repo.loadBlockedNow())
        assertTrue(repo.weightOffConfirmedForTest())
    }

    @Test
    fun `server only, a daemon frame reading on never passes as off while it replaces a paired kiosk's`() {
        startKiosk(localDaemon = false)
        repo.handleServerMessageForTest(relayed(45.0))
        repo.handleServerMessageForTest(relayed(46.0, paired = true))
        val seen = mutableListOf<Boolean>()
        // Runs as the daemon's frame is being taken in, before it is published.
        repo.assistedRepClockForTest = {
            seen += repo.weightOffConfirmedForTest()
            seen += repo.isWeightConfirmedOff()
            seen += repo.workoutScreenMayChange()
            seen += !repo.loadBlockedNow()
            1L
        }
        repo.handleServerMessageForTest(relayed(47.0, weightOn = true))
        assertEquals(List(4) { false }, seen)
        assertTrue(repo.isWeightCurrentlyEngaged())
    }

    @Test
    fun `server only, a paired kiosk's time never vouches for a late daemon frame`() {
        startKiosk(localDaemon = false)
        repo.handleServerMessageForTest(relayed(45.0))
        var unblocked: Boolean? = null
        repo.afterFrameArrivedForTest = { frame ->
            // The daemon's frame 81 has arrived: then a press, and past its settle window a paired kiosk's frame.
            if (frame.targetWeightLb == 81.0) {
                repo.handleServerMessageForTest(handlePress())
                val settled = System.nanoTime() + (MotorAccessoryGate.ENGAGE_SETTLE_MS + 50) * 1_000_000L
                while (System.nanoTime() < settled) Thread.onSpinWait()
                repo.handleServerMessageForTest(relayed(46.0, paired = true))
            }
        }
        repo.assistedRepClockForTest = {
            if (repo.latestTelemetryFrame().targetWeightLb == 46.0 && unblocked == null) unblocked = !repo.loadBlockedNow()
            1L
        }
        repo.handleServerMessageForTest(relayed(81.0))
        assertEquals(false, unblocked, "a paired kiosk's frame time resolved the press")
        assertTrue(repo.loadBlockedNow())
    }

    @Test
    fun `server only, a paired kiosk's frame landing mid-check doesn't confirm off`() {
        startKiosk(localDaemon = false)
        repo.handleServerMessageForTest(relayed(45.0, weightOn = true))
        repo.midWeightOffCheckForTest = {
            repo.midWeightOffCheckForTest = null
            repo.handleServerMessageForTest(relayed(46.0, paired = true))
        }
        assertFalse(repo.isWeightConfirmedOff())
        assertEquals(46.0, repo.latestTelemetryFrame().targetWeightLb, "the paired frame landed mid-check")
    }

    private fun handlePress() = com.swonal.kiosk.model.WsInboundMessage.Handle(
        com.swonal.kiosk.model.HandleEvent(action = "toggle_weight")
    )

    private fun serverOff(lb: Double) = com.swonal.kiosk.model.WsInboundMessage.Telemetry(
        com.swonal.kiosk.model.TelemetryFrame(weightEnabled = false, targetWeightLb = lb)
    )

    private companion object {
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
