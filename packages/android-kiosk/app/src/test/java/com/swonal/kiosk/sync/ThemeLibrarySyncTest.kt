package com.swonal.kiosk.sync

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.themeLibrarySnapshot
import com.swonal.kiosk.db.ThemeLibrarySyncState
import com.swonal.kiosk.db.themeLibrarySource
import com.swonal.kiosk.db.themeLibrarySyncState
import com.swonal.kiosk.engine.LocalWorkoutEngine
import com.swonal.kiosk.net.SwonalPreferences
import com.swonal.kiosk.net.SyncMode
import com.swonal.kiosk.sync.CloudSyncManager.ThemeSyncOutcome
import com.swonal.kiosk.theme.ThemeChoices
import com.swonal.kiosk.theme.ThemeLibraryEntry
import com.swonal.kiosk.util.PlaintextTestCipher
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/** The one-way theme library sync: the home server's /api/themes mirrored into this kiosk's database. */
class ThemeLibrarySyncTest {

    private class MemoryPrefs : SharedPreferences {
        private val map = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(k: String?, d: String?): String? = map[k] as? String ?: d
        override fun getStringSet(k: String?, d: MutableSet<String>?): MutableSet<String>? = d
        override fun getInt(k: String?, d: Int): Int = map[k] as? Int ?: d
        override fun getLong(k: String?, d: Long): Long = map[k] as? Long ?: d
        override fun getFloat(k: String?, d: Float): Float = map[k] as? Float ?: d
        override fun getBoolean(k: String?, d: Boolean): Boolean = map[k] as? Boolean ?: d
        override fun contains(k: String?): Boolean = map.containsKey(k)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            override fun putString(k: String?, v: String?) = apply { if (k != null) pending[k] = v }
            override fun putStringSet(k: String?, v: MutableSet<String>?) = apply { }
            override fun putInt(k: String?, v: Int) = apply { if (k != null) pending[k] = v }
            override fun putLong(k: String?, v: Long) = apply { if (k != null) pending[k] = v }
            override fun putFloat(k: String?, v: Float) = apply { if (k != null) pending[k] = v }
            override fun putBoolean(k: String?, v: Boolean) = apply { if (k != null) pending[k] = v }
            override fun remove(k: String?) = apply { if (k != null) pending[k] = null }
            override fun clear() = apply { map.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                pending.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
            }
        }
    }

    /** What the fake home server answers for GET /api/themes, and every request it saw. */
    private class FakeServer : NanoHTTPD("127.0.0.1", 0) {
        @Volatile var status: Response.Status = Response.Status.OK
        @Volatile var revision = 0L
        @Volatile var body = """{"revision":0,"maxThemes":24,"themes":[]}"""
        @Volatile var sendEtag = true
        /** How long GET /api/themes takes to answer (a hanging server). */
        @Volatile var themesDelayMs = 0L
        val requests = CopyOnWriteArrayList<String>()
        val ifNoneMatch = CopyOnWriteArrayList<String?>()

        override fun serve(session: IHTTPSession): Response {
            requests += "${session.method} ${session.uri}"
            when (session.uri) {
                "/api/sync/push" -> {
                    runCatching { session.parseBody(HashMap()) }
                    return newFixedLengthResponse(Response.Status.OK, "application/json", """{"ok":true,"serverTimeMs":1000,"exerciseIdRemap":{}}""")
                }
                "/api/sync/pull" -> return newFixedLengthResponse(
                    Response.Status.OK,
                    "application/json",
                    """{"serverTimeMs":1000,"users":[],"exercises":[],"templates":[],"sessions":[],"setLogs":[],"personalRecords":[],"friends":[]}"""
                )
                "/api/themes" -> Unit
                else -> return newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", "{}")
            }
            if (themesDelayMs > 0) Thread.sleep(themesDelayMs)
            ifNoneMatch += session.headers["if-none-match"]
            val etag = "\"themes-$revision\""
            if (status == Response.Status.OK && sendEtag && session.headers["if-none-match"] == etag) {
                return newFixedLengthResponse(Response.Status.NOT_MODIFIED, "application/json", "").apply { addHeader("ETag", etag) }
            }
            return newFixedLengthResponse(status, "application/json", body).apply { if (sendEtag) addHeader("ETag", etag) }
        }

        fun library(revision: Long, vararg themes: String) {
            this.revision = revision
            body = """{"revision":$revision,"maxThemes":24,"themes":[${themes.joinToString(",")}]}"""
        }
    }

    private fun pack(id: String, version: Int, canvas: String = "#0B0A08") =
        """{"format":"swonal-theme","schemaVersion":1,"id":"$id","name":"${id.replaceFirstChar { it.uppercase() }}","version":$version,"dark":{"canvas":"$canvas"}}"""

    private fun record(id: String, version: Int, revision: Long, json: String? = pack(id, version), deleted: Boolean = false): String {
        val jsonField = if (json == null) "null" else "\"" + json.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        return """{"id":"$id","version":$version,"name":"${id.replaceFirstChar { it.uppercase() }}","author":"Alex","updatedAt":"2026-12-12T10:00:00.000Z","deleted":$deleted,"revision":$revision,"json":$jsonField}"""
    }

    private lateinit var dir: File
    private lateinit var scope: CoroutineScope
    private lateinit var prefs: SwonalPreferences
    private lateinit var db: SwonalDatabase
    private lateinit var fake: FakeServer
    private lateinit var sync: CloudSyncManager
    private val changes = CopyOnWriteArrayList<Long>()
    private var clockMs = 1_000_000L

    @BeforeEach
    fun setUp() {
        dir = Files.createTempDirectory("swonal-theme-sync-").toFile()
        val mem = MemoryPrefs()
        val ctx = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = mem
            override fun getApplicationContext(): Context = this
        }
        prefs = SwonalPreferences(ctx)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        fake = FakeServer().also { it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false) }
        prefs.syncMode = SyncMode.SERVER_SYNC
        prefs.syncServerUrl = "http://127.0.0.1:${fake.listeningPort}"
        db = SwonalDatabase(":memory:", PlaintextTestCipher)
        sync = CloudSyncManager(
            db = db,
            engine = LocalWorkoutEngine(db),
            prefs = prefs,
            scope = scope,
            onThemeLibraryChanged = { changes += it },
            elapsedMs = { clockMs },
            themeDebounceMs = 200L
        )
    }

    @AfterEach
    fun tearDown() {
        fake.stop()
        scope.cancel()
        db.close()
        dir.deleteRecursively()
    }

    private fun library() = runBlocking { db.themeLibrarySnapshot() }

    @Test
    fun `fetches the library, then asks with its ETag and gets a 304 until the revision changes`() = runBlocking {
        fake.library(2, record("dawn", 1, 1), record("gone", 3, 2, json = null, deleted = true))
        assertEquals(ThemeSyncOutcome.UPDATED, sync.syncThemeLibrary())
        assertEquals(listOf(2L), changes)
        assertEquals(2L, library().revision)
        assertEquals(listOf("dawn", "gone"), library().themes.map { it.id })
        assertTrue(library().themes.single { it.id == "gone" }.deleted)
        assertNull(fake.ifNoneMatch.last())

        assertEquals(ThemeSyncOutcome.UNCHANGED, sync.syncThemeLibrary())
        assertEquals("\"themes-2\"", fake.ifNoneMatch.last())
        assertEquals(listOf(2L), changes)

        // A change on the server: the dawn update, a new theme, the tombstone gone.
        fake.library(4, record("dawn", 2, 3), record("dusk", 1, 4))
        assertEquals(ThemeSyncOutcome.UPDATED, sync.syncThemeLibrary())
        assertEquals(listOf(2L, 4L), changes)
        assertEquals(listOf("dawn" to 2, "dusk" to 1), library().themes.map { it.id to it.version })
        // The kiosk only reads: every request was a GET of /api/themes.
        assertTrue(fake.requests.all { it == "GET /api/themes" }, fake.requests.toString())
    }

    @Test
    fun `an older server without the endpoint is an empty library, without asking again every cycle`() = runBlocking {
        fake.library(1, record("dawn", 1, 1))
        assertEquals(ThemeSyncOutcome.UPDATED, sync.syncThemeLibrary())

        // The server is replaced by one without the theme library.
        fake.status = NanoHTTPD.Response.Status.NOT_FOUND
        fake.body = """{"error":"Not found"}"""
        assertEquals(ThemeSyncOutcome.UNSUPPORTED, sync.syncThemeLibrary())
        assertTrue(library().themes.isEmpty())
        assertEquals(listOf(1L, 0L), changes)

        val asked = fake.requests.size
        clockMs += 60_000L
        assertEquals(ThemeSyncOutcome.SKIPPED, sync.syncThemeLibrary())
        assertEquals(asked, fake.requests.size, "not asked again within the wait")
        // A new sync socket asks anyway (the server may have been updated).
        assertEquals(ThemeSyncOutcome.UNSUPPORTED, sync.syncThemeLibrary(force = true))
        assertEquals(asked + 1, fake.requests.size)
        // Nothing changed locally the second time, so nobody is told.
        assertEquals(listOf(1L, 0L), changes)
        clockMs += CloudSyncManager.THEMES_UNSUPPORTED_RETRY_MS
        fake.status = NanoHTTPD.Response.Status.OK
        fake.library(5, record("dusk", 1, 5))
        assertEquals(ThemeSyncOutcome.UPDATED, sync.syncThemeLibrary())
        assertEquals(listOf("dusk"), library().themes.map { it.id })
    }

    @Test
    fun `a failure or a body that isn't a library keeps the last library`() = runBlocking {
        fake.library(1, record("dawn", 1, 1))
        sync.syncThemeLibrary()
        fake.status = NanoHTTPD.Response.Status.INTERNAL_ERROR
        assertEquals(ThemeSyncOutcome.FAILED, sync.syncThemeLibrary())
        fake.status = NanoHTTPD.Response.Status.UNAUTHORIZED
        assertEquals(ThemeSyncOutcome.FAILED, sync.syncThemeLibrary())
        fake.status = NanoHTTPD.Response.Status.OK
        fake.revision = 9
        fake.body = """{"themes":"nope"}"""
        assertEquals(ThemeSyncOutcome.FAILED, sync.syncThemeLibrary())
        assertEquals(listOf("dawn"), library().themes.map { it.id })
        assertEquals(listOf(1L), changes)
    }

    @Test
    fun `another server URL fetches without the old ETag and replaces the library`() = runBlocking {
        fake.library(3, record("dawn", 1, 3))
        sync.syncThemeLibrary()
        val other = FakeServer().also { it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false) }
        try {
            other.library(3, record("other", 1, 3))
            prefs.syncServerUrl = "http://127.0.0.1:${other.listeningPort}"
            assertEquals(ThemeSyncOutcome.UPDATED, sync.syncThemeLibrary())
            assertNull(other.ifNoneMatch.single())
            assertEquals(listOf("other"), library().themes.map { it.id })
        } finally {
            other.stop()
        }
    }

    private fun themeGets() = fake.requests.count { it == "GET /api/themes" }

    private fun waitFor(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue(condition(), "timed out")
    }

    @Test
    fun `a theme written locally forgets the server's ETag, so going back to that server fetches it again`() = runBlocking {
        fake.library(5, record("dawn", 1, 5))
        assertEquals(ThemeSyncOutcome.UPDATED, sync.syncThemeLibrary())
        // Standalone for a while: a theme added on this kiosk.
        prefs.syncMode = SyncMode.STANDALONE
        val store = com.swonal.kiosk.db.DbThemeLibraryStore(db)
        val x = com.swonal.kiosk.theme.LibraryThemeRecord("x", 1, "X", "", pack("x", 1), false, "2026-12-12T11:00:00.000Z", 0L)
        store.put(x) { _, _ -> com.swonal.kiosk.theme.ThemePutDecision.Create }
        assertEquals(null to null, db.themeLibrarySource())
        // Back to the same server, unchanged since (revision 5): it is asked without the old ETag and
        // its library replaces the local one, instead of a 304 leaving "x" stuck read-only.
        prefs.syncMode = SyncMode.SERVER_SYNC
        assertEquals(ThemeSyncOutcome.UPDATED, sync.syncThemeLibrary())
        assertNull(fake.ifNoneMatch.last())
        assertEquals(listOf("dawn"), library().themes.map { it.id })
        // A local delete forgets it too.
        prefs.syncMode = SyncMode.STANDALONE
        store.delete("dawn")
        assertEquals(null to null, db.themeLibrarySource())
    }

    @Test
    fun `an answer that lands after a switch to standalone and a local theme changes nothing`() = runBlocking {
        fake.library(3, record("dawn", 1, 3))
        fake.themesDelayMs = 1_500L
        val inFlight = async(Dispatchers.IO) { sync.syncThemeLibrary() }
        Thread.sleep(400)
        // Meanwhile: switched to standalone, and a theme added in the kiosk's Companion.
        prefs.syncMode = SyncMode.STANDALONE
        val store = com.swonal.kiosk.db.DbThemeLibraryStore(db)
        val mine = com.swonal.kiosk.theme.LibraryThemeRecord("mine", 1, "Mine", "", pack("mine", 1), false, "2026-12-12T11:00:00.000Z", 0L)
        store.put(mine) { _, _ -> com.swonal.kiosk.theme.ThemePutDecision.Create }
        assertEquals(ThemeSyncOutcome.SKIPPED, inFlight.await())
        assertEquals(listOf("mine"), library().themes.map { it.id })
        assertEquals(null to null, db.themeLibrarySource())
        assertTrue(changes.isEmpty())
    }

    @Test
    fun `a local write while a fetch is in flight wins even if the mode didn't change`() = runBlocking {
        fake.library(3, record("dawn", 1, 3))
        fake.themesDelayMs = 1_000L
        val inFlight = async(Dispatchers.IO) { sync.syncThemeLibrary() }
        Thread.sleep(300)
        val store = com.swonal.kiosk.db.DbThemeLibraryStore(db)
        val mine = com.swonal.kiosk.theme.LibraryThemeRecord("mine", 1, "Mine", "", pack("mine", 1), false, "2026-12-12T11:00:00.000Z", 0L)
        store.put(mine) { _, _ -> com.swonal.kiosk.theme.ThemePutDecision.Create }
        assertEquals(ThemeSyncOutcome.SKIPPED, inFlight.await())
        assertEquals(listOf("mine"), library().themes.map { it.id })
    }

    @Test
    fun `stop cancels a fetch in flight`() {
        fake.library(3, record("dawn", 1, 3))
        fake.themesDelayMs = 1_000L
        sync.requestThemeLibrarySync()
        waitFor { fake.requests.isNotEmpty() }
        sync.stop()
        Thread.sleep(1_500)
        assertTrue(library().themes.isEmpty())
        assertTrue(changes.isEmpty())
    }

    @Test
    fun `stop closes a hanging fetch at once, so the next server's fetch doesn't wait for it`() {
        fake.library(3, record("dawn", 1, 3))
        fake.themesDelayMs = 10_000L
        sync.requestThemeLibrarySync()
        waitFor { fake.requests.isNotEmpty() }
        sync.stop()
        val other = FakeServer().also { it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false) }
        try {
            other.library(4, record("other", 1, 4))
            prefs.syncServerUrl = "http://127.0.0.1:${other.listeningPort}"
            // The cancelled fetch released the lock without waiting for the first server's answer.
            val outcome = runBlocking { withTimeout(2_000L) { sync.syncThemeLibrary() } }
            assertEquals(ThemeSyncOutcome.UPDATED, outcome)
            assertEquals(listOf("other"), library().themes.map { it.id })
        } finally {
            other.stop()
        }
    }

    @Test
    fun `a fetch reads the source, ETag and local write count together, and a local write changes all three`() = runBlocking {
        fake.library(5, record("dawn", 1, 5))
        assertEquals(ThemeSyncOutcome.UPDATED, sync.syncThemeLibrary())
        val before = db.themeLibrarySyncState()
        assertEquals(ThemeLibrarySyncState(prefs.syncServerUrl, "\"themes-5\"", before.localWrites), before)
        val store = com.swonal.kiosk.db.DbThemeLibraryStore(db)
        val mine = com.swonal.kiosk.theme.LibraryThemeRecord("mine", 1, "Mine", "", pack("mine", 1), false, "2026-12-12T11:00:00.000Z", 0L)
        store.put(mine) { _, _ -> com.swonal.kiosk.theme.ThemePutDecision.Create }
        assertEquals(ThemeLibrarySyncState(null, null, before.localWrites + 1), db.themeLibrarySyncState())
    }

    @Test
    fun `a themes_updated event asks even a server that answered 404 lately`() {
        fake.library(1, record("dawn", 1, 1))
        assertEquals(ThemeSyncOutcome.UPDATED, runBlocking { sync.syncThemeLibrary() })
        // A passing 404 (a proxy, say) clears the copy and starts the wait.
        fake.status = NanoHTTPD.Response.Status.NOT_FOUND
        assertEquals(ThemeSyncOutcome.UNSUPPORTED, runBlocking { sync.syncThemeLibrary() })
        assertTrue(library().themes.isEmpty())
        fake.status = NanoHTTPD.Response.Status.OK
        fake.library(2, record("dawn", 1, 2))
        assertEquals(ThemeSyncOutcome.SKIPPED, runBlocking { sync.syncThemeLibrary() })
        // The event shows the server has a library: it is fetched despite the wait.
        sync.onThemesUpdatedEvent()
        waitFor { library().themes.isNotEmpty() }
        assertEquals(listOf("dawn"), library().themes.map { it.id })
    }

    @Test
    fun `themes made on a standalone kiosk survive an older server's 404`() = runBlocking {
        val store = com.swonal.kiosk.db.DbThemeLibraryStore(db)
        val mine = com.swonal.kiosk.theme.LibraryThemeRecord("mine", 1, "Mine", "", pack("mine", 1), false, "2026-12-12T11:00:00.000Z", 0L)
        store.put(mine) { _, _ -> com.swonal.kiosk.theme.ThemePutDecision.Create }
        fake.status = NanoHTTPD.Response.Status.NOT_FOUND
        assertEquals(ThemeSyncOutcome.UNSUPPORTED, sync.syncThemeLibrary())
        assertEquals(listOf("mine"), library().themes.map { it.id })
        assertTrue(changes.isEmpty())
    }

    @Test
    fun `a hanging theme fetch never holds up a sync`() {
        fake.library(1, record("dawn", 1, 1))
        fake.themesDelayMs = 3_000L
        val started = System.currentTimeMillis()
        runBlocking {
            assertTrue(sync.syncNow().isSuccess)
            assertTrue(sync.syncNow().isSuccess)
        }
        assertTrue(System.currentTimeMillis() - started < 2_500L, "syncNow waited for the theme fetch")
        // One fetch in flight; the second sync's request runs once after it, not alongside.
        waitFor(10_000L) { library().themes.isNotEmpty() }
        waitFor(10_000L) { themeGets() == 2 }
        Thread.sleep(300)
        assertEquals(2, themeGets())
    }

    @Test
    fun `a burst of themes_updated events is one fetch`() {
        fake.library(1, record("dawn", 1, 1))
        repeat(24) { sync.onThemesUpdatedEvent(); Thread.sleep(5) }
        waitFor { library().themes.isNotEmpty() }
        Thread.sleep(400)
        assertEquals(1, themeGets())
        assertEquals(listOf(1L), changes)
    }

    @Test
    fun `standalone mode never asks`() = runBlocking {
        prefs.syncMode = SyncMode.STANDALONE
        assertEquals(ThemeSyncOutcome.SKIPPED, sync.syncThemeLibrary(force = true))
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun `every synced pack is re-validated by this kiosk's codec before it is listed as usable`() = runBlocking {
        // The server stored a pack this kiosk rejects (a white canvas in the dark variant).
        fake.library(2, record("dawn", 1, 1), record("snow", 1, 2, json = pack("snow", 1, canvas = "#FFFFFF")))
        sync.syncThemeLibrary()
        val entries = library().themes.mapNotNull { ThemeLibraryEntry.of(it) }
        val snow = entries.single { it.id == "snow" }
        assertNull(snow.pack)
        assertTrue(snow.error!!.contains("dark: canvas is too light for a dark variant"), snow.error)
        assertEquals("dawn", entries.single { it.id == "dawn" }.pack!!.id)
        // A profile that chose it shows Classic.
        assertEquals("classic", ThemeChoices.resolve("snow", entries).id)
        assertEquals("dawn", ThemeChoices.resolve("dawn", entries).id)
    }

    @Test
    fun `parses only entries it can use and skips malformed ones`() {
        val parsed = CloudSyncManager.parseThemeLibrary(
            """{"revision":7,"themes":[${record("ok", 1, 1)},{"id":"no-version","deleted":false,"json":"{}"},
               {"id":"live-without-json","version":1,"deleted":false,"json":null},"junk",${record("ok", 2, 2)}]}"""
        )!!
        assertEquals(7L, parsed.first)
        assertEquals(listOf("ok" to 1), parsed.second.map { it.id to it.version })
        assertNull(CloudSyncManager.parseThemeLibrary("""{"revision":"7","themes":[]}"""))
        assertNull(CloudSyncManager.parseThemeLibrary("[]"))
    }
}
