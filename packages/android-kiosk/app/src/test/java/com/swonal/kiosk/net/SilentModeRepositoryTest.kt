package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.User
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.PlaintextTestCipher
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/** The per-profile Silent Mode setting: stored on this kiosk only, bound to the active lifter, and refreshed. */
class SilentModeRepositoryTest {

    init {
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var mockDaemon: NanoHTTPD
    private lateinit var localDaemon: LocalDaemonFailSafeClient
    private lateinit var store: InMemorySharedPreferences
    private lateinit var prefs: SwonalPreferences
    private lateinit var repo: SwonalRepository

    @BeforeEach
    fun setUp() {
        // The daemon's HTTP routes (weight, reps reset, attachment) all just answer OK.
        mockDaemon = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response =
                newFixedLengthResponse(Response.Status.OK, "application/json", """{"ok":true}""")
        }
        mockDaemon.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        localDaemon = LocalDaemonFailSafeClient(
            daemonBaseUrlProvider = { "http://127.0.0.1:${mockDaemon.listeningPort}" },
            scope = scope,
            uiAliveCheck = { true }
        )
        store = InMemorySharedPreferences()
        prefs = SwonalPreferences(testContext(Files.createTempDirectory("swonal-silent-mode-test-").toFile(), store))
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
    fun `turning it on and off is stored for the active lifter and shown at once`() {
        assertFalse(shown("u-alex"), "Off before anything is set")
        assertFalse(repo.uiStateFlow.value.silentModeActive)

        assertTrue(repo.setSilentMode(true, forUserId = "u-alex"))
        assertTrue(prefs.isSilentMode("u-alex"), "stored")
        assertTrue(shown("u-alex"), "shown")
        assertTrue(repo.uiStateFlow.value.silentModeActive, "applies")

        assertTrue(repo.setSilentMode(false, forUserId = "u-alex"))
        assertFalse(prefs.isSilentMode("u-alex"))
        assertFalse(shown("u-alex"))
        assertFalse(repo.uiStateFlow.value.silentModeActive)
    }

    @Test
    fun `refused while the kiosk is locked`() {
        setLocked(true)
        assertFalse(repo.setSilentMode(true, forUserId = "u-alex"))
        assertFalse(prefs.isSilentMode("u-alex"), "nothing stored")
        assertFalse(shown("u-alex"), "nothing shown")
    }

    @Test
    fun `refused for a lifter who is no longer active`() {
        val sam = runBlocking { repo.localEngine.createUser("Sam") }
        runBlocking { repo.refreshAppState() }
        // Settings opened for Alex; Sam became active (a Companion switch or a Work-In rotation) before the tap.
        repo.switchUser(sam.id)
        awaitTrue("Sam active") { repo.uiStateFlow.value.activeUser?.id == sam.id }

        assertFalse(repo.setSilentMode(true, forUserId = "u-alex"), "refused")
        assertFalse(repo.setSilentMode(true, forUserId = null), "no lifter named")
        assertFalse(prefs.isSilentMode("u-alex"), "Alex's not stored")
        assertFalse(prefs.isSilentMode(sam.id), "nor Sam's")
        assertFalse(repo.uiStateFlow.value.silentModeActive)

        assertTrue(repo.setSilentMode(true, forUserId = sam.id), "Settings drawn for Sam: saved")
        assertTrue(prefs.isSilentMode(sam.id))
        assertFalse(prefs.isSilentMode("u-alex"), "Alex's unchanged")
    }

    @Test
    fun `a refresh reads every current profile and drops a deleted one`() {
        val sam = runBlocking { repo.localEngine.createUser("Sam") }
        // Stored before this start (Silent Mode lives in preferences, not the database).
        prefs.setSilentMode(sam.id, true)
        runBlocking { repo.refreshAppState() }
        assertEquals(mapOf("u-alex" to false, sam.id to true), repo.uiStateFlow.value.silentModeByUser)
        assertFalse(repo.uiStateFlow.value.silentModeActive, "Alex is active and has it off")

        repo.switchUser(sam.id)
        awaitTrue("Sam active") { repo.uiStateFlow.value.activeUser?.id == sam.id }
        assertTrue(repo.uiStateFlow.value.silentModeActive, "Sam's own setting applies")

        repo.switchUser("u-alex")
        awaitTrue("Alex active") { repo.uiStateFlow.value.activeUser?.id == "u-alex" }
        runBlocking { repo.localEngine.deleteUser(sam.id) }
        runBlocking { repo.refreshAppState() }
        assertEquals(mapOf("u-alex" to false), repo.uiStateFlow.value.silentModeByUser)
    }

    @Test
    fun `before the first refresh, the cached profiles' settings are already applied`() {
        prefs.cachedUsersJson = SwonalJson.encodeToString(listOf(User(id = "u-cached", name = "Cached")))
        prefs.setSilentMode("u-cached", true)
        val starting = SwonalRepository(
            prefs = prefs,
            scope = scope,
            localDaemonOverride = localDaemon,
            localDbPath = ":memory:",
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )
        assertEquals(mapOf("u-cached" to true), starting.uiStateFlow.value.silentModeByUser)
        assertTrue(starting.uiStateFlow.value.silentModeActive, "the cached lifter shown first is held silent")
    }

    @Test
    fun `a refresh publishes each profile's setting in the same state as the profile`() {
        val sam = runBlocking { repo.localEngine.createUser("Sam") }
        prefs.setSilentMode(sam.id, true)
        // Every state from here on: none may show Sam without Sam's setting.
        val seen = Collections.synchronizedList(mutableListOf<KioskUiState>())
        val watcher = CoroutineScope(Dispatchers.Unconfined).launch { repo.uiStateFlow.collect { seen += it } }
        try {
            runBlocking { repo.refreshAppState() }
        } finally {
            watcher.cancel()
        }
        val states = synchronized(seen) { seen.toList() }
        assertTrue(states.any { st -> st.users.any { it.id == sam.id } }, "Sam was published")
        for (st in states) {
            if (st.users.any { it.id == sam.id }) assertEquals(true, st.silentModeByUser[sam.id], "Sam's setting with Sam")
        }
    }

    @Test
    fun `a refresh that read the setting before an Off-then-On pair of taps doesn't publish the stale Off`() {
        assertTrue(repo.setSilentMode(true, forUserId = "u-alex"))
        val key = "silent_mode:u-alex"
        val armed = AtomicBoolean(true)
        // What each tap returned, asserted after the refresh: a failure inside the hook would be caught by the
        // refresh's own error handling and never reach the test.
        val tapsAccepted = Collections.synchronizedList(mutableListOf<Boolean>())
        // The refresh has taken its starting state (On). The first tap's Off is stored before the refresh reads the
        // preference; that tap's publication and a second tap (On) land after the read and before the refresh
        // publishes, leaving the state equal to the refresh's starting state again.
        store.beforeBooleanRead = { k -> if (armed.get() && k == key) prefs.setSilentMode("u-alex", false) }
        store.afterBooleanRead = { k ->
            if (k == key && armed.compareAndSet(true, false)) {
                tapsAccepted += repo.setSilentMode(false, forUserId = "u-alex")
                tapsAccepted += repo.setSilentMode(true, forUserId = "u-alex")
            }
        }
        try {
            runBlocking { repo.refreshAppState() }
        } finally {
            store.beforeBooleanRead = null
            store.afterBooleanRead = null
        }
        assertFalse(armed.get(), "the refresh read the setting between the taps")
        assertEquals(listOf(true, true), synchronized(tapsAccepted) { tapsAccepted.toList() }, "both taps were accepted")
        assertTrue(prefs.isSilentMode("u-alex"), "stored On")
        assertEquals(true, repo.uiStateFlow.value.silentModeByUser["u-alex"], "the last choice (On) is shown")
        assertTrue(repo.uiStateFlow.value.silentModeActive, "and applies")
    }

    /** Locks the kiosk (passcode required), as the startup lock check does. */
    private fun setLocked(locked: Boolean) = updateState { it.copy(authRequired = locked) }

    /** What the kiosk shows as [userId]'s Silent Mode setting (the Settings row reads this map). */
    private fun shown(userId: String): Boolean = repo.uiStateFlow.value.silentModeByUser[userId] == true

    private fun updateState(change: (KioskUiState) -> KioskUiState) {
        val field = SwonalRepository::class.java.getDeclaredField("_uiStateFlow").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(repo) as MutableStateFlow<KioskUiState>).update(change)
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
        /** The repository's IO scope and the test thread use it at once: every access is synchronized. */
        private val data: MutableMap<String, Any?> = java.util.Collections.synchronizedMap(mutableMapOf())

        /** Run around each boolean read, to place another thread's step between a read and its publication. */
        @Volatile var beforeBooleanRead: ((String?) -> Unit)? = null
        @Volatile var afterBooleanRead: ((String?) -> Unit)? = null
        override fun getAll(): MutableMap<String, *> = synchronized(data) { HashMap(data) }
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean {
            beforeBooleanRead?.invoke(key)
            val value = data[key] as? Boolean ?: defValue
            afterBooleanRead?.invoke(key)
            return value
        }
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
            override fun apply() = synchronized(data) {
                if (clearAll) data.clear()
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
            }
        }
    }

    private fun testContext(dir: java.io.File, prefs: SharedPreferences): Context {
        return object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): java.io.File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getApplicationContext(): Context = this
        }
    }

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
