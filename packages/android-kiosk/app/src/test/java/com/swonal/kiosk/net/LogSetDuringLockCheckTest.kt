package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.util.PlaintextTestCipher
import fi.iki.elonen.NanoWSD
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/**
 * "Complete & Log Set" and the "No reps counted" prompt's confirm while the kiosk is still checking
 * its lock ([KioskUiState.authChecking]: the startup check, run again after a sync settings change).
 * The kiosk is in use then, so neither tap is dropped.
 *
 * [lockCheckGate] pauses [SwonalRepository.bootstrapAndConnect] via
 * [SwonalRepository.beforeLockCheckDoneForTest] while [KioskUiState.authChecking] is true, keeping the
 * startup lock check deterministic without relying on socket read timeouts.
 */
class LogSetDuringLockCheckTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val effects = CopyOnWriteArrayList<KioskEffect>()
    private val loggedReps = CopyOnWriteArrayList<Int>()
    private val lockCheckGate = CompletableDeferred<Unit>()
    private lateinit var tempDir: File
    private lateinit var mockDaemon: NanoWSD
    private lateinit var localDaemon: LocalDaemonFailSafeClient
    private lateinit var repo: SwonalRepository

    @BeforeEach
    fun setUp() {
        mockDaemon = object : NanoWSD("127.0.0.1", 0) {
            override fun serveHttp(session: IHTTPSession): Response =
                newFixedLengthResponse(Response.Status.OK, "application/json", """{"ok":true}""")

            // Live weight-off telemetry: the "No reps counted" prompt opens only once live telemetry
            // shows the weight off. The keepalive ping is answered with it, so the socket stays up.
            override fun openWebSocket(handshake: IHTTPSession): WebSocket = object : WebSocket(handshake) {
                // Like a real daemon, also stream it while the socket is open: with a motor link up
                // the prompt opens, and its count is logged, only on a fresh frame reading the weight off.
                override fun onOpen() {
                    send(WEIGHT_OFF_FRAME)
                    scope.launch {
                        while (isOpen) {
                            delay(100L)
                            runCatching { send(WEIGHT_OFF_FRAME) }
                        }
                    }
                }
                override fun onClose(code: WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) = Unit
                override fun onMessage(message: WebSocketFrame?) {
                    if (message?.textPayload?.contains("\"ping\"") == true) send(WEIGHT_OFF_FRAME)
                }
                override fun onPong(pong: WebSocketFrame?) = Unit
                override fun onException(exception: IOException?) = Unit
            }
        }
        mockDaemon.start(0, false)
        val daemonUrl = "http://127.0.0.1:${mockDaemon.listeningPort}"
        localDaemon = LocalDaemonFailSafeClient(
            daemonBaseUrlProvider = { daemonUrl },
            scope = scope,
            uiAliveCheck = { true }
        )
        tempDir = Files.createTempDirectory("swonal-lock-check-test-").toFile()
        val prefs = SwonalPreferences(testContext(tempDir))
        prefs.localDaemonUrl = daemonUrl
        repo = SwonalRepository(
            prefs = prefs,
            scope = scope,
            localDaemonOverride = localDaemon,
            localDbPath = ":memory:",
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )
        repo.beforeLockCheckDoneForTest = { lockCheckGate.await() }
        runBlocking {
            repo.localEngine.initialize(SEED, includeDemoUsersAndRoutines = false)
            repo.refreshAppState()
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { repo.effectsFlow.collect { effects += it } }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            repo.wsBroadcastFlow.collect { text ->
                val obj = SwonalJson.parseToJsonElement(text).jsonObject
                if (obj["type"]?.jsonPrimitive?.content == "set_logged") {
                    loggedReps += obj["setLog"]!!.jsonObject["repsCompleted"]!!.jsonPrimitive.int
                }
            }
        }
    }

    @AfterEach
    fun tearDown() {
        lockCheckGate.complete(Unit)
        localDaemon.stop()
        scope.cancel()
        mockDaemon.stop()
        tempDir.deleteRecursively()
    }

    @Test
    fun `a tap while the lock is being checked opens the prompt, and its confirm logs the set`() {
        repo.start()
        awaitTrue("startup lock check running") { repo.uiStateFlow.value.authChecking }
        awaitTrue("live weight-off telemetry") { localDaemon.connected.value && localDaemon.lastLocalTelemetry.value != null }

        repo.logCompletedSet() // nothing counted: asks
        awaitTrue("ConfirmReps effect") { effects.any { it is KioskEffect.ConfirmReps } }
        repo.confirmRepCount(8)
        awaitTrue("set logged") { loggedReps.isNotEmpty() }
        assertEquals(listOf(8), loggedReps)
        assertTrue(repo.uiStateFlow.value.authChecking, "the lock check ended before the taps ran")

        lockCheckGate.complete(Unit)
        awaitTrue("startup lock check done") { !repo.uiStateFlow.value.authChecking }
        assertFalse(repo.uiStateFlow.value.authRequired)
    }

    @Test
    fun `a background data refresh never unlocks the trainer`() {
        runBlocking { repo.localEngine.configureAuth(enabled = true, passcode = "2468", trustLocalhost = false) }
        repo.start()
        awaitTrue("startup lock check running") { repo.uiStateFlow.value.authChecking }
        lockCheckGate.complete(Unit)
        awaitTrue("trainer locked") { repo.uiStateFlow.value.authRequired && !repo.uiStateFlow.value.authChecking }
        runBlocking { repo.refreshAppState() }
        assertTrue(repo.uiStateFlow.value.authRequired)
    }

    private fun awaitTrue(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000L
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        throw AssertionError("Timed out waiting for $what")
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = synchronized(data) { HashMap(data) }
        override fun getString(key: String?, defValue: String?): String? = synchronized(data) { data[key] as? String ?: defValue }
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = synchronized(data) { data[key] as? Int ?: defValue }
        override fun getLong(key: String?, defValue: Long): Long = synchronized(data) { data[key] as? Long ?: defValue }
        override fun getFloat(key: String?, defValue: Float): Float = synchronized(data) { data[key] as? Float ?: defValue }
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = synchronized(data) { data[key] as? Boolean ?: defValue }
        override fun contains(key: String?): Boolean = synchronized(data) { data.containsKey(key) }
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
                synchronized(data) {
                    if (clearAll) data.clear()
                    pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
                }
            }
        }
    }

    private fun testContext(dir: File): Context {
        val prefs = InMemorySharedPreferences()
        return object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getApplicationContext(): Context = this
        }
    }

    private companion object {
        const val WEIGHT_OFF_FRAME = """{"type":"telemetry","weight_enabled":false,"rep_count":0}"""
        val SEED = """
            {
              "users": [
                { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" }
              ],
              "exercises": [
                { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
              ]
            }
        """.trimIndent()
    }
}
