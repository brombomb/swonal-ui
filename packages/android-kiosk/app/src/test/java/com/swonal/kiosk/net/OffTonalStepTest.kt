package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.AutoAdjust
import com.swonal.kiosk.model.OffTonal
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.WeightLimits
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.model.WsInboundMessage
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.double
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
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * An exercise done off the Tonal (place `off-tonal`: dumbbells, bodyweight) never puts resistance on the cables:
 * every load for it is the motor's lowest weight, Weight On is refused, the daemon is told to hold handle-button
 * engages, and Complete Set asks for the reps and the weight used, which the set is logged at. Leaving it loads the
 * next step's own weight as before.
 */
class OffTonalStepTest {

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
          "users": [ { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" } ],
          "exercises": [
            { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" },
            { "id": "ex-curl", "name": "Dumbbell Curl", "muscleGroup": "Arms", "accessory": "HANDLES", "defaultWeight": 25, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" },
            { "id": "ex-pushup", "name": "Push-Up", "muscleGroup": "Chest", "accessory": "BODYWEIGHT", "defaultWeight": 5, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
          ]
        }
    """.trimIndent()

    /**
     * The mock daemon's motor: what it was last told, which every telemetry frame it streams reports, as
     * tonal-daemon's do.
     */
    private class MockMotor {
        @Volatile var weightLb = 25.0
        @Volatile var profile = "standard"
        @Volatile var modifierPct = 0
        @Volatile var accessory = "HANDLES"
        @Volatile var enabled = false
        @Volatile var repCount = 0
        /** The daemon's bridge state, sent only when set (older frames carry none). */
        @Volatile var motorState: String? = null
        /** The daemon marks its FAULT as a refused press's own confirmation (`held_press_confirming`). */
        @Volatile var heldPressConfirming = false

        fun frame(): String =
            """{"type":"telemetry","weight_enabled":$enabled,"target_weight_lb":$weightLb,"profile_mode":"$profile",""" +
                """"modifier_pct":$modifierPct,"accessory":"$accessory","rep_count":$repCount""" +
                (motorState?.let { ""","motor_state":"$it"""" } ?: "") +
                ""","held_press_confirming":$heldPressConfirming}"""
    }

    private class Harness(
        val repo: SwonalRepository,
        val messages: MutableList<String>,
        val effects: MutableList<KioskEffect>,
        private val wsCommands: MutableList<JsonObject>,
        val motor: MockMotor,
        /** While set, the daemon streams a telemetry frame every 40 ms (the real one streams ~30 a second). */
        val streaming: AtomicBoolean,
        private val daemonSocket: AtomicReference<WebSocket?>,
        /** While set, the daemon answers nothing: its socket and its HTTP WEIGHT OFF are refused (503). */
        val daemonRefusing: AtomicBoolean
    ) {
        /** Every command the daemon was sent, in order, as its type and its `held` value (null if it has none). */
        fun commandsInOrder(): List<Pair<String, String>> = synchronized(wsCommands) {
            wsCommands.map { (it["type"]?.jsonPrimitive?.content ?: "") to it["held"].toString() }
        }

        fun commands(type: String): List<JsonObject> = synchronized(wsCommands) {
            wsCommands.filter { it["type"]?.jsonPrimitive?.content == type }
        }

        fun clearCommands() = synchronized(wsCommands) { wsCommands.clear() }

        /** The weights the daemon was sent, in order. */
        fun weightsSent(): List<Double> = commands("set_weight").map { it["weight_lb"]!!.jsonPrimitive.double }

        /** The off-Tonal step holds the daemon was sent, in order. */
        fun offTonalHolds(): List<Boolean> = commands("off_tonal_step").map { it["held"]!!.jsonPrimitive.booleanOrNull!! }

        fun daemonSends(json: String) {
            assertTrue(daemonSocket.get()?.send(json) == true, "no daemon socket to send on")
        }

        fun closeDaemonSocket() {
            daemonSocket.get()?.close(1001, "daemon restart")
        }

        suspend fun awaitTrue(what: String, condition: () -> Boolean) {
            withTimeoutOrNull(AWAIT_MS) { while (!condition()) delay(10) }
            assertTrue(condition(), what)
        }

        fun exerciseId(name: String): String = repo.uiStateFlow.value.exercises.first { it.name == name }.id

        suspend fun setsLogged(): List<com.swonal.kiosk.model.SetLog> {
            val ui = repo.uiStateFlow.value
            val sessionId = ui.sessionState.activeSessionId ?: return emptyList()
            return repo.localEngine.listSessions("u-alex").firstOrNull { it.id == sessionId }?.setLogs.orEmpty()
        }

        /** Starts a routine of one set per item ([items]: exercise name to its weight), the weight off and confirmed. */
        suspend fun startRoutine(
            vararg items: Pair<String, Double>,
            targetReps: Int = 10,
            mode: String = "standard",
            modifierPct: Int = 0,
            autoWeight: Boolean = false,
            perSide: Boolean? = null
        ) {
            awaitTrue("the kiosk confirms the weight off") { repo.weightOffConfirmedForTest() }
            // An off-Tonal move shown before the start has its own load (the lowest weight put back over the motor's
            // first 25 lb): it lands first, so it can't pass for the routine's.
            if (repo.offTonalShown()) awaitLoadLanded(0)
            val sentBefore = weightsSent().size
            repo.startWorkoutTemplate(
                WorkoutTemplate(
                    id = "",
                    userId = "u-alex",
                    name = "Mixed",
                    blocks = items.map { (name, lb) ->
                        WorkoutBlock(
                            blockType = "STRAIGHT_SET",
                            restSeconds = 60,
                            items = listOf(
                                WorkoutBlockItem(
                                    exerciseId = exerciseId(name), sets = 1, targetReps = targetReps,
                                    mode = mode, modifierPct = modifierPct, targetWeightLb = lb, autoWeight = autoWeight,
                                    perSide = perSide
                                )
                            )
                        )
                    }
                )
            )
            awaitTrue("the routine started and its first step loaded") {
                repo.uiStateFlow.value.routineSteps.size == items.size * (if (perSide == true) 2 else 1) &&
                    repo.uiStateFlow.value.sessionState.activeSessionId != null
            }
            awaitLoadLanded(sentBefore)
        }

        /**
         * Waits until the daemon has taken more than [sentBefore] loads and the kiosk has a frame reading the last one.
         * The dial shows every frame as it comes, so until then an older frame still on its way puts the old weight
         * back on it. Frames arrive in the order they were built: once one reads the load, no older one follows.
         */
        private suspend fun awaitLoadLanded(sentBefore: Int) {
            awaitTrue("a load went out") { weightsSent().size > sentBefore }
            val arrived = AtomicReference<Double?>(null)
            repo.afterFrameArrivedForTest = { arrived.set(it.targetWeightLb) }
            try {
                awaitTrue("a frame reads the load sent: ${weightsSent()}") {
                    val sent = weightsSent().last()
                    arrived.get() == sent && repo.latestTelemetryFrame().targetWeightLb == sent
                }
            } finally {
                repo.afterFrameArrivedForTest = null
            }
        }

        /** Runs [action] and returns the messages the kiosk shows within a short while. */
        suspend fun messagesFrom(action: () -> Unit): List<String> {
            messages.clear()
            action()
            delay(300)
            return messages.toList()
        }
    }

    /** [daemonUp] false: no daemon answers at all (a kiosk with no motor), from the start. */
    private fun withRepo(daemonUp: Boolean = true, body: suspend Harness.() -> Unit) {
        val tempDir = Files.createTempDirectory("swonal-off-tonal-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefsStore = MemoryPrefs()
        val context = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefsStore
            override fun getApplicationContext(): Context = this
        }
        val daemon = MockWebServer()
        val wsCommands = mutableListOf<JsonObject>()
        val motor = MockMotor()
        val streaming = AtomicBoolean(true)
        val daemonSocket = AtomicReference<WebSocket?>(null)
        val daemonRefusing = AtomicBoolean(!daemonUp)
        val openSockets = AtomicInteger(0)
        val socketListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                openSockets.incrementAndGet()
                daemonSocket.set(webSocket)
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
                val obj = SwonalJson.parseToJsonElement(text).jsonObject
                when (obj["type"]?.jsonPrimitive?.content) {
                    "ping" -> {
                        webSocket.send("""{"type":"pong"}""")
                        return
                    }
                    "set_weight" -> {
                        motor.weightLb = obj["weight_lb"]!!.jsonPrimitive.double
                        motor.profile = obj["profile"]?.jsonPrimitive?.content ?: motor.profile
                        motor.modifierPct = obj["modifier_pct"]?.jsonPrimitive?.content?.toIntOrNull() ?: motor.modifierPct
                    }
                    "set_accessory" -> motor.accessory = obj["accessory"]!!.jsonPrimitive.content
                    "enable_weight" -> motor.enabled = true
                    "disable_weight" -> motor.enabled = false
                }
                synchronized(wsCommands) { wsCommands += obj }
            }
        }
        daemon.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (daemonRefusing.get()) return MockResponse().setResponseCode(503)
                if (path == "/ws") return MockResponse().withWebSocketUpgrade(socketListener)
                if (path == "/api/motor/disable") motor.enabled = false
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
        val effects = Collections.synchronizedList(mutableListOf<KioskEffect>())
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            repo.effectsFlow.collect {
                effects += it
                if (it is KioskEffect.ShowMessage) messages += it.message
            }
        }
        val streamer = Thread {
            try {
                while (true) {
                    if (streaming.get()) daemonSocket.get()?.send(motor.frame())
                    // As the app's main thread does: Weight On is refused 1.6 s after the last one.
                    repo.markUiHeartbeat(isForeground = true)
                    Thread.sleep(40)
                }
            } catch (ignored: InterruptedException) {
                // The test is over.
            }
        }.apply {
            name = "mock-daemon-telemetry"
            isDaemon = true
            start()
        }
        try {
            runBlocking {
                repo.localEngine.initialize(seedJson, includeDemoUsersAndRoutines = false)
                // The seed's place isn't read: set it as the Admin form or a sync would.
                for (id in listOf("ex-curl", "ex-pushup")) {
                    val stored = repo.localEngine.listExercises().first { it.name == if (id == "ex-curl") "Dumbbell Curl" else "Push-Up" }
                    repo.localEngine.updateExercise(stored.id, place = "off-tonal")
                }
                repo.refreshAppState()
                // start() checks the passcode lock in the background, and the rep buttons refuse taps while it does.
                // With no daemon there is no connection to wait for below, so wait for the check itself.
                val lockCheck = CompletableDeferred<Unit>()
                repo.beforeLockCheckDoneForTest = { lockCheck.complete(Unit) }
                repo.start()
                withTimeout(15_000) {
                    lockCheck.await()
                    while (repo.uiStateFlow.value.authChecking) delay(20)
                }
                // The mock daemon's end too: it can open later than the kiosk's.
                if (daemonUp) withTimeout(15_000) { while (!repo.localDaemon.connected.value || daemonSocket.get() == null) delay(20) }
                val harness = Harness(repo, messages, effects, wsCommands, motor, streaming, daemonSocket, daemonRefusing)
                assertEquals(
                    listOf(true, true),
                    listOf("Dumbbell Curl", "Push-Up").map { name -> OffTonal.isOffTonal(repo.uiStateFlow.value.exercises.first { it.name == name }) },
                    "the seed's off-Tonal moves"
                )
                harness.body()
            }
        } finally {
            // Every step runs whatever an earlier one threw, and a test's own failure is never replaced by a teardown one:
            // the wait for the sockets to close is bounded and never fails the test.
            try {
                streamer.interrupt()
                streamer.join(2_000)
                // Stops the daemon client and the server link, and closes the in-memory database.
                repo.stop()
                runBlocking { withTimeoutOrNull(5_000) { while (openSockets.get() > 0) delay(20) } }
            } finally {
                scope.cancel()
                runCatching { daemon.shutdown() }
                tempDir.deleteRecursively()
            }
        }
    }

    @Test
    fun `an off-Tonal step loads only the lowest weight, and the next Tonal step its own`() = withRepo {
        startRoutine("Dumbbell Curl" to 40.0, "Bench Press" to 45.0)
        assertTrue(repo.offTonalShown())
        // The seed's first exercise, shown before the start, is the curl too: every load is the lowest weight.
        assertTrue(weightsSent().all { it == 5.0 }, "never the curl's 40 lb: ${weightsSent()}")
        assertTrue(commands("set_weight").all { it["profile"]!!.jsonPrimitive.content == "standard" })
        awaitTrue("the daemon holds button engages") { offTonalHolds().lastOrNull() == true }

        clearCommands()
        repo.stepRoutine(1)
        awaitTrue("the bench step loads its own weight") { weightsSent() == listOf(45.0) }
        assertEquals("Bench Press", repo.uiStateFlow.value.activeExercise?.name)
        assertFalse(repo.offTonalShown())
        awaitTrue("the hold is released once the bench step shows") { offTonalHolds().lastOrNull() == false }

        // Back to the curl: the lowest weight again, and the hold again.
        clearCommands()
        repo.stepRoutine(-1)
        awaitTrue("the curl step loads the lowest weight") { weightsSent() == listOf(5.0) }
        awaitTrue("held again") { offTonalHolds().lastOrNull() == true }
    }

    @Test
    fun `a logged Tonal set advances to an off-Tonal step at the lowest weight`() = withRepo {
        startRoutine("Bench Press" to 45.0, "Dumbbell Curl" to 40.0)
        clearCommands()
        repo.logCompletedSet(10)
        awaitTrue("advanced to the curl") { repo.uiStateFlow.value.currentStepIdx == 1 && weightsSent().isNotEmpty() }
        assertEquals(listOf(5.0), weightsSent(), "never the curl's 40 lb")
        awaitTrue("held") { offTonalHolds().lastOrNull() == true }
    }

    @Test
    fun `a load that reaches the motor while an off-Tonal step is shown is put back to the lowest weight`() = withRepo {
        startRoutine("Dumbbell Curl" to 40.0)
        clearCommands()
        // Say a lifter's tap raced the step change, or an older phone loaded its step: the motor reads 60 lb.
        motor.weightLb = 60.0
        awaitTrue("the kiosk sends the lowest weight again") { weightsSent().contains(5.0) }
        awaitTrue("the motor is back at 5 lb") { motor.weightLb == 5.0 }
        delay(1_500)
        assertEquals(listOf(5.0), weightsSent(), "once, not on every frame")
    }

    @Test
    fun `a load another app engages on an off-Tonal step is turned off, the board's own 5 lb engage is left to the daemon`() = withRepo {
        startRoutine("Dumbbell Curl" to 40.0)
        awaitTrue("the motor is at the lowest weight") { motor.weightLb == 5.0 }
        clearCommands()
        // The board's own engage on a handle press the daemon refuses: the lowest weight, standard. The daemon turns
        // it off itself; the kiosk sends nothing on top.
        motor.enabled = true
        delay(600)
        assertEquals(emptyList<JsonObject>(), commands("disable_weight"))
        motor.enabled = false
        delay(200)

        // Another app (a home server's web page showing a Tonal move) loads 60 lb and engages it.
        messages.clear()
        motor.weightLb = 60.0
        motor.enabled = true
        awaitTrue("the kiosk turns the weight off") { commands("disable_weight").isNotEmpty() && !motor.enabled }
        awaitTrue("and says why") { messages.contains(OffTonal.WEIGHT_TURNING_OFF) }
        awaitTrue("then puts the lowest weight back") { motor.weightLb == 5.0 }
    }

    @Test
    fun `Weight On is refused on an off-Tonal step and still works on a Tonal one`() = withRepo {
        startRoutine("Dumbbell Curl" to 40.0, "Bench Press" to 45.0)
        clearCommands()
        assertEquals(listOf(OffTonal.WEIGHT_ON_REFUSED), messagesFrom { repo.toggleWeight() })
        // A phone's or a voice command's engage goes the same way.
        assertEquals(listOf(OffTonal.WEIGHT_ON_REFUSED), messagesFrom { repo.setWeightEnabled(true) })
        assertEquals(emptyList<JsonObject>(), commands("enable_weight"))
        assertFalse(motor.enabled)

        repo.stepRoutine(1)
        awaitTrue("the bench step shows") { repo.uiStateFlow.value.activeExercise?.name == "Bench Press" && weightsSent().contains(45.0) }
        awaitTrue("the kiosk confirms the weight off") { repo.weightOffConfirmedForTest() }
        delay(400) // past the engage debounce
        repo.toggleWeight()
        awaitTrue("the bench step engages") { commands("enable_weight").isNotEmpty() }
    }

    @Test
    fun `a weight change on an off-Tonal step loads only the lowest weight and says why`() = withRepo {
        startRoutine("Dumbbell Curl" to 40.0)
        clearCommands()
        assertEquals(listOf(OffTonal.MOTOR_STAYS_AT_LOWEST), messagesFrom { repo.stepWeight(5.0) })
        // A phone's set_weight (the embedded server's) and a mode change too.
        assertEquals(listOf(OffTonal.MOTOR_STAYS_AT_LOWEST), messagesFrom { repo.setWeight(60.0, allowWhileEngaged = false, byLifter = true) })
        assertEquals(listOf(OffTonal.MOTOR_STAYS_AT_LOWEST), messagesFrom { repo.setWeight(5.0, "eccentric", 20) })
        assertEquals(listOf(5.0, 5.0, 5.0), weightsSent())
        assertTrue(commands("set_weight").all { it["profile"]!!.jsonPrimitive.content == "standard" && it["modifier_pct"]!!.jsonPrimitive.content == "0" })
        assertFalse(repo.overloadPillOffered())
    }

    @Test
    fun `a combined mode on an off-Tonal step still loads only the lowest weight in standard`() = withRepo {
        // A routine built with a combined Spotter / Burnout mode on a dumbbell move: neither its mode nor its % goes out.
        startRoutine("Dumbbell Curl" to 40.0, "Bench Press" to 45.0, mode = "chains+burnout", modifierPct = 40)
        assertTrue(weightsSent().all { it == 5.0 }, "never the curl's 40 lb: ${weightsSent()}")
        assertTrue(
            commands("set_weight").all { it["profile"]!!.jsonPrimitive.content == "standard" && it["modifier_pct"]!!.jsonPrimitive.content == "0" },
            "${commands("set_weight")}"
        )
        // The lifter (or a phone) picking a combined mode there: still the lowest weight in standard, and told why.
        clearCommands()
        assertEquals(listOf(OffTonal.MOTOR_STAYS_AT_LOWEST), messagesFrom { repo.setWeight(30.0, "eccentric+spotter", 30) })
        assertEquals(listOf(5.0), weightsSent())
        assertEquals("standard", commands("set_weight").single()["profile"]!!.jsonPrimitive.content)
        // A combined mode that reaches the motor anyway (an older phone) is put back to the lowest weight in standard.
        clearCommands()
        motor.profile = "chains+burnout"
        motor.modifierPct = 40
        awaitTrue("the kiosk sends the lowest weight in standard again") {
            commands("set_weight").any { it["profile"]!!.jsonPrimitive.content == "standard" }
        }
        awaitTrue("the motor is back in standard at 0%") { motor.profile == "standard" && motor.modifierPct == 0 }

        // The next, Tonal, step loads its own combined mode as before.
        clearCommands()
        repo.stepRoutine(1)
        awaitTrue("the bench step loads its own weight") { weightsSent() == listOf(45.0) }
        assertEquals("chains+burnout", commands("set_weight").single()["profile"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a Free Lift pick of an off-Tonal exercise loads only the lowest weight`() = withRepo {
        awaitTrue("the kiosk confirms the weight off") { repo.weightOffConfirmedForTest() }
        repo.selectFreeExercise(repo.uiStateFlow.value.exercises.first { it.name == "Bench Press" })
        awaitTrue("the bench shows") { repo.uiStateFlow.value.activeExercise?.name == "Bench Press" }
        clearCommands()
        motor.weightLb = 50.0 // say the lifter had 50 lb on the dial
        awaitTrue("the dial reads 50 lb") { repo.telemetryFlow.value.targetWeightLb == 50.0 }
        repo.selectFreeExercise(repo.uiStateFlow.value.exercises.first { it.name == "Dumbbell Curl" })
        awaitTrue("the curl loads the lowest weight") { weightsSent() == listOf(5.0) }
        assertTrue(repo.offTonalShown())
        awaitTrue("held") { offTonalHolds().lastOrNull() == true }
    }

    @Test
    fun `a Companion step load while an off-Tonal move is shown loads only the lowest weight`() = withRepo {
        startRoutine("Dumbbell Curl" to 40.0)
        clearCommands()
        val replies = Collections.synchronizedList(mutableListOf<StepLoadStatus>())
        repo.applyRemoteStepLoad("load-1", null, 80.0, "standard", 0, "u-alex") { replies += it }
        awaitTrue("the step load is answered") { replies.isNotEmpty() }
        delay(1_500)
        // The motor already has the lowest weight, so nothing (or only that) goes out; never 80 lb.
        assertTrue(weightsSent().all { it == 5.0 }, "${weightsSent()}")
        assertEquals(5.0, motor.weightLb)
    }

    @Test
    fun `the step-load hold and the off-Tonal hold stay separate on the kiosk, the off-Tonal one first`() = withRepo {
        // #376 / section 8: with reps counted on a Tonal step, a Companion's step load is owed and the kiosk holds button
        // engages (hold_button_engage). Next to an off-Tonal step drops that step load: the off-Tonal hold must reach the
        // daemon before the step-load hold is released (else a press in between could engage the bench's load), and
        // releasing the step-load hold never clears the off-Tonal one (DECISIONS section 17).
        startRoutine("Bench Press" to 45.0, "Dumbbell Curl" to 40.0)
        awaitTrue("the bench loaded") { weightsSent().contains(45.0) }
        clearCommands()
        motor.repCount = 3 // reps counted on the bench
        delay(800)
        val replies = Collections.synchronizedList(mutableListOf<StepLoadStatus>())
        repo.applyRemoteStepLoad("load-1", "HANDLES", 80.0, "standard", 0, "u-alex") { replies += it }
        awaitTrue("the step load is owed and button engages held") {
            replies.any { it.state == "owed" } && holdCommandsInOrder().lastOrNull() == "hold_button_engage:true"
        }

        clearCommands()
        repo.stepRoutine(1)
        awaitTrue("the curl shows, held off the Tonal, and the step-load hold is released") {
            holdCommandsInOrder().containsAll(listOf("off_tonal_step:true", "hold_button_engage:false"))
        }
        val order = holdCommandsInOrder()
        assertTrue(
            order.indexOf("off_tonal_step:true") < order.indexOf("hold_button_engage:false"),
            "the off-Tonal hold goes out before the step-load hold is released: $order"
        )
        assertEquals("Dumbbell Curl", repo.uiStateFlow.value.activeExercise?.name)
        assertTrue(weightsSent().all { it == 5.0 }, "never the step load's 80 lb or the bench's 45: ${weightsSent()}")

        // The reps reset, frames keep coming: nothing clears the off-Tonal hold while the curl shows.
        motor.repCount = 0
        delay(1_500)
        assertFalse(offTonalHolds().contains(false), "${holdCommandsInOrder()}")
        assertTrue(repo.offTonalShown())
    }

    /** The two button holds the daemon received, in order, as "type:held". */
    private fun Harness.holdCommandsInOrder(): List<String> =
        commandsInOrder().filter { it.first == "hold_button_engage" || it.first == "off_tonal_step" }.map { "${it.first}:${it.second}" }

    @Test
    fun `Complete Set on an off-Tonal step asks for reps and weight and logs the weight entered`() = withRepo {
        startRoutine("Dumbbell Curl" to 40.0, "Bench Press" to 45.0, targetReps = 12)
        clearCommands()
        effects.clear()
        repo.logCompletedSet()
        awaitTrue("the Done off the Tonal prompt opens") { effects.any { it is KioskEffect.ConfirmReps } }
        val prompt = effects.filterIsInstance<KioskEffect.ConfirmReps>().single()
        assertEquals(12, prompt.suggestedReps)
        assertEquals(KioskEffect.OffTonalEntry(40.0, "LB", askWeight = true), prompt.offTonal)

        repo.confirmRepCount(11, prompt.promptId, weightLb = 35.0)
        awaitTrue("the set is logged and the routine advances") {
            repo.uiStateFlow.value.currentStepIdx == 1 && runBlocking { setsLogged().size } == 1
        }
        val set = setsLogged().single()
        assertEquals(35.0, set.weightLb, "the weight entered, not the motor's 5 lb")
        assertEquals(11, set.repsCompleted)
        assertEquals("standard", set.mode)
        assertEquals(0, set.modifierPct)
        awaitTrue("the bench step loads its own weight") { weightsSent() == listOf(45.0) }
        awaitTrue("the hold is released") { offTonalHolds().lastOrNull() == false }
    }

    @Test
    fun `the Done off the Tonal prompt starts from the reps set with the rep buttons`() = withRepo {
        startRoutine("Dumbbell Curl" to 40.0, "Bench Press" to 45.0, targetReps = 12)
        repeat(8) { assertTrue(repo.adjustSetReps(1)) }
        effects.clear()
        repo.logCompletedSet()
        awaitTrue("prompt") { effects.any { it is KioskEffect.ConfirmReps } }
        assertEquals(8, effects.filterIsInstance<KioskEffect.ConfirmReps>().single().suggestedReps)
    }

    @Test
    fun `a rep tap while the Done off the Tonal prompt is opening counts in it`() = withRepo {
        startRoutine("Dumbbell Curl" to 40.0, "Bench Press" to 45.0, targetReps = 12)
        repeat(8) { assertTrue(repo.adjustSetReps(1)) }
        repo.beforeRepPromptForTest = {
            repo.beforeRepPromptForTest = null
            assertTrue(repo.adjustSetReps(1))
        }
        effects.clear()
        repo.logCompletedSet()
        awaitTrue("prompt") { effects.any { it is KioskEffect.ConfirmReps } }
        assertEquals(9, effects.filterIsInstance<KioskEffect.ConfirmReps>().single().suggestedReps)
    }

    @Test
    fun `reps taken back to none while the Done off the Tonal prompt is opening start it from the goal`() = withRepo {
        startRoutine("Dumbbell Curl" to 40.0, "Bench Press" to 45.0, targetReps = 12)
        assertTrue(repo.adjustSetReps(1))
        repo.beforeRepPromptForTest = {
            repo.beforeRepPromptForTest = null
            assertTrue(repo.adjustSetReps(-1))
        }
        effects.clear()
        repo.logCompletedSet()
        awaitTrue("prompt") { effects.any { it is KioskEffect.ConfirmReps } }
        assertEquals(12, effects.filterIsInstance<KioskEffect.ConfirmReps>().single().suggestedReps)
    }

    @Test
    fun `the Done off the Tonal prompt ignores reps only the cables counted`() = withRepo {
        startRoutine("Dumbbell Curl" to 40.0, "Bench Press" to 45.0, targetReps = 12)
        motor.repCount = 3
        awaitTrue("the board's count is held") { repo.setRepCountFlow.value == 3 }
        effects.clear()
        repo.logCompletedSet()
        awaitTrue("prompt") { effects.any { it is KioskEffect.ConfirmReps } }
        assertEquals(12, effects.filterIsInstance<KioskEffect.ConfirmReps>().single().suggestedReps)
    }

    @Test
    fun `the next off-Tonal set is prefilled with the weight entered last`() = withRepo {
        startRoutine("Dumbbell Curl" to 40.0, "Dumbbell Curl" to 40.0)
        repo.logCompletedSet()
        awaitTrue("prompt") { effects.any { it is KioskEffect.ConfirmReps } }
        repo.confirmRepCount(10, effects.filterIsInstance<KioskEffect.ConfirmReps>().last().promptId, weightLb = 30.0)
        awaitTrue("advanced") { repo.uiStateFlow.value.currentStepIdx == 1 }
        effects.clear()
        repo.logCompletedSet()
        awaitTrue("second prompt") { effects.any { it is KioskEffect.ConfirmReps } }
        assertEquals(30.0, effects.filterIsInstance<KioskEffect.ConfirmReps>().single().offTonal?.suggestedWeightLb)
    }

    @Test
    fun `a one-side off-Tonal set asks for Side 1 then Side 2, prefilled with Side 1's weight and nothing sent`() = withRepo {
        startRoutine("Dumbbell Curl" to 40.0, perSide = true)
        clearCommands()
        effects.clear()
        repo.logCompletedSet()
        awaitTrue("prompt") { effects.any { it is KioskEffect.ConfirmReps } }
        repo.confirmRepCount(10, effects.filterIsInstance<KioskEffect.ConfirmReps>().single().promptId, weightLb = 30.0)
        awaitTrue("Side 2 is shown") { repo.uiStateFlow.value.currentStep?.side == 2 }
        effects.clear()
        repo.logCompletedSet()
        awaitTrue("second prompt") { effects.any { it is KioskEffect.ConfirmReps } }
        assertEquals(30.0, effects.filterIsInstance<KioskEffect.ConfirmReps>().single().offTonal?.suggestedWeightLb)
        assertEquals(emptyList<Double>(), weightsSent())
        assertTrue(commands("enable_weight").isEmpty())
        assertEquals(listOf<Int?>(1), setsLogged().map { it.side })
    }

    @Test
    fun `an AUTO off-Tonal step with Auto-Adjust on shows its rep goal and prefills no placeholder weight`() = withRepo {
        repo.setAutoAdjustWeights(true)
        awaitTrue("Auto-Adjust on") { repo.uiStateFlow.value.autoAdjustWeights && repo.autoAdjustKnownForTest("u-alex") == true }
        // The routine builder stores 45 lb on an AUTO item: a placeholder, not a weight anybody chose.
        startRoutine("Dumbbell Curl" to AutoAdjust.FIXED_DEFAULT_WEIGHT_LB, "Bench Press" to 45.0, targetReps = 12, autoWeight = true)
        val ui = repo.uiStateFlow.value
        assertEquals(
            OffTonal.DialTarget("12", "TARGET REPS"),
            OffTonal.dialTarget(ui.activeExercise, ui.currentStep, ui.activeAccessory, ui.activeUnit, ui.autoAdjustWeights)
        )
        repo.logCompletedSet()
        awaitTrue("prompt") { effects.any { it is KioskEffect.ConfirmReps } }
        // No records and nothing entered yet: nothing prefilled (never the 45 lb placeholder, nor the motor's lowest weight).
        assertEquals(
            KioskEffect.OffTonalEntry(null, "LB", askWeight = true),
            effects.filterIsInstance<KioskEffect.ConfirmReps>().single().offTonal
        )
    }

    @Test
    fun `a lifter switched to whose Auto-Adjust setting is read late redraws the dial once it is read`() = withRepo {
        // Alex and Bea both have Auto-Adjust off. Bea's setting is read only once beaRead completes: until then the
        // dial shows the AUTO step's rep goal (not known counts as on), then the step's weight.
        val bea = repo.localEngine.createUser("Bea").id
        repo.refreshAppState()
        awaitTrue("Alex's setting is read") { repo.uiStateFlow.value.activeAutoAdjustSetting == false }
        startRoutine("Dumbbell Curl" to AutoAdjust.FIXED_DEFAULT_WEIGHT_LB, "Bench Press" to 45.0, targetReps = 12, autoWeight = true)
        fun dial() = repo.uiStateFlow.value.let {
            OffTonal.dialTarget(it.activeExercise, it.currentStep, it.activeAccessory, it.activeUnit, it.activeAutoAdjustSetting)
        }
        assertEquals(OffTonal.DialTarget("45", "TARGET LB"), dial())

        val beaRead = CompletableDeferred<Unit>()
        repo.beforeAutoAdjustReadForTest = { beaRead.await() }
        repo.switchUser(bea)
        awaitTrue("Bea active") { repo.uiStateFlow.value.activeUser?.id == bea }
        assertNull(repo.uiStateFlow.value.activeAutoAdjustSetting)
        assertFalse(repo.uiStateFlow.value.autoAdjustWeights, "still Alex's value, the same as Bea's")
        assertEquals(OffTonal.DialTarget("12", "TARGET REPS"), dial())

        // Her read lands with the value autoAdjustWeights already holds: a new UI state still arrives with it.
        beaRead.complete(Unit)
        awaitTrue("a UI state with Bea's setting") { repo.uiStateFlow.value.activeAutoAdjustSetting == false }
        assertEquals(bea, repo.uiStateFlow.value.activeUser?.id)
        assertEquals(OffTonal.DialTarget("45", "TARGET LB"), dial())
    }

    @Test
    fun `a Bodyweight off-Tonal move asks for reps only and logs its own weight`() = withRepo {
        startRoutine("Push-Up" to 20.0, "Bench Press" to 45.0)
        repo.logCompletedSet()
        awaitTrue("prompt") { effects.any { it is KioskEffect.ConfirmReps } }
        val prompt = effects.filterIsInstance<KioskEffect.ConfirmReps>().single()
        assertEquals(KioskEffect.OffTonalEntry(20.0, "LB", askWeight = false), prompt.offTonal)
        repo.confirmRepCount(15, prompt.promptId)
        awaitTrue("logged") { runBlocking { setsLogged().size } == 1 }
        assertEquals(20.0, setsLogged().single().weightLb)
        assertEquals(15, setsLogged().single().repsCompleted)
    }

    @Test
    fun `a set counted on the cables is still asked about off the Tonal, and a release logs nothing`() = withRepo {
        startRoutine("Dumbbell Curl" to 40.0, "Bench Press" to 45.0)
        // The board engaged by itself on a handle press and counted the whole rep goal: a release would auto-log that
        // on a Tonal step, but nothing is logged here.
        streaming.set(false)
        delay(100)
        for (reps in 1..10) {
            repo.handleLocalTelemetryFrame(com.swonal.kiosk.model.TelemetryFrame(weightEnabled = true, targetWeightLb = 5.0, repCount = reps))
        }
        repo.handleLocalTelemetryFrame(com.swonal.kiosk.model.TelemetryFrame(weightEnabled = false, targetWeightLb = 5.0, repCount = 10))
        streaming.set(true)
        delay(500)
        assertEquals(0, setsLogged().size, "a release never logs an off-Tonal set")

        // Complete Set asks, whatever the cables counted.
        effects.clear()
        repo.logCompletedSet()
        awaitTrue("prompt") { effects.any { it is KioskEffect.ConfirmReps } }
        assertNotNull(effects.filterIsInstance<KioskEffect.ConfirmReps>().single().offTonal)
        assertEquals(0, setsLogged().size)
    }

    @Test
    fun `reps entered off the Tonal are saved whole, whatever lighter reps the cables counted`() = withRepo {
        startRoutine("Dumbbell Curl" to 40.0, "Bench Press" to 45.0)
        streaming.set(false)
        delay(100)
        // Another app's Burnout load engaged on this move: the motor reads lighter than its target, so #312 counts
        // those reps as lighter ones.
        var clockMs = 10_000L
        repo.assistedRepClockForTest = { clockMs }
        fun frame(on: Boolean, reps: Int) = repo.handleLocalTelemetryFrame(
            com.swonal.kiosk.model.TelemetryFrame(
                weightEnabled = on, targetWeightLb = 50.0, profileMode = "burnout", repCount = reps,
                motorBaseWeightLb = if (on && reps > 0) 25.0 else null
            )
        )
        frame(on = true, reps = 0)
        clockMs += 1_000
        for (reps in 1..5) {
            repeat(4) { frame(on = true, reps = reps); clockMs += 40 }
        }
        assertTrue(repo.lighterRepsFlow.value.lighterReps > 0, "the cables counted lighter reps: ${repo.lighterRepsFlow.value}")
        frame(on = false, reps = 5)

        effects.clear()
        repo.logCompletedSet()
        awaitTrue("the Done off the Tonal prompt opens") { effects.any { it is KioskEffect.ConfirmReps } }
        val prompt = effects.filterIsInstance<KioskEffect.ConfirmReps>().single()
        repo.confirmRepCount(11, prompt.promptId, weightLb = 35.0)
        awaitTrue("logged") { runBlocking { setsLogged().size } == 1 }
        val set = setsLogged().single()
        assertEquals(11, set.repsCompleted)
        assertNull(set.assistedReps)
        assertEquals(35.0, set.weightLb)
    }

    @Test
    fun `the same release on a Tonal step auto-logs, as before`() = withRepo {
        startRoutine("Bench Press" to 45.0, "Bench Press" to 45.0)
        streaming.set(false)
        delay(100)
        for (reps in 1..10) {
            repo.handleLocalTelemetryFrame(com.swonal.kiosk.model.TelemetryFrame(weightEnabled = true, targetWeightLb = 45.0, repCount = reps))
        }
        repo.handleLocalTelemetryFrame(com.swonal.kiosk.model.TelemetryFrame(weightEnabled = false, targetWeightLb = 45.0, repCount = 10))
        streaming.set(true)
        awaitTrue("the release auto-logs the bench set") { runBlocking { setsLogged().size } == 1 }
    }

    @Test
    fun `a Tonal step still logs without asking`() = withRepo {
        // Two steps, so the workout (and its session) is still on once the first set is logged.
        startRoutine("Bench Press" to 45.0, "Bench Press" to 45.0)
        repo.logCompletedSet(10)
        awaitTrue("logged") { runBlocking { setsLogged().size } == 1 }
        assertEquals(45.0, setsLogged().single().weightLb)
        assertTrue(effects.none { it is KioskEffect.ConfirmReps })
    }

    @Test
    fun `a handle press the daemon held on an off-Tonal step is a notice, not a cutout`() = withRepo {
        startRoutine("Dumbbell Curl" to 40.0)
        val shown = messagesFrom {
            daemonSends(
                """{"type":"safety_event","reason":"OFF_TONAL_STEP","source":"button","message":"Refused","timestamp":1}"""
            )
            daemonSends("""{"type":"handle_event","action":"toggle_weight","source":"ble"}""")
        }
        assertEquals(listOf(OffTonal.BUTTON_HELD_MESSAGE), shown)
        assertNull(repo.uiStateFlow.value.safetyEvent, "no cutout banner")
    }

    @Test
    fun `a press held for a mode switch on an off-Tonal step says so, and the off-Tonal notice still follows it`() = withRepo {
        startRoutine("Dumbbell Curl" to 40.0)
        // The daemon reports the switch first (#315; DECISIONS section 8's order), then, once it has ended, the
        // off-Tonal hold: each its own notice, the second not swallowed as a repeat of the first, neither a cutout.
        val shown = messagesFrom {
            daemonSends(
                """{"type":"safety_event","reason":"MODE_SWITCH_IN_PROGRESS","source":"button",""" +
                    """"message":"Refused: mode switch to Custom in progress","timestamp":1}"""
            )
            daemonSends("""{"type":"handle_event","action":"toggle_weight","source":"ble"}""")
            daemonSends(
                """{"type":"safety_event","reason":"OFF_TONAL_STEP","source":"button","message":"Refused","timestamp":2}"""
            )
            daemonSends("""{"type":"handle_event","action":"toggle_weight","source":"ble"}""")
        }
        assertEquals(listOf(MODE_SWITCH_IN_PROGRESS_MESSAGE, OffTonal.BUTTON_HELD_MESSAGE), shown)
        assertNull(repo.uiStateFlow.value.safetyEvent, "no cutout banner")
        assertTrue(commands("enable_weight").isEmpty() && commands("toggle_weight").isEmpty(), "nothing engaged")
    }

    @Test
    fun `a +- tap on an off-Tonal step sends only the lowest weight, whatever load it steps from`() = withRepo {
        // #375: a tap steps from the last weight sent until a frame late enough settles it. However slow this runner
        // is, every frame here counts as built before the last send, so taps step from it (and from the dial).
        repo.tapBaseSettleMs = 60_000L
        startRoutine("Bench Press" to 45.0, "Dumbbell Curl" to 40.0)
        clearCommands()
        repo.stepWeight(5.0)
        awaitTrue("a tap on the Tonal step loads its step up") { weightsSent() == listOf(50.0) }

        clearCommands()
        repo.stepRoutine(1)
        awaitTrue("the curl loads the lowest weight") { weightsSent() == listOf(5.0) }
        // Each tap is checked by the command it adds itself (the step's own load above is not one of them).
        suspend fun tapSends(delta: Double, says: List<String>) {
            val before = weightsSent().size
            assertEquals(says, messagesFrom { repo.stepWeight(delta) })
            awaitTrue("the $delta tap went out: ${weightsSent()}") { weightsSent().size > before }
            assertEquals(5.0, weightsSent()[before], "the $delta tap sends the lowest weight: ${weightsSent()}")
        }
        // Quick + taps: each steps from the last weight sent (the lowest) or the dial, and goes out as the lowest.
        tapSends(5.0, listOf(OffTonal.MOTOR_STAYS_AT_LOWEST))
        tapSends(5.0, listOf(OffTonal.MOTOR_STAYS_AT_LOWEST))
        // From here every frame settles the last send, so a tap steps from the dial alone. A frame that reads 50 lb in
        // Chains (another app's load, say): a tap from it (55 lb Chains) still goes out as the lowest weight, in standard.
        repo.tapBaseSettleMs = 0L
        streaming.set(false)
        val sentBefore = weightsSent().size
        daemonSends(
            """{"type":"telemetry","weight_enabled":false,"target_weight_lb":50.0,"profile_mode":"chains",""" +
                """"modifier_pct":30,"accessory":"HANDLES","rep_count":0}"""
        )
        // Normally within the backstop's 1 s since the last send, so the dial shows it; on a slow runner the backstop
        // may already have put the lowest weight back on the dial, and the tap below steps from that instead.
        awaitTrue("the kiosk took the 50 lb frame") {
            repo.latestTelemetryFrame().targetWeightLb == 50.0 || weightsSent().size > sentBefore
        }
        // That frame's own correction (the backstop's, at most one: no other frame comes while streaming is off) has gone
        // out by now if it was due, so it can't stand in for the tap's command below.
        delay(300)
        tapSends(5.0, listOf(OffTonal.MOTOR_STAYS_AT_LOWEST))
        // A - tap at the lowest in standard asks for nothing it doesn't get: nothing to say, but it still goes out.
        streaming.set(true)
        awaitTrue("the motor's own frames are back at 5 lb") { repo.latestTelemetryFrame().targetWeightLb == 5.0 }
        val beforeMinus = weightsSent().size
        assertFalse(messagesFrom { repo.stepWeight(-5.0) }.contains(OffTonal.MOTOR_STAYS_AT_LOWEST))
        awaitTrue("the - tap went out: ${weightsSent()}") { weightsSent().size > beforeMinus }
        assertTrue(weightsSent().all { it == 5.0 }, "never anything but the lowest weight: ${weightsSent()}")
        assertTrue(
            commands("set_weight").all {
                it["profile"]!!.jsonPrimitive.content == "standard" && it["modifier_pct"]!!.jsonPrimitive.content == "0"
            },
            "${commands("set_weight")}"
        )
        assertEquals(5.0, motor.weightLb)
    }

    @Test
    fun `a mode pill, the modifier or the keypad on an off-Tonal step send only the lowest weight and say why`() = withRepo {
        // #378: these go from the last weight sent and the dial ([lighterOfShownAndSent]) and out as the lifter's own
        // change ([sendHandChangeLocked], byLifter false); every load still goes through weightCommandFor.
        startRoutine("Dumbbell Curl" to 40.0)
        awaitTrue("held") { offTonalHolds().lastOrNull() == true }
        clearCommands()
        // A mode pill: Chains asked for, the lowest weight in standard sent, and told so.
        assertEquals(listOf(OffTonal.MOTOR_STAYS_AT_LOWEST), messagesFrom { repo.setDynamicMode("chains") })
        awaitTrue("the pill went out") { weightsSent().size == 1 }
        // The keypad (its number doesn't open there, but a typed weight still goes through the same send).
        assertEquals(listOf(OffTonal.MOTOR_STAYS_AT_LOWEST), messagesFrom { assertTrue(repo.enterWeight(60.0)) })
        awaitTrue("the keypad's weight went out") { weightsSent().size == 2 }
        // The modifier with the dial in standard (no modifier there): nothing goes out, nothing to say.
        assertTrue(messagesFrom { repo.stepModifierPct(10) }.none { it == OffTonal.MOTOR_STAYS_AT_LOWEST })
        assertEquals(2, weightsSent().size, "a modifier in standard sends nothing: ${weightsSent()}")
        // The modifier with the dial reading another app's Chains at the lowest weight (the motor's frames paused, and
        // the last send settled so the change goes from the dial): Chains 40% asked for, the lowest in standard sent.
        repo.tapBaseSettleMs = 0L
        streaming.set(false)
        repo.enterWeight(60.0) // a send just now: the kiosk's lowest-weight backstop waits its second after it
        awaitTrue("that one went out too") { weightsSent().size == 3 }
        daemonSends(
            """{"type":"telemetry","weight_enabled":false,"target_weight_lb":5.0,"profile_mode":"chains",""" +
                """"modifier_pct":30,"accessory":"HANDLES","rep_count":0}"""
        )
        awaitTrue("the dial reads Chains") { repo.latestTelemetryFrame().profileMode == "chains" }
        assertEquals(listOf(OffTonal.MOTOR_STAYS_AT_LOWEST), messagesFrom { repo.stepModifierPct(10) })
        awaitTrue("the modifier's change went out") { weightsSent().size >= 4 }
        streaming.set(true)
        delay(300)
        assertTrue(weightsSent().all { it == 5.0 }, "never anything but the lowest weight: ${weightsSent()}")
        assertTrue(
            commands("set_weight").all {
                it["profile"]!!.jsonPrimitive.content == "standard" && it["modifier_pct"]!!.jsonPrimitive.content == "0"
            },
            "${commands("set_weight")}"
        )
        assertEquals(5.0, motor.weightLb)
        assertEquals("standard", motor.profile)
    }

    @Test
    fun `a load carrying an asked weight over the limit says nothing about it on an off-Tonal step`() = withRepo {
        // #388: a load worked out before (an owed or partner weight) carries the weight it was lowered from, and
        // noteLoweredLoad says "N LB is over the 100 LB per cable limit. Set to M LB." Off the Tonal only the lowest
        // weight goes out, which no limit lowered: the asked weight (a dumbbell's, or a Tonal step's) is never named.
        startRoutine("Dumbbell Curl" to 40.0)
        awaitTrue("held") { offTonalHolds().lastOrNull() == true }
        repo.setWeightLimitsForTest(WeightLimits(5.0, 100.0))
        clearCommands()
        val said = messagesFrom {
            repo.setWeight(
                150.0, "chains", 30, allowWhileEngaged = false, owedIfLinkLost = false, byLifter = false,
                askedModifierPct = 30, askedWeightLb = 150.0, sizedUnderMaxLb = 100.0
            )
        }
        assertTrue(said.none { "per cable" in it }, "no lowered-load notice off the Tonal: $said")
        awaitTrue("the lowest weight went out") { weightsSent().isNotEmpty() }
        assertTrue(weightsSent().all { it == 5.0 }, "only the lowest weight: ${weightsSent()}")
        assertTrue(
            commands("set_weight").all {
                it["profile"]!!.jsonPrimitive.content == "standard" && it["modifier_pct"]!!.jsonPrimitive.content == "0"
            },
            "${commands("set_weight")}"
        )
    }

    @Test
    fun `the off-Tonal hold goes out again on a new daemon socket`() = withRepo {
        startRoutine("Dumbbell Curl" to 40.0)
        awaitTrue("held") { offTonalHolds().lastOrNull() == true }
        clearCommands()
        closeDaemonSocket()
        awaitTrue("the kiosk reconnects and sends the hold again") { offTonalHolds().firstOrNull() == true }
    }

    @Test
    fun `a held press whose disengage the daemon couldn't confirm is a cutout, not a notice`() = withRepo {
        startRoutine("Dumbbell Curl" to 40.0)
        val shown = messagesFrom {
            daemonSends(
                """{"type":"safety_event","reason":"HELD_PRESS_NOT_CONFIRMED_OFF","source":"button",""" +
                    """"held_reason":"OFF_TONAL_STEP","message":"may still be on","timestamp":1}"""
            )
            daemonSends("""{"type":"handle_event","action":"toggle_weight","source":"ble"}""")
        }
        assertFalse(shown.contains(OffTonal.BUTTON_HELD_MESSAGE), "never the 'nothing engaged' notice: $shown")
        awaitTrue("the cutout banner shows") { repo.uiStateFlow.value.safetyEvent?.reason == "HELD_PRESS_NOT_CONFIRMED_OFF" }
    }

    @Test
    fun `a bar tilt needs no acknowledging and is over once the weight is back on`() = withRepo {
        startRoutine("Bench Press" to 45.0)
        motor.enabled = true
        awaitTrue("weight on") { repo.latestTelemetryFrame().weightEnabled }
        daemonSends("""{"type":"safety_event","reason":"BAR_TILT_CUTOUT","delta":14.2,"timestamp":1}""")
        awaitTrue("the notice shows") { repo.uiStateFlow.value.safetyEvent?.isBarTilt == true }
        delay(200)
        assertTrue(repo.uiStateFlow.value.safetyEvent != null, "stays while the weight the bar tilted under goes off")
        motor.enabled = false
        awaitTrue("weight off") { repo.weightOffConfirmedForTest() }
        assertTrue(repo.uiStateFlow.value.safetyEvent != null, "stays with the weight off")
        delay(400) // past the engage debounce
        repo.toggleWeight()
        awaitTrue("the dial turns it back on") { commands("enable_weight").isNotEmpty() && motor.enabled }
        awaitTrue("and the notice is gone") { repo.uiStateFlow.value.safetyEvent == null }
    }

    @Test
    fun `a bar tilt whose weight-off frame came first is over once the weight is back on too`() = withRepo {
        startRoutine("Bench Press" to 45.0)
        motor.enabled = true
        awaitTrue("weight on") { repo.latestTelemetryFrame().weightEnabled }
        motor.enabled = false
        awaitTrue("weight off") { repo.weightOffConfirmedForTest() }
        daemonSends("""{"type":"safety_event","reason":"BAR_TILT_CUTOUT","delta":14.2,"timestamp":1}""")
        awaitTrue("the notice shows") { repo.uiStateFlow.value.safetyEvent?.isBarTilt == true }
        motor.enabled = true
        awaitTrue("and is gone") { repo.uiStateFlow.value.safetyEvent == null }
    }

    @Test
    fun `a bar tilt never replaces a cutout to acknowledge`() = withRepo {
        startRoutine("Bench Press" to 45.0)
        daemonSends("""{"type":"safety_event","reason":"WATCHDOG_TIMEOUT","timestamp":2}""")
        daemonSends("""{"type":"safety_event","reason":"BAR_TILT_CUTOUT","delta":14.2,"timestamp":3}""")
        awaitTrue("the cutout shows") { repo.uiStateFlow.value.safetyEvent?.reason == "WATCHDOG_TIMEOUT" }
        delay(200)
        assertEquals("WATCHDOG_TIMEOUT", repo.uiStateFlow.value.safetyEvent?.reason)
        assertTrue(repo.uiStateFlow.value.cutoutHoldsEngage)
    }

    @Test
    fun `any other cutout still has to be acknowledged`() = withRepo {
        startRoutine("Bench Press" to 45.0)
        daemonSends("""{"type":"safety_event","reason":"WATCHDOG_TIMEOUT","timestamp":1}""")
        awaitTrue("the cutout shows") { repo.uiStateFlow.value.safetyEvent != null }
        awaitTrue("weight off") { repo.weightOffConfirmedForTest() }
        clearCommands()
        delay(400)
        assertEquals(listOf("Acknowledge safety cutout banner before re-engaging"), messagesFrom { repo.setWeightEnabled(true) })
        assertEquals(emptyList<JsonObject>(), commands("enable_weight"))
        motor.enabled = true
        awaitTrue("a handle turned the weight on") { repo.latestTelemetryFrame().weightEnabled }
        assertTrue(repo.uiStateFlow.value.safetyEvent != null, "never clears by itself")
        repo.acknowledgeSafetyEvent()
        assertNull(repo.uiStateFlow.value.safetyEvent)
    }

    @Test
    fun `a refused press's own latch the daemon is still confirming off plays no engage or weight-off cue`() = withRepo {
        // tonal-dsx.180: the board latches a refused handle press on by itself; while the daemon confirms it off its
        // frames read FAULT marked held_press_confirming. Only the press's notice follows: no cue, no cutout.
        startRoutine("Dumbbell Curl" to 40.0)
        awaitTrue("the motor is at the lowest weight") { motor.weightLb == 5.0 }
        fun weightCues() = effects.filterIsInstance<KioskEffect.PlayCue>().map { it.cue }.filter {
            it == com.swonal.kiosk.audio.SwonalSoundEngine.Cue.WEIGHT_ENGAGE ||
                it == com.swonal.kiosk.audio.SwonalSoundEngine.Cue.WEIGHT_DISENGAGE ||
                it == com.swonal.kiosk.audio.SwonalSoundEngine.Cue.SAFETY_CUTOUT
        }
        effects.clear()
        motor.motorState = "FAULT"
        motor.heldPressConfirming = true
        motor.enabled = true
        awaitTrue("the latch frame landed") { repo.latestTelemetryFrame().weightEnabled }
        assertFalse(repo.latestTelemetryFrame().faultShown, "no fault banner for the press's own FAULT")
        motor.enabled = false
        awaitTrue("the off frame landed") { !repo.latestTelemetryFrame().weightEnabled }
        motor.motorState = "IDLE_WEIGHT_OFF"
        motor.heldPressConfirming = false
        val shown = messagesFrom {
            daemonSends("""{"type":"safety_event","reason":"OFF_TONAL_STEP","source":"button","message":"Refused","timestamp":1}""")
        }
        assertEquals(listOf(OffTonal.BUTTON_HELD_MESSAGE), shown)
        assertEquals(emptyList<com.swonal.kiosk.audio.SwonalSoundEngine.Cue>(), weightCues())
        assertNull(repo.uiStateFlow.value.safetyEvent, "no cutout banner")

        // A quiet engage whose confirmation then ends with the latch still on (not confirmed off: a cutout follows): the
        // weight off that ends it later is no longer the press's, and plays its cue (Neon, round 3).
        effects.clear()
        motor.motorState = "FAULT"
        motor.heldPressConfirming = true
        motor.enabled = true
        awaitTrue("the latch frame landed") { repo.latestTelemetryFrame().weightEnabled }
        motor.heldPressConfirming = false
        awaitTrue("the confirmation is over, the latch still on") {
            repo.latestTelemetryFrame().let { it.weightEnabled && !it.heldPressConfirming }
        }
        motor.enabled = false
        motor.motorState = "IDLE_WEIGHT_OFF"
        awaitTrue("the weight-off cue plays: ${weightCues()}") {
            weightCues() == listOf(com.swonal.kiosk.audio.SwonalSoundEngine.Cue.WEIGHT_DISENGAGE)
        }

        // The same latch with no such mark (an engage the daemon didn't refuse, or an older daemon): both cues, as before.
        effects.clear()
        motor.enabled = true
        awaitTrue("engaged") { repo.latestTelemetryFrame().weightEnabled }
        motor.enabled = false
        awaitTrue("off") { !repo.latestTelemetryFrame().weightEnabled }
        awaitTrue("both cues: ${weightCues()}") {
            weightCues() == listOf(
                com.swonal.kiosk.audio.SwonalSoundEngine.Cue.WEIGHT_ENGAGE,
                com.swonal.kiosk.audio.SwonalSoundEngine.Cue.WEIGHT_DISENGAGE
            )
        }
    }

    @Test
    fun `a FAULT the daemon doesn't mark as a refused press's stays a fault, cue and banner included`() = withRepo {
        startRoutine("Dumbbell Curl" to 40.0)
        motor.motorState = "FAULT"
        awaitTrue("a FAULT frame landed") { repo.latestTelemetryFrame().motorState == "FAULT" }
        assertTrue(repo.latestTelemetryFrame().faultShown)
        // The press's confirmation gave up: a cutout, with its alarm.
        effects.clear()
        daemonSends(
            """{"type":"safety_event","reason":"HELD_PRESS_NOT_CONFIRMED_OFF","source":"button",""" +
                """"held_reason":"OFF_TONAL_STEP","message":"may still be on","timestamp":1}"""
        )
        awaitTrue("the cutout cue plays") {
            effects.any { it is KioskEffect.PlayCue && it.cue == com.swonal.kiosk.audio.SwonalSoundEngine.Cue.SAFETY_CUTOUT }
        }
    }

    @Test
    fun `with nothing entered, logged, stepped or best for a move, the card prefills no weight, never the motor's lowest`() = withRepo {
        // tonal-dui.21: a Free Lift of the curl with no set of it on record (Kevin's 12-15 set was deleted in a cleanup).
        awaitTrue("the kiosk confirms the weight off") { repo.weightOffConfirmedForTest() }
        assertEquals("Dumbbell Curl", repo.uiStateFlow.value.activeExercise?.name)
        awaitTrue("the motor is at the lowest weight") { motor.weightLb == 5.0 }
        effects.clear()
        repo.logCompletedSet()
        awaitTrue("the Done off the Tonal prompt opens") { effects.any { it is KioskEffect.ConfirmReps } }
        val prompt = effects.filterIsInstance<KioskEffect.ConfirmReps>().single()
        assertEquals(KioskEffect.OffTonalEntry(null, "LB", askWeight = true), prompt.offTonal)
        // Its Log Set needs a weight; a confirmation without one logs nothing.
        assertEquals(listOf(OFF_TONAL_WEIGHT_NEEDED), messagesFrom { repo.confirmRepCount(10, prompt.promptId) })
        assertEquals(emptyList<com.swonal.kiosk.model.SetLog>(), setsLogged())
    }

    @Test
    fun `after a restart the card prefills the newest set logged of the move, not the best`() = withRepo {
        awaitTrue("the kiosk confirms the weight off") { repo.weightOffConfirmedForTest() }
        assertEquals("Dumbbell Curl", repo.uiStateFlow.value.activeExercise?.name)
        suspend fun logViaCard(weightLb: Double) {
            effects.clear()
            val logged = setsLogged().size
            repo.logCompletedSet()
            awaitTrue("prompt") { effects.any { it is KioskEffect.ConfirmReps } }
            repo.confirmRepCount(10, effects.filterIsInstance<KioskEffect.ConfirmReps>().last().promptId, weightLb = weightLb)
            awaitTrue("logged at $weightLb") { runBlocking { setsLogged().size } == logged + 1 }
        }
        logViaCard(30.0)
        logViaCard(25.0)
        awaitTrue("their best on it is 30 lb") {
            repo.uiStateFlow.value.prs.firstOrNull { it.exerciseId == exerciseId("Dumbbell Curl") }?.maxWeightLb == 30.0
        }
        repo.forgetOffTonalEntriesForTest() // a kiosk restart: this run's entries are gone, the logged sets stay
        effects.clear()
        repo.logCompletedSet()
        awaitTrue("prompt") { effects.any { it is KioskEffect.ConfirmReps } }
        assertEquals(25.0, effects.filterIsInstance<KioskEffect.ConfirmReps>().single().offTonal?.suggestedWeightLb)
    }

    @Test
    fun `another client's pick of an off-Tonal move sets the hold as it shows, with no frame after it`() = withRepo {
        // CodeRabbit (#339 round 3): the hold went out on the next frame's check only, so a press in between wasn't held.
        awaitTrue("the kiosk confirms the weight off") { repo.weightOffConfirmedForTest() }
        repo.selectFreeExercise(repo.uiStateFlow.value.exercises.first { it.name == "Bench Press" })
        awaitTrue("the bench shows, unheld") {
            repo.uiStateFlow.value.activeExercise?.name == "Bench Press" && offTonalHolds().lastOrNull() == false
        }
        streaming.set(false)
        delay(100)
        fun serverPicks(name: String) = repo.handleServerMessageForTest(
            WsInboundMessage.SessionStateUpdate(repo.uiStateFlow.value.sessionState.copy(activeExerciseId = exerciseId(name)))
        )
        fun frame(on: Boolean) = repo.handleLocalTelemetryFrame(
            com.swonal.kiosk.model.TelemetryFrame(weightEnabled = on, targetWeightLb = motor.weightLb)
        )
        // Shown at once (the weight reads off on a fresh frame).
        frame(on = false)
        clearCommands()
        serverPicks("Dumbbell Curl")
        assertEquals("Dumbbell Curl", repo.uiStateFlow.value.activeExercise?.name)
        awaitTrue("held with no frame since: ${holdCommandsInOrder()}") { offTonalHolds() == listOf(true) }

        // Back to the bench (the kiosk's own pick), then another off-Tonal move picked while the weight reads on (a
        // repeat of the server's last pick is no change): shown on the frame that reads it off, held with that frame.
        repo.selectFreeExercise(repo.uiStateFlow.value.exercises.first { it.name == "Bench Press" })
        awaitTrue("the bench shows, unheld") {
            repo.uiStateFlow.value.activeExercise?.name == "Bench Press" && offTonalHolds().lastOrNull() == false
        }
        frame(on = true)
        clearCommands()
        serverPicks("Push-Up")
        assertEquals("Bench Press", repo.uiStateFlow.value.activeExercise?.name, "held while the weight reads on")
        frame(on = false)
        assertEquals("Push-Up", repo.uiStateFlow.value.activeExercise?.name)
        awaitTrue("held with that frame: ${holdCommandsInOrder()}") { offTonalHolds() == listOf(true) }
    }

    @Test
    fun `turning off another app's load says the kiosk is turning it off, and warns when no route took the WEIGHT OFF`() = withRepo {
        startRoutine("Dumbbell Curl" to 40.0)
        // The daemon stops answering (its socket and its HTTP WEIGHT OFF), just after a frame read 60 lb engaged.
        streaming.set(false)
        daemonRefusing.set(true)
        closeDaemonSocket()
        awaitTrue("the daemon link is down") { !repo.localDaemon.connected.value }
        messages.clear()
        repo.handleLocalTelemetryFrame(com.swonal.kiosk.model.TelemetryFrame(weightEnabled = true, targetWeightLb = 60.0))
        awaitTrue("says it is turning the weight off, not that it was") { messages.contains(OffTonal.WEIGHT_TURNING_OFF) }
        awaitTrue("and that WEIGHT OFF may not have worked: ${messages.toList()}") { messages.contains(WEIGHT_OFF_UNANSWERED) }
    }

    @Test
    fun `the lowest weight left engaged on an off-Tonal step is turned off once a refused press has had its time`() = withRepo {
        repo.offTonalLowestEngagedGraceMs = 1_500L
        startRoutine("Dumbbell Curl" to 40.0)
        awaitTrue("the motor is at the lowest weight") { motor.weightLb == 5.0 }
        clearCommands()
        // An app's own Weight On at the lowest weight (a home server's web page showing a Tonal move): no daemon
        // disengage follows it, as one does a refused handle press.
        motor.enabled = true
        delay(600)
        assertEquals(emptyList<JsonObject>(), commands("disable_weight"), "not at once: a refused press's latch is the daemon's")
        awaitTrue("turned off once the grace has run") { commands("disable_weight").isNotEmpty() && !motor.enabled }
    }

    @Test
    fun `a new kiosk showing an off-Tonal move sends the hold set first, never a cleared one before it`() = withRepo {
        // A fresh repository and daemon client (a kiosk process after a restart), the curl shown from the start.
        assertTrue(repo.offTonalShown())
        awaitTrue("a hold went out") { offTonalHolds().isNotEmpty() }
        assertEquals(true, offTonalHolds().first(), "${offTonalHolds()}")
    }

    /** With no motor ([withRepo] daemonUp = false): starts a routine of a 40 lb curl, then a 45 lb bench. */
    private suspend fun Harness.startCurlThenBenchWithNoMotor() {
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "", userId = "u-alex", name = "No Tonal",
                blocks = listOf(
                    WorkoutBlock(blockType = "STRAIGHT_SET", restSeconds = 60, items = listOf(WorkoutBlockItem(exerciseId = exerciseId("Dumbbell Curl"), sets = 1, targetReps = 10, targetWeightLb = 40.0))),
                    WorkoutBlock(blockType = "STRAIGHT_SET", restSeconds = 60, items = listOf(WorkoutBlockItem(exerciseId = exerciseId("Bench Press"), sets = 1, targetReps = 10, targetWeightLb = 45.0)))
                )
            )
        )
        awaitTrue("the routine started") {
            repo.uiStateFlow.value.routineSteps.size == 2 && repo.uiStateFlow.value.sessionState.activeSessionId != null &&
                repo.uiStateFlow.value.activeExercise?.name == "Dumbbell Curl"
        }
    }

    @Test
    fun `with no motor at all, reps entered with the rep buttons still log an off-Tonal set`() = withRepo(daemonUp = false) {
        startCurlThenBenchWithNoMotor()
        repeat(8) { assertTrue(repo.adjustSetReps(1)) }
        repo.logCompletedSet()
        awaitTrue("logged: ${messages.toList()}") { runBlocking { setsLogged().size } == 1 }
        val set = setsLogged().single()
        assertEquals(8, set.repsCompleted)
        assertEquals(40.0, set.weightLb, "the weight the card would prefill (the step's), never a motor's")
        assertEquals("standard", set.mode)
    }

    @Test
    fun `with no motor at all, a rep count passed in logs an off-Tonal set at the prefill weight`() = withRepo(daemonUp = false) {
        startCurlThenBenchWithNoMotor()
        repo.logCompletedSet(10)
        awaitTrue("logged: ${messages.toList()}") { runBlocking { setsLogged().size } == 1 }
        val set = setsLogged().single()
        assertEquals(10, set.repsCompleted)
        assertEquals(40.0, set.weightLb)
        assertEquals("standard", set.mode)
        assertTrue(effects.none { it is KioskEffect.ConfirmReps }, "no card: it can't open with no motor")
    }

    companion object {
        private const val AWAIT_MS = 10_000L
    }
}
