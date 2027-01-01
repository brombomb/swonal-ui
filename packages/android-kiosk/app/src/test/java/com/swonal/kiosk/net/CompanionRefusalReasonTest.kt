package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.server.EmbeddedSwonalServer
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * A Companion's weight or step load the kiosk refuses is answered with the real reason: an
 * experimental mode while experimental modes are off is never reported as "weight is engaged" (or
 * owed "until the weight is off"), since turning the weight off would never make it go out.
 */
class CompanionRefusalReasonTest {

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
            { "id": "u-bea", "name": "Bea", "avatarColor": "#10B981", "weightUnit": "LB" }
          ],
          "exercises": []
        }
    """.trimIndent()

    private class Harness(
        val repo: SwonalRepository,
        /** Every command the (fake) daemon received over its WebSocket, in order. */
        private val wsCommands: MutableList<JsonObject>,
        /** The embedded server's port. */
        val port: Int,
        /** Every Companion socket opened, closed when the test ends. */
        val companions: MutableList<WebSocket>,
        /** The (fake) daemon's side of its WebSocket. */
        private val daemonSocket: AtomicReference<WebSocket?>
    ) {
        /** The attachment and weight commands the daemon received. */
        fun motorChanges(): List<JsonObject> = synchronized(wsCommands) {
            wsCommands.filter { it.str("type") in setOf("set_accessory", "set_weight") }
        }

        /**
         * A Companion connected to the embedded server's /ws: its socket and every frame it received
         * (once the connect replay is in). The kiosk UI counts as alive, so closing it disables nothing.
         */
        suspend fun companion(): Pair<WebSocket, MutableList<JsonObject>> {
            repo.markUiHeartbeat(true)
            val received = Collections.synchronizedList(mutableListOf<JsonObject>())
            val ws = client.newWebSocket(
                Request.Builder().url("ws://127.0.0.1:$port/ws").build(),
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        received += SwonalJson.parseToJsonElement(text).jsonObject
                    }
                }
            )
            companions += ws
            withTimeout(5_000) { while (received.ofType("telemetry").isEmpty()) delay(20) }
            return ws to received
        }

        /** Sends [json] as a Companion's step_load and waits for its one answer. */
        suspend fun stepLoad(ws: WebSocket, received: MutableList<JsonObject>, json: String): JsonObject {
            ws.send(json)
            return withTimeout(5_000) {
                while (received.ofType("step_load_status").isEmpty()) delay(20)
                received.ofType("step_load_status").single()
            }
        }

        /** Locks the kiosk (passcode required), as the startup lock check does. */
        fun setLocked(locked: Boolean) {
            val field = SwonalRepository::class.java.getDeclaredField("_uiStateFlow").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            (field.get(repo) as MutableStateFlow<KioskUiState>).update { it.copy(authRequired = locked) }
        }

        /** The daemon reports the weight off (or on: [weightOn]) on [mode] at [modifierPct]. */
        fun daemonReports(mode: String, modifierPct: Int = 25, weightOn: Boolean = false) =
            repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = weightOn, profileMode = mode, modifierPct = modifierPct))

        /** Sends [json] from the (fake) daemon over its WebSocket, as its own frames come. */
        fun daemonSends(json: String) {
            assertTrue(daemonSocket.get()?.send(json) == true, "no daemon socket to send on")
        }

        /** The weights the daemon received, in pounds. */
        fun weightsSent(): List<Double> = motorChanges().filter { it.str("type") == "set_weight" }
            .map { it["weight_lb"]!!.jsonPrimitive.content.toDouble() }
    }

    /** Runs [body] with a fake daemon linked over its WebSocket and the kiosk's embedded server up. */
    private fun withKiosk(body: suspend Harness.() -> Unit) {
        val tempDir = Files.createTempDirectory("swonal-companion-refusal-test-").toFile()
        val mediaDir = File(tempDir, "media").apply { mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefsStore = MemoryPrefs()
        val context = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefsStore
            override fun getApplicationContext(): Context = this
        }
        val wsCommands = mutableListOf<JsonObject>()
        val openSockets = AtomicInteger(0)
        val daemonSocket = AtomicReference<WebSocket?>(null)
        val daemon = MockWebServer()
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
                if (obj.str("type") == "ping") webSocket.send("""{"type":"pong"}""")
            }
        }
        daemon.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path == "/ws") MockResponse().withWebSocketUpgrade(socketListener)
                else MockResponse().setResponseCode(200).setBody("{}")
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
        repo.useLegacyWeightRangeForTest()
        // The server notes Companion activity for the screen sleep timeout; SystemClock is stubbed on the JVM.
        val clockBefore = IdleActivityTracker.clock
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
        val server = EmbeddedSwonalServer(repo = repo, hostname = "127.0.0.1", port = 0, mediaDir = mediaDir, webAssetOpener = { null }, mediaAssetOpener = { null })
        val companions = Collections.synchronizedList(mutableListOf<WebSocket>())
        try {
            runBlocking {
                repo.localEngine.initialize(seedJson, includeDemoUsersAndRoutines = false)
                repo.refreshAppState()
                repo.localDaemon.start()
                // Generous: a loaded CI runner has taken over 5 s to open the mock daemon's socket.
                withTimeout(15_000) { while (!repo.localDaemon.connected.value) delay(20) }
                // The kiosk's side can be connected before the mock's onOpen has stored its side (MockWebServer
                // answers the upgrade first), so daemonSends could find no socket yet.
                withTimeout(15_000) { while (daemonSocket.get() == null) delay(20) }
                server.startServer()
                Harness(repo, wsCommands, server.listeningPort, companions, daemonSocket).body()
            }
        } finally {
            repo.beforeSetWeightForTest = null
            synchronized(companions) { companions.forEach { it.close(1000, null) } }
            server.stopServer()
            // Close the daemon socket first, or the mock server can't shut down.
            repo.localDaemon.stop()
            runBlocking { withTimeout(5_000) { while (openSockets.get() > 0) delay(20) } }
            scope.cancel()
            daemon.shutdown()
            tempDir.deleteRecursively()
            IdleActivityTracker.clock = clockBefore
        }
    }

    @Test
    fun `a Companion weight with no mode, on an experimental mode while they are off, is told so, not that the weight is on`() =
        withKiosk {
            repo.prefs.experimentalModesEnabled = false
            // The motor is on an experimental mode (e.g. chosen before they were turned off), weight off.
            daemonReports("perturbation")
            val (ws, received) = companion()
            ws.send("""{"type":"set_weight","weight_lb":60}""")
            val err = received.awaitError()
            assertEquals("set_weight", err.str("command"))
            assertNull(err.str("code"), "an experimental refusal is no motor refusal: $err")
            assertEquals(EmbeddedSwonalServer.EXPERIMENTAL_MODES_OFF, err.str("message"))
            delay(200)
            assertEquals(emptyList<JsonObject>(), motorChanges())
        }

    @Test
    fun `a Companion weight whose experimental mode is turned off before it is sent is told so, not that the weight is on`() =
        withKiosk {
            repo.prefs.experimentalModesEnabled = true
            daemonReports("standard", modifierPct = 0)
            val (ws, received) = companion()
            // Turned off between the server's own check and the repository's: the repository refuses it.
            repo.beforeSetWeightForTest = { repo.prefs.experimentalModesEnabled = false }
            ws.send("""{"type":"set_weight","weight_lb":60,"profile":"PERTURBATION","modifier_pct":25}""")
            val err = received.awaitError()
            assertEquals("set_weight", err.str("command"))
            assertNull(err.str("code"), "an experimental refusal is no motor refusal: $err")
            assertEquals(EmbeddedSwonalServer.EXPERIMENTAL_MODES_OFF, err.str("message"))
            repo.beforeSetWeightForTest = null
            delay(200)
            assertEquals(emptyList<JsonObject>(), motorChanges())

            // Experimental modes on again: the same weight goes out.
            repo.prefs.experimentalModesEnabled = true
            received.clear()
            ws.send("""{"type":"set_weight","weight_lb":60,"profile":"PERTURBATION","modifier_pct":25}""")
            withTimeout(5_000) { while (motorChanges().isEmpty()) delay(20) }
            assertEquals("perturbation", motorChanges().single().str("profile"))
            assertTrue(received.ofType("error").isEmpty(), "${received.ofType("error")}")
        }

    @Test
    fun `a Companion step load in an experimental mode while they are off is refused with the reason, never owed`() =
        withKiosk {
            repo.prefs.experimentalModesEnabled = false
            daemonReports("standard", modifierPct = 0)
            val (ws, received) = companion()
            val status = stepLoad(
                ws, received,
                """{"type":"step_load","id":"s1","accessory":"ROPE","weight_lb":50,"profile":"PERTURBATION","modifier_pct":25}"""
            )
            assertEquals("s1", status.str("id"))
            assertEquals(StepLoadStatus.REFUSED, status.str("state"))
            assertEquals(StepLoadStatus.REASON_INVALID, status.str("reason"))
            assertEquals(StepLoadStatus.MESSAGE_EXPERIMENTAL_MODES_OFF, status.str("message"))
            delay(200)
            assertEquals(emptyList<JsonObject>(), motorChanges())
        }

    @Test
    fun `a Companion step load with no mode, on an experimental mode while they are off, is refused with the reason`() =
        withKiosk {
            repo.prefs.experimentalModesEnabled = false
            daemonReports("eccentric_reduction")
            val (ws, received) = companion()
            val status = stepLoad(ws, received, """{"type":"step_load","id":"s1","weight_lb":50}""")
            assertEquals(StepLoadStatus.REFUSED, status.str("state"))
            assertEquals(StepLoadStatus.REASON_INVALID, status.str("reason"))
            assertEquals(StepLoadStatus.MESSAGE_EXPERIMENTAL_MODES_OFF, status.str("message"))
            delay(200)
            assertEquals(emptyList<JsonObject>(), motorChanges())
        }

    @Test
    fun `a Companion step load with only an attachment is still taken while the motor is on an experimental mode`() =
        withKiosk {
            repo.prefs.experimentalModesEnabled = false
            daemonReports("eccentric_reduction")
            val (ws, received) = companion()
            val status = stepLoad(ws, received, """{"type":"step_load","id":"s1","accessory":"ROPE"}""")
            assertTrue(
                status.str("state") in setOf(StepLoadStatus.SENT, StepLoadStatus.OWED),
                "an attachment alone has no mode to refuse: $status"
            )
        }

    @Test
    fun `a step load matching an experimental mode the motor kept as they were turned off is still refused whole`() =
        withKiosk {
            repo.prefs.experimentalModesEnabled = false
            // The weight is on, at Perturbation 80 lb +25%, kept since experimental modes were turned off under it.
            coroutineScope {
                val stream = launch {
                    while (true) {
                        daemonSends(
                            """{"type":"telemetry","weight_enabled":true,"accessory":"HANDLES","target_weight_lb":80.0,""" +
                                """"profile_mode":"perturbation","modifier_pct":25}"""
                        )
                        delay(30)
                    }
                }
                try {
                    withTimeout(15_000) {
                        while (!repo.localDaemon.hasReconciledCurrentConnection() ||
                            repo.localDaemon.lastLocalTelemetry.value?.profileMode != "perturbation"
                        ) delay(20)
                    }
                    // The repository isn't started here, so the frame shown is set as daemonReports sets it.
                    repo.handleLocalTelemetryFrame(
                        TelemetryFrame(weightEnabled = true, targetWeightLb = 80.0, profileMode = "perturbation", modifierPct = 25)
                    )
                    val (ws, received) = companion()
                    // The Companion sends the step's own load on navigation, here the one the motor has.
                    val status = stepLoad(
                        ws, received,
                        """{"type":"step_load","id":"s1","accessory":"ROPE","weight_lb":80,"profile":"PERTURBATION","modifier_pct":25}"""
                    )
                    // Refused, attachment too: the daemon puts the motor back on standard before its next Weight On,
                    // so the step's set would never run in that mode, and taking it as loaded would say it would.
                    assertEquals(StepLoadStatus.REFUSED, status.str("state"), "$status")
                    assertEquals(StepLoadStatus.REASON_INVALID, status.str("reason"), "$status")
                    assertEquals(StepLoadStatus.MESSAGE_EXPERIMENTAL_MODES_OFF, status.str("message"))
                    assertNull(repo.owedWeightForTest(), "nothing is owed for it")
                    delay(200)
                    assertEquals(emptyList<JsonObject>(), motorChanges())
                } finally {
                    stream.cancel()
                }
            }
        }

    @Test
    fun `a Companion weight or step load in a combined mode is never refused as experimental and goes out whole`() =
        withKiosk {
            repo.prefs.experimentalModesEnabled = false
            daemonReports("standard", modifierPct = 0)
            val (ws, received) = companion()
            // A step load is taken whole, not refused. This harness feeds no fresh weight-off frame, so it is
            // owed until one confirms the weight off, as any step load is.
            val status = stepLoad(
                ws, received,
                """{"type":"step_load","id":"s1","weight_lb":50,"profile":"Chains+Burnout","modifier_pct":80}"""
            )
            assertEquals(StepLoadStatus.OWED, status.str("state"), "$status")
            assertEquals(50.0, repo.owedWeightForTest())

            // A weight goes out at once: the daemon gets the combined mode in lower case, with chains' modifier.
            ws.send("""{"type":"set_weight","weight_lb":60,"profile":"CHAINS+BURNOUT","modifier_pct":80}""")
            val sent = withTimeout(5_000) {
                while (motorChanges().none { it.str("type") == "set_weight" }) delay(20)
                motorChanges().single { it.str("type") == "set_weight" }
            }
            assertEquals("chains+burnout", sent.str("profile"))
            assertEquals("80", sent.str("modifier_pct"))
            assertEquals(listOf(60.0), weightsSent())
            assertTrue(received.ofType("error").isEmpty(), "${received.ofType("error")}")
        }

    @Test
    fun `a late Free Lift attachment reset cannot replace a new workout load`() = withKiosk {
        val shown = repo.uiStateFlow.value.activeUser!!.id
        val (ws, received) = companion()
        daemonReports("standard", modifierPct = 0, weightOn = true)
        repo.localEngine.setActiveSession("replacement")
        val owed = stepLoad(ws, received,
            """{"type":"step_load","id":"new","sessionId":"replacement","userId":"$shown","weight_lb":50}""")
        assertEquals(StepLoadStatus.OWED, owed.str("state"))
        received.clear()
        val reset = stepLoad(ws, received,
            """{"type":"step_load","id":"late","userId":"$shown","requireNoSession":true,"accessory":"ROPE"}""")
        assertEquals(StepLoadStatus.DROPPED, reset.str("state"))
        assertEquals(StepLoadStatus.REASON_SESSION_CHANGED, reset.str("reason"))
        assertEquals(50.0, repo.owedWeightForTest())
        assertTrue(motorChanges().isEmpty())
    }

    @Test
    fun `Free Lift attachment restoration is accepted after the session ends`() = withKiosk {
        val shown = repo.uiStateFlow.value.activeUser!!.id
        val (ws, received) = companion()
        daemonReports("standard", modifierPct = 0, weightOn = false)
        val reset = stepLoad(ws, received,
            """{"type":"step_load","id":"restore","userId":"$shown","requireNoSession":true,"accessory":"ROPE"}""")
        assertTrue(reset.str("state") in setOf(StepLoadStatus.SENT, StepLoadStatus.OWED), "$reset")
    }

    @Test
    fun `a previous session cannot load a fixed or AUTO step for the same lifter`() = withKiosk {
        val shown = repo.uiStateFlow.value.activeUser!!.id
        daemonReports("standard", modifierPct = 0, weightOn = false)
        val (ws, received) = companion()
        for (auto in listOf(false, true)) {
            received.clear()
            val stale = stepLoad(
                ws, received,
                """{"type":"step_load","id":"old-$auto","userId":"$shown","sessionId":"ended","accessory":"BAR","weight_lb":80,"auto":$auto,"exerciseId":"press","targetReps":8}"""
            )
            assertEquals(StepLoadStatus.DROPPED, stale.str("state"))
            assertEquals(StepLoadStatus.REASON_SESSION_CHANGED, stale.str("reason"))
        }
        assertTrue(weightsSent().isEmpty())
    }

    @Test
    fun `a stale experimental step load for a lifter no longer shown is dropped, and the shown lifter's owed step load stays`() =
        withKiosk {
            repo.prefs.experimentalModesEnabled = false
            val shown = repo.uiStateFlow.value.activeUser!!.id
            val other = repo.uiStateFlow.value.users.first { it.id != shown }.id
            // The weight is on: the shown lifter's step load is owed until it is off.
            daemonReports("standard", modifierPct = 0, weightOn = true)
            val (ws, received) = companion()
            val owed = stepLoad(ws, received, """{"type":"step_load","id":"s1","weight_lb":50,"userId":"$shown"}""")
            assertEquals(StepLoadStatus.OWED, owed.str("state"), "$owed")
            received.clear()

            // A Companion that hasn't seen the switch yet still asks for the other lifter's experimental step.
            val stale = stepLoad(
                ws, received,
                """{"type":"step_load","id":"s2","weight_lb":80,"profile":"PERTURBATION","modifier_pct":25,"userId":"$other"}"""
            )
            assertEquals("s2", stale.str("id"))
            assertEquals(StepLoadStatus.DROPPED, stale.str("state"), "$stale")
            assertEquals(StepLoadStatus.REASON_USER_CHANGED, stale.str("reason"))
            delay(200)
            assertTrue(
                received.ofType("step_load_status").none { it.str("id") == "s1" },
                "the shown lifter's owed step load was settled: ${received.ofType("step_load_status")}"
            )

            // s1 is still the step load held: the shown lifter's next one is what supersedes it.
            ws.send("""{"type":"step_load","id":"s3","weight_lb":60,"userId":"$shown"}""")
            val superseded = withTimeout(5_000) {
                while (received.ofType("step_load_status").none { it.str("id") == "s1" }) delay(20)
                received.ofType("step_load_status").single { it.str("id") == "s1" }
            }
            assertEquals(StepLoadStatus.SUPERSEDED, superseded.str("state"), "$superseded")
            assertEquals(emptyList<Double>(), weightsSent(), "nothing goes out while the weight is on")
        }

    @Test
    fun `a locked kiosk answers an experimental weight or step load as locked`() =
        withKiosk {
            repo.prefs.experimentalModesEnabled = false
            daemonReports("perturbation")
            val (ws, received) = companion()
            setLocked(true)
            ws.send("""{"type":"set_weight","weight_lb":60}""")
            val err = received.awaitError()
            assertEquals("set_weight", err.str("command"))
            assertEquals(EmbeddedSwonalServer.REFUSED_LOCKED, err.str("code"))
            val status = stepLoad(
                ws, received, """{"type":"step_load","id":"s1","weight_lb":50,"profile":"PERTURBATION","modifier_pct":25}"""
            )
            assertEquals(StepLoadStatus.REFUSED, status.str("state"))
            assertEquals(StepLoadStatus.REASON_LOCKED, status.str("reason"))
            setLocked(false)
            delay(200)
            assertEquals(emptyList<JsonObject>(), motorChanges())
        }

    private companion object {
        /** One HTTP client for every Companion socket (its threads are shared, not leaked per test). */
        val client = OkHttpClient()

        fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.content

        fun List<JsonObject>.ofType(type: String): List<JsonObject> =
            synchronized(this) { filter { it.str("type") == type } }

        /** The first error frame a Companion got (waits for it). */
        suspend fun MutableList<JsonObject>.awaitError(): JsonObject =
            withTimeout(5_000) {
                while (ofType("error").isEmpty()) delay(20)
                ofType("error").first()
            }
    }
}
