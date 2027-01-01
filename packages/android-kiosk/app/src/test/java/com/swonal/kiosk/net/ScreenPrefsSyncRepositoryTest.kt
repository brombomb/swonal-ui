package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import androidx.sqlite.execSQL
import com.swonal.kiosk.db.SyncPullResponse
import com.swonal.kiosk.db.applyPulledSync
import com.swonal.kiosk.db.collectSyncPushRequest
import com.swonal.kiosk.model.CardMode
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.WorkoutCard
import com.swonal.kiosk.model.WorkoutLayout
import com.swonal.kiosk.model.WorkoutLayoutCodec
import com.swonal.kiosk.model.WorkoutLayoutGate
import com.swonal.kiosk.server.EmbeddedSwonalServer
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.PlaintextTestCipher
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Workout Screen layouts stored with the profile (Stage 1b): the one-time move from SharedPreferences,
 * a Settings change saved and pushed, and a change from elsewhere (a sync pull, the Companion through
 * the embedded API) held by the same gate as a local one: never applied mid-set, applied once live
 * telemetry confirms the weight off.
 */
class ScreenPrefsSyncRepositoryTest {

    init {
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sockets = CopyOnWriteArrayList<NanoWSD.WebSocket>()
    private lateinit var tempDir: File
    private lateinit var mockDaemon: NanoWSD
    private lateinit var localDaemon: LocalDaemonFailSafeClient
    private lateinit var prefs: SwonalPreferences
    private lateinit var repo: SwonalRepository

    @BeforeEach
    fun setUp() {
        mockDaemon = object : NanoWSD("127.0.0.1", 0) {
            override fun serveHttp(session: IHTTPSession): Response =
                newFixedLengthResponse(Response.Status.OK, "application/json", """{"ok":true}""")

            override fun openWebSocket(handshake: IHTTPSession): WebSocket = object : WebSocket(handshake) {
                override fun onOpen() { sockets += this }
                override fun onClose(code: WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) {
                    sockets -= this
                }
                override fun onMessage(message: WebSocketFrame?) = Unit
                override fun onPong(pong: WebSocketFrame?) = Unit
                override fun onException(exception: IOException?) = Unit
            }
        }
        mockDaemon.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        localDaemon = LocalDaemonFailSafeClient(
            daemonBaseUrlProvider = { "http://127.0.0.1:${mockDaemon.listeningPort}" },
            scope = scope,
            uiAliveCheck = { true }
        )
        tempDir = Files.createTempDirectory("swonal-screen-prefs-test-").toFile()
        prefs = SwonalPreferences(testContext(tempDir))
        prefs.localDaemonUrl = "http://127.0.0.1:${mockDaemon.listeningPort}"
        repo = SwonalRepository(
            prefs = prefs,
            scope = scope,
            localDaemonOverride = localDaemon,
            localDbPath = ":memory:",
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )
    }

    @AfterEach
    fun tearDown() {
        localDaemon.stop()
        scope.cancel()
        mockDaemon.stop()
        tempDir.deleteRecursively()
    }

    @Test
    fun `layouts saved by an older build move to the profile once, and only moved entries are removed`() = runBlocking {
        // What Settings → Workout Screen wrote before this change (Kevin's Tonal has these).
        prefs.setWorkoutLayoutJson(ALEX, HIDDEN_UP_NEXT)
        prefs.setWorkoutLayoutJson("u-not-here", HIDDEN_UP_NEXT)

        repo.refreshAppState()

        assertEquals(HIDDEN_UP_NEXT, repo.localEngine.getScreenPrefsJson(ALEX))
        assertEquals(CardMode.HIDDEN, repo.uiStateFlow.value.workoutLayout.modeOf(WorkoutCard.UP_NEXT))
        assertEquals(mapOf("u-not-here" to HIDDEN_UP_NEXT), prefs.workoutLayoutJsonByUser(), "only the moved entry goes")
        assertEquals(HIDDEN_UP_NEXT, repo.localDb.collectSyncPushRequest().users.single { it.id == ALEX }.screenPrefs.toString())

        // Once moved, the database is the source: a later change there shows, and nothing moves again.
        repo.localEngine.updateScreenPrefsJson(ALEX) { """{"v":1,"cards":{"coach":{"mode":"hidden"}}}""" }
        repo.refreshAppState()
        assertTrue(repo.uiStateFlow.value.workoutLayout.isHidden(WorkoutCard.COACH))
        assertFalse(repo.uiStateFlow.value.workoutLayout.isHidden(WorkoutCard.UP_NEXT))
    }

    @Test
    fun `a Settings change is saved with the profile, keeps a newer kiosk's cards, and is pushed`() = runBlocking {
        repo.refreshAppState()
        val newer = """{"v":1,"cards":{"heartRate":{"mode":"compact","slot":"topBar"}}}"""
        repo.localEngine.updateScreenPrefsJson(ALEX) { newer }
        repo.refreshAppState()

        repo.setWorkoutLayout(ALEX, repo.uiStateFlow.value.workoutLayout.with(WorkoutCard.PR_LINE, CardMode.HIDDEN))
        // Shown at once (Settings reads it straight back), stored shortly after.
        assertTrue(repo.uiStateFlow.value.workoutLayout.isHidden(WorkoutCard.PR_LINE))
        awaitTrue("the layout stored") { runBlocking { repo.localEngine.getScreenPrefsJson(ALEX) } != newer }
        assertEquals(
            """{"v":1,"cards":{"prLine":{"mode":"hidden"},"heartRate":{"mode":"compact","slot":"topBar"}}}""",
            repo.localEngine.getScreenPrefsJson(ALEX)
        )
        assertTrue(prefs.workoutLayoutJsonByUser().isEmpty(), "no longer written to SharedPreferences")
        val pushed = repo.localDb.collectSyncPushRequest().users.single { it.id == ALEX }
        assertEquals(repo.localEngine.getScreenPrefsJson(ALEX), pushed.screenPrefs.toString())

        // Reset: today's screen, stored as an empty value (so it syncs), the newer kiosk's card cleared too.
        repo.resetWorkoutLayout(ALEX)
        awaitTrue("the reset stored") { runBlocking { repo.localEngine.getScreenPrefsJson(ALEX) } == """{"v":1,"cards":{}}""" }
        assertTrue(repo.uiStateFlow.value.workoutLayout.isDefault)
    }

    @Test
    fun `a layout from a sync pull during a set is held, then applied once the weight is off`() = runBlocking {
        repo.localEngine.initialize(SEED, includeDemoUsersAndRoutines = false)
        repo.refreshAppState()
        val gate = WorkoutLayoutGate()
        localDaemon.start()
        awaitTrue("the daemon socket open") { sockets.isNotEmpty() && localDaemon.connected.value }
        awaitTrue("live weight-off telemetry") { sendFrame(weightEnabled = false); Thread.sleep(30); repo.workoutScreenMayChange() }
        assertFalse(offer(gate), "nothing to apply yet")

        // Mid-set: the weight is on.
        sendFrame(weightEnabled = true)
        awaitTrue("the weight on") { localDaemon.lastLocalTelemetry.value?.weightEnabled == true && !repo.workoutScreenMayChange() }

        // Another device (or the Companion through the server) changed Alex's layout; a sync pull brings it in.
        val pulled = SwonalJson.decodeFromString(
            SyncPullResponse.serializer(),
            """{"serverTimeMs":1,"users":[{"id":"$ALEX","name":"Alex","avatarColor":"#3B82F6","preferredMusicProvider":"spotify","themeMode":"dark","accentColor":"#00F0FF","weightUnit":"LB","createdAt":"","updatedAt":"","updatedAtMs":${Long.MAX_VALUE / 4},"screenPrefs":$HIDDEN_UP_NEXT}]}"""
        )
        repo.localDb.applyPulledSync(pulled)
        repo.refreshAppState() // CloudSyncManager's onDataPulled
        val remote = repo.uiStateFlow.value.workoutLayout
        assertEquals(CardMode.HIDDEN, remote.modeOf(WorkoutCard.UP_NEXT))

        assertFalse(offer(gate), "the screen changed mid-set")
        assertEquals(WorkoutLayout.DEFAULT, gate.applied)
        assertEquals(remote, gate.pending)
        // Every frame of the set re-offers it; it stays held.
        repeat(3) {
            sendFrame(weightEnabled = true)
            Thread.sleep(30)
            assertFalse(offer(gate))
        }

        // Weight off, confirmed by live telemetry: applied.
        awaitTrue("live weight-off telemetry") { sendFrame(weightEnabled = false); Thread.sleep(30); repo.workoutScreenMayChange() }
        assertTrue(offer(gate))
        assertEquals(remote, gate.applied)
        assertNull(gate.pending)
    }

    @Test
    fun `the Companion edits it through the embedded API, and the screen holds it until the weight is off`() = runBlocking {
        repo.localEngine.initialize(SEED, includeDemoUsersAndRoutines = false)
        repo.refreshAppState()
        val server = EmbeddedSwonalServer(
            repo = repo,
            hostname = "127.0.0.1", port = 0,
            mediaDir = tempDir.resolve("media").apply { mkdirs() },
            webAssetOpener = { null },
            mediaAssetOpener = { null }
        )
        server.startServer()
        val http = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
        fun call(method: String, user: String, body: String? = null): Pair<Int, String> {
            val req = Request.Builder().url("http://127.0.0.1:${server.listeningPort}/api/users/$user/screen-prefs")
                .method(method, body?.toRequestBody("application/json".toMediaType()))
                .build()
            return http.newCall(req).execute().use { it.code to it.body!!.string() }
        }
        try {
            // Never set: null (the Companion shows today's screen), unlike a stored reset.
            assertEquals(200 to """{"screenPrefs":null}""", call("GET", ALEX))
            assertEquals(404, call("GET", "nobody").first)
            assertEquals(404, call("PATCH", "nobody", """{"screenPrefs":$HIDDEN_UP_NEXT}""").first)
            for (bad in listOf("""{}""", """{"screenPrefs":"x"}""", """{"screenPrefs":{"v":1}}""", """{"screenPrefs":{"v":"1","cards":{}}}""", """{"screenPrefs":[]}""")) {
                assertEquals(400, call("PATCH", ALEX, bad).first, bad)
            }

            val gate = WorkoutLayoutGate()
            localDaemon.start()
            awaitTrue("the daemon socket open") { sockets.isNotEmpty() && localDaemon.connected.value }
            sendFrame(weightEnabled = true)
            awaitTrue("the weight on") { localDaemon.lastLocalTelemetry.value?.weightEnabled == true && !repo.workoutScreenMayChange() }

            // From a newer Companion: a card this kiosk doesn't know passes through untouched.
            val fromPhone = """{"v":1,"cards":{"upNext":{"mode":"compact"},"heartRate":{"mode":"compact"}}}"""
            assertEquals(200 to """{"screenPrefs":$fromPhone}""", call("PATCH", ALEX, """{"screenPrefs":$fromPhone}"""))
            assertEquals(fromPhone, repo.localEngine.getScreenPrefsJson(ALEX))
            assertEquals(200 to """{"screenPrefs":$fromPhone}""", call("GET", ALEX))
            assertEquals(CardMode.COMPACT, repo.uiStateFlow.value.workoutLayout.modeOf(WorkoutCard.UP_NEXT))
            assertEquals(fromPhone, repo.localDb.collectSyncPushRequest().users.single { it.id == ALEX }.screenPrefs.toString())

            assertFalse(offer(gate), "the screen changed mid-set")
            assertEquals(WorkoutLayout.DEFAULT, gate.applied)
            awaitTrue("live weight-off telemetry") { sendFrame(weightEnabled = false); Thread.sleep(30); repo.workoutScreenMayChange() }
            assertTrue(offer(gate))
            assertEquals(CardMode.COMPACT, gate.applied.modeOf(WorkoutCard.UP_NEXT))
        } finally {
            server.stopServer()
        }
    }

    @Test
    fun `a refresh that read an older layout doesn't replace a Settings change made meanwhile`() = runBlocking {
        repo.localEngine.initialize(SEED, includeDemoUsersAndRoutines = false)
        repo.refreshAppState()
        repo.localEngine.updateScreenPrefsJson(ALEX) { HIDDEN_UP_NEXT }
        repo.refreshScreenPrefs()
        assertTrue(repo.uiStateFlow.value.workoutLayout.isHidden(WorkoutCard.UP_NEXT))

        // The refresh reads (Up Next hidden) and pauses before it publishes; the lifter changes the layout meanwhile.
        val first = AtomicBoolean(true)
        val read = CountDownLatch(1)
        val release = CountDownLatch(1)
        repo.afterScreenPrefsReadForTest = {
            if (first.getAndSet(false)) {
                read.countDown()
                release.await()
            }
        }
        val refresh = Thread { runBlocking { repo.refreshScreenPrefs() } }.apply { start() }
        try {
            assertTrue(read.await(5, TimeUnit.SECONDS))
            val chosen = WorkoutLayout.DEFAULT.with(WorkoutCard.COACH, CardMode.HIDDEN)
            repo.setWorkoutLayout(ALEX, chosen)
            awaitTrue("the change stored") { runBlocking { repo.localEngine.getScreenPrefsJson(ALEX) }?.contains("coach") == true }
            release.countDown()
            refresh.join(10_000)
            assertFalse(refresh.isAlive)
            assertEquals(chosen, repo.uiStateFlow.value.workoutLayout, "the older read replaced the newer choice")
        } finally {
            release.countDown()
            repo.afterScreenPrefsReadForTest = null
        }
    }

    @Test
    fun `a layout moved while the server was older reaches it once the server keeps the field`() = runBlocking {
        prefs.setWorkoutLayoutJson(ALEX, HIDDEN_UP_NEXT)
        repo.refreshAppState() // the move from SharedPreferences
        val upgraded = AtomicBoolean(false)
        val layoutsReceived = CopyOnWriteArrayList<String>()
        val pushesWithLayout = AtomicInteger(0)
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response = when (session.uri) {
                "/api/sync/push" -> {
                    val files = HashMap<String, String>()
                    runCatching { session.parseBody(files) }
                    val body = files["postData"].orEmpty()
                    if (body.contains("\"screenPrefs\":{")) {
                        pushesWithLayout.incrementAndGet()
                        // An older server drops the field it doesn't know and still answers 200.
                        if (upgraded.get()) layoutsReceived += body
                    }
                    newFixedLengthResponse(Response.Status.OK, "application/json", """{"ok":true,"serverTimeMs":2000000,"exerciseIdRemap":{},"acceptedCounts":{}}""")
                }
                "/api/sync/pull" -> {
                    // Incremental and nothing changed on the server: no profiles in it.
                    val flag = if (upgraded.get()) ""","screenPrefsSync":true""" else ""
                    newFixedLengthResponse(Response.Status.OK, "application/json", """{"serverTimeMs":2000500,"users":[]$flag}""")
                }
                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", "{}")
            }
        }
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        try {
            prefs.syncMode = SyncMode.SERVER_SYNC
            prefs.syncServerUrl = "http://127.0.0.1:${server.listeningPort}"
            // The older server: the layout goes out once, is dropped there, and the profile is marked clean.
            assertTrue(repo.cloudSyncManager.syncNow().isSuccess)
            assertEquals(1, pushesWithLayout.get())
            assertTrue(repo.localDb.collectSyncPushRequest().users.none { it.id == ALEX }, "the profile should be clean")
            assertTrue(repo.cloudSyncManager.syncNow().isSuccess)
            assertEquals(1, pushesWithLayout.get(), "an older server must not get it again and again")

            // The server is upgraded: the next sync sees it keeps the field and sends the layout again.
            upgraded.set(true)
            assertTrue(repo.cloudSyncManager.syncNow().isSuccess)
            assertEquals(1, layoutsReceived.size)
            assertTrue(layoutsReceived.single().contains(HIDDEN_UP_NEXT), layoutsReceived.single())
            // Only once: later syncs don't send it again.
            assertTrue(repo.cloudSyncManager.syncNow().isSuccess)
            assertEquals(1, layoutsReceived.size)

            // The server goes back to an older version (or is restored from an old backup), then is upgraded again at
            // the same URL: the layouts are sent again.
            upgraded.set(false)
            assertTrue(repo.cloudSyncManager.syncNow().isSuccess)
            assertNull(repo.localDb.getSetting(com.swonal.kiosk.sync.CloudSyncManager.SETTING_SCREEN_PREFS_SERVER))
            upgraded.set(true)
            assertTrue(repo.cloudSyncManager.syncNow().isSuccess)
            assertEquals(2, layoutsReceived.size)
            assertTrue(repo.cloudSyncManager.syncNow().isSuccess)
            assertEquals(2, layoutsReceived.size)

            // Layout revisions follow the server's time from the pull (this mock's is in 1970), until sync stops.
            assertTrue(repo.localDb.serverNowMs() < 10_000_000L)
            repo.cloudSyncManager.stop()
            assertTrue(repo.localDb.serverNowMs() >= System.currentTimeMillis() - 60_000L)
        } finally {
            repo.cloudSyncManager.stop()
            server.stop()
        }
    }

    @Test
    fun `the first pull from a server that keeps the field is a full one, so an earlier layout there arrives`() = runBlocking {
        repo.refreshAppState()
        val pulls = CopyOnWriteArrayList<String>()
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response = when (session.uri) {
                "/api/sync/push" -> {
                    runCatching { session.parseBody(HashMap<String, String>()) }
                    newFixedLengthResponse(Response.Status.OK, "application/json", """{"ok":true,"serverTimeMs":2000000,"exerciseIdRemap":{},"acceptedCounts":{}}""")
                }
                "/api/sync/pull" -> {
                    val since = session.parameters["since"]?.first().orEmpty()
                    pulls += since
                    // Set before this kiosk could read the field: a delta pull no longer lists the profile.
                    val users = if (since != "0") "" else
                        """{"id":"$ALEX","name":"Alex","avatarColor":"#3B82F6","preferredMusicProvider":"spotify","themeMode":"dark","accentColor":"#00F0FF","weightUnit":"LB","createdAt":"","updatedAt":"","updatedAtMs":1,"screenPrefs":$HIDDEN_UP_NEXT,"screenPrefsUpdatedAtMs":5000}"""
                    newFixedLengthResponse(Response.Status.OK, "application/json", """{"serverTimeMs":2000500,"screenPrefsSync":true,"users":[$users]}""")
                }
                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", "{}")
            }
        }
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        try {
            prefs.syncMode = SyncMode.SERVER_SYNC
            prefs.syncServerUrl = "http://127.0.0.1:${server.listeningPort}"
            // What the older build left behind: this server already synced once, so there is a cursor.
            repo.localDb.setSetting(com.swonal.kiosk.engine.LocalWorkoutEngine.SETTING_INITIAL_SERVER_IMPORT_DONE, "true")
            repo.localDb.setSetting(com.swonal.kiosk.engine.LocalWorkoutEngine.SETTING_SYNC_CURSOR_MS, "1000")
            repo.localDb.setSetting("program_targets_sync_base", prefs.syncServerUrl)

            assertTrue(repo.cloudSyncManager.syncNow().isSuccess)
            assertEquals(HIDDEN_UP_NEXT, repo.localEngine.getScreenPrefsJson(ALEX))
            assertEquals("0", pulls.last())
            // Only the first: later pulls follow the cursor again.
            pulls.clear()
            assertTrue(repo.cloudSyncManager.syncNow().isSuccess)
            assertEquals(listOf("2000500"), pulls.toList())
        } finally {
            repo.cloudSyncManager.stop()
            server.stop()
        }
    }

    @Test
    fun `putting the last card back to Shown keeps a newer kiosk's cards, only Reset clears them`() = runBlocking {
        repo.refreshAppState()
        repo.localEngine.updateScreenPrefsJson(ALEX) { """{"v":1,"cards":{"heartRate":{"mode":"compact"},"upNext":{"mode":"hidden"}}}""" }
        repo.refreshAppState()

        // The last card this kiosk knows goes back to Shown: the layout it sees is the default one.
        repo.setWorkoutLayout(ALEX, repo.uiStateFlow.value.workoutLayout.with(WorkoutCard.UP_NEXT, CardMode.SHOWN))
        val kept = """{"v":1,"cards":{"heartRate":{"mode":"compact"}}}"""
        awaitTrue("the layout stored") { runBlocking { repo.localEngine.getScreenPrefsJson(ALEX) } == kept }

        repo.resetWorkoutLayout(ALEX)
        awaitTrue("the reset stored") { runBlocking { repo.localEngine.getScreenPrefsJson(ALEX) } == """{"v":1,"cards":{}}""" }
    }

    @Test
    fun `a newer layout pulled while a save is finishing is shown once the save is done`() = runBlocking {
        repo.localEngine.initialize(SEED, includeDemoUsersAndRoutines = false)
        repo.refreshAppState()
        val pulled = """{"v":1,"cards":{"coach":{"mode":"hidden"}}}"""
        repo.afterScreenPrefsWriteForTest = {
            // A sync pull lands after this save wrote, and refreshes while the save still counts as in flight.
            repo.localDb.withDb { c ->
                c.execSQL("UPDATE users SET screen_prefs_json = '$pulled', screen_prefs_updated_at_ms = screen_prefs_updated_at_ms + 1000 WHERE id = '$ALEX'")
            }
            repo.refreshScreenPrefs()
        }
        repo.setWorkoutLayout(ALEX, WorkoutLayout.DEFAULT.with(WorkoutCard.UP_NEXT, CardMode.HIDDEN))
        awaitTrue("the pulled layout shown") {
            repo.uiStateFlow.value.workoutLayout == WorkoutLayout.DEFAULT.with(WorkoutCard.COACH, CardMode.HIDDEN)
        }
        repo.afterScreenPrefsWriteForTest = null
    }

    /** What MainActivity's syncWorkoutLayout does on each state update. */
    private fun offer(gate: WorkoutLayoutGate): Boolean {
        val mayChange = !repo.telemetryFlow.value.weightEnabled && repo.workoutScreenMayChange()
        return gate.offer(repo.uiStateFlow.value.workoutLayout, weightEngaged = !mayChange)
    }

    private fun sendFrame(weightEnabled: Boolean) {
        sockets.forEach { runCatching { it.send("""{"type":"telemetry","weight_enabled":$weightEnabled}""") } }
    }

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

    private fun testContext(dir: File): Context {
        val sharedPrefs = InMemorySharedPreferences()
        return object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = sharedPrefs
            override fun getApplicationContext(): Context = this
        }
    }

    private companion object {
        const val ALEX = "u-alex"
        const val HIDDEN_UP_NEXT = """{"v":1,"cards":{"upNext":{"mode":"hidden"}}}"""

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
