package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.LOAD_REFUSED_ENGAGED
import com.swonal.kiosk.model.REQUIRE_DISENGAGED
import com.swonal.kiosk.model.SwonalJson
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
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * `server-app` relays a daemon refusal of its own Work-In rotation weight marked `"origin":
 * "server"`, and one of another /ws client's set_weight (a web or Companion +/-) marked `"origin":
 * "other-client"`. Neither answers a load of this kiosk's, even one the kiosk sent flagged just
 * before over the same link: no backoff starts, nothing is owed and the lifter isn't told.
 */
class ServerOwnRefusalTest {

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
        val accessory = AtomicReference("HANDLES")
        val weightLb = AtomicReference(25.0)
        @Volatile var socket: WebSocket? = null

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (!request.getHeader("Upgrade").equals("websocket", ignoreCase = true) ||
                        request.path?.substringBefore('?') != "/ws"
                    ) {
                        return MockResponse().setResponseCode(404)
                    }
                    return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            socket = webSocket
                            webSocket.send("""{"type":"daemon_status","connected":true}""")
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val obj = SwonalJson.parseToJsonElement(text).jsonObject
                            received += obj
                            val type = obj["type"]?.jsonPrimitive?.content
                            if (type != "set_accessory" && type != "set_weight") return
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

    private fun waitUntil(
        what: String,
        timeoutMs: Long = 10_000,
        detail: () -> String = { "" },
        condition: () -> Boolean
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() >= deadline) {
                assertTrue(false, "timed out waiting for $what ${detail()}")
            }
            Thread.sleep(10)
        }
    }

    @Test
    fun `a refusal the server marks as its own starts no backoff and owes nothing`() =
        assertMarkedRefusalAnswersNothing(origin = "server", whose = "the server's own")

    @Test
    fun `a refusal the server marks as another client's starts no backoff and owes nothing`() =
        assertMarkedRefusalAnswersNothing(origin = "other-client", whose = "another client's")

    /**
     * The kiosk has just sent a flagged weight over the server link that the daemon's frames don't
     * show yet; a refusal the server relays marked with [origin] ([whose] refusal) must not be taken
     * for that weight's.
     */
    private fun assertMarkedRefusalAnswersNothing(origin: String, whose: String) {
        val fake = FakeServer()
        // No local daemon link: its WebSocket upgrade is refused, so every load goes through the server.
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
                fake.socket?.let { runCatching { it.send(fake.frame()) } }
                Thread.sleep(40)
            }
        }.apply { isDaemon = true; start() }
        cleanup += { ticking.set(false); ticker.join(2_000) }

        val tempDir = Files.createTempDirectory("swonal-server-own-refusal-test-").toFile()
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
        cleanup += { tempDir.deleteRecursively() }
        cleanup += { scope.cancel() }
        cleanup += { runCatching { repo.stop() } }
        val messages = CopyOnWriteArrayList<String>()
        scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            repo.effectsFlow.collect { if (it is KioskEffect.ShowMessage) messages += it.message }
        }
        repo.start()
        // The kiosk's refreshAppState() on connect can overwrite the daemon_status the fake server
        // sends on open (it reads daemonConnected before a suspending read and writes it back
        // after); on a loaded machine that leaves the daemon reading disconnected for good. So the
        // server says it again while the kiosk shows its link up but the daemon down. The limit is
        // generous for a loaded machine; the wait returns as soon as the link is up.
        var lastAnnounceMs = 0L
        waitUntil("the server link up", timeoutMs = 30_000) {
            val ui = repo.uiStateFlow.value
            if (ui.wsConnected && !ui.daemonConnected && System.currentTimeMillis() - lastAnnounceMs > 500L) {
                lastAnnounceMs = System.currentTimeMillis()
                fake.socket?.let { runCatching { it.send("""{"type":"daemon_status","connected":true}""") } }
            }
            ui.wsConnected && ui.daemonConnected && ui.exercisesLoaded && !ui.authRequired && ui.activeAccessory != null
        }
        Thread.sleep(500) // startup's own attachment sends are done

        // A workout start sends its first step's weight, flagged, over the server link.
        val bench = repo.uiStateFlow.value.exercises.first { it.name == "Bench Press" }.id
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "",
                userId = "u-alex",
                name = "Bench",
                blocks = listOf(
                    WorkoutBlock(
                        blockType = "STRAIGHT_SET",
                        restSeconds = 60,
                        items = listOf(WorkoutBlockItem(exerciseId = bench, sets = 1, targetReps = 10, targetWeightLb = 30.0))
                    )
                )
            )
        )
        waitUntil("the routine started", timeoutMs = 30_000, detail = {
            val ui = repo.uiStateFlow.value
            "(wsConnected=${ui.wsConnected}, daemonConnected=${ui.daemonConnected}, " +
                "steps=${ui.routineSteps.size}, messages=$messages, sent=${fake.loads("set_weight")})"
        }) {
            repo.uiStateFlow.value.routineSteps.size == 1 && fake.loads("set_weight").any { it.flagged() }
        }
        // The daemon's frames don't show the weight yet: a refusal of it would owe it.
        fake.weightLb.set(25.0)
        Thread.sleep(150)
        // No more streamed frames: the one sent after the refusal below is the last the kiosk shows.
        ticking.set(false)
        ticker.join(2_000)
        messages.clear()

        // A load that isn't this kiosk's was refused, and the server relays that refusal marked.
        fake.socket!!.send(
            """{"type":"error","code":"ENGAGED","command":"set_weight","message":"Refused: weight is engaged","origin":"$origin"}"""
        )
        // The kiosk handles the server link's messages in order: once a frame sent after the refusal
        // is shown, the refusal has been handled. A cached (snapshot) frame, so it delivers no weight.
        fake.socket!!.send(
            """{"type":"telemetry","weight_enabled":false,"target_weight_lb":25.5,"accessory":"${fake.accessory.get()}","snapshot":true}"""
        )
        waitUntil("the frame after the refusal handled") { repo.telemetryFlow.value.targetWeightLb == 25.5 }
        assertFalse(repo.loadRefusalBackoffForTest(), "a backoff started for $whose refusal")
        assertNull(repo.owedWeightForTest(), "a weight is owed for $whose refusal")
        assertEquals(emptyList<String>(), messages.toList())
    }
}
