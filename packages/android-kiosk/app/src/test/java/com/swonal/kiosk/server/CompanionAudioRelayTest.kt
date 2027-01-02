package com.swonal.kiosk.server

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioManager
import com.swonal.kiosk.audio.DeviceVolumeController
import com.swonal.kiosk.audio.StreamVolumes
import com.swonal.kiosk.audio.SwonalSoundEngine
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.net.SwonalPreferences
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class CompanionAudioRelayTest {

    init {
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
    }

    private class FakeStreamVolumes(
        initialMusic: Int = 10,
        private val maxMusic: Int = 15,
        private val maxSystem: Int = 7
    ) : StreamVolumes {
        private val values = mutableMapOf(
            AudioManager.STREAM_MUSIC to initialMusic,
            AudioManager.STREAM_SYSTEM to 5,
            AudioManager.STREAM_ALARM to 0
        )

        override fun maxIndex(stream: Int): Int = when (stream) {
            AudioManager.STREAM_MUSIC -> maxMusic
            AudioManager.STREAM_SYSTEM -> maxSystem
            AudioManager.STREAM_ALARM -> 7
            else -> 15
        }

        override fun index(stream: Int): Int = values[stream] ?: 0

        override fun setIndex(stream: Int, index: Int) {
            values[stream] = index
        }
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
            override fun apply() {
                if (clearAll) data.clear()
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
            }
        }
    }

    private fun testContext(dir: File): Context {
        val prefs = InMemorySharedPreferences()
        return object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getApplicationContext(): Context = this
        }
    }

    private fun withServer(
        attachAudio: Boolean = true,
        block: (
            repo: SwonalRepository,
            server: EmbeddedSwonalServer,
            controller: DeviceVolumeController,
            volumes: FakeStreamVolumes,
            client: OkHttpClient,
            baseUrl: String
        ) -> Unit
    ) {
        val dir = Files.createTempDirectory("swonal-audio-relay-test").toFile()
        val ctx = testContext(dir)
        val prefs = SwonalPreferences(ctx)
        val volumes = FakeStreamVolumes(initialMusic = 10)
        val controller = DeviceVolumeController(volumes, prefs).apply { restore() }
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repo = SwonalRepository(
            prefs = prefs,
            scope = testScope,
            localDbPath = ":memory:",
            mediaRootDir = dir,
            secretCipherOverride = PlaintextTestCipher
        )
        if (attachAudio) {
            repo.kioskAudioController = object : SwonalRepository.KioskAudioController {
                override fun isKioskMuted(): Boolean = controller.state.value.isSilent
                override fun isSilentHold(): Boolean = controller.state.value.silentHold
                override suspend fun setKioskMuted(muted: Boolean?): SwonalRepository.KioskMuteResult {
                    val cur = controller.state.value
                    if (cur.silentHold) {
                        return SwonalRepository.KioskMuteResult(
                            supported = true,
                            kioskMuted = true,
                            silentHold = true,
                            changed = false
                        )
                    }
                    val before = cur.isSilent
                    if (muted == null) controller.toggleMute() else controller.setMuted(muted)
                    val after = controller.state.value
                    if (after.isSilent != before) {
                        repo.broadcastKioskAudioState(after.isSilent, after.silentHold)
                    }
                    return SwonalRepository.KioskMuteResult(
                        supported = true,
                        kioskMuted = after.isSilent,
                        silentHold = after.silentHold,
                        changed = after.isSilent != before
                    )
                }
            }
        }
        val server = EmbeddedSwonalServer(
            repo = repo,
            port = 0,
            mediaDir = File(dir, "media"),
            webAssetOpener = { null },
            mediaAssetOpener = { null }
        )
        server.startServer()
        val client = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()
        try {
            block(repo, server, controller, volumes, client, "http://127.0.0.1:${server.listeningPort}")
        } finally {
            server.stopServer()
            testScope.cancel()
            repo.localDb.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `kiosk-mute endpoint mutes, unmutes, toggles, and respects SilentModeHold`() = withServer { _, _, controller, volumes, client, baseUrl ->
        val jsonType = "application/json; charset=utf-8".toMediaType()

        // 1. /api/state exposes kioskMuted = false initially
        client.newCall(Request.Builder().url("$baseUrl/api/state").get().build()).execute().use { res ->
            assertEquals(200, res.code)
            val body = SwonalJson.parseToJsonElement(res.body!!.string()).jsonObject
            assertEquals(false, body["kioskMuted"]?.jsonPrimitive?.boolean)
        }

        // 2. Explicit mute preserves savedIndex (10) and sets stream to 0
        client.newCall(
            Request.Builder().url("$baseUrl/api/audio/kiosk-mute")
                .post("""{"muted":true}""".toRequestBody(jsonType)).build()
        ).execute().use { res ->
            assertEquals(200, res.code)
            val body = SwonalJson.parseToJsonElement(res.body!!.string()).jsonObject
            assertEquals(true, body["supported"]?.jsonPrimitive?.boolean)
            assertEquals(true, body["kioskMuted"]?.jsonPrimitive?.boolean)
            assertEquals(true, body["changed"]?.jsonPrimitive?.boolean)
        }
        assertEquals(0, volumes.index(AudioManager.STREAM_MUSIC))
        assertEquals(10, controller.state.value.savedIndex)

        // 3. Omitted body toggles back to unmuted (restores savedIndex = 10)
        client.newCall(
            Request.Builder().url("$baseUrl/api/audio/kiosk-mute")
                .post("""{}""".toRequestBody(jsonType)).build()
        ).execute().use { res ->
            assertEquals(200, res.code)
            val body = SwonalJson.parseToJsonElement(res.body!!.string()).jsonObject
            assertEquals(false, body["kioskMuted"]?.jsonPrimitive?.boolean)
            assertEquals(true, body["changed"]?.jsonPrimitive?.boolean)
        }
        assertEquals(10, volumes.index(AudioManager.STREAM_MUSIC))

        // 4. Invalid muted type -> 400
        client.newCall(
            Request.Builder().url("$baseUrl/api/audio/kiosk-mute")
                .post("""{"muted":"yes"}""".toRequestBody(jsonType)).build()
        ).execute().use { res ->
            assertEquals(400, res.code)
        }

        // 5. SilentModeHold prevents unmuting and preserves saved volume
        controller.setSilentHold(true)
        assertEquals(0, volumes.index(AudioManager.STREAM_MUSIC))
        client.newCall(
            Request.Builder().url("$baseUrl/api/audio/kiosk-mute")
                .post("""{"muted":false}""".toRequestBody(jsonType)).build()
        ).execute().use { res ->
            assertEquals(200, res.code)
            val body = SwonalJson.parseToJsonElement(res.body!!.string()).jsonObject
            assertEquals(true, body["kioskMuted"]?.jsonPrimitive?.boolean)
            assertEquals(true, body["silentHold"]?.jsonPrimitive?.boolean)
            assertEquals(false, body["changed"]?.jsonPrimitive?.boolean)
        }
        assertEquals(0, volumes.index(AudioManager.STREAM_MUSIC))
        assertEquals(10, controller.state.value.savedIndex)

        // Releasing SilentModeHold restores saved volume 10
        controller.setSilentHold(false)
        assertEquals(10, volumes.index(AudioManager.STREAM_MUSIC))
    }

    @Test
    fun `kiosk-mute returns 501 and state returns null when no kiosk audio controller is attached`() =
        withServer(attachAudio = false) { _, _, _, _, client, baseUrl ->
            val jsonType = "application/json; charset=utf-8".toMediaType()
            client.newCall(Request.Builder().url("$baseUrl/api/state").get().build()).execute().use { res ->
                assertEquals(200, res.code)
                val body = SwonalJson.parseToJsonElement(res.body!!.string()).jsonObject
                assertTrue(body["kioskMuted"] == null || body["kioskMuted"] is JsonNull)
            }
            client.newCall(
                Request.Builder().url("$baseUrl/api/audio/kiosk-mute")
                    .post("""{"muted":true}""".toRequestBody(jsonType)).build()
            ).execute().use { res ->
                assertEquals(501, res.code)
                val body = SwonalJson.parseToJsonElement(res.body!!.string()).jsonObject
                assertEquals(false, body["supported"]?.jsonPrimitive?.boolean)
            }
        }

    @Test
    fun `kiosk-mute enforces auth lock when auth is enabled or kiosk is locked`() = withServer { repo, server, _, _, client, baseUrl ->
        val jsonType = "application/json; charset=utf-8".toMediaType()
        runBlocking {
            repo.localEngine.configureAuth(enabled = true, passcode = "1234", trustLocalhost = false)
        }
        // Unauthenticated client -> 401
        client.newCall(
            Request.Builder().url("$baseUrl/api/audio/kiosk-mute")
                .post("""{"muted":true}""".toRequestBody(jsonType)).build()
        ).execute().use { res ->
            assertEquals(401, res.code)
        }

        // Authenticated client while kiosk UI is locked (authRequired = true) -> 403
        val cookie = "${EmbeddedSwonalServer.COOKIE_NAME}=${server.issueAuthSessionCookie()}"
        val uiFlowField = SwonalRepository::class.java.getDeclaredField("_uiStateFlow").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val uiFlow = uiFlowField.get(repo) as kotlinx.coroutines.flow.MutableStateFlow<com.swonal.kiosk.net.KioskUiState>
        uiFlow.value = uiFlow.value.copy(authRequired = true)

        client.newCall(
            Request.Builder().url("$baseUrl/api/audio/kiosk-mute")
                .header("Cookie", cookie)
                .post("""{"muted":true}""".toRequestBody(jsonType)).build()
        ).execute().use { res ->
            assertEquals(403, res.code)
        }
    }

    @Test
    fun `websocket receives audio_state on open and mute change, and relays workout audio_cue even when muted`() =
        withServer { repo, _, _, _, client, baseUrl ->
            val wsUrl = baseUrl.replace("http://", "ws://") + "/ws"
            val messages = CopyOnWriteArrayList<String>()
            val initialAudioLatch = CountDownLatch(1)
            val mutedStateLatch = CountDownLatch(1)
            val cueLatch = CountDownLatch(2)

            val ws = client.newWebSocket(
                Request.Builder().url(wsUrl).build(),
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        messages.add(text)
                        val obj = SwonalJson.parseToJsonElement(text).jsonObject
                        val type = obj["type"]?.jsonPrimitive?.contentOrNull
                        if (type == "audio_state") {
                            if (obj["kioskMuted"]?.jsonPrimitive?.boolean == false) {
                                initialAudioLatch.countDown()
                            } else if (obj["kioskMuted"]?.jsonPrimitive?.boolean == true) {
                                mutedStateLatch.countDown()
                            }
                        } else if (type == "audio_cue") {
                            cueLatch.countDown()
                        }
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = Unit
                }
            )
            try {
                assertTrue(initialAudioLatch.await(5, TimeUnit.SECONDS), "Expected initial audio_state on WS open")

                // Mute the kiosk via REST
                val jsonType = "application/json; charset=utf-8".toMediaType()
                client.newCall(
                    Request.Builder().url("$baseUrl/api/audio/kiosk-mute")
                        .post("""{"muted":true}""".toRequestBody(jsonType)).build()
                ).execute().close()
                assertTrue(mutedStateLatch.await(5, TimeUnit.SECONDS), "Expected audio_state broadcast after mute")

                // Relay cues while muted: TAP must be ignored; ARM_ALIGNED and SET_COMPLETE must be broadcast
                repo.relayAudioCue(SwonalSoundEngine.Cue.TAP)
                repo.relayAudioCue(SwonalSoundEngine.Cue.ARM_ALIGNED)
                repo.relayAudioCue(SwonalSoundEngine.Cue.SET_COMPLETE)
                assertTrue(cueLatch.await(5, TimeUnit.SECONDS), "Expected audio_cue frames while kiosk muted")

                val cues = messages.mapNotNull { raw ->
                    val obj = SwonalJson.parseToJsonElement(raw).jsonObject
                    if (obj["type"]?.jsonPrimitive?.contentOrNull == "audio_cue") {
                        obj["cue"]?.jsonPrimitive?.contentOrNull
                    } else null
                }
                assertEquals(listOf("ARM_ALIGNED", "SET_COMPLETE"), cues)
                assertFalse("TAP" in cues)
            } finally {
                ws.close(1000, "done")
            }
        }
}
