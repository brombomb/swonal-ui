package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import androidx.sqlite.execSQL
import com.swonal.kiosk.util.IsoTime
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.Calendar
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
        assertEquals(Calendar.MONDAY, repo.mergeRefreshedUsers(readSunday, onScreenMonday).single().weekStart)
        // The refresh read a later winner (Saturday, 3000), e.g. a newer sync write: it's published,
        // although the Monday save reached the screen after the refresh started.
        val readSaturday = listOf(at(Calendar.SATURDAY, 3_000))
        assertEquals(Calendar.SATURDAY, repo.mergeRefreshedUsers(readSaturday, onScreenMonday).single().weekStart)
        // A tie takes the database row.
        assertEquals(Calendar.SUNDAY, repo.mergeRefreshedUsers(readSunday, listOf(at(Calendar.MONDAY, 1_000))).single().weekStart)

        // Saves back to back (same millisecond or not) get strictly newer revisions, so a refresh
        // that read Sunday just before a Monday save can't tie with it and keep Sunday.
        repo.localEngine.updateUser(uid, weekStart = Calendar.SUNDAY)
        val readBeforeSave = repo.localEngine.listUsers()
        val saved = repo.localEngine.updateUser(uid, weekStart = Calendar.MONDAY)!!
        assertTrue(
            IsoTime.parseUtcMs(saved.updatedAt) > IsoTime.parseUtcMs(readBeforeSave.first { it.id == uid }.updatedAt)
        )
        assertEquals(Calendar.MONDAY, repo.mergeRefreshedUsers(readBeforeSave, listOf(saved)).first { it.id == uid }.weekStart)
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
