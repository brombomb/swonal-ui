package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.REQUIRE_DISENGAGED
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.int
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The kiosk's mode pills on the repository ([SwonalRepository.setDynamicMode], [SwonalRepository.setAssist]): what
 * goes to the daemon for each tap, and that a combined mode goes out only to a daemon whose `/health` says it runs one
 * (`composite_modes: true`): otherwise the pill's own mode goes alone, as before combined modes.
 */
class ModePillsRepositoryTest {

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
            { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" }
          ],
          "exercises": [
            { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
          ]
        }
    """.trimIndent()

    private class Harness(
        val repo: SwonalRepository,
        val prefs: SwonalPreferences,
        /** What the daemon answers on /health. */
        val healthJson: AtomicReference<String>,
        /** How many times the daemon has answered /health. */
        private val healthReads: AtomicInteger,
        private val wsCommands: MutableList<JsonObject>,
        private val messages: MutableList<String>
    ) {
        /** The set_weight commands the daemon received: "mode pct%", with " !" when sent with require_disengaged. */
        fun weightSends(): List<String> = synchronized(wsCommands) {
            wsCommands.filter { it["type"]?.jsonPrimitive?.content == "set_weight" }.map {
                val flag = if (it[REQUIRE_DISENGAGED]?.jsonPrimitive?.booleanOrNull == true) " !" else ""
                "${it["profile"]!!.jsonPrimitive.content} ${it["modifier_pct"]!!.jsonPrimitive.int}%$flag"
            }
        }

        fun messages(): List<String> = synchronized(messages) { messages.toList() }

        /** Every command type the daemon received, in order (pings left out). */
        fun commandTypes(): List<String> = synchronized(wsCommands) { wsCommands.mapNotNull { it["type"]?.jsonPrimitive?.content } }

        /** Waits until the daemon has received [count] set_weight commands. */
        suspend fun awaitWeightSends(count: Int) {
            withTimeout(AWAIT_MS) { while (weightSends().size < count) delay(10) }
        }

        /** A daemon frame reports [mode] at [pct]% (weight [on] or off), and the kiosk shows it. */
        fun daemonShows(mode: String, pct: Int, on: Boolean = false) {
            repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = on, targetWeightLb = 50.0, profileMode = mode, modifierPct = pct))
            val shown = repo.telemetryFlow.value
            assertEquals(Triple(mode, pct, on), Triple(shown.profileMode, shown.modifierPct, shown.weightEnabled))
        }

        /** Reads the daemon's /health again, as the diagnostics refresh does: waits until it answered [json] and [done] holds. */
        suspend fun readHealth(json: String, done: (KioskUiState) -> Boolean) {
            healthJson.set(json)
            val reads = healthReads.get()
            repo.refreshDiagnostics()
            withTimeout(AWAIT_MS) { while (healthReads.get() == reads || !done(repo.uiStateFlow.value)) delay(10) }
        }

        /**
         * A [tap] that should send nothing: a plain Standard weight sent right after it is the next one the daemon
         * gets, so any send from the tap would have reached the daemon first (one socket, in order).
         */
        suspend fun assertSendsNothing(tap: () -> Unit) {
            val before = weightSends()
            tap()
            repo.setWeight(50.0, "standard", 0)
            awaitWeightSends(before.size + 1)
            assertEquals(before + "standard 0%", weightSends())
        }
    }

    private fun withRepo(body: suspend Harness.() -> Unit) {
        val tempDir = Files.createTempDirectory("swonal-mode-pills-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefsStore = MemoryPrefs()
        val context = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefsStore
            override fun getApplicationContext(): Context = this
        }
        val daemon = MockWebServer()
        val wsCommands = Collections.synchronizedList(mutableListOf<JsonObject>())
        val healthJson = AtomicReference(OLD_HEALTH)
        val healthReads = AtomicInteger(0)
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
                // Answer the kiosk's keepalive so it doesn't drop the socket as stalled.
                if (obj["type"]?.jsonPrimitive?.content == "ping") {
                    webSocket.send("""{"type":"pong"}""")
                    return
                }
                wsCommands += obj
            }
        }
        daemon.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path == "/ws") return MockResponse().withWebSocketUpgrade(socketListener)
                if (path == "/health") {
                    val body = healthJson.get()
                    healthReads.incrementAndGet()
                    return MockResponse().setResponseCode(200).setBody(body)
                }
                return MockResponse().setResponseCode(200).setBody("{}")
            }
        }
        daemon.start()
        val prefs = SwonalPreferences(context)
        val repo = SwonalRepository(
            prefs = prefs,
            scope = scope,
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:${daemon.port}" },
                scope = scope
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
                repo.localDaemon.start()
                withTimeout(CONNECT_MS) { while (!repo.localDaemon.connected.value || daemonSocket.get() == null) delay(20) }
                Harness(repo, prefs, healthJson, healthReads, wsCommands, messages).body()
            }
        } finally {
            repo.localDaemon.stop()
            runBlocking { withTimeout(AWAIT_MS) { while (openSockets.get() > 0) delay(20) } }
            scope.cancel()
            daemon.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `with a daemon that runs combined modes, the pills send them`() = withRepo {
        readHealth(COMPOSITE_HEALTH) { it.compositeModesSupported }
        daemonShows("chains", 40)

        repo.setDynamicMode("burnout")
        awaitWeightSends(1)
        assertEquals(listOf("chains+burnout 40%"), weightSends())

        // Each tap carries the mode the one before it left on screen.
        repo.setDynamicMode("eccentric")
        repo.setDynamicMode("spotter")
        repo.setDynamicMode("spotter")
        repo.setDynamicMode("standard")
        awaitWeightSends(5)
        assertEquals(
            listOf("chains+burnout 40%", "eccentric+burnout 25%", "eccentric+spotter 25%", "eccentric 25%", "standard 0%"),
            weightSends()
        )
        assertTrue(messages().isEmpty(), "${messages()}")
    }

    @Test
    fun `an assist tapped with the weight on goes out like any mode tap, not held for weight off`() = withRepo {
        readHealth(COMPOSITE_HEALTH) { it.compositeModesSupported }
        daemonShows("smart_flex", 30, on = true)

        repo.setDynamicMode("spotter")
        awaitWeightSends(1)
        assertEquals(listOf("smart_flex+spotter 30%"), weightSends())
    }

    @Test
    fun `an older daemon gets the pill's own mode, as before combined modes`() = withRepo {
        // It said true, then a daemon without the field answers: false again.
        readHealth(COMPOSITE_HEALTH) { it.compositeModesSupported }
        readHealth(OLD_HEALTH) { !it.compositeModesSupported }

        daemonShows("chains", 40)
        repo.setDynamicMode("burnout")
        awaitWeightSends(1)
        daemonShows("spotter", 0)
        repo.setDynamicMode("chains")
        awaitWeightSends(2)
        daemonShows("eccentric", 25)
        repo.setAssist("spotter")
        awaitWeightSends(3)
        daemonShows("smart_flex", 40)
        repo.setDynamicMode("smart_flex")
        awaitWeightSends(4)
        assertEquals(listOf("burnout 0%", "chains 25%", "spotter 0%", "smart_flex 40%"), weightSends())
        assertTrue(messages().isEmpty(), "${messages()}")
    }

    @Test
    fun `a combined mode shown can always go back to a single mode, and its lit weight pill re-sends it`() = withRepo {
        readHealth(OLD_HEALTH) { !it.compositeModesSupported }
        // A routine step's combined mode the daemon runs, though its /health didn't say so.
        daemonShows("chains+burnout", 40)
        repo.setDynamicMode("burnout")
        awaitWeightSends(1)
        daemonShows("smart_flex+spotter", 30)
        repo.setDynamicMode("standard")
        awaitWeightSends(2)
        // Its lit weight pill sends the mode it shows again, as a lit pill's re-tap does on main.
        daemonShows("chains+burnout", 40)
        repo.setDynamicMode("chains")
        awaitWeightSends(3)
        // Another combined mode from it isn't confirmed: the pill's own mode.
        daemonShows("chains+burnout", 40)
        repo.setDynamicMode("eccentric")
        awaitWeightSends(4)
        daemonShows("chains+burnout", 40)
        repo.setDynamicMode("spotter")
        awaitWeightSends(5)
        // Enable Spotter too: plain Spotter, and nothing when the shown mode has Spotter on already.
        daemonShows("chains+burnout", 40)
        repo.setAssist("spotter")
        awaitWeightSends(6)
        assertEquals(
            listOf("chains 40%", "spotter 0%", "chains+burnout 40%", "eccentric 25%", "spotter 0%", "spotter 0%"),
            weightSends()
        )
        daemonShows("chains+spotter", 40)
        assertSendsNothing { repo.setAssist("spotter") }
        assertTrue(messages().isEmpty(), "${messages()}")
    }

    @Test
    fun `a pick that couldn't combine reads the daemon's health again, so a later one can`() = withRepo {
        // No /health read yet, as when the read at connect failed (a daemon busy just after a restart); it answers now.
        assertFalse(repo.uiStateFlow.value.compositeModesSupported)
        healthJson.set(COMPOSITE_HEALTH)
        daemonShows("chains", 40)

        repo.setDynamicMode("burnout")
        awaitWeightSends(1)
        assertEquals(listOf("burnout 0%"), weightSends())
        withTimeout(AWAIT_MS) { while (!repo.uiStateFlow.value.compositeModesSupported) delay(10) }

        daemonShows("chains", 40)
        repo.setDynamicMode("burnout")
        awaitWeightSends(2)
        assertEquals("chains+burnout 40%", weightSends().last())
    }

    @Test
    fun `a daemon that says false, or whose health can't be read, is taken as one without combined modes`() = withRepo {
        readHealth(COMPOSITE_HEALTH) { it.compositeModesSupported }
        readHealth("""{"composite_modes":false}""") { !it.compositeModesSupported }

        readHealth(COMPOSITE_HEALTH) { it.compositeModesSupported }
        readHealth("not json") { !it.compositeModesSupported }

        daemonShows("eccentric", 25)
        repo.setDynamicMode("spotter")
        awaitWeightSends(1)
        assertEquals(listOf("spotter 0%"), weightSends())
    }

    @Test
    fun `Spotter or Burnout in an experimental mode goes alone, and an experimental pick drops the assist`() = withRepo {
        readHealth(COMPOSITE_HEALTH) { it.compositeModesSupported }
        prefs.experimentalModesEnabled = true
        daemonShows("perturbation", 25)
        repo.setDynamicMode("burnout")
        awaitWeightSends(1)
        daemonShows("perturbation", 25)
        repo.setAssist("spotter")
        awaitWeightSends(2)

        daemonShows("chains+burnout", 40)
        repo.setDynamicMode("perturbation")
        awaitWeightSends(3)
        assertEquals(listOf("burnout 0%", "spotter 0%", "perturbation 25%"), weightSends())
        assertTrue(messages().isEmpty(), "${messages()}")
    }

    @Test
    fun `Enable Spotter turns Spotter on with the weight mode, and never off`() = withRepo {
        readHealth(COMPOSITE_HEALTH) { it.compositeModesSupported }
        daemonShows("chains+burnout", 60)

        repo.setAssist("spotter")
        awaitWeightSends(1)
        assertEquals(listOf("chains+spotter 60%"), weightSends())

        daemonShows("chains+spotter", 60)
        assertSendsNothing { repo.setAssist("spotter") }
        daemonShows("spotter", 0)
        assertSendsNothing { repo.setAssist("spotter") }
        assertTrue(messages().isEmpty(), "${messages()}")
    }

    @Test
    fun `while the kiosk is locked no pill or Enable Spotter sends anything`() = withRepo {
        readHealth(COMPOSITE_HEALTH) { it.compositeModesSupported }
        daemonShows("chains", 40)
        repo.localEngine.configureAuth(enabled = true, passcode = "2468", trustLocalhost = false)
        repo.bootstrapAndConnect()
        assertTrue(repo.uiStateFlow.value.authRequired, "the kiosk didn't lock")

        repo.setDynamicMode("burnout")
        repo.setDynamicMode("eccentric")
        repo.setAssist("spotter")
        // WEIGHT OFF is allowed while locked: the next motor command the daemon gets, so any send from the taps came first.
        repo.disableWeight()
        withTimeout(AWAIT_MS) { while ("disable_weight" !in commandTypes()) delay(10) }

        assertTrue(weightSends().isEmpty(), "${weightSends()}")
        assertEquals("chains", repo.telemetryFlow.value.profileMode)
    }

    private companion object {
        const val COMPOSITE_HEALTH = """{"composite_modes":true}"""

        /** A daemon from before combined modes: no composite_modes. */
        const val OLD_HEALTH = "{}"

        const val AWAIT_MS = 5_000L

        /** Generous: a loaded CI runner has taken over 5 s to open a mock daemon's socket. */
        const val CONNECT_MS = 15_000L
    }
}
