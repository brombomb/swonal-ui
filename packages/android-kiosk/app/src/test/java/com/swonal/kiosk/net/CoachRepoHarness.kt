package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.SwonalJson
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
import kotlinx.coroutines.withTimeoutOrNull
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
import org.junit.jupiter.api.Assertions.assertTrue
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * A [SwonalRepository] on an in-memory database, connected to a fake local daemon, for the coach
 * tests ([CoachWeightOffTest], [CoachSuggestionTest]): records what reaches the daemon and what the
 * kiosk shows the lifter.
 */
internal class CoachRepoHarness(
    val repo: SwonalRepository,
    /** Every command the (fake) daemon received over its WebSocket, in order, pings left out. */
    private val wsCommands: MutableList<String>,
    /** Every HTTP path the daemon was asked for, in order. */
    private val daemonPaths: MutableList<String>,
    /** Every message the kiosk showed the lifter. */
    private val messages: MutableList<String>,
    /** The daemon's side of each open socket. */
    private val daemonSockets: MutableList<WebSocket>,
    /** What the daemon answers on /health (its weight range): `{}` until a test sets it. */
    val healthJson: AtomicReference<String>
) {
    /** The type of every command the daemon received, in order. */
    fun commandTypes(): List<String> = commands().map {
        SwonalJson.parseToJsonElement(it).jsonObject["type"]?.jsonPrimitive?.content.orEmpty()
    }

    /** Every command the daemon received, as sent, in order. */
    fun commands(): List<String> = synchronized(wsCommands) { wsCommands.toList() }

    fun messages(): List<String> = synchronized(messages) { messages.toList() }

    /**
     * Gives anything already on its way time to land before a check that nothing happened: a
     * disengage's HTTP fallback runs on another thread, and a coach answer comes back later.
     */
    suspend fun settle() = delay(SETTLE_MS)

    /** Waits until the kiosk has shown [count] weight-off messages. */
    suspend fun awaitWeightOffMessages(count: Int) {
        withTimeoutOrNull(AWAIT_MS) {
            while (messages().count { it == SwonalRepository.COACH_WEIGHT_OFF_REPLY } < count) delay(10)
        }
        assertEquals(count, messages().count { it == SwonalRepository.COACH_WEIGHT_OFF_REPLY }, "${messages()}")
    }

    /** The motor commands the daemon received: weight on/off, toggles and loads. */
    fun motorCommands(): List<String> = commandTypes().filter { it in MOTOR_COMMANDS }

    /** How many emergency disengages reached the daemon's HTTP fallback. */
    fun disableRequests(): Int = synchronized(daemonPaths) { daemonPaths.count { it == "/api/motor/disable" } }

    fun clear() {
        synchronized(wsCommands) { wsCommands.clear() }
        synchronized(daemonPaths) { daemonPaths.clear() }
        synchronized(messages) { messages.clear() }
    }

    /** Waits for the dial's WEIGHT OFF disengage: `disable_weight` on the socket and the HTTP fallback. */
    suspend fun awaitDisengage() {
        withTimeoutOrNull(AWAIT_MS) {
            while ("disable_weight" !in commandTypes() || disableRequests() == 0) delay(10)
        }
        assertTrue("disable_weight" in commandTypes(), "no disable_weight reached the daemon: ${commandTypes()}")
        assertTrue(disableRequests() > 0, "the emergency HTTP disengage never reached the daemon")
    }

    /** Waits until the coach has answered a prompt, and returns its reply. */
    suspend fun awaitCoachReply(): String {
        withTimeout(AWAIT_MS) {
            while (repo.uiStateFlow.value.let { it.coachLoading || it.coachReply == null }) delay(10)
        }
        return repo.uiStateFlow.value.coachReply!!
    }

    /** Waits until the daemon has received a command of [type], and returns the first one. */
    suspend fun awaitCommand(type: String): String {
        withTimeoutOrNull(AWAIT_MS) { while (type !in commandTypes()) delay(10) }
        val index = commandTypes().indexOf(type)
        assertTrue(index >= 0, "no $type reached the daemon: ${commandTypes()}")
        return commands()[index]
    }

    /** Waits until the kiosk has shown [message]. */
    suspend fun awaitMessage(message: String) {
        withTimeoutOrNull(AWAIT_MS) { while (message !in messages()) delay(10) }
        assertTrue(message in messages(), "never shown: $message; shown: ${messages()}")
    }

    /** Has the daemon report the weight on, and waits until the kiosk reads it as on. */
    suspend fun reportWeightOn() {
        synchronized(daemonSockets) {
            daemonSockets.forEach { it.send("""{"type":"telemetry","weight_enabled":true,"target_weight_lb":45.0}""") }
        }
        withTimeoutOrNull(AWAIT_MS) { while (!repo.isWeightCurrentlyEngaged()) delay(10) }
        assertTrue(repo.isWeightCurrentlyEngaged(), "the kiosk never read the weight on")
    }

    /** The daemon refused a handle press while the kiosk holds them ([LocalDaemonFailSafeClient.setButtonEngageHold]). */
    fun sendHeldPress() {
        val payload = """{"type":"safety_event","reason":"STEP_LOAD_PENDING","source":"button","message":"held"}"""
        synchronized(daemonSockets) { daemonSockets.forEach { it.send(payload) } }
    }

    /** Sends a weight-off telemetry frame from the mock local daemon socket. */
    fun sendLocalFrame(lb: Double, mode: String = "standard", pct: Int = 0) {
        val payload = """{"type":"telemetry","weight_enabled":false,"target_weight_lb":$lb,"profile_mode":"$mode","modifier_pct":$pct}"""
        synchronized(daemonSockets) { daemonSockets.forEach { it.send(payload) } }
    }

    /** Has the daemon report its motor board link down, with the weight off, and waits until the kiosk reads it. */
    /** The daemon reports its motor board link back (weight off), and the kiosk read it. */
    suspend fun reportBoardLinkBack(targetLb: Double = 45.0) {
        synchronized(daemonSockets) {
            daemonSockets.forEach {
                it.send("""{"type":"telemetry","weight_enabled":false,"link_lost":false,"target_weight_lb":$targetLb}""")
            }
        }
        withTimeoutOrNull(AWAIT_MS) { while (repo.latestTelemetryFrame().linkLost) delay(10) }
    }

    suspend fun reportBoardLinkLost() {
        synchronized(daemonSockets) {
            daemonSockets.forEach {
                it.send("""{"type":"telemetry","weight_enabled":false,"link_lost":true,"target_weight_lb":45.0}""")
            }
        }
        val readsLost = { repo.latestTelemetryFrame().linkLost || repo.localDaemon.lastLocalTelemetry.value?.linkLost == true }
        withTimeoutOrNull(AWAIT_MS) { while (!readsLost()) delay(10) }
        assertTrue(readsLost(), "the kiosk never read the board link down")
    }

    /** Locks the kiosk: passcode on, localhost not trusted. */
    suspend fun lock() {
        repo.localEngine.configureAuth(enabled = true, passcode = "2468", trustLocalhost = false)
        repo.bootstrapAndConnect()
        assertTrue(repo.uiStateFlow.value.authRequired, "the kiosk didn't lock")
    }

    companion object {
        const val AWAIT_MS = 5_000L
        const val SETTLE_MS = 500L
        val MOTOR_COMMANDS = setOf("disable_weight", "enable_weight", "toggle_weight", "set_weight", "emergency_stop")

        /** Two lifters: Alex, active at first, who lifts in [unit], and Blake. */
        fun seedJson(unit: String = "LB") = """
            {
              "users": [
                { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "$unit" },
                { "id": "u-blake", "name": "Blake", "avatarColor": "#10B981", "weightUnit": "LB" }
              ],
              "exercises": [
                { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
              ]
            }
        """.trimIndent()
    }
}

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
 * Runs [body] against a fresh [CoachRepoHarness] whose lifter, Alex, is active and lifts in [unit].
 * Nothing sent while connecting counts.
 */
/**
 * @param legacyWeightRange the 5-200 lb motor range these tests were written for ([useLegacyWeightRangeForTest]);
 *   false: the real per-model rule (a Tonal 1's 100 lb until the fake daemon's /health says otherwise).
 * @param startsLow the new look's rules ([SwonalPreferences.startsLow]); false: the classic screen's.
 */
internal fun withCoachRepo(
    unit: String = "LB",
    seed: String = CoachRepoHarness.seedJson(unit),
    legacyWeightRange: Boolean = true,
    startsLow: Boolean = false,
    body: suspend CoachRepoHarness.() -> Unit
) {
    val seedJson = seed
    val tempDir = Files.createTempDirectory("swonal-coach-test-").toFile()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val prefsStore = MemoryPrefs()
    val context = object : android.content.ContextWrapper(null) {
        override fun getFilesDir(): File = tempDir
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefsStore
        override fun getApplicationContext(): Context = this
    }
    val daemon = MockWebServer()
    val paths = mutableListOf<String>()
    val wsCommands = mutableListOf<String>()
    val daemonSockets = mutableListOf<WebSocket>()
    val openSockets = AtomicInteger(0)
    val healthJson = AtomicReference("{}")
    val socketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            openSockets.incrementAndGet()
            synchronized(daemonSockets) { daemonSockets += webSocket }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            openSockets.decrementAndGet()
            synchronized(daemonSockets) { daemonSockets -= webSocket }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            openSockets.decrementAndGet()
            synchronized(daemonSockets) { daemonSockets -= webSocket }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val type = SwonalJson.parseToJsonElement(text).jsonObject["type"]?.jsonPrimitive?.content ?: return
            // Answer the kiosk's keepalive so it doesn't drop the socket as stalled.
            if (type == "ping") {
                webSocket.send("""{"type":"pong"}""")
                return
            }
            synchronized(wsCommands) { wsCommands += text }
        }
    }
    daemon.dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty()
            if (path == "/ws") return MockResponse().withWebSocketUpgrade(socketListener)
            synchronized(paths) { paths += path }
            return MockResponse().setResponseCode(200).setBody(if (path == "/health") healthJson.get() else "{}")
        }
    }
    daemon.start()
    val repo = SwonalRepository(
        prefs = SwonalPreferences(context).also { it.newLook = startsLow },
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
    if (legacyWeightRange) repo.useLegacyWeightRangeForTest()
    val messages = Collections.synchronizedList(mutableListOf<String>())
    scope.launch(start = CoroutineStart.UNDISPATCHED) {
        repo.effectsFlow.collect { if (it is KioskEffect.ShowMessage) messages += it.message }
    }
    try {
        runBlocking {
            repo.localEngine.initialize(seedJson, includeDemoUsersAndRoutines = false)
            repo.refreshAppState()
            repo.localDaemon.start()
            withTimeout(15_000) { while (!repo.localDaemon.connected.value) delay(20) }
            val harness = CoachRepoHarness(repo, wsCommands, paths, messages, daemonSockets, healthJson)
            harness.clear()
            harness.body()
        }
    } finally {
        // Close the daemon socket first, or the mock server can't shut down.
        repo.localDaemon.stop()
        runBlocking { withTimeout(5_000) { while (openSockets.get() > 0) delay(20) } }
        scope.cancel()
        daemon.shutdown()
        tempDir.deleteRecursively()
    }
}
