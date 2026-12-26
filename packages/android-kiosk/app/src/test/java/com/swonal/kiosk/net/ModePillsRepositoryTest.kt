package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.REQUIRE_DISENGAGED
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.Units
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The kiosk's mode pills on the repository ([SwonalRepository.setDynamicMode], [SwonalRepository.setAssist]): what
 * goes to the daemon for each tap, and that a combined mode goes out only to a daemon whose `/health` says it runs one
 * (`composite_modes: true`) or one is shown: otherwise every pick gives its own mode alone, exactly as before combined modes.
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
        private val messages: MutableList<String>,
        /** The daemon's side of the kiosk's socket, once it opened. */
        val daemonSocket: AtomicReference<WebSocket?>,
        /** While true the daemon refuses the kiosk's socket (503), so it stays disconnected. */
        val socketRefused: AtomicBoolean
    ) {
        /** How many times the daemon has answered /health. */
        fun healthReads(): Int = healthReads.get()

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

    /** [startRepo]: the repository's own [SwonalRepository.start] (its connection watcher too), not just its daemon link. */
    private fun withRepo(startRepo: Boolean = false, health: String = OLD_HEALTH, body: suspend Harness.() -> Unit) {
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
        val healthJson = AtomicReference(health)
        val healthReads = AtomicInteger(0)
        val daemonSocket = AtomicReference<WebSocket?>(null)
        val openSockets = AtomicInteger(0)
        val socketRefused = AtomicBoolean(false)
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
                if (path == "/ws") {
                    return if (socketRefused.get()) MockResponse().setResponseCode(503) else MockResponse().withWebSocketUpgrade(socketListener)
                }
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
                if (startRepo) repo.start() else repo.localDaemon.start()
                withTimeout(CONNECT_MS) { while (!repo.localDaemon.connected.value || daemonSocket.get() == null) delay(20) }
                Harness(repo, prefs, healthJson, healthReads, wsCommands, messages, daemonSocket, socketRefused).body()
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
    fun `the machine model follows each health read, gone when a daemon reports none`() = withRepo {
        readHealth("""{"machine_model":"tonal2","model_max_per_cable_lb":125}""") { it.machineModel == "tonal2" }
        readHealth("""{"machine_model":"tonal1","model_max_per_cable_lb":100}""") { it.machineModel == "tonal1" }
        readHealth(OLD_HEALTH) { it.machineModel == null }
    }

    @Test
    fun `an assist on or off keeps the weight mode's shown modifier, 0 included`() = withRepo {
        readHealth(COMPOSITE_HEALTH) { it.compositeModesSupported }
        // A Chains step saved at 0%: Spotter on, then off, never takes Chains' 25% default.
        daemonShows("chains", 0)
        repo.setDynamicMode("spotter")
        awaitWeightSends(1)
        daemonShows("chains+spotter", 0)
        repo.setDynamicMode("spotter")
        awaitWeightSends(2)
        daemonShows("chains", 0)
        repo.setAssist("spotter")
        awaitWeightSends(3)
        // The lit weight pill again: main's rule (0% shown takes the default).
        daemonShows("chains+spotter", 0)
        repo.setDynamicMode("chains")
        awaitWeightSends(4)
        assertEquals(listOf("chains+spotter 0%", "chains 0%", "chains+spotter 0%", "chains+spotter 25%"), weightSends())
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
    fun `without combined modes every pick gives what main's six buttons give`() = withRepo {
        // It said true, then a daemon without the field answers: false again.
        readHealth(COMPOSITE_HEALTH) { it.compositeModesSupported }
        readHealth(OLD_HEALTH) { !it.compositeModesSupported }

        // Main's rule, written out on its own: the picked mode alone, at the shown % if it is that mode again
        // (clamped), else its default.
        fun mainPct(shown: String, shownPct: Int, picked: String): Int =
            if (shown == picked && shownPct > 0) Units.clampModifierPctForMode(picked, shownPct) else Units.dynamicModeDefaultPct(picked)

        // Every single mode shown (a combined one shown combines: the next test).
        val shownStates = listOf(
            "standard" to 0, "eccentric" to 30, "chains" to 60, "smart_flex" to 40, "spotter" to 0, "burnout" to 0
        )
        val pills = listOf("standard", "eccentric", "chains", "smart_flex", "spotter", "burnout")
        var sends = 0
        shownStates.forEach { (shown, pct) ->
            pills.forEach { pill ->
                daemonShows(shown, pct)
                repo.setDynamicMode(pill)
                awaitWeightSends(++sends)
                assertEquals("$pill ${mainPct(shown, pct, pill)}%", weightSends().last(), "$shown $pct% + $pill")
            }
            // Enable Spotter: plain Spotter, as main's Spotter button; nothing when that is shown already.
            daemonShows(shown, pct)
            if (shown == "spotter") {
                assertSendsNothing { repo.setAssist("spotter") }
            } else {
                repo.setAssist("spotter")
                awaitWeightSends(sends + 1)
                assertEquals("spotter 0%", weightSends().last(), "$shown $pct% + Enable Spotter")
            }
            sends++
        }
        assertTrue(messages().isEmpty(), "${messages()}")
    }

    @Test
    fun `a combined mode shown combines the picks though the daemon's health didn't say so`() = withRepo {
        // A routine step's combined mode the daemon took, after a /health read that didn't say composite_modes.
        readHealth(OLD_HEALTH) { !it.compositeModesSupported }
        val pills = listOf("standard", "eccentric", "chains", "smart_flex", "spotter", "burnout")
        val expected = mapOf(
            ("chains+burnout" to 40) to listOf(
                "burnout 0%", "eccentric+burnout 25%", "chains+burnout 40%", "smart_flex+burnout 25%",
                "chains+spotter 40%", "chains 40%"
            ),
            ("smart_flex+spotter" to 30) to listOf(
                "spotter 0%", "eccentric+spotter 25%", "chains+spotter 25%", "smart_flex+spotter 30%",
                "smart_flex 30%", "smart_flex+burnout 30%"
            )
        )
        var sends = 0
        expected.forEach { (state, sent) ->
            val (shown, pct) = state
            pills.zip(sent).forEach { (pill, want) ->
                daemonShows(shown, pct)
                repo.setDynamicMode(pill)
                awaitWeightSends(++sends)
                assertEquals(want, weightSends().last(), "$shown $pct% + $pill")
            }
        }
        // Enable Spotter: swaps Burnout for Spotter, keeping the weight mode; nothing when Spotter is on already.
        daemonShows("chains+burnout", 40)
        repo.setAssist("spotter")
        awaitWeightSends(++sends)
        assertEquals("chains+spotter 40%", weightSends().last())
        daemonShows("smart_flex+spotter", 30)
        assertSendsNothing { repo.setAssist("spotter") }
        assertFalse(repo.uiStateFlow.value.compositeModesSupported)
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
    fun `only a pick that would have combined reads the daemon's health again`() = withRepo {
        val before = healthReads()
        // Without combined modes none of these would have combined: Standard from Spotter, the lit Spotter, Burnout
        // from Standard. Each one's send has reached the daemon before the next tap.
        listOf(Triple("spotter", 0, "standard"), Triple("spotter", 0, "spotter"), Triple("standard", 0, "burnout"))
            .forEachIndexed { i, (shown, pct, pill) ->
                daemonShows(shown, pct)
                repo.setDynamicMode(pill)
                awaitWeightSends(i + 1)
            }
        // Burnout from Chains would have been chains+burnout: that one reads /health, once.
        daemonShows("chains", 60)
        repo.setDynamicMode("burnout")
        awaitWeightSends(4)
        withTimeout(AWAIT_MS) { while (healthReads() == before) delay(10) }
        assertEquals(before + 1, healthReads())
        assertEquals(listOf("standard 0%", "spotter 0%", "burnout 0%", "burnout 0%"), weightSends())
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
    fun `a local daemon disconnect clears combined modes, and a reconnect whose health can't be read leaves them off`() =
        withRepo(startRepo = true, health = COMPOSITE_HEALTH) {
            // The read at connect said true, and start()'s bootstrap has read and applied its own (it would set true
            // again if it answered after the disconnect: a known limit, the flag isn't tied to its socket).
            withTimeout(AWAIT_MS) {
                while (!repo.uiStateFlow.value.compositeModesSupported || healthReads() < 2 || repo.uiStateFlow.value.authChecking) delay(10)
            }

            // The daemon goes away and stays away: off while it is gone.
            socketRefused.set(true)
            daemonSocket.getAndSet(null)!!.close(1001, "daemon restarting")
            withTimeout(AWAIT_MS) { while (repo.localDaemon.connected.value) delay(10) }
            withTimeout(AWAIT_MS) { while (repo.uiStateFlow.value.compositeModesSupported) delay(10) }

            // It comes back, but its /health can't be read: still off once that read answered.
            healthJson.set("not json")
            val reads = healthReads()
            socketRefused.set(false)
            withTimeout(CONNECT_MS) { while (!repo.localDaemon.connected.value || daemonSocket.get() == null) delay(20) }
            withTimeout(AWAIT_MS) { while (healthReads() == reads) delay(10) }
            assertFalse(repo.uiStateFlow.value.compositeModesSupported)
            daemonShows("chains", 40)
            repo.setDynamicMode("burnout")
            awaitWeightSends(1)
            assertEquals(listOf("burnout 0%"), weightSends())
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
        // A weight pill from an experimental mode: that weight mode alone, as on main.
        daemonShows("perturbation", 25)
        repo.setDynamicMode("standard")
        awaitWeightSends(4)
        assertEquals(listOf("burnout 0%", "spotter 0%", "perturbation 25%", "standard 0%"), weightSends())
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
    fun `Enable Spotter again after a pick no link carried sends it, and once carried sends nothing`() = withRepo {
        readHealth(COMPOSITE_HEALTH) { it.compositeModesSupported }
        // The daemon goes away: Enable Spotter shows chains+spotter, but no link carries it.
        socketRefused.set(true)
        daemonSocket.getAndSet(null)!!.close(1001, "daemon restarting")
        withTimeout(AWAIT_MS) { while (repo.localDaemon.connected.value) delay(10) }
        // Gone long enough that no motor is expected: a pick no link carries is shown (one expected puts it back).
        repo.motorLinkGraceMs = 0L
        daemonShows("chains", 40)
        repo.setAssist("spotter")
        assertEquals("chains+spotter", repo.telemetryFlow.value.profileMode)

        // Back before any frame replaced it: the repeat tap sends it, not "on already".
        socketRefused.set(false)
        withTimeout(CONNECT_MS) { while (!repo.localDaemon.connected.value || daemonSocket.get() == null) delay(20) }
        assertTrue(weightSends().isEmpty(), "${weightSends()}")
        repo.setAssist("spotter")
        awaitWeightSends(1)
        assertEquals(listOf("chains+spotter 40%"), weightSends())

        // Carried (no frame yet): on already, so nothing.
        assertSendsNothing { repo.setAssist("spotter") }
    }

    @Test
    fun `a frame after a pick no link carried shows the daemon's mode, and Enable Spotter goes by it`() = withRepo {
        readHealth(COMPOSITE_HEALTH) { it.compositeModesSupported }
        socketRefused.set(true)
        daemonSocket.getAndSet(null)!!.close(1001, "daemon restarting")
        withTimeout(AWAIT_MS) { while (repo.localDaemon.connected.value) delay(10) }
        // Gone long enough that no motor is expected: a pick no link carries is shown (one expected puts it back).
        repo.motorLinkGraceMs = 0L
        daemonShows("chains", 40)
        repo.setAssist("spotter")
        assertEquals("chains+spotter", repo.telemetryFlow.value.profileMode)

        // Back, and a frame says the daemon runs chains+spotter (another client set it): on already, so nothing.
        socketRefused.set(false)
        withTimeout(CONNECT_MS) { while (!repo.localDaemon.connected.value || daemonSocket.get() == null) delay(20) }
        daemonShows("chains+spotter", 40)
        assertSendsNothing { repo.setAssist("spotter") }
    }

    @Test
    fun `a frame arriving during a pick is serialized with modeShownUnsent`() = withRepo {
        readHealth(COMPOSITE_HEALTH) { it.compositeModesSupported }
        socketRefused.set(true)
        daemonSocket.getAndSet(null)!!.close(1001, "daemon restarting")
        withTimeout(AWAIT_MS) { while (repo.localDaemon.connected.value) delay(10) }
        // Gone long enough that no motor is expected: a pick no link carries is shown (one expected puts it back).
        repo.motorLinkGraceMs = 0L
        daemonShows("chains", 40)

        val frameStarted = java.util.concurrent.CountDownLatch(1)
        val frameFinished = AtomicBoolean(false)
        val frameThreadRef = AtomicReference<Thread?>(null)
        repo.beforeSetWeightForTest = {
            repo.beforeSetWeightForTest = null
            val t = Thread {
                frameStarted.countDown()
                repo.handleLocalTelemetryFrame(
                    TelemetryFrame(weightEnabled = false, targetWeightLb = 50.0, profileMode = "chains", modifierPct = 40)
                )
                frameFinished.set(true)
            }
            frameThreadRef.set(t)
            t.start()
            frameStarted.await()
            // Because changeMode holds telemetryLock, the frame cannot overtake it and clear modeShownUnsent mid-pick.
            Thread.sleep(50)
            assertFalse(frameFinished.get())
        }

        repo.setAssist("spotter")
        frameThreadRef.get()!!.join(AWAIT_MS)
        assertTrue(frameFinished.get())
        // The frame ran after changeMode finished, so the daemon's real mode is shown.
        assertEquals("chains", repo.telemetryFlow.value.profileMode)

        socketRefused.set(false)
        withTimeout(CONNECT_MS) { while (!repo.localDaemon.connected.value || daemonSocket.get() == null) delay(20) }
        repo.setAssist("spotter")
        awaitWeightSends(1)
        assertEquals(listOf("chains+spotter 40%"), weightSends())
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
