package com.swonal.kiosk.server

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.net.KioskUiState
import com.swonal.kiosk.net.LocalDaemonFailSafeClient
import com.swonal.kiosk.net.SwonalPreferences
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** PATCH /api/users/:id/demo-pip on the kiosk's own server changes the lifter in the URL. */
class DemoPipRouteTest {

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
          "users": [
            { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" },
            { "id": "u-sam", "name": "Sam", "avatarColor": "#EF4444", "weightUnit": "LB" },
            { "id": "u-gone", "name": "Gone", "avatarColor": "#22C55E", "weightUnit": "LB" }
          ],
          "exercises": []
        }
    """.trimIndent()

    @Test
    fun `it sets the lifter in the URL, and the screen only for the active lifter`() {
        val tempDir = Files.createTempDirectory("swonal-demo-pip-route-test-").toFile()
        val mediaDir = Files.createTempDirectory("swonal-demo-pip-route-media-").toFile()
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
        val broadcasts = LinkedBlockingQueue<JsonObject>()
        // The server notes each request as activity; SystemClock isn't available in unit tests.
        val clockBefore = IdleActivityTracker.clock
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
        var server: EmbeddedSwonalServer? = null
        try {
            runBlocking {
                repo.localEngine.initialize(seedJson, includeDemoUsersAndRoutines = false)
                repo.refreshAppState()
            }
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                repo.wsBroadcastFlow.collect { text ->
                    val obj = SwonalJson.parseToJsonElement(text).jsonObject
                    if (obj["type"]?.jsonPrimitive?.content == "demo_pip_updated") broadcasts += obj
                }
            }
            val active = repo.uiStateFlow.value.activeUser!!.id
            val other = listOf("u-alex", "u-sam").first { it != active }
            assertTrue(repo.uiStateFlow.value.showDemoPip)

            val port = EmbeddedSwonalServer(
                repo = repo,
                hostname = "127.0.0.1", port = 0,
                mediaDir = mediaDir,
                webAssetOpener = { null },
                mediaAssetOpener = { null }
            ).also { server = it; it.startServer() }.listeningPort
            val http = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
            fun patch(uid: String, enabled: Boolean): Int = http.newCall(
                Request.Builder().url("http://127.0.0.1:$port/api/users/$uid/demo-pip")
                    .patch("""{"enabled":$enabled}""".toRequestBody("application/json".toMediaType()))
                    .build()
            ).execute().use { it.code }

            // Another lifter's setting: stored for them and broadcast with their id; the active
            // lifter's setting and the screen are left alone.
            assertEquals(200, patch(other, false))
            val otherEvent = broadcasts.poll(5, TimeUnit.SECONDS)!!
            assertEquals(other, otherEvent["userId"]!!.jsonPrimitive.content)
            assertFalse(otherEvent["enabled"]!!.jsonPrimitive.boolean)
            runBlocking {
                assertFalse(repo.localEngine.getDemoPip(other))
                assertTrue(repo.localEngine.getDemoPip(active))
            }
            assertTrue(repo.uiStateFlow.value.showDemoPip)

            // The active lifter's: stored, broadcast, and on screen.
            assertEquals(200, patch(active, false))
            assertEquals(active, broadcasts.poll(5, TimeUnit.SECONDS)!!["userId"]!!.jsonPrimitive.content)
            runBlocking { assertFalse(repo.localEngine.getDemoPip(active)) }
            assertFalse(repo.uiStateFlow.value.showDemoPip)

            // A locked kiosk refuses the change: nothing stored, shown or broadcast.
            val field = SwonalRepository::class.java.getDeclaredField("_uiStateFlow").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val state = field.get(repo) as MutableStateFlow<KioskUiState>
            state.update { it.copy(authRequired = true) }
            assertEquals(403, patch(active, true))
            runBlocking { assertFalse(repo.localEngine.getDemoPip(active)) }
            assertFalse(repo.uiStateFlow.value.showDemoPip)
            assertEquals(null, broadcasts.poll(300, TimeUnit.MILLISECONDS))
            state.update { it.copy(authRequired = false) }

            // An unknown or deleted profile is not found, and nothing is broadcast.
            assertEquals(404, patch("u-nobody", true))
            runBlocking { assertTrue(repo.localEngine.deleteUser("u-gone")) }
            assertEquals(404, patch("u-gone", true))
            assertEquals(null, broadcasts.poll(300, TimeUnit.MILLISECONDS))
            assertFalse(repo.uiStateFlow.value.showDemoPip)
        } finally {
            server?.stopServer()
            IdleActivityTracker.clock = clockBefore
            scope.cancel()
            tempDir.deleteRecursively()
            mediaDir.deleteRecursively()
        }
    }
}
