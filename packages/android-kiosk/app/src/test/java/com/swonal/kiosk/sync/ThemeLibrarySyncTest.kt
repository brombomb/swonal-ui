package com.swonal.kiosk.sync

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.themeLibrarySnapshot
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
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
        val requests = CopyOnWriteArrayList<String>()
        val ifNoneMatch = CopyOnWriteArrayList<String?>()

        override fun serve(session: IHTTPSession): Response {
            requests += "${session.method} ${session.uri}"
            if (session.uri != "/api/themes") return newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", "{}")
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
        return """{"id":"$id","version":$version,"name":"${id.replaceFirstChar { it.uppercase() }}","author":"Kevin","updatedAt":"2026-12-12T10:00:00.000Z","deleted":$deleted,"revision":$revision,"json":$jsonField}"""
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
            elapsedMs = { clockMs }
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
