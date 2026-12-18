package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.PlaintextTestCipher
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/**
 * [SwonalRepository.themeStyleMayChange], the signal that lets a theme pack's font and corners
 * (which can resize the load dial) apply: only on fresh frames reading the weight off, never while
 * a Weight On tap is unresolved, and never on a link that reconnected but hasn't sent a frame.
 * The mock daemon (as in RepCountPromptWeightOnTest) streams weight-off frames while [streamOff].
 * The tests stop that stream with [stopOffFrames], so no off-frame is still being sent after it.
 */
class ThemeStyleMayChangeTest {

    init {
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sockets = CopyOnWriteArrayList<NanoWSD.WebSocket>()
    private val received = CopyOnWriteArrayList<String>()
    private lateinit var mockDaemon: NanoWSD
    private lateinit var localDaemon: LocalDaemonFailSafeClient
    private lateinit var repo: SwonalRepository

    @Volatile private var streamOff = true

    /** Held by the sender around its check-and-send, and by [stopOffFrames]. */
    private val sendLock = Any()

    /** Stops the weight-off stream. Once it returns, no off-frame is in flight (TCP keeps the order). */
    private fun stopOffFrames() = synchronized(sendLock) { streamOff = false }

    @BeforeEach
    fun setUp() {
        mockDaemon = object : NanoWSD("127.0.0.1", 0) {
            override fun serveHttp(session: IHTTPSession): Response =
                newFixedLengthResponse(Response.Status.OK, "application/json", """{"ok":true}""")

            override fun openWebSocket(handshake: IHTTPSession): WebSocket = object : WebSocket(handshake) {
                override fun onOpen() {
                    sockets += this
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
                synchronized(sendLock) {
                    if (streamOff) sockets.forEach { runCatching { it.send(telemetry(weightEnabled = false)) } }
                }
                delay(100L)
            }
        }
        localDaemon = LocalDaemonFailSafeClient(
            daemonBaseUrlProvider = { "http://127.0.0.1:${mockDaemon.listeningPort}" },
            scope = scope,
            uiAliveCheck = { true }
        )
        val prefs = SwonalPreferences(testContext(Files.createTempDirectory("swonal-theme-style-gate-test-").toFile()))
        prefs.localDaemonUrl = "http://127.0.0.1:${mockDaemon.listeningPort}"
        repo = SwonalRepository(
            prefs = prefs,
            scope = scope,
            localDaemonOverride = localDaemon,
            localDbPath = ":memory:",
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )
        runBlocking {
            repo.localEngine.initialize(SEED, includeDemoUsersAndRoutines = false)
            repo.refreshAppState()
        }
    }

    @AfterEach
    fun tearDown() {
        localDaemon.stop()
        scope.cancel()
        mockDaemon.stop()
    }

    @Test
    fun `before any frame it holds, and fresh frames reading off let a style change`() {
        assertFalse(repo.themeStyleMayChange(), "no telemetry yet")
        stopOffFrames()
        repo.start()
        awaitTrue("local daemon socket open") { localDaemon.connected.value && sockets.isNotEmpty() }
        assertFalse(repo.themeStyleMayChange(), "a link with no frame yet")
        streamOff = true
        awaitTrue("fresh weight-off frames let the style change") { repo.themeStyleMayChange() }
        // A frame reading the weight on holds it.
        stopOffFrames()
        sockets.forEach { it.send(telemetry(weightEnabled = true)) }
        awaitTrue("the weight reads on") { repo.isWeightCurrentlyEngaged() }
        assertFalse(repo.themeStyleMayChange())
    }

    @Test
    fun `a Weight On tap no frame has resolved holds the style even while frames still read off`() {
        repo.start()
        awaitTrue("fresh weight-off frames") { repo.themeStyleMayChange() }
        repo.toggleWeight()
        awaitTrue("enable_weight sent to the daemon") { received.any { "enable_weight" in it } }
        // Frames keep reading off (the motor hasn't acted yet): inside the settle window it must hold.
        assertFalse(repo.isWeightCurrentlyEngaged())
        assertFalse(repo.themeStyleMayChange(), "a style may change while resistance may be coming on")
        // Past the settle window, frames newer than the tap still read off: the tap is resolved.
        awaitTrue("the tap resolved by later off frames") { repo.themeStyleMayChange() }
    }

    @Test
    fun `a local link that reconnected holds the style until its first frame`() {
        repo.start()
        awaitTrue("fresh weight-off frames") { repo.themeStyleMayChange() }
        stopOffFrames()
        val before = sockets.toList()
        localDaemon.reconnectNow()
        awaitTrue("a new socket, open, with no frame yet") {
            localDaemon.connected.value && sockets.any { it !in before } && localDaemon.isConnectionAwaitingFirstFrame()
        }
        assertFalse(repo.themeStyleMayChange(), "a reconnected link without a frame vouched for the weight off")
        streamOff = true
        awaitTrue("its first frames let the style change") { repo.themeStyleMayChange() }
        assertEquals(false, repo.isWeightCurrentlyEngaged())
    }

    private fun telemetry(weightEnabled: Boolean): String =
        """{"type":"telemetry","weight_enabled":$weightEnabled,"rep_count":0}"""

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
