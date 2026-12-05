package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import androidx.sqlite.execSQL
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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The first Free Lift set makes a session for itself and makes it active. If that set then fails,
 * the session stays active (it is not deleted: sync may already have copied it), and the next set
 * goes into it rather than starting another one.
 */
class FreeLiftFirstSetFailureTest {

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
          "exercises": [
            { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
          ]
        }
    """.trimIndent()

    /** A repository on an in-memory DB seeded with Alex and Bench Press; [effects] collects its effects. */
    private fun withRepo(
        setupPrefs: (SwonalPreferences) -> Unit = {},
        body: suspend (repo: SwonalRepository, effects: List<KioskEffect>) -> Unit
    ) {
        val tempDir = Files.createTempDirectory("swonal-free-lift-first-set-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefs = SwonalPreferences(testContext(tempDir)).also(setupPrefs)
        val repo = SwonalRepository(
            prefs = prefs,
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
        val effects = CopyOnWriteArrayList<KioskEffect>()
        val collector = scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            repo.effectsFlow.collect { effects += it }
        }
        try {
            runBlocking {
                repo.localEngine.initialize(seedJson, includeDemoUsersAndRoutines = false)
                repo.refreshAppState()
                body(repo, effects)
            }
        } finally {
            collector.cancel()
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    /** Waits for the first message shown and returns it. */
    private suspend fun awaitMessage(effects: List<KioskEffect>): String = withTimeout(5_000) {
        var found: String? = null
        while (found == null) {
            found = effects.filterIsInstance<KioskEffect.ShowMessage>().firstOrNull()?.message
            if (found == null) delay(20)
        }
        found
    }

    private suspend fun awaitSetCount(repo: SwonalRepository, count: Int) = withTimeout(5_000) {
        while (repo.localEngine.listSessions(null).sumOf { it.setLogs.size } < count) delay(20)
    }

    @Test
    fun `a refused first set keeps its session active and the next set goes into it`() = withRepo { repo, effects ->
        // The selected profile is deleted under the kiosk (its UI still shows Alex as active).
        val sam = repo.localEngine.createUser("Sam")
        assertTrue(repo.localEngine.deleteUser("u-alex"))
        assertEquals("u-alex", repo.uiStateFlow.value.activeUser?.id)
        assertNull(repo.uiStateFlow.value.sessionState.activeSessionId)

        repo.logCompletedSet(5) // first set: makes the session, then is refused
        assertTrue("userId" in awaitMessage(effects), "the refusal is shown")
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId
        assertNotNull(sessionId)
        assertEquals(sessionId, repo.localEngine.getSessionState().activeSessionId)
        assertEquals(listOf(sessionId to 0), repo.localEngine.listSessions(null).map { it.id to it.setLogs.size })

        // Sam's set goes into that session, not a new one.
        repo.refreshAppState()
        repo.switchUser(sam.id)
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != sam.id) delay(20) }
        repo.logCompletedSet(6)
        awaitSetCount(repo, 1)
        val sessions = repo.localEngine.listSessions(null)
        assertEquals(listOf(sessionId), sessions.map { it.id })
        assertEquals(sam.id, sessions.single().setLogs.single().userId)
    }

    @Test
    fun `a first set saved before a later step fails keeps its session active for the next set`() = withRepo { repo, effects ->
        // Work In with Taylor: after Alex's set is saved, rotation writes Taylor as the active lifter.
        val taylor = repo.localEngine.createUser("Taylor")
        repo.localEngine.setPartnerMode(true, listOf("u-alex", taylor.id))
        repo.refreshAppState()
        // That write fails (after the set is committed in its own transaction).
        repo.localEngine.db.withTx { c ->
            c.execSQL(
                "CREATE TRIGGER fail_rotation BEFORE INSERT ON app_settings " +
                    "WHEN NEW.key = 'active_user_id' AND NEW.value_json LIKE '%${taylor.id}%' " +
                    "BEGIN SELECT RAISE(ABORT, 'rotation failed'); END"
            )
        }

        repo.logCompletedSet(5)
        awaitMessage(effects) // the failure is reported (its text depends on the SQLite driver)
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId
        assertNotNull(sessionId, "the session holding the saved set stays active")
        assertEquals(sessionId, repo.localEngine.getSessionState().activeSessionId)
        assertEquals(listOf(1), repo.localEngine.listSessions(null).map { it.setLogs.size })

        // The next set goes into the same session, not a new one.
        repo.localEngine.db.withTx { c -> c.execSQL("DROP TRIGGER fail_rotation") }
        repo.logCompletedSet(6)
        awaitSetCount(repo, 2)
        val sessions = repo.localEngine.listSessions(null)
        assertEquals(listOf(sessionId), sessions.map { it.id })
        assertEquals(2, sessions.single().setLogs.size)
    }
}
