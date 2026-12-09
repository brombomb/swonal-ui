package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.engine.LocalAiCoachEngine
import com.swonal.kiosk.model.SwonalJson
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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Telling the coach "weight off" (the inline voice button or the coach box) turns the weight off
 * the way the dial's WEIGHT OFF does, even while the kiosk is locked, instead of only replying
 * that it did. Every other prompt, "weight on" included, still goes to the coach and sends
 * nothing to the motor.
 */
class CoachWeightOffTest {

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

    private val seedJson = """
        {
          "users": [
            { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" }
          ],
          "exercises": [
            { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
          ]
        }
    """.trimIndent()

    private class Harness(
        val repo: SwonalRepository,
        /** Every command type the (fake) daemon received over its WebSocket, in order, pings left out. */
        private val wsCommandTypes: MutableList<String>,
        /** Every HTTP path the daemon was asked for, in order. */
        private val daemonPaths: MutableList<String>,
        /** Every message the kiosk showed the lifter. */
        private val messages: MutableList<String>
    ) {
        fun commandTypes(): List<String> = synchronized(wsCommandTypes) { wsCommandTypes.toList() }

        fun messages(): List<String> = synchronized(messages) { messages.toList() }

        /**
         * Gives anything already on its way time to land before a check that nothing happened: a
         * disengage's HTTP fallback runs on another thread, and a coach answer comes back later.
         */
        suspend fun settle() = delay(SETTLE_MS)

        /** Waits until the kiosk has shown [count] weight-off messages. */
        suspend fun awaitWeightOffMessages(count: Int) {
            withTimeoutOrNull(AWAIT_MS) {
                while (messages().count { it == SwonalRepository.COACH_WEIGHT_OFF_REPLY } < count) delay(10)
            }
            assertEquals(count, messages().count { it == SwonalRepository.COACH_WEIGHT_OFF_REPLY }, "${messages()}")
        }

        /** The motor commands the daemon received: weight on/off, toggles and loads. */
        fun motorCommands(): List<String> = commandTypes().filter { it in MOTOR_COMMANDS }

        /** How many emergency disengages reached the daemon's HTTP fallback. */
        fun disableRequests(): Int = synchronized(daemonPaths) { daemonPaths.count { it == "/api/motor/disable" } }

        fun clear() {
            synchronized(wsCommandTypes) { wsCommandTypes.clear() }
            synchronized(daemonPaths) { daemonPaths.clear() }
            synchronized(messages) { messages.clear() }
        }

        /** Waits for the dial's WEIGHT OFF disengage: `disable_weight` on the socket and the HTTP fallback. */
        suspend fun awaitDisengage() {
            withTimeoutOrNull(AWAIT_MS) {
                while ("disable_weight" !in commandTypes() || disableRequests() == 0) delay(10)
            }
            assertTrue("disable_weight" in commandTypes(), "no disable_weight reached the daemon: ${commandTypes()}")
            assertTrue(disableRequests() > 0, "the emergency HTTP disengage never reached the daemon")
        }

        /** Waits until the coach has answered a prompt, and returns its reply. */
        suspend fun awaitCoachReply(): String {
            withTimeout(AWAIT_MS) {
                while (repo.uiStateFlow.value.let { it.coachLoading || it.coachReply == null }) delay(10)
            }
            return repo.uiStateFlow.value.coachReply!!
        }

        /** Locks the kiosk: passcode on, localhost not trusted. */
        suspend fun lock() {
            repo.localEngine.configureAuth(enabled = true, passcode = "2468", trustLocalhost = false)
            repo.bootstrapAndConnect()
            assertTrue(repo.uiStateFlow.value.authRequired, "the kiosk didn't lock")
        }
    }

    private fun withRepo(body: suspend Harness.() -> Unit) {
        val tempDir = Files.createTempDirectory("swonal-coach-weight-off-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefsStore = MemoryPrefs()
        val context = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefsStore
            override fun getApplicationContext(): Context = this
        }
        val daemon = MockWebServer()
        val paths = mutableListOf<String>()
        val wsCommandTypes = mutableListOf<String>()
        val openSockets = AtomicInteger(0)
        val socketListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                openSockets.incrementAndGet()
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                openSockets.decrementAndGet()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                openSockets.decrementAndGet()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val type = SwonalJson.parseToJsonElement(text).jsonObject["type"]?.jsonPrimitive?.content ?: return
                // Answer the kiosk's keepalive so it doesn't drop the socket as stalled.
                if (type == "ping") {
                    webSocket.send("""{"type":"pong"}""")
                    return
                }
                synchronized(wsCommandTypes) { wsCommandTypes += type }
            }
        }
        daemon.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path == "/ws") return MockResponse().withWebSocketUpgrade(socketListener)
                synchronized(paths) { paths += path }
                return MockResponse().setResponseCode(200).setBody("{}")
            }
        }
        daemon.start()
        val repo = SwonalRepository(
            prefs = SwonalPreferences(context),
            scope = scope,
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:${daemon.port}" },
                scope = scope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = seedJson,
            secretCipherOverride = PlaintextTestCipher
        )
        val messages = Collections.synchronizedList(mutableListOf<String>())
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            repo.effectsFlow.collect { if (it is KioskEffect.ShowMessage) messages += it.message }
        }
        try {
            runBlocking {
                repo.localEngine.initialize(seedJson, includeDemoUsersAndRoutines = false)
                repo.refreshAppState()
                repo.localDaemon.start()
                withTimeout(15_000) { while (!repo.localDaemon.connected.value) delay(20) }
                val harness = Harness(repo, wsCommandTypes, paths, messages)
                // Start from a clean slate: nothing that went out while connecting counts.
                harness.clear()
                harness.body()
            }
        } finally {
            // Close the daemon socket first, or the mock server can't shut down.
            repo.localDaemon.stop()
            runBlocking { withTimeout(5_000) { while (openSockets.get() > 0) delay(20) } }
            scope.cancel()
            daemon.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "weight off", "Emergency stop!", "rack it", "kill weight",
            // Next to another command, which the coach's command parser would have picked instead.
            "toggle weight off", "next set rack it", "drop twenty pounds no kill weight"
        ]
    )
    fun `telling the coach to turn the weight off disengages the motor`(prompt: String) = withRepo {
        assertEquals("u-alex", repo.uiStateFlow.value.activeUser?.id)
        repo.askCoach(prompt)
        awaitDisengage()
        awaitWeightOffMessages(1)

        val ui = repo.uiStateFlow.value
        assertEquals(SwonalRepository.COACH_WEIGHT_OFF_REPLY, ui.coachReply)
        assertFalse(ui.coachLoading)
        assertNull(ui.coachAction)
        settle()
        assertEquals(emptyList<String>(), motorCommands().filter { it != "disable_weight" })
    }

    @Test
    fun `a locked kiosk still turns the weight off for the coach`() = withRepo {
        lock()
        clear()

        repo.askCoach("weight off")
        awaitDisengage()
        awaitWeightOffMessages(1)
        assertEquals(SwonalRepository.COACH_WEIGHT_OFF_REPLY, repo.uiStateFlow.value.coachReply)
        assertFalse(repo.uiStateFlow.value.coachLoading)
    }

    @Test
    fun `saying weight off again sends it again and says so again`() = withRepo {
        repo.askCoach("weight off")
        awaitDisengage()
        awaitWeightOffMessages(1)
        clear()

        // The same reply as before, so only the message tells the lifter it went out again.
        repo.askCoach("weight off")
        awaitDisengage()
        awaitWeightOffMessages(1)
    }

    @Test
    fun `a coach answer still on its way never replaces the weight off reply`() {
        val requestArrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val coach = MockWebServer()
        coach.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestArrived.countDown()
                release.await(AWAIT_MS, TimeUnit.MILLISECONDS)
                return MockResponse().setResponseCode(200).setBody("""{"message":{"content":"$SLOW_COACH_REPLY"}}""")
            }
        }
        coach.start()
        try {
            withRepo {
                val answerHandled = CountDownLatch(1)
                repo.afterCoachAnswerForTest = { answerHandled.countDown() }
                // A slow coach: a local Ollama that answers only when released.
                repo.localAiCoach.setConfig(provider = "ollama", baseUrl = "http://127.0.0.1:${coach.port}")
                repo.askCoach("Form cue?")
                assertTrue(requestArrived.await(AWAIT_MS, TimeUnit.MILLISECONDS), "the prompt never reached the coach")

                repo.askCoach("weight off")
                awaitDisengage()
                release.countDown()
                assertTrue(answerHandled.await(AWAIT_MS, TimeUnit.MILLISECONDS), "the coach's answer never came back")

                val ui = repo.uiStateFlow.value
                assertEquals(SwonalRepository.COACH_WEIGHT_OFF_REPLY, ui.coachReply)
                assertFalse(ui.coachLoading)
                assertNull(ui.coachAction)
                // Only the first prompt went to the coach; the weight off never did.
                assertEquals(1, coach.requestCount)
            }
        } finally {
            release.countDown()
            coach.shutdown()
        }
    }

    @Test
    fun `an older prompt's late answer never replaces a newer prompt's`() {
        val arrivals = AtomicInteger(0)
        val firstArrived = CountDownLatch(1)
        val secondArrived = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        val coach = MockWebServer()
        coach.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val n = arrivals.incrementAndGet()
                if (n == 1) firstArrived.countDown() else secondArrived.countDown()
                (if (n == 1) releaseFirst else releaseSecond).await(AWAIT_MS, TimeUnit.MILLISECONDS)
                return MockResponse().setResponseCode(200).setBody("""{"message":{"content":"Answer $n"}}""")
            }
        }
        coach.start()
        try {
            withRepo {
                val answersHandled = Semaphore(0)
                repo.afterCoachAnswerForTest = { answersHandled.release() }
                repo.localAiCoach.setConfig(provider = "ollama", baseUrl = "http://127.0.0.1:${coach.port}")
                repo.askCoach("Form cue?")
                assertTrue(firstArrived.await(AWAIT_MS, TimeUnit.MILLISECONDS), "the first prompt never reached the coach")
                repo.askCoach("My PR?")
                assertTrue(secondArrived.await(AWAIT_MS, TimeUnit.MILLISECONDS), "the second prompt never reached the coach")

                // The first answer comes back while the second is still with the coach: dropped.
                releaseFirst.countDown()
                assertTrue(answersHandled.tryAcquire(AWAIT_MS, TimeUnit.MILLISECONDS), "the first answer never came back")
                assertTrue(repo.uiStateFlow.value.coachLoading, "the first answer ended the second prompt's wait")
                assertNull(repo.uiStateFlow.value.coachReply)

                releaseSecond.countDown()
                assertTrue(answersHandled.tryAcquire(AWAIT_MS, TimeUnit.MILLISECONDS), "the second answer never came back")
                assertEquals("Answer 2", repo.uiStateFlow.value.coachReply)
                assertFalse(repo.uiStateFlow.value.coachLoading)
            }
        } finally {
            releaseFirst.countDown()
            releaseSecond.countDown()
            coach.shutdown()
        }
    }

    @Test
    fun `the weight off reply holds no weight off phrase, so a microphone that hears it asks for no second weight off`() {
        // CoachPromptDialog speaks the reply while the kiosk's Voice may still be listening.
        assertFalse(LocalAiCoachEngine.isDisengageCommand(SwonalRepository.COACH_WEIGHT_OFF_REPLY))
    }

    @Test
    fun `a locked kiosk still sends nothing else to the coach`() = withRepo {
        lock()
        clear()

        repo.askCoach("Form cue?")
        settle()
        assertFalse(repo.uiStateFlow.value.coachLoading)
        assertNull(repo.uiStateFlow.value.coachReply)
        assertEquals(emptyList<String>(), motorCommands())
        assertEquals(0, disableRequests())
        assertEquals(emptyList<String>(), messages())
    }

    @Test
    fun `a normal prompt still goes to the coach and sends nothing to the motor`() = withRepo {
        repo.askCoach("Form cue?")
        val reply = awaitCoachReply()
        assertTrue(reply.isNotBlank())
        assertNotEquals(SwonalRepository.COACH_WEIGHT_OFF_REPLY, reply)
        settle()
        assertEquals(emptyList<String>(), motorCommands())
        assertEquals(0, disableRequests())
    }

    @Test
    fun `telling the coach weight on sends nothing to the motor`() = withRepo {
        repo.askCoach("weight on")
        val reply = awaitCoachReply()
        // The coach answers as before; only a disengage is acted on here, never an engage.
        assertTrue(reply.isNotBlank())
        assertNotEquals(SwonalRepository.COACH_WEIGHT_OFF_REPLY, reply)
        assertNull(repo.uiStateFlow.value.coachAction)
        settle()
        assertEquals(emptyList<String>(), motorCommands())
        assertEquals(0, disableRequests())
    }

    private companion object {
        const val AWAIT_MS = 5_000L
        const val SETTLE_MS = 500L
        const val SLOW_COACH_REPLY = "Keep your elbows tucked."
        val MOTOR_COMMANDS = setOf("disable_weight", "enable_weight", "toggle_weight", "set_weight", "emergency_stop")
    }
}
