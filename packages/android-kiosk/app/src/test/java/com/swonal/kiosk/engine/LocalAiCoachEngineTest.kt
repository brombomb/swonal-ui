package com.swonal.kiosk.engine

import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.model.CoachSuggestedAction
import com.swonal.kiosk.model.WeightLimits
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.ui.views.DialTap
import com.swonal.kiosk.ui.views.dialTapAction
import com.swonal.kiosk.util.CryptoCompat
import com.swonal.kiosk.util.PlaintextTestCipher
import com.swonal.kiosk.util.UrlSecurity
import java.io.File
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LocalAiCoachEngineTest {

    @Test
    fun `voice command parser extracts numeric and spoken strength adjustments`() {
        val addTen = LocalAiCoachEngine.detectVoiceCommand("add ten pounds")
        assertNotNull(addTen)
        assertEquals("set_weight_delta", addTen?.type)
        assertEquals(10.0, addTen?.deltaLb)

        val dropDecimalKg = LocalAiCoachEngine.detectVoiceCommand("drop 2.5 kg")
        assertNotNull(dropDecimalKg)
        assertEquals("set_weight_delta", dropDecimalKg?.type)
        assertEquals(-5.5, dropDecimalKg?.deltaLb)

        val dropDecimalLb = LocalAiCoachEngine.detectVoiceCommand("drop 2.5 lb")
        assertNotNull(dropDecimalLb)
        assertEquals(-2.5, dropDecimalLb?.deltaLb)

        val kgDefault = LocalAiCoachEngine.detectVoiceCommand("add 5", defaultUnit = "KG")
        assertEquals(11.0, kgDefault?.deltaLb)

        val clampedDelta = LocalAiCoachEngine.detectVoiceCommand("add 50 lb")
        assertEquals(20.0, clampedDelta?.deltaLb)

        val target = LocalAiCoachEngine.detectVoiceCommand("set weight to forty five lb")
        assertNotNull(target)
        assertEquals("set_weight_target", target?.type)
        assertEquals(45.0, target?.targetLb)

        val chains = LocalAiCoachEngine.detectVoiceCommand("switch to chains mode")
        assertEquals("set_mode", chains?.type)
        assertEquals("CHAINS", chains?.mode)

        val skip = LocalAiCoachEngine.detectVoiceCommand("skip rest timer please")
        assertEquals("skip_rest", skip?.type)

        val kill = LocalAiCoachEngine.detectVoiceCommand("weight off!")
        assertEquals("set_weight_enabled", kill?.type)
        assertEquals(false, kill?.enabled)

        assertNull(LocalAiCoachEngine.detectVoiceCommand("how many calories did i burn"))
    }

    @Test
    fun `spoken coach text never holds a weight off phrase, and the rest is unchanged`() {
        // What an offline recognizer would write down on hearing the text read aloud: characters TTS doesn't
        // say dropped, a number read as its own word ("5weight" is "five weight"), lowercase words without
        // punctuation. TTS splitting "TapWeightOff" into words isn't modelled.
        fun heard(spoken: String) = spoken.lowercase()
            .replace(Regex("[\\u00AD\\u200B\\u200C\\u2060\\uFEFF]"), "")
            .replace(Regex("(?<=\\p{N})(?=\\p{L})|(?<=\\p{L})(?=\\p{N})"), " ")
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
        listOf(
            "Weight off. Great set, catch your breath.", "Rack it and rest for ninety seconds.",
            "Hit EMERGENCY STOP if it hurts", "kill weight, then drop load and turn off weight",
            "Tap the weight-off button.", "Lower the weight. Off you go!", "load off", "turn weight—off",
            "rack...it", "Don't stop, rack it yet", "Stop weight off now", "weight weight off off",
            "_Weight off_ and rest", "__rack it__", "Tap weight_off_button", "#WeightOff", "EmergencyStop",
            "5weight off", "rack it2", "wei­ght off", "wei​ght off"
        ).forEach {
            val heard = heard(LocalAiCoachEngine.spokenCoachText(it))
            assertFalse(LocalAiCoachEngine.isDisengageCommand(heard), "$it -> heard $heard")
        }
        mapOf(
            "Weight off. Great set." to "motor off. Great set.",
            "Tap the weight-off button." to "Tap the motor off button.",
            "Turn weight off." to "motor off.",
            "stop weight off" to "motor off off",
            "_Weight off_ and rest" to "_motor off_ and rest",
            "5weight off" to "5motor off",
            "wei­ght off now" to "motor off now"
        ).forEach { (reply, spoken) -> assertEquals(spoken, LocalAiCoachEngine.spokenCoachText(reply), reply) }
        listOf(
            "Keep your elbows tucked.", "Weight on, track it, and drop 5 pounds.", "Load the bar. Stop and breathe.",
            "Use your bodyweight off the bench.", "weight 5 off"
        ).forEach { assertEquals(it, LocalAiCoachEngine.spokenCoachText(it)) }
        // The replacement must neither turn the weight off nor trigger any other voice command when heard.
        assertFalse(LocalAiCoachEngine.isDisengageCommand("motor off"))
        assertNull(LocalAiCoachEngine.detectVoiceCommand("motor off"))
    }

    @Test
    fun `every weight off phrase turns the weight off when said, and is never said by the coach`() {
        listOf(
            "weight off", "turn weight off", "turn off weight", "stop weight", "rack weight", "rack it",
            "kill weight", "drop load", "emergency stop", "disable weight", "load off"
        ).forEach { phrase ->
            assertTrue(LocalAiCoachEngine.isDisengageCommand(phrase), phrase)
            val action = LocalAiCoachEngine.detectVoiceCommand(phrase)
            assertEquals("set_weight_enabled", action?.type, phrase)
            assertEquals(false, action?.enabled, phrase)
            val spread = phrase.replace(" ", " \t  ")
            assertTrue(LocalAiCoachEngine.isDisengageCommand(spread), spread)
            assertEquals("motor off", LocalAiCoachEngine.spokenCoachText(phrase.uppercase()), phrase)
        }
        listOf("weightoff", "rack items", "overweight off", "kill weighting")
            .forEach { assertFalse(LocalAiCoachEngine.isDisengageCommand(it), it) }
    }

    @Test
    fun `a weight off phrase anywhere in a prompt is a disengage, even next to another command`() {
        listOf("weight off", "Emergency stop!", "rack it", "kill weight", "load off.")
            .forEach { assertTrue(LocalAiCoachEngine.isDisengageCommand(it), it) }
        // detectVoiceCommand returns the other command for these, so only isDisengageCommand catches them.
        listOf("toggle weight off", "next set rack it", "drop twenty pounds no kill weight", "rack it i'm done with set")
            .forEach {
                assertTrue(LocalAiCoachEngine.isDisengageCommand(it), it)
                assertNotEquals("set_weight_enabled", LocalAiCoachEngine.detectVoiceCommand(it)?.type, it)
            }
        listOf("weight on", "engage weight", "toggle weight", "Form cue?", "track it", "drop 5 pounds", "")
            .forEach { assertFalse(LocalAiCoachEngine.isDisengageCommand(it), it) }
    }

    @Test
    fun `ask carries a weight target and replies with what a tap does`() = runBlocking {
        val coach = LocalAiCoachEngine(lifterDb("LB"), PlaintextTestCipher)
        val target = coach.ask("u-1", "set weight to forty five pounds", currentWeightLb = 30.0)
        assertEquals(CoachSuggestedAction(type = "set_weight_target", weightLb = 45.0, label = "Set Weight to 45 lb"), target.suggestedAction)
        assertEquals("Tap to set 45 LB.", target.reply)
        assertEquals("The dial allows 5–200 LB. Tap to set 200 LB.", coach.ask("u-1", "set weight to 250").reply)

        val add = coach.ask("u-1", "add 5 pounds", currentWeightLb = 45.0)
        assertEquals("Tap the button for 5 LB more.", add.reply)
        val drop = coach.ask("u-1", "drop 5 pounds", currentWeightLb = 45.0)
        assertEquals("Tap the button for 5 LB less.", drop.reply)
    }

    @Test
    fun `a weight target stays inside the daemon's range`() = runBlocking {
        val coach = LocalAiCoachEngine(lifterDb("LB"), PlaintextTestCipher)
        val target = coach.ask("u-1", "set weight to 100", weightLimits = WeightLimits(minLb = 5.0, maxLb = 60.0))
        assertEquals(60.0, target.suggestedAction?.weightLb)
        assertEquals("The dial allows 5–60 LB. Tap to set 60 LB.", target.reply)
    }

    @Test
    fun `a capped voice step says so, and labels show what is sent in the lifter's unit`() = runBlocking {
        val coach = LocalAiCoachEngine(lifterDb("LB"), PlaintextTestCipher)
        val capped = coach.ask("u-1", "add 50 pounds", currentWeightLb = 45.0)
        assertEquals("Coach steps are capped at 20 LB. Tap the button for 20 LB more.", capped.reply)
        assertEquals("Add +20 lb", capped.suggestedAction?.label)
        assertEquals(20.0, capped.suggestedAction?.deltaLb)

        val kilos = LocalAiCoachEngine.detectVoiceCommand("add 5 kilos")
        assertEquals("Add +11 lb", kilos?.label)
        val kgLifter = LocalAiCoachEngine.detectVoiceCommand("drop 10 pounds", defaultUnit = "KG")
        assertEquals("Drop -4.5 kg", kgLifter?.label)
        val kgCapped = LocalAiCoachEngine(lifterDb("KG"), PlaintextTestCipher).ask("u-1", "add 20")
        assertEquals("Coach steps are capped at 9.1 KG. Tap the button for 9.1 KG more.", kgCapped.reply)
    }

    @Test
    fun `a kg weight target reads as the dial and its range show it`() = runBlocking {
        val kg = LocalAiCoachEngine(lifterDb("KG"), PlaintextTestCipher).ask("u-1", "set weight to 100")
        assertEquals("The dial allows 2.5–90.5 KG. Tap to set 90.5 KG.", kg.reply)
        assertEquals("Set Weight to 90.5 kg", kg.suggestedAction?.label)
        assertEquals("Set 90.5 KG", SwonalRepository.sanitizeCoachAction(kg.suggestedAction, "KG")?.label)
    }

    @Test
    fun `local replies never claim the kiosk did something it didn't`() = runBlocking {
        val coach = LocalAiCoachEngine(lifterDb("LB"), PlaintextTestCipher)
        val claims = listOf("Setting", "Switched", "Moving", "logged!", "engaged", "skipped", "Switching", "Going back", "Target is now")
        for (prompt in listOf(
            "set weight to 50", "add 5", "drop 5", "eccentric mode", "chains mode", "next exercise",
            "previous exercise", "switch to bench press", "complete set", "skip rest", "weight on", "toggle weight",
            "weight off", "set weight to 500", "switch to next set", "switch to weight on", "switch to complete set"
        )) {
            val reply = coach.ask("u-1", prompt, currentWeightLb = 45.0).reply
            assertTrue(claims.none { reply.contains(it) }, "$prompt -> $reply")
            assertTrue(reply.contains("tap ", ignoreCase = true), "$prompt -> $reply")
            // Heard back by Voice, a reply must ask for nothing: no weight off, and no command to offer again.
            assertFalse(LocalAiCoachEngine.isDisengageCommand(reply), "$prompt -> $reply")
            assertNull(LocalAiCoachEngine.detectVoiceCommand(reply), "$prompt -> $reply")
        }
    }

    @Test
    fun `a dial instruction names the dial status its tap needs, and no tap it names engages unasked`() = runBlocking {
        val coach = LocalAiCoachEngine(lifterDb("LB"), PlaintextTestCipher)
        val engage = LocalAiCoachEngine.COACH_DIAL_ENGAGE_REPLY
        val release = LocalAiCoachEngine.COACH_DIAL_RELEASE_REPLY
        val toggle = LocalAiCoachEngine.COACH_DIAL_TOGGLE_REPLY
        val change = LocalAiCoachEngine.COACH_DIAL_CHANGE_REPLY
        assertEquals(engage, coach.ask("u-1", "weight on").reply)
        assertEquals(toggle, coach.ask("u-1", "toggle weight").reply)
        // A tap as the dial resolves it, for each status it can show; "away" is a tap off the number.
        fun tap(on: Boolean, unknown: Boolean, onNumber: Boolean) =
            dialTapAction(startedForWeightOff = unknown, statusUnknown = unknown, weightEnabled = on, editTap = onNumber)
        // The dial prints these under its number (LoadDialView.update): TARGET with the weight off, APPLIED with it
        // on, STATUS UNKNOWN with no motor status.
        val dial = File("src/main/java/com/swonal/kiosk/ui/views/LoadDialView.kt").readText()
        assertTrue("if (enabled) \"APPLIED\" else \"TARGET\"" in dial && "UNKNOWN_STATUS_LABEL = \"STATUS UNKNOWN\"" in dial)
        val off = "When the kiosk's dial reads TARGET under the number"
        // Engage: only a dial reading TARGET, away from the number; that tap engages (TOGGLE from off).
        assertTrue(engage.startsWith(off) && "away from the number" in engage, engage)
        assertEquals(DialTap.TOGGLE, tap(on = false, unknown = false, onNumber = false))
        // On the number it would open the keypad instead, which the instruction rules out.
        assertEquals(DialTap.EDIT_WEIGHT, tap(on = false, unknown = false, onNumber = true))
        // Release: APPLIED or STATUS UNKNOWN; every tap there releases (TOGGLE from on) or is WEIGHT OFF.
        assertEquals(release, coach.ask("u-1", "weight off").reply)
        assertTrue(release.startsWith("When the kiosk's dial reads APPLIED or STATUS UNKNOWN under the number"), release)
        for (onNumber in listOf(false, true)) {
            assertEquals(DialTap.TOGGLE, tap(on = true, unknown = false, onNumber = onNumber))
            for (on in listOf(false, true)) assertEquals(DialTap.WEIGHT_OFF, tap(on = on, unknown = true, onNumber = onNumber))
        }
        // The release instruction never names the weight-off dial (TARGET), whose tap would engage.
        assertFalse("TARGET" in release, release)
        // Toggle: both halves, each with its own label; a weight change: the step buttons, or the number on TARGET.
        assertTrue(toggle.startsWith(off) && "away from the number to engage" in toggle && "when it reads APPLIED, tap it to release" in toggle, toggle)
        // A weight change, step buttons included (they change the load live while APPLIED), only on TARGET.
        assertTrue(change.startsWith("$off, ") && "tapping the number" in change, change)
        assertFalse(Regex("plus|minus|\\+|-\\d").containsMatchIn(change), change)
        // None suggests an engage tap for a dial with no status, nor puts "weight" by "on" or "off" (one dropped
        // word from a phrase Voice acts on).
        val nearOnOff = Regex("\\bweight\\W+(?:\\w+\\W+)?(?:on|off)\\b", RegexOption.IGNORE_CASE)
        for (reply in listOf(engage, release, toggle, change)) {
            assertFalse("UNKNOWN" in reply.substringBefore("to engage", ""), reply)
            assertNull(nearOnOff.find(reply), reply)
        }
        // Heard back by Voice (as it is spoken), none asks for anything: no weight off, no weight on, no command.
        for (reply in listOf(engage, release, toggle, change)) {
            for (heard in listOf(reply, LocalAiCoachEngine.spokenCoachText(reply))) {
                assertFalse(LocalAiCoachEngine.isDisengageCommand(heard), heard)
                assertNull(LocalAiCoachEngine.detectVoiceCommand(heard), heard)
            }
            assertEquals(reply, LocalAiCoachEngine.spokenCoachText(reply))
        }
    }

    private suspend fun lifterDb(unit: String): SwonalDatabase = SwonalDatabase(":memory:", PlaintextTestCipher).apply {
        seedIfEmpty("""{ "users": [ { "id": "u-1", "name": "Alex", "weightUnit": "$unit" } ] }""", includeDemoUsersAndRoutines = true)
    }

    @Test
    fun `local heuristic coach answers PR and VBT prompts offline`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        db.seedIfEmpty(
            """
            {
              "users": [
                { "id": "u-1", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" }
              ],
              "exercises": [
                { "id": "ex-1", "name": "Bench Press", "muscleGroup": "Chest", "equipment": "Handles", "defaultWeight": 60, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
              ]
            }
            """.trimIndent(),
            includeDemoUsersAndRoutines = true
        )
        val workout = LocalWorkoutEngine(db)
        val session = workout.createSession("u-1")
        workout.logSet(
            sessionId = session.id,
            userId = "u-1",
            exerciseId = "ex-1",
            setNumber = 1,
            mode = "STANDARD",
            weightLb = 100.0,
            repsCompleted = 5
        )

        val coach = LocalAiCoachEngine(db, PlaintextTestCipher)
        val prResp = coach.ask("u-1", "What is my best PR right now?")
        assertEquals("local", prResp.provider)
        assertTrue(prResp.reply.contains("Bench Press"))
        assertTrue(prResp.reply.contains("1RM"))

        val vbtResp = coach.ask(
            userId = "u-1",
            prompt = "How does my bar speed look?",
            exerciseName = "Bench Press",
            currentWeightLb = 100.0,
            repCount = 6,
            meanVelocity = 34.2,
            velocityDropPct = 28.0
        )
        assertEquals("local", vbtResp.provider)
        assertTrue(vbtResp.reply.contains("28%"))
        assertTrue(vbtResp.reply.contains("dropping load") || vbtResp.reply.contains("Velocity"))
    }

    @Test
    fun `encrypts BYOK api key and calls OpenAI client when configured`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        db.seedIfEmpty(
            """{ "users": [ { "id": "u-1", "name": "Alex", "weightUnit": "LB" } ] }""",
            includeDemoUsersAndRoutines = true
        )

        var seenAuthHeader: String? = null
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            seenAuthHeader = req.header("Authorization")
            val json = """
                {
                  "choices": [
                    { "message": { "content": "Solid bar speed—stay smooth on the eccentric." } }
                  ]
                }
            """.trimIndent()
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(json.toResponseBody("application/json".toMediaType()))
                .build()
        }
        val mockHttp = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val coach = LocalAiCoachEngine(db, PlaintextTestCipher, httpClientOverride = mockHttp)

        val saved = coach.setConfig(provider = "openai", model = "gpt-4o-mini", apiKey = "sk-test-secret-6789")
        assertEquals("openai", saved.provider)
        assertTrue(saved.hasApiKey)
        assertEquals("••••6789", saved.keyHint)

        val resp = coach.ask("u-1", "Give me a form cue for bench press")
        assertEquals("openai", resp.provider)
        assertEquals("Bearer sk-test-secret-6789", seenAuthHeader)
        assertTrue(resp.reply.contains("Solid bar speed"))

        // SSRF guard: cloud providers must reject loopback and metadata URLs, while Ollama permits localhost
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { coach.setConfig(provider = "openai", baseUrl = "http://127.0.0.1:8765") }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { coach.setConfig(provider = "openai", baseUrl = "http://169.254.169.254/latest") }
        }
        val ollamaCfg = coach.setConfig(provider = "ollama", baseUrl = "http://localhost:11434")
        assertEquals("ollama", ollamaCfg.provider)
        assertEquals("http://localhost:11434", ollamaCfg.baseUrl)

        // API 23 PBKDF2-HMAC-SHA256 matches RFC 7914 / standard test vector (password, salt, c=1, dkLen=32)
        assertEquals(
            "120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b",
            CryptoCompat.derivePbkdf2("password", "salt", iterations = 1, dkLenBytes = 32)
        )
        val hashed = CryptoCompat.hashPasscode("2468")
        assertTrue(CryptoCompat.verifyPasscode("2468", hashed))

        // DNS-rebinding SSRF guard rejects loopback and metadata resolved IPs while allowing LAN IPs
        val loopbackDns = UrlSecurity.createSafeDns(
            allowLoopback = false,
            delegate = object : Dns {
                override fun lookup(hostname: String) = listOf(java.net.InetAddress.getByName("127.0.0.1"))
            }
        )
        assertThrows(java.net.UnknownHostException::class.java) {
            loopbackDns.lookup("evil-rebind.example")
        }
        val lanDns = UrlSecurity.createSafeDns(
            allowLoopback = false,
            delegate = object : Dns {
                override fun lookup(hostname: String) = listOf(java.net.InetAddress.getByName("192.168.1.50"))
            }
        )
        assertEquals("192.168.1.50", lanDns.lookup("homeassistant.local").first().hostAddress)
    }
}
