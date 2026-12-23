package com.swonal.kiosk.net

import com.swonal.kiosk.model.BarWeight
import com.swonal.kiosk.model.ExercisePref
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.WeightLimits
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Smart Bar moves through the repository: what the stepper and the coach send to the motor is per arm, half the
 * bar total the lifter sees; handle moves are unchanged; a suggestion made for one kind of move is never applied
 * to the other. The weight buttons go from the last weight sent ([SwonalRepository.stepWeight], `main`'s #375/#378),
 * which is per cable: each check below fails if a bar move's step, keypad, pill or modifier doubles or halves it.
 */
class BarTotalRepositoryTest {

    private val seed = """
        {
          "users": [
            { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" },
            { "id": "u-blake", "name": "Blake", "avatarColor": "#10B981", "weightUnit": "LB" }
          ],
          "exercises": [
            { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false },
            { "id": "ex-deadlift", "name": "Deadlift", "muscleGroup": "Legs", "accessory": "BAR", "defaultWeight": 45, "unilateral": false }
          ]
        }
    """.trimIndent()

    /** Picks the move in Free Lift and waits for it, keeping what was recorded so far. */
    private suspend fun CoachRepoHarness.pick(id: String) {
        val ex = repo.uiStateFlow.value.exercises.first { it.id == id }
        repo.selectFreeExercise(ex)
        withTimeout(CoachRepoHarness.AWAIT_MS) { while (repo.uiStateFlow.value.activeExercise?.id != id) delay(20) }
        settle()
    }

    /** [pick], then forgets what was recorded, so the test sees only what follows. */
    private suspend fun CoachRepoHarness.select(id: String) {
        pick(id)
        clear()
    }

    private fun CoachRepoHarness.sentWeights(): List<Double> = commands().filter { "\"set_weight\"" in it }
        .map { SwonalJson.parseToJsonElement(it).jsonObject["weight_lb"]!!.jsonPrimitive.double }

    /** Waits for the [count]th `set_weight` since the last [clear]. */
    private suspend fun CoachRepoHarness.awaitSetWeights(count: Int) {
        withTimeout(CoachRepoHarness.AWAIT_MS) { while (sentWeights().size < count) delay(10) }
    }

    /** The per-arm target the dial holds and the number it shows ([BarWeight.shownLb]: the total on a bar move). */
    private fun CoachRepoHarness.dial(): Pair<Double, Double> {
        val perArm = repo.telemetryFlow.value.targetWeightLb
        return perArm to BarWeight.shownLb(perArm, repo.uiStateFlow.value.activeBarMove)
    }

    @Test
    fun `SAFETY the stepper on a bar move moves the total, half a pound per arm per lb`() = withCoachRepo(seed = seed) {
        select("ex-deadlift")
        assertTrue(repo.uiStateFlow.value.activeBarMove)
        val before = repo.telemetryFlow.value.targetWeightLb
        repo.stepWeight(1.0)
        awaitCommand("set_weight")
        assertEquals(listOf(before + 0.5), sentWeights())
        clear()
        repo.stepWeight(5.0)
        awaitCommand("set_weight")
        assertEquals(listOf(before + 3.0), sentWeights())
    }

    @Test
    fun `the stepper on a handle move is per arm, as before`() = withCoachRepo(seed = seed) {
        select("ex-bench")
        assertFalse(repo.uiStateFlow.value.activeBarMove)
        val before = repo.telemetryFlow.value.targetWeightLb
        repo.stepWeight(1.0)
        awaitCommand("set_weight")
        assertEquals(listOf(before + 1.0), sentWeights())
    }

    @Test
    fun `SAFETY switching between a bar move and a handle move never doubles the weight sent`() = withCoachRepo(seed = seed) {
        // Nothing is cleared after the start: every set_weight the daemon gets across the switches is checked.
        select("ex-bench")
        val start = repo.telemetryFlow.value.targetWeightLb
        val expected = mutableListOf<Double>()

        /** A weight change on the move now picked: the motor gets exactly [perArm], and the dial shows it. */
        suspend fun sends(perArm: Double, shown: Double, act: suspend () -> Unit) {
            act()
            expected += perArm
            awaitSetWeights(expected.size)
            settle()
            assertEquals(expected, sentWeights(), "every set_weight so far")
            assertEquals(perArm to shown, dial())
        }

        // Handle move: per arm, as before.
        sends(start + 1.0, start + 1.0) { repo.stepWeight(1.0) }
        val handles = start + 1.0

        // To the bar move: the switch itself sends no weight, the dial shows the same per-arm weight doubled.
        pick("ex-deadlift")
        assertTrue(repo.uiStateFlow.value.activeBarMove)
        assertEquals(expected, sentWeights(), "the switch to the bar move sent a weight")
        assertEquals(handles to handles * 2, dial())
        // A step moves the total by 1 lb (0.5 per arm), a typed or spoken total sends half.
        sends(handles + 0.5, handles * 2 + 1.0) { repo.stepWeight(1.0) }
        repo.askCoach("set weight to 61 pounds")
        awaitCoachReply()
        val target = repo.uiStateFlow.value.coachAction!!
        sends(30.5, 61.0) { repo.executeCoachAction(target) }

        // Back to the handle move: nothing sent on the switch, and the per-arm weight is not the 61 shown before.
        pick("ex-bench")
        assertFalse(repo.uiStateFlow.value.activeBarMove)
        assertEquals(expected, sentWeights(), "the switch to the handle move sent a weight")
        assertEquals(30.5 to 30.5, dial())
        sends(31.5, 31.5) { repo.stepWeight(1.0) }

        // And to the bar move once more: a step down moves the total down by 5 (2.5 per arm).
        pick("ex-deadlift")
        assertEquals(expected, sentWeights(), "the second switch to the bar move sent a weight")
        sends(29.0, 58.0) { repo.stepWeight(-5.0) }

        // On every bar-move send the motor got half the total the dial showed; nothing ever reached the 61 shown.
        assertEquals(listOf(start + 1.0, start + 1.5, 30.5, 31.5, 29.0), sentWeights())
        assertTrue(sentWeights().all { it <= 31.5 }, "sent ${sentWeights()}")
    }

    @Test
    fun `SAFETY a spoken target on a bar move is a total, and the motor gets half`() = withCoachRepo(seed = seed) {
        select("ex-deadlift")
        repo.askCoach("set weight to 80 pounds")
        assertEquals("Tap to set 80 LB TOTAL.", awaitCoachReply())
        val action = repo.uiStateFlow.value.coachAction!!
        assertEquals(40.0, action.weightLb)
        assertEquals("Set 80 LB TOTAL", action.label)
        settle()
        assertEquals(emptyList<String>(), motorCommands())
        repo.executeCoachAction(action)
        awaitCommand("set_weight")
        assertEquals(listOf(40.0), sentWeights())
    }

    @Test
    fun `SAFETY a spoken step on a bar move moves the total`() = withCoachRepo(seed = seed) {
        select("ex-deadlift")
        val before = repo.telemetryFlow.value.targetWeightLb
        repo.askCoach("add 10 pounds")
        awaitCoachReply()
        val action = repo.uiStateFlow.value.coachAction!!
        assertEquals(5.0, action.deltaLb)
        assertEquals("Adjust +10 LB TOTAL", action.label)
        repo.executeCoachAction(action)
        awaitCommand("set_weight")
        assertEquals(listOf(before + 5.0), sentWeights())
    }

    @Test
    fun `SAFETY a coach target offered on a bar move is not applied once the move is a handle move`() = withCoachRepo(seed = seed) {
        select("ex-deadlift")
        repo.askCoach("set weight to 80 pounds")
        awaitCoachReply()
        val action = repo.uiStateFlow.value.coachAction!!
        select("ex-bench")
        repo.executeCoachAction(action)
        awaitMessage(SwonalRepository.COACH_ACTION_MOVE_CHANGED)
        settle()
        assertEquals(emptyList<Double>(), sentWeights())
        assertNull(repo.uiStateFlow.value.coachAction)
    }

    @Test
    fun `SAFETY a coach target offered on a handle move is not applied as a total on a bar move`() = withCoachRepo(seed = seed) {
        select("ex-bench")
        repo.askCoach("set weight to 80 pounds")
        awaitCoachReply()
        val action = repo.uiStateFlow.value.coachAction!!
        assertEquals(80.0, action.weightLb)
        assertEquals("Set 80 LB", action.label)
        select("ex-deadlift")
        repo.executeCoachAction(action)
        awaitMessage(SwonalRepository.COACH_ACTION_MOVE_CHANGED)
        settle()
        assertEquals(emptyList<Double>(), sentWeights())
    }

    @Test
    fun `SAFETY a coach target is refused when the move changes between its check and the send`() = withCoachRepo(seed = seed) {
        // CodeRabbit #380: the move is checked again under the lock the exercise change publishes under.
        select("ex-deadlift")
        repo.askCoach("set weight to 80 pounds")
        awaitCoachReply()
        val action = repo.uiStateFlow.value.coachAction!!
        assertTrue(action.barTotal)
        assertEquals(40.0, action.weightLb)
        clear()
        // Between the tap's checks and the send's lock, the lifter picks the handle move.
        repo.beforeCoachLoadLockForTest = {
            repo.beforeCoachLoadLockForTest = null
            repo.selectFreeExercise(repo.uiStateFlow.value.exercises.first { it.id == "ex-bench" })
            kotlinx.coroutines.runBlocking {
                withTimeout(CoachRepoHarness.AWAIT_MS) {
                    while (repo.uiStateFlow.value.activeExercise?.id != "ex-bench") delay(10)
                }
            }
        }
        repo.executeCoachAction(action)
        awaitMessage(SwonalRepository.COACH_ACTION_MOVE_CHANGED)
        settle()
        // The bar total's half (40 per cable) never went out on the handle move.
        assertFalse(40.0 in sentWeights(), "sent: ${sentWeights()}")
        assertFalse(repo.uiStateFlow.value.activeBarMove)
        assertNull(repo.uiStateFlow.value.coachAction)
    }

    @Test
    fun `SAFETY a coach step is cleared when the move changes between its check and the send`() = withCoachRepo(seed = seed) {
        // The move check comes before the dial check (Neon review): a change of move usually moves the dial too.
        barAt(40.0)
        repo.askCoach("add 10 pounds")
        awaitCoachReply()
        val action = repo.uiStateFlow.value.coachAction!!
        assertTrue(action.barTotal)
        clear()
        repo.beforeCoachLoadLockForTest = {
            repo.beforeCoachLoadLockForTest = null
            repo.selectFreeExercise(repo.uiStateFlow.value.exercises.first { it.id == "ex-bench" })
            kotlinx.coroutines.runBlocking {
                withTimeout(CoachRepoHarness.AWAIT_MS) {
                    while (repo.uiStateFlow.value.activeExercise?.id != "ex-bench") delay(10)
                }
            }
            // The handle move's own load moves the dial, as a switch would.
            frame(25.0)
        }
        repo.executeCoachAction(action)
        awaitMessage(SwonalRepository.COACH_ACTION_MOVE_CHANGED)
        settle()
        assertFalse(SwonalRepository.COACH_STEP_DIAL_MOVED in messages())
        // Nothing stepped from the bar's 40 per cable went out on the handle move, and the button is gone.
        assertEquals(emptyList<Double>(), sentWeights().filter { it == 45.0 || it == 30.0 })
        assertNull(repo.uiStateFlow.value.coachAction)
    }

    @Test
    fun `a lowered load's notice counts in the move it loads, sent before that move shows`() =
        withCoachRepo(seed = seed, legacyWeightRange = false) {
            // CodeRabbit #380: a change's load goes out before its move is shown. A Tonal 1 (100 lb per cable); each move
            // remembers more per cable than the machine takes.
            repo.localEngine.saveExercisePref(ExercisePref("u-alex", "ex-deadlift", 150.0))
            repo.localEngine.saveExercisePref(ExercisePref("u-alex", "ex-bench", 140.0))
            repo.refreshAppState()
            select("ex-bench")
            // To the bar move: its 300 total, lowered to 200 total (100 per cable), said in bar totals.
            pick("ex-deadlift")
            awaitMessage("300 LB total is over the 200 LB total limit. Set to 200 LB total.")
            assertFalse(messages().any { it.startsWith("150 LB is over") }, "said per cable: ${messages()}")
            // Back to the handle move: per cable, never twice it.
            pick("ex-bench")
            awaitMessage("140 LB is over the 100 LB per cable limit. Set to 100 LB.")
            assertFalse(messages().any { it.startsWith("280 LB total") }, "said as a total: ${messages()}")
        }

    // --- the weight buttons, from the last weight sent (main's #375/#378) --------------------------------------

    /** A live frame from the local daemon: [perArmLb] on each cable in [mode] at [pct], weight off. */
    private fun CoachRepoHarness.frame(perArmLb: Double, mode: String = "standard", pct: Int = 0) =
        repo.handleLocalTelemetryFrame(TelemetryFrame(targetWeightLb = perArmLb, profileMode = mode, modifierPct = pct))

    /** The bar move picked, the dial on [perArmLb] per cable (twice that shown), and nothing sent so far counts. */
    private suspend fun CoachRepoHarness.barAt(perArmLb: Double, mode: String = "standard", pct: Int = 0) {
        select("ex-deadlift")
        assertTrue(repo.uiStateFlow.value.activeBarMove)
        frame(perArmLb, mode, pct)
        settle()
        clear()
        assertEquals(perArmLb, repo.latestTelemetryFrame().targetWeightLb)
    }

    /** Each `set_weight` since the last [clear] as "weight mode pct". */
    private fun CoachRepoHarness.sentLoads(): List<String> = commands()
        .map { SwonalJson.parseToJsonElement(it).jsonObject }
        .filter { it["type"]?.jsonPrimitive?.content == "set_weight" }
        .map { "${it["weight_lb"]!!.jsonPrimitive.double} ${it["profile"]?.jsonPrimitive?.content} ${it["modifier_pct"]?.jsonPrimitive?.int}" }

    @Test
    fun `SAFETY quick taps on a bar move step the bar total from the last weight sent, half of it per cable`() =
        withCoachRepo(seed = seed) {
            // However slow this runner is, the frame below counts as one built before the tap went out.
            repo.tapBaseSettleMs = STALE_FOR_THIS_TEST_MS
            barAt(50.0) // 100 lb total
            repo.stepWeight(-5.0)
            awaitSetWeights(1)
            // -5 on the bar: 95 total, 47.5 per cable (not 45: that is -5 per cable, -10 on the bar).
            assertEquals(listOf(47.5), sentWeights())
            // The daemon built this frame before it had the tap: the dial reads 50 per cable (100) again.
            frame(50.0)
            repo.stepWeight(-5.0)
            awaitSetWeights(2)
            // From the last weight sent (95 total), not the stale 100: 90 total, 45 per cable.
            assertEquals(listOf(47.5, 45.0), sentWeights())
            assertEquals(45.0 to 90.0, dial())
            // +5 on the bar is +2.5 per cable: 95 total, never 100 (+5 per cable) or 92.5 (+2.5 on the bar).
            repo.stepWeight(5.0)
            awaitSetWeights(3)
            assertEquals(listOf(47.5, 45.0, 47.5), sentWeights())
            assertEquals(47.5 to 95.0, dial())
        }

    /** Has the daemon's /health report a Tonal 2 (125 lb per cable) and waits for the kiosk to take it. */
    private suspend fun CoachRepoHarness.reportTonal2() {
        healthJson.set(
            """{"status":"ok","minimum_resistance_lb":5,"maximum_resistance_lb":125,"machine_model":"tonal2","model_max_per_cable_lb":125}"""
        )
        repo.refreshDiagnostics()
        withTimeout(CoachRepoHarness.AWAIT_MS) { while (repo.uiStateFlow.value.weightLimits.maxLb != 125.0) delay(10) }
    }

    @Test
    fun `SAFETY a +5 tap on a bar move at the top stops at 200 lb total on a Tonal 1, 100 per cable`() =
        withCoachRepo(seed = seed, legacyWeightRange = false) {
            // A Tonal 1's 100 lb per cable: twice it on the bar.
            assertEquals(WeightLimits.MACHINE_DEFAULT, repo.uiStateFlow.value.weightLimits)
            barAt(98.0) // 196 total
            repo.stepWeight(5.0)
            awaitSetWeights(1)
            assertEquals(listOf(100.0), sentWeights())
            assertEquals(100.0 to 200.0, dial())
        }

    @Test
    fun `SAFETY a +5 tap on a bar move at the top stops at 250 lb total on a Tonal 2, 125 per cable`() =
        withCoachRepo(seed = seed, legacyWeightRange = false) {
            reportTonal2()
            barAt(123.0) // 246 total
            repo.stepWeight(5.0)
            awaitSetWeights(1)
            assertEquals(listOf(125.0), sentWeights())
            assertEquals(125.0 to 250.0, dial())
            // The keypad's 300 total from 120 total: the bar's top there, 125 per cable (250 total), never 150.
            barAt(60.0)
            assertEquals(
                125.0,
                BarWeight.perArmFromShown(300.0, "LB", bar = true, repo.uiStateFlow.value.weightLimits)
            )
            // And the repository holds a weight handed in past it (not through perArmFromShown) to the same top.
            assertTrue(repo.enterWeight(150.0, typedAsBarTotal = true))
            awaitSetWeights(1)
            assertEquals(listOf(125.0), sentWeights())
            assertEquals(125.0 to 250.0, dial())
        }

    @Test
    fun `SAFETY the keypad on a bar move takes the bar total and sends half per cable`() =
        withCoachRepo(seed = seed, legacyWeightRange = false) {
        barAt(50.0)
        // The keypad (WeightKeypadDialog) halves what was typed, within the motor's range, and says it was typed as a total.
        val limits = repo.uiStateFlow.value.weightLimits
        assertTrue(repo.enterWeight(BarWeight.perArmFromShown(120.0, "LB", bar = true, limits), typedAsBarTotal = true))
        awaitSetWeights(1)
        assertEquals(listOf(60.0), sentWeights())
        assertEquals(60.0 to 120.0, dial())
        // Past the bar's top on a Tonal 1: 200 total, 100 per cable, never 150 (300 halved).
        assertTrue(repo.enterWeight(BarWeight.perArmFromShown(300.0, "LB", bar = true, limits), typedAsBarTotal = true))
        awaitSetWeights(2)
        assertEquals(listOf(60.0, 100.0), sentWeights())
        // kg: 40 kg total is 88.18 lb, 88 lb total on the whole-lb grid, 44 per cable.
        assertTrue(repo.enterWeight(BarWeight.perArmFromShown(40.0, "KG", bar = true, limits), typedAsBarTotal = true))
        awaitSetWeights(3)
        assertEquals(listOf(60.0, 100.0, 44.0), sentWeights())
        }

    @Test
    fun `SAFETY a keypad weight typed for one kind of move is never set on the other`() = withCoachRepo(seed = seed) {
        // Typed as a bar total (120: 60 per cable), the move a handle move by Set Weight: 60 would be half of the 120
        // the lifter meant on handles. Nothing is sent.
        select("ex-bench")
        assertTrue(repo.enterWeight(BarWeight.perArmFromShown(120.0, "LB", bar = true), typedAsBarTotal = true))
        awaitMessage(KEYPAD_MOVE_CHANGED)
        settle()
        assertEquals(emptyList<Double>(), sentWeights())
        // Typed per cable on handles (80), the move a bar move by Set Weight: 80 per cable would be 160 on the bar,
        // twice the 80 the lifter meant. Nothing is sent.
        select("ex-deadlift")
        assertTrue(repo.enterWeight(80.0, typedAsBarTotal = false))
        awaitMessage(KEYPAD_MOVE_CHANGED)
        settle()
        assertEquals(emptyList<Double>(), sentWeights())
        // Typed as a total on the bar move it is on: sent, halved.
        assertTrue(repo.enterWeight(BarWeight.perArmFromShown(80.0, "LB", bar = true), typedAsBarTotal = true))
        awaitSetWeights(1)
        assertEquals(listOf(40.0), sentWeights())
    }

    @Test
    fun `SAFETY a mode pill and the modifier on a bar move keep the bar total shown, after a quick tap too`() =
        withCoachRepo(seed = seed) {
            repo.tapBaseSettleMs = STALE_FOR_THIS_TEST_MS
            barAt(50.0, "chains", 20) // 100 total
            repo.stepWeight(-5.0)
            awaitSetWeights(1)
            // A frame built before the tap shows 100 again; the modifier and the pill go from the 95 total sent.
            frame(50.0, "chains", 20)
            repo.stepModifierPct(5)
            awaitSetWeights(2)
            frame(50.0, "chains", 20)
            repo.setDynamicMode("eccentric")
            awaitSetWeights(3)
            // Per cable throughout: never 95 (the total sent as per cable) nor 23.75 (halved again).
            assertEquals(listOf("47.5 chains 20", "47.5 chains 25", "47.5 eccentric 25"), sentLoads())
            assertEquals(47.5 to 95.0, dial())
        }

    @Test
    fun `SAFETY a mode pill or the modifier on a bar move keeps each cable's peak within 100 lb on a Tonal 1`() =
        withCoachRepo(seed = seed, legacyWeightRange = false) {
            // A Tonal 1's 100 lb per cable holds each cable's peak to 100, 200 on the bar.
            assertEquals(WeightLimits.MACHINE_DEFAULT, repo.uiStateFlow.value.weightLimits)
            barAt(90.0) // 180 total
            // Eccentric's 25% on 90 per cable would peak at 112.5. #388 (stock's rule): the base stays 90 (180 on the
            // bar) and the mode's extra is trimmed to 11% (peak 99.9), said as the bar total the dial shows.
            repo.setDynamicMode("eccentric")
            awaitSetWeights(1)
            assertEquals(listOf("90.0 eccentric 11"), sentLoads())
            awaitMessage("Eccentric trimmed to 11% to keep the peak within 200 LB total.")
            assertEquals(90.0 to 180.0, dial())
            // The modifier up and + at the cap: each cable's peak never over 100.
            frame(90.0, "eccentric", 11)
            repo.stepModifierPct(5)
            settle()
            repo.stepWeight(5.0)
            settle()
            val peaks = commands()
                .map { SwonalJson.parseToJsonElement(it).jsonObject }
                .filter { it["type"]?.jsonPrimitive?.content == "set_weight" }
                .map {
                    Units.motorPeakLb(
                        it["weight_lb"]!!.jsonPrimitive.double,
                        it["profile"]!!.jsonPrimitive.content,
                        it["modifier_pct"]!!.jsonPrimitive.int
                    )
                }
            assertTrue(peaks.isNotEmpty() && peaks.all { it <= 100.0 }, "${sentLoads()}")
        }

    @Test
    fun `a handle move keeps the daemon's range for a mode's cap`() = withCoachRepo(seed = seed) {
        select("ex-bench")
        frame(90.0)
        settle()
        clear()
        repo.setDynamicMode("eccentric")
        awaitSetWeights(1)
        // 90 x 1.25 = 112.5, within 200 per cable: sent as it is.
        assertEquals(listOf("90.0 eccentric 25"), sentLoads())
    }

    @Test
    fun `a handle move's trim notice stays per cable`() = withCoachRepo(seed = seed, legacyWeightRange = false) {
        select("ex-bench")
        frame(90.0)
        settle()
        clear()
        repo.setDynamicMode("eccentric")
        awaitSetWeights(1)
        assertEquals(listOf("90.0 eccentric 11"), sentLoads())
        awaitMessage("Eccentric trimmed to 11% to keep the peak within 100 LB per cable.")
    }

    @Test
    fun `SAFETY the repository holds a keypad weight on a bar move to the bar's top whatever it is given`() =
        withCoachRepo(seed = seed) {
            // The tests' 5-200 lb range per cable (legacyWeightRange), above any model's: the bar is still held to the
            // most any Tonal takes per cable, 125 (250 total).
            assertEquals(WeightLimits.DEFAULT, repo.uiStateFlow.value.weightLimits)
            barAt(50.0)
            // 150 per cable handed in directly (not through BarWeight.perArmFromShown): still 125 per cable, 250 total.
            assertTrue(repo.enterWeight(150.0, typedAsBarTotal = true))
            awaitSetWeights(1)
            assertEquals(listOf(125.0), sentWeights())
            // On a handle move 150 stays 150 (the daemon's 200 per cable).
            select("ex-bench")
            assertTrue(repo.enterWeight(150.0, typedAsBarTotal = false))
            awaitSetWeights(1)
            assertEquals(listOf(150.0), sentWeights())
        }

    @Test
    fun `a capped coach step on a bar move says its cap as a bar total`() = withCoachRepo(seed = seed) {
        select("ex-deadlift")
        repo.askCoach("add 30 pounds")
        assertEquals("Coach steps are capped at 20 LB TOTAL. Tap the button for 20 LB TOTAL more.", awaitCoachReply())
    }

    @Test
    fun `SAFETY a +5 tap on a bar move made as a lifter switch's weight loads sends nothing, then steps the next lifter's total`() =
        withCoachRepo(seed = seed) {
            // No wait for the switch's load: only the load's own mark drops the tap.
            repo.switchLoadWaitMs = 0L
            repo.localEngine.saveExercisePref(ExercisePref("u-blake", "ex-deadlift", 30.0))
            repo.refreshAppState()
            barAt(50.0)
            // Alex's 100 total shown, the lifter taps +5 just as the switch to Blake sends his remembered 30 per cable:
            // the tap's step (from Alex's 50) is worked out before that send, and waits for it.
            val tap = AtomicReference<TapThread>()
            repo.beforeSetWeightForTest = {
                repo.beforeSetWeightForTest = null
                tap.set(tapOnAnotherThread())
            }
            repo.switchUser("u-blake")
            awaitTapDone(tap)
            awaitSetWeights(1)
            awaitMessage(TAP_WEIGHT_CHANGED)
            settle()
            // Blake's per-cable 30 (60 on the bar), as remembered; never 52.5 (Alex's total + 5, halved).
            assertEquals(listOf(30.0), sentWeights())
            assertTrue(repo.uiStateFlow.value.activeBarMove)
            assertEquals(30.0 to 60.0, dial())
            // A tap now steps Blake's total: 65 on the bar, 32.5 per cable.
            repo.stepWeight(5.0)
            awaitSetWeights(2)
            assertEquals(listOf(30.0, 32.5), sentWeights())
        }

    /** A +5 tap on another thread, and whether its step was worked out before the caller went on. */
    private class TapThread(val thread: Thread, val workedOut: Boolean)

    /** Starts a +5 tap on another thread, and returns once its step is worked out (as WeightControlsTest does). */
    private fun CoachRepoHarness.tapOnAnotherThread(): TapThread {
        val worked = CountDownLatch(1)
        repo.afterTapReadForTest = {
            repo.afterTapReadForTest = null
            worked.countDown()
        }
        val thread = Thread { repo.stepWeight(5.0) }.also { it.start() }
        return TapThread(thread, worked.await(CoachRepoHarness.AWAIT_MS, TimeUnit.MILLISECONDS))
    }

    private suspend fun CoachRepoHarness.awaitTapDone(tap: AtomicReference<TapThread>) {
        withTimeout(CoachRepoHarness.AWAIT_MS) { while (tap.get() == null) delay(10) }
        repo.afterTapReadForTest = null
        assertTrue(tap.get().workedOut, "the tap's step wasn't worked out before the switch went on")
        tap.get().thread.join(CoachRepoHarness.AWAIT_MS)
        assertFalse(tap.get().thread.isAlive, "the tap never finished")
    }

    private companion object {
        /** Longer than any test step takes: no frame settles a send by its arrival time alone. */
        const val STALE_FOR_THIS_TEST_MS = 60_000L
    }
}
