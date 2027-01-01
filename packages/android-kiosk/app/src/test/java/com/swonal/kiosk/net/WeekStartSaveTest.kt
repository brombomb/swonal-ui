package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import androidx.sqlite.execSQL
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.server.EmbeddedSwonalServer
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.IsoTime
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.Calendar
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Week Starts On saves: the last tap wins, and only the profile the row was drawn for is changed. */
class WeekStartSaveTest {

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

    private fun testContext(dir: File): Context {
        val prefs = MemoryPrefs()
        return object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getApplicationContext(): Context = this
        }
    }

    private val seedJson = """
        {
          "users": [ { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" } ],
          "exercises": []
        }
    """.trimIndent()

    private fun withRepo(body: suspend (repo: SwonalRepository) -> Unit) {
        val tempDir = Files.createTempDirectory("swonal-week-start-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repo = SwonalRepository(
            prefs = SwonalPreferences(testContext(tempDir)),
            scope = scope,
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:9" },
                scope = scope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = seedJson,
            secretCipherOverride = PlaintextTestCipher
        )
        try {
            runBlocking {
                repo.localEngine.initialize(seedJson, includeDemoUsersAndRoutines = false)
                repo.refreshAppState()
                body(repo)
            }
        } finally {
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `quick taps store the last choice`() = withRepo { repo ->
        val uid = repo.uiStateFlow.value.activeUser!!.id
        val taps = 40
        val done = CountDownLatch(taps)
        // Alternate Sunday/Monday, ending on Monday; the saves run concurrently on the IO scope.
        for (i in 0 until taps) {
            val day = if (i % 2 == 0) Calendar.SUNDAY else Calendar.MONDAY
            repo.setWeekStart(uid, day) { done.countDown() }
        }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertEquals(Calendar.MONDAY, repo.localEngine.listUsers().first { it.id == uid }.weekStart)
        assertEquals(Calendar.MONDAY, repo.uiStateFlow.value.activeUser?.weekStart)
        assertNull(repo.pendingWeekStartChoice(uid))
    }

    @Test
    fun `a stored choice is retired so it can't overwrite a later change`() = withRepo { repo ->
        val uid = repo.uiStateFlow.value.activeUser!!.id
        val done = CountDownLatch(2)
        repo.setWeekStart(uid, Calendar.SUNDAY) { done.countDown() }
        repo.setWeekStart(uid, Calendar.MONDAY) { done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(Calendar.MONDAY, repo.localEngine.listUsers().first { it.id == uid }.weekStart)
        // Nothing is left for a queued save to replay once the latest tap is stored.
        assertNull(repo.pendingWeekStartChoice(uid))
        // A later write to the profile (e.g. PATCH /users) stands.
        repo.localEngine.updateUser(uid, weekStart = Calendar.SATURDAY)
        assertEquals(Calendar.SATURDAY, repo.localEngine.listUsers().first { it.id == uid }.weekStart)
    }

    @Test
    fun `a refresh publishes the newest revision of each profile`() = withRepo { repo ->
        val uid = repo.uiStateFlow.value.activeUser!!.id
        val base = repo.localEngine.listUsers().first { it.id == uid }
        fun at(day: Int, revMs: Long) = base.copy(weekStart = day, updatedAt = IsoTime.formatUtc(revMs))
        // The refresh read Sunday (revision 1000); a save then put Monday (2000) on screen.
        val readSunday = listOf(at(Calendar.SUNDAY, 1_000))
        val onScreenMonday = listOf(at(Calendar.MONDAY, 2_000))
        val saving = setOf(uid)
        assertEquals(Calendar.MONDAY, repo.mergeRefreshedUsers(readSunday, onScreenMonday, saving).single().weekStart)
        // With no save published during the read, the database row is published, even an older one.
        assertEquals(Calendar.SUNDAY, repo.mergeRefreshedUsers(readSunday, onScreenMonday, emptySet()).single().weekStart)
        // The refresh read a later winner (Saturday, 3000), e.g. a newer sync write: it's published,
        // although the Monday save reached the screen after the refresh started.
        val readSaturday = listOf(at(Calendar.SATURDAY, 3_000))
        assertEquals(Calendar.SATURDAY, repo.mergeRefreshedUsers(readSaturday, onScreenMonday, saving).single().weekStart)
        // A tie takes the database row.
        assertEquals(Calendar.SUNDAY, repo.mergeRefreshedUsers(readSunday, listOf(at(Calendar.MONDAY, 1_000)), saving).single().weekStart)

        // Saves back to back (same millisecond or not) get strictly newer revisions, so a refresh
        // that read Sunday just before a Monday save can't tie with it and keep Sunday.
        repo.localEngine.updateUser(uid, weekStart = Calendar.SUNDAY)
        val readBeforeSave = repo.localEngine.listUsers()
        val saved = repo.localEngine.updateUser(uid, weekStart = Calendar.MONDAY)!!
        assertTrue(
            IsoTime.parseUtcMs(saved.updatedAt) > IsoTime.parseUtcMs(readBeforeSave.first { it.id == uid }.updatedAt)
        )
        assertEquals(Calendar.MONDAY, repo.mergeRefreshedUsers(readBeforeSave, listOf(saved), saving).first { it.id == uid }.weekStart)
        var last = IsoTime.parseUtcMs(saved.updatedAt)
        repeat(20) { i ->
            val next = IsoTime.parseUtcMs(repo.localEngine.updateUser(uid, weekStart = Calendar.SUNDAY + i % 2)!!.updatedAt)
            assertTrue(next > last)
            last = next
        }

        // A save's callback that runs after a refresh already published a newer row (Monday saved,
        // then a later sync winner Saturday is refreshed in, then Monday's callback publishes):
        // the older Monday doesn't replace Saturday on screen or in the cache.
        val mondaySave = repo.localEngine.updateUser(uid, weekStart = Calendar.MONDAY)!!
        repo.localEngine.updateUser(uid, weekStart = Calendar.SATURDAY)
        repo.refreshAppState()
        assertEquals(Calendar.SATURDAY, repo.uiStateFlow.value.activeUser?.weekStart)
        repo.updateUserInState(mondaySave)
        assertEquals(Calendar.SATURDAY, repo.uiStateFlow.value.activeUser?.weekStart)
        repo.refreshAppState()
        assertEquals(Calendar.SATURDAY, repo.uiStateFlow.value.activeUser?.weekStart)
        // A newer save still publishes.
        repo.updateUserInState(repo.localEngine.updateUser(uid, weekStart = Calendar.SUNDAY)!!)
        assertEquals(Calendar.SUNDAY, repo.uiStateFlow.value.activeUser?.weekStart)

        // Any other profile update goes through the same guard: a theme change whose callback is
        // delayed past a newer Monday save and a refresh doesn't put Sunday (or the old theme) back.
        val themeBefore = repo.uiStateFlow.value.activeUser!!.themeMode
        val delayedTheme = repo.localEngine.updateUser(uid, themeMode = if (themeBefore == "light") "dark" else "light")!!
        val mondayAfter = repo.localEngine.updateUser(uid, weekStart = Calendar.MONDAY)!!
        repo.refreshAppState()
        repo.updateUserInState(delayedTheme)
        assertEquals(Calendar.MONDAY, repo.uiStateFlow.value.activeUser?.weekStart)
        assertEquals(mondayAfter.updatedAt, repo.uiStateFlow.value.activeUser?.updatedAt)
        // The theme change itself is in the newer row, so it isn't lost.
        assertEquals(delayedTheme.themeMode, repo.uiStateFlow.value.activeUser?.themeMode)

        // End to end: a save, then a refresh, shows (and caches) what the database holds.
        val done = CountDownLatch(1)
        repo.setWeekStart(uid, Calendar.MONDAY) { done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        repo.refreshAppState()
        assertEquals(Calendar.MONDAY, repo.uiStateFlow.value.activeUser?.weekStart)
    }

    @Test
    fun `a refresh that read before a PATCH doesn't put the older row back`() = withRepo { repo ->
        val uid = repo.uiStateFlow.value.activeUser!!.id
        repo.localEngine.updateUser(uid, weekStart = Calendar.SUNDAY)
        repo.refreshAppState()
        // Refresh A reads Sunday and pauses before it publishes; later refreshes run straight through.
        // A stays paused until the test releases it (always, in the finally below): a timed wait could
        // let A publish before the PATCH, and the test would pass without the race it's here for.
        val first = AtomicBoolean(true)
        val aRead = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        repo.afterRefreshSnapshotForTest = {
            if (first.getAndSet(false)) {
                aRead.countDown()
                releaseA.await()
            }
        }
        // The server notes each request as activity; SystemClock isn't available in unit tests.
        val clockBefore = IdleActivityTracker.clock
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
        val mediaDir = Files.createTempDirectory("swonal-week-start-media-").toFile()
        val server = EmbeddedSwonalServer(
            repo = repo,
            hostname = "127.0.0.1", port = 0,
            mediaDir = mediaDir,
            webAssetOpener = { null },
            mediaAssetOpener = { null }
        )
        server.startServer()
        try {
            val refreshA = Thread { runBlocking { repo.refreshAppState() } }.apply { start() }
            assertTrue(aRead.await(5, TimeUnit.SECONDS))
            // PATCH /api/users/:id saves Saturday and runs its own refresh, which publishes Saturday.
            val http = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
            http.newCall(
                Request.Builder().url("http://127.0.0.1:${server.listeningPort}/api/users/$uid")
                    .patch("""{"weekStart":7}""".toRequestBody("application/json".toMediaType()))
                    .build()
            ).execute().use { assertEquals(200, it.code, it.body?.string()) }
            assertEquals(Calendar.SATURDAY, repo.uiStateFlow.value.activeUser?.weekStart)
            // A is still holding its Sunday snapshot, so it publishes after the PATCH.
            assertTrue(refreshA.isAlive, "refresh A published before the PATCH")
            // A then publishes its Sunday snapshot: it must not replace the saved Saturday.
            releaseA.countDown()
            refreshA.join(10_000)
            assertFalse(refreshA.isAlive, "refresh A didn't finish")
            assertEquals(Calendar.SATURDAY, repo.localEngine.listUsers().first { it.id == uid }.weekStart)
            assertEquals(Calendar.SATURDAY, repo.uiStateFlow.value.activeUser?.weekStart)
        } finally {
            releaseA.countDown()
            repo.afterRefreshSnapshotForTest = null
            server.stopServer()
            mediaDir.deleteRecursively()
            IdleActivityTracker.clock = clockBefore
        }
    }

    @Test
    fun `a late save callback doesn't hide a newer save from a refresh`() = withRepo { repo ->
        val uid = repo.uiStateFlow.value.activeUser!!.id
        // Save A takes sequence n+1 and pauses; a refresh then marks n+1 and reads A's row. Save B
        // takes n+2 and is noted first; A's callback is noted last with its lower sequence.
        val mark = repo.userSaveMark()
        val a = mark + 1
        val b = mark + 2
        repo.noteUserSaved(uid, b)
        repo.noteUserSaved(uid, a)
        // The refresh that marked A's sequence must still see B as saved during its read, or it
        // would put A's older row back over B.
        assertTrue(uid in repo.usersSavedSince(a))
    }

    @Test
    fun `a save after the clock moves back is still the newest revision`() = withRepo { repo ->
        val uid = repo.uiStateFlow.value.activeUser!!.id
        // The stored row (and the screen) carry a time a day ahead of the clock, as after the device
        // clock is set back.
        val ahead = System.currentTimeMillis() + 24L * 60 * 60 * 1000
        repo.localDb.withDb { c ->
            c.execSQL("UPDATE users SET week_start = 1, updated_at_ms = $ahead, updated_at = '${IsoTime.formatUtc(ahead)}' WHERE id = '$uid'")
        }
        repo.refreshAppState()
        assertEquals(Calendar.SUNDAY, repo.uiStateFlow.value.activeUser?.weekStart)

        // A profile edit through the same path as PATCH /api/users/:id, then a refresh: shown.
        val saved = repo.localEngine.updateUser(uid, weekStart = Calendar.MONDAY)!!
        assertTrue(IsoTime.parseUtcMs(saved.updatedAt) > ahead)
        repo.refreshAppState()
        assertEquals(Calendar.MONDAY, repo.uiStateFlow.value.activeUser?.weekStart)

        // Other profile writes (demo video here) also move the revision forward, never back, so the
        // next edit still wins over the screen.
        repo.localDb.setDemoPip(uid, false)
        repo.localEngine.updateUser(uid, weekStart = Calendar.SATURDAY)
        repo.refreshAppState()
        assertEquals(Calendar.SATURDAY, repo.uiStateFlow.value.activeUser?.weekStart)
    }

    @Test
    fun `a refresh picks the copy the database would`() = withRepo { repo ->
        val uid = repo.uiStateFlow.value.activeUser!!.id
        val t1 = 1_700_000_000_000L
        val t2 = t1 + 1_000
        val t3 = t1 + 2_000
        // A row whose updated_at_ms moved without updated_at (an older demo video write, or a
        // backup holding one): its revision is updated_at_ms, the one sync and restore compare.
        repo.localDb.withDb { c ->
            c.execSQL("UPDATE users SET week_start = 7, updated_at_ms = $t3, updated_at = '${IsoTime.formatUtc(t1)}' WHERE id = '$uid'")
        }
        val read = repo.localEngine.listUsers()
        assertEquals(IsoTime.formatUtc(t3), read.first { it.id == uid }.updatedAt)
        // A save at t2 on screen during the read doesn't hide the newer t3 row.
        val onScreen = read.map { if (it.id == uid) it.copy(weekStart = Calendar.MONDAY, updatedAt = IsoTime.formatUtc(t2)) else it }
        assertEquals(Calendar.SATURDAY, repo.mergeRefreshedUsers(read, onScreen, setOf(uid)).first { it.id == uid }.weekStart)
        repo.refreshAppState()
        assertEquals(Calendar.SATURDAY, repo.uiStateFlow.value.activeUser?.weekStart)

        // The database moves to an older revision without a save here (as a first sync import
        // replaces an untouched local profile): the next refresh shows it, not the newer copy on screen.
        repo.localDb.withDb { c ->
            c.execSQL("UPDATE users SET week_start = 2, updated_at_ms = $t1, updated_at = '${IsoTime.formatUtc(t1)}' WHERE id = '$uid'")
        }
        repo.refreshAppState()
        assertEquals(Calendar.MONDAY, repo.uiStateFlow.value.activeUser?.weekStart)
        assertEquals(IsoTime.formatUtc(t1), repo.uiStateFlow.value.activeUser?.updatedAt)

        // A demo video write keeps both fields in step.
        repo.localDb.setDemoPip(uid, false)
        val row = repo.localDb.withDb { c ->
            c.prepare("SELECT updated_at, updated_at_ms FROM users WHERE id = '$uid'").useStmt { s ->
                s.step(); s.getText(0) to s.getLong(1)
            }
        }
        assertEquals(IsoTime.formatUtc(row.second), row.first)
    }

    @Test
    fun `a save for a profile that is not active is refused and still completes`() = withRepo { repo ->
        val uid = repo.uiStateFlow.value.activeUser!!.id
        val before = repo.localEngine.listUsers().first { it.id == uid }.weekStart
        val done = CountDownLatch(2)
        repo.setWeekStart("someone-else", Calendar.MONDAY) { done.countDown() }
        repo.setWeekStart(null, Calendar.MONDAY) { done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(before, repo.localEngine.listUsers().first { it.id == uid }.weekStart)
    }
}
