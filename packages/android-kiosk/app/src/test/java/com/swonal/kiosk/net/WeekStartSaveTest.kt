package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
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
    fun `a refresh that read the users before a save can't undo it`() = withRepo { repo ->
        val uid = repo.uiStateFlow.value.activeUser!!.id
        repo.localEngine.updateUser(uid, weekStart = Calendar.SUNDAY)
        repo.refreshAppState()
        // A refresh reads the users (Sunday) ...
        val readSeq = repo.currentUserWriteSeq()
        val staleUsers = repo.localEngine.listUsers()
        // ... then the save commits Monday before the refresh publishes.
        val done = CountDownLatch(1)
        repo.setWeekStart(uid, Calendar.MONDAY) { done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(Calendar.SUNDAY, staleUsers.first { it.id == uid }.weekStart)
        val published = repo.mergeRefreshedUsers(staleUsers, repo.uiStateFlow.value.users, readSeq)
        assertEquals(Calendar.MONDAY, published.first { it.id == uid }.weekStart)
        // A refresh that read after the save takes what it read.
        val laterRead = repo.currentUserWriteSeq()
        assertEquals(staleUsers, repo.mergeRefreshedUsers(staleUsers, repo.uiStateFlow.value.users, laterRead))
        // And a real refresh leaves the saved day on screen.
        repo.refreshAppState()
        assertEquals(Calendar.MONDAY, repo.uiStateFlow.value.activeUser?.weekStart)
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
