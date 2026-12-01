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
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * A load sent with require_disengaged over the server link (no local daemon link): the server
 * forwards the field and relays the daemon's refusal to all of its clients. The kiosk owes what it
 * shows when the refusal is for its own last load, and ignores one that can't be.
 */
class LoadRefusalServerPathTest {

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

    private fun waitUntil(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            assertTrue(System.currentTimeMillis() < deadline, "timed out waiting for $what")
            Thread.sleep(10)
        }
    }

    @Test
    fun `a load refused through the server is owed and sent again, a refusal that isn't this kiosk's is ignored`() {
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

        val tempDir = Files.createTempDirectory("swonal-refusal-server-test-").toFile()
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
        waitUntil("the server link up") {
            val ui = repo.uiStateFlow.value
            ui.wsConnected && ui.daemonConnected && ui.exercisesLoaded && !ui.authRequired && ui.activeAccessory != null
        }
        Thread.sleep(500) // startup's own attachment sends are done

        val ex = repo.uiStateFlow.value.exercises
        val items = listOf("Bench Press" to 30.0, "Front Squat" to 40.0).map { (name, lb) ->
            WorkoutBlockItem(exerciseId = ex.first { it.name == name }.id, sets = 1, targetReps = 10, targetWeightLb = lb)
        }
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "",
                userId = "u-alex",
                name = "Mixed",
                blocks = items.map { WorkoutBlock(blockType = "STRAIGHT_SET", restSeconds = 60, items = listOf(it)) }
            )
        )
        waitUntil("the routine started") {
            repo.uiStateFlow.value.routineSteps.size == 2 && fake.loads("set_weight").isNotEmpty() &&
                repo.pendingAttachmentResendForTest() == null
        }
        // The server forwards the field untouched.
        assertTrue(fake.loads("set_weight").all { it.flagged() }, "${fake.received}")

        // A handle press engaged the weight before the squat step's bar and weight ran.
        fake.refuse.set(LOAD_REFUSED_ENGAGED)
        messages.clear()
        fake.received.clear()
        repo.stepRoutine(1)
        waitUntil("the lifter told") { LOAD_REFUSED_WEIGHT_ON in messages }
        assertEquals(1, repo.uiStateFlow.value.currentStepIdx)
        assertEquals("Front Squat", repo.uiStateFlow.value.activeExercise?.name)
        // The attachment's and the weight's refusals are two replies: the message comes with the
        // first, the weight is owed once the second is handled.
        waitUntil("the bar and weight owed") {
            repo.pendingAttachmentResendForTest() == "BAR" && repo.owedWeightForTest() == 40.0
        }
        assertEquals("HANDLES", fake.accessory.get())
        assertEquals(30.0, fake.weightLb.get())

        // The daemon takes loads again: after the backoff the bar and the weight go out again, flagged.
        fake.refuse.set(null)
        waitUntil("the bar and weight sent again") {
            fake.accessory.get() == "BAR" && fake.weightLb.get() == 40.0 &&
                repo.pendingAttachmentResendForTest() == null && repo.owedWeightForTest() == null
        }
        assertTrue((fake.loads("set_accessory") + fake.loads("set_weight")).all { it.flagged() }, "${fake.received}")
        assertEquals(1, messages.count { it == LOAD_REFUSED_WEIGHT_ON }, "$messages")

        // The lifter picks the rope (never flagged). A refusal the server relays now can't be this
        // kiosk's last attachment change: nothing is owed and nobody is told.
        repo.setAccessory("ROPE")
        waitUntil("the rope taken") { fake.accessory.get() == "ROPE" }
        assertTrue(!fake.loads("set_accessory").last().flagged(), "${fake.received}")
        messages.clear()
        fake.socket!!.send("""{"type":"error","code":"ENGAGED","command":"set_accessory","message":"Refused: weight is engaged"}""")
        Thread.sleep(300)
        assertNull(repo.pendingAttachmentResendForTest())
        assertEquals(emptyList<String>(), messages.toList())
    }
}
