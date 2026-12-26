package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.WsInboundMessage
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A state refresh reads the daemon link before its suspending reads and must not write that early
 * read back over a server daemon_status that arrived meanwhile. Server mode with no local daemon
 * link, so only the server's status decides the link.
 */
class RefreshDaemonStatusTest {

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

    /** A server-mode repository, not started: no socket, and its local daemon link stays down. */
    private fun withRepo(body: suspend (SwonalRepository) -> Unit) {
        val tempDir = Files.createTempDirectory("swonal-refresh-daemon-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefs = SwonalPreferences(testContext(tempDir)).also {
            it.syncMode = SyncMode.SERVER_SYNC
            it.syncServerUrl = "http://127.0.0.1:9"
        }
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
        try {
            runBlocking { body(repo) }
        } finally {
            runCatching { repo.stop() }
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `a state refresh keeps a daemon link the server reported up while it read the app state`() = withRepo { repo ->
        repo.refreshAppState()
        assertFalse(repo.uiStateFlow.value.daemonConnected, "the daemon link read up before the server said so")
        val ran = AtomicBoolean(false)
        repo.afterRefreshSnapshotForTest = {
            repo.afterRefreshSnapshotForTest = null
            repo.handleServerMessageForTest(WsInboundMessage.DaemonStatus(connected = true))
            assertTrue(repo.uiStateFlow.value.daemonConnected)
            ran.set(true)
        }
        repo.refreshAppState()
        assertTrue(ran.get(), "the server's status did not land inside the refresh")
        assertTrue(repo.uiStateFlow.value.daemonConnected, "the refresh put back the daemon link as down")
    }

    @Test
    fun `a state refresh keeps a daemon link the server reported down while it read the app state`() = withRepo { repo ->
        repo.handleServerMessageForTest(WsInboundMessage.DaemonStatus(connected = true))
        assertTrue(repo.uiStateFlow.value.daemonConnected)
        val ran = AtomicBoolean(false)
        repo.afterRefreshSnapshotForTest = {
            repo.afterRefreshSnapshotForTest = null
            repo.handleServerMessageForTest(WsInboundMessage.DaemonStatus(connected = false))
            assertFalse(repo.uiStateFlow.value.daemonConnected)
            ran.set(true)
        }
        repo.refreshAppState()
        assertTrue(ran.get(), "the server's status did not land inside the refresh")
        assertFalse(repo.uiStateFlow.value.daemonConnected, "the refresh put back the daemon link as up")
    }

    @Test
    fun `exercise media refresh preserves a lock acquired after import`() = withRepo { repo ->
        repo.refreshAppState()
        val exerciseId = repo.uiStateFlow.value.exercises.first().id
        repo.localEngine.configureAuth(enabled = true, passcode = "2468", trustLocalhost = false)
        repo.bootstrapAndConnect()
        assertTrue(repo.uiStateFlow.value.authRequired)
        repo.localDb.updateExercise(exerciseId, mediaUrl = "/media/test.mp4", updateMediaUrl = true)
        repo.refreshExerciseMedia()
        assertTrue(repo.uiStateFlow.value.authRequired)
        assertEquals("/media/test.mp4", repo.uiStateFlow.value.exercises.first { it.id == exerciseId }.mediaUrl)
    }

}
