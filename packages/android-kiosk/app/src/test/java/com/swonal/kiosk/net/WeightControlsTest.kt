package com.swonal.kiosk.net

import com.swonal.kiosk.model.CoachSuggestedAction
import com.swonal.kiosk.model.ExercisePref
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.WeightLimits
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.WorkoutTemplate
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The lifter's other weight controls, beside the +/- taps ([WeightTapTest]): a mode pill's weight and the modifier
 * buttons go from the lighter of the load shown and the last one sent, and say once when the mode lowers the
 * weight; the keypad, a pill and the modifier buttons leave the dial on the motor's load and say so when no link
 * takes them while a motor is expected; a +/- tap worked out before a lifter switch showed the next lifter, or
 * before a load the kiosk sends by itself (a lifter's, a step's, a coach load) went out, goes out for no one; and
 * the weight buttons send nothing while a switched-to lifter's weight loads, unless the weight is on.
 */
class WeightControlsTest {

    /** Every `set_weight` the daemon received, in order. */
    private fun CoachRepoHarness.weightSends(): List<JsonObject> = commands()
        .map { SwonalJson.parseToJsonElement(it).jsonObject }
        .filter { it["type"]?.jsonPrimitive?.content == "set_weight" }

    /** Each `set_weight` the daemon received as "weight mode pct", in order. */
    private fun CoachRepoHarness.sentLoads(): List<String> = weightSends().map {
        "${it["weight_lb"]!!.jsonPrimitive.double} ${it["profile"]?.jsonPrimitive?.content} ${it["modifier_pct"]?.jsonPrimitive?.int}"
    }

    /** The weight of every `set_weight` the daemon received, in order. */
    private fun CoachRepoHarness.sentWeights(): List<Double> = weightSends().map { it["weight_lb"]!!.jsonPrimitive.double }

    /** Waits until the daemon received [count] `set_weight`s, and lets anything else on its way land. */
    private suspend fun CoachRepoHarness.awaitWeightSends(count: Int) {
        withTimeoutOrNull(CoachRepoHarness.AWAIT_MS) { while (weightSends().size < count) delay(10) }
        settle()
    }

    /** A live frame from the local daemon showing [lb] in [mode] at [pct], weight off. */
    private fun CoachRepoHarness.frame(lb: Double, mode: String = "standard", pct: Int = 0) =
        repo.handleLocalTelemetryFrame(TelemetryFrame(targetWeightLb = lb, profileMode = mode, modifierPct = pct))

    /** The dial shows [lb] in [mode] at [pct] (and nothing else sent while it came in counts). */
    private suspend fun CoachRepoHarness.startAt(lb: Double, mode: String = "standard", pct: Int = 0) {
        frame(lb, mode, pct)
        settle()
        clear()
        assertEquals(Triple(lb, mode, pct), shown())
    }

    private fun CoachRepoHarness.shown(): Triple<Double, String, Int> =
        repo.latestTelemetryFrame().let { Triple(it.targetWeightLb, it.profileMode, it.modifierPct) }

    private suspend fun withTimeoutUntil(timeoutMs: Long = CoachRepoHarness.AWAIT_MS, condition: () -> Boolean) {
        withTimeout(timeoutMs) { while (!condition()) delay(10) }
    }

    @Test
    fun `a mode pill or modifier button after a quick change keeps that change, though a frame built before it shows more`() =
        withCoachRepo {
            // However slow this runner is, the frames below count as ones built before the change went out.
            repo.tapBaseSettleMs = STALE_FOR_THIS_TEST_MS
            startAt(50.0, mode = "chains", pct = 20)
            repo.stepWeight(-5.0)
            awaitWeightSends(1)
            // The daemon built this frame before it had the tap: the dial reads 50 again.
            frame(50.0, mode = "chains", pct = 20)
            repo.stepModifierPct(5)
            awaitWeightSends(2)
            frame(50.0, mode = "chains", pct = 20)
            repo.setModifierPct(30)
            awaitWeightSends(3)
            // Two quick -5% taps, a frame built before the first between them: 30, 25, then 20 (not 25 again).
            repo.stepModifierPct(-5)
            awaitWeightSends(4)
            frame(45.0, mode = "chains", pct = 30)
            repo.stepModifierPct(-5)
            awaitWeightSends(5)
            frame(50.0, mode = "chains", pct = 20)
            repo.setDynamicMode("eccentric")
            awaitWeightSends(6)
            assertEquals(
                listOf(
                    "45.0 chains 20", "45.0 chains 25", "45.0 chains 30", "45.0 chains 25", "45.0 chains 20",
                    "45.0 eccentric 25"
                ),
                sentLoads()
            )
            assertEquals(Triple(45.0, "eccentric", 25), shown())
            // A frame shows Standard (another client's pick, say), which has no modifier: modifier + changes nothing
            // from it, and that is the lighter, so nothing goes out (not the Standard 45 shown again).
            frame(45.0)
            repo.stepModifierPct(5)
            settle()
            assertEquals(6, sentLoads().size, "${sentLoads()}")
        }

    @Test
    fun `a mode pill whose extra is trimmed says so, and dial taps take the extra back as the base moves`() = withCoachRepo {
        startAt(190.0)
        val changesBefore = repo.lifterWeightChangesForTest()
        fun trimmed(pct: Int) = "Eccentric trimmed to $pct% to keep the peak within 200 LB per cable."
        // Eccentric's 25% on 190 lb would be over 200 lb: the base stays 190 (Tonal's own rule) and the extra is
        // trimmed to 5% (190 x 1.05 = 199.5).
        repo.setDynamicMode("eccentric")
        awaitWeightSends(1)
        assertEquals(listOf("190.0 eccentric 5"), sentLoads())
        assertEquals(listOf(trimmed(5)), messages())
        // + from there goes from the 25% asked: 195 lb at 2% (198.9), told the new trim.
        repo.stepWeight(5.0)
        awaitWeightSends(2)
        assertEquals("195.0 eccentric 2", sentLoads().last())
        assertEquals(listOf(trimmed(5), trimmed(2)), messages())
        // - back: 5% again.
        repo.stepWeight(-5.0)
        awaitWeightSends(3)
        assertEquals("190.0 eccentric 5", sentLoads().last())
        assertEquals(listOf(trimmed(5), trimmed(2), trimmed(5)), messages())
        // Each took effect, so each is the lifter's change.
        assertEquals(changesBefore + 3, repo.lifterWeightChangesForTest())

        // Off the half-pound grid (another client's 20 kg, 44.1 lb): the range rounds it to 44, which is no trim.
        frame(44.1)
        repo.setDynamicMode("chains")
        awaitWeightSends(4)
        assertEquals("44.0 chains 25", sentLoads().last())
        assertEquals(3, messages().size)
    }

    @Test
    fun `the keypad, a mode pill or a modifier button no link takes puts the dial back and says so`() = withCoachRepo {
        startAt(50.0, mode = "chains", pct = 20)
        val changesBefore = repo.lifterWeightChangesForTest()
        repo.localDaemon.stop()
        withTimeoutUntil { !repo.localDaemon.connected.value }
        // A motor was seen moments ago: one is expected (for longer than this test), so the screen must keep in step.
        repo.motorLinkGraceMs = STALE_FOR_THIS_TEST_MS
        repo.noteMotorLinkSeenForTest()

        repo.enterWeight(70.0)
        assertEquals(Triple(50.0, "chains", 20), shown())
        repo.setDynamicMode("eccentric")
        assertEquals(Triple(50.0, "chains", 20), shown())
        repo.setAssist("spotter")
        assertEquals(Triple(50.0, "chains", 20), shown())
        repo.stepModifierPct(5)
        assertEquals(Triple(50.0, "chains", 20), shown())
        repo.setModifierPct(30)
        assertEquals(Triple(50.0, "chains", 20), shown())
        settle()
        assertEquals(List(5) { MOTOR_UNREACHABLE_NOT_CHANGED }, messages())
        // Nothing took effect: none of them is the lifter's change.
        assertEquals(changesBefore, repo.lifterWeightChangesForTest())

        // No motor expected any more (as with no Tonal at all): the dial moves, as it always has.
        repo.motorLinkGraceMs = 0L
        repo.enterWeight(70.0)
        assertEquals(Triple(70.0, "chains", 20), shown())
        assertEquals(changesBefore + 1, repo.lifterWeightChangesForTest())
        settle()
        assertEquals(List(5) { MOTOR_UNREACHABLE_NOT_CHANGED }, messages())
        assertEquals(emptyList<Double>(), sentWeights())
    }

    @Test
    fun `a +5 tap made as a lifter switch's weight loads sends nothing, never the previous lifter's weight plus 5`() =
        withCoachRepo {
            // No wait for the switch's load: only the load's own mark drops the tap.
            repo.switchLoadWaitMs = 0L
            repo.localEngine.saveExercisePref(ExercisePref("u-blake", "ex-bench", 90.0))
            repo.refreshAppState()
            startAt(50.0)
            // Alex's 50 lb shown, the lifter taps +5 just as the switch to Blake sends his remembered 90 lb: the tap's
            // step is worked out (from 50) before that send, and waits for it.
            val tap = AtomicReference<TapThread>()
            repo.beforeSetWeightForTest = {
                repo.beforeSetWeightForTest = null
                tap.set(tapOnAnotherThread())
            }
            repo.switchUser("u-blake")
            awaitTapDone(tap)
            awaitWeightSends(1)
            assertEquals(listOf(90.0), sentWeights())
            awaitMessage(TAP_WEIGHT_CHANGED)
            assertEquals(90.0, repo.latestTelemetryFrame().targetWeightLb)
            // A tap now steps from Blake's weight.
            repo.stepWeight(5.0)
            awaitWeightSends(2)
            assertEquals(listOf(90.0, 95.0), sentWeights())
        }

    @Test
    fun `a +5 tap worked out before the switch shows the next lifter sends nothing, though no weight of theirs loads`() =
        withCoachRepo {
            // Blake has nothing remembered, and no wait for a switch's load: only showing him marks the tap as stepped
            // from another lifter's load.
            repo.switchLoadWaitMs = 0L
            startAt(50.0)
            // The tap's step (from Alex's 50) is worked out as the switch shows Blake.
            val tap = AtomicReference<TapThread>()
            repo.afterSwitchActivatedForTest = {
                repo.afterSwitchActivatedForTest = null
                tap.set(tapOnAnotherThread())
            }
            repo.switchUser("u-blake")
            awaitTapDone(tap)
            awaitMessage(TAP_WEIGHT_CHANGED)
            settle()
            assertEquals(emptyList<Double>(), sentWeights())
            assertEquals(50.0, repo.latestTelemetryFrame().targetWeightLb)
        }

    /** With [accessory] on, under a 99 lb cap: 45 kg (99.2 lb, which the dial's kg rounding shows as the cap). */
    private fun a45KgKeypadWeightGoesOutAtA99LbCap(accessory: String) = withCoachRepo {
        val cap99 = WeightLimits(5.0, 99.0)
        repo.setWeightLimitsForTest(cap99)
        repo.handleLocalTelemetryFrame(
            TelemetryFrame(targetWeightLb = 50.0, profileMode = "standard", modifierPct = 0, accessory = accessory)
        )
        settle()
        clear()
        assertEquals(accessory, repo.latestTelemetryFrame().accessory)
        // As the keypad sends it, then unclamped, as a caller that skipped the keypad's own clamp would.
        repo.enterWeight(Units.parseDisplayWeightToLb(45.0, "KG", cap99))
        awaitWeightSends(1)
        repo.enterWeight(50.0)
        awaitWeightSends(2)
        repo.enterWeight(45.0 * Units.KG_TO_LB)
        awaitWeightSends(3)
        assertEquals(listOf(99.0, 50.0, 99.0), sentWeights())
    }

    @Test
    fun `SAFETY a kg weight that rounds over the cap goes out at the cap with the handles`() =
        a45KgKeypadWeightGoesOutAtA99LbCap("HANDLES")

    @Test
    fun `SAFETY a kg weight that rounds over the cap goes out at the cap on the bar`() =
        a45KgKeypadWeightGoesOutAtA99LbCap("BAR")

    @Test
    fun `the weight buttons send nothing while a switched-to lifter's weight loads, and say so`() = withCoachRepo {
        repo.localEngine.saveExercisePref(ExercisePref("u-blake", "ex-bench", 90.0))
        repo.refreshAppState()
        startAt(50.0, "chains", 20)
        // Blake is shown, his 90 lb not yet loaded, the dial still on Alex's load: +5, the keypad, a mode pill and
        // the modifier would all go from it.
        val pressed = AtomicBoolean(false)
        val entered = AtomicBoolean(true)
        repo.afterSwitchPublishedForTest = {
            repo.afterSwitchPublishedForTest = null
            repo.stepWeight(5.0)
            entered.set(repo.enterWeight(70.0))
            repo.setDynamicMode("eccentric")
            repo.setAssist("spotter")
            repo.stepModifierPct(5)
            repo.setModifierPct(30)
            pressed.set(true)
        }
        repo.switchUser("u-blake")
        withTimeoutUntil { pressed.get() }
        awaitWeightSends(1)
        // Only Blake's weight went out, and each press said why it didn't.
        assertEquals(listOf(90.0), sentWeights())
        assertEquals(List(6) { switchLoadingMessage("Blake") }, messages())
        // Answered as held: a keypad stays open on a number the lifter typed, to set again in a moment.
        assertFalse(entered.get(), "the keypad's weight was answered as set though it was held")
        // Once it's loaded, the buttons go from it.
        withTimeoutUntil { !repo.switchLoadWaitingForTest() }
        repo.stepWeight(5.0)
        awaitWeightSends(2)
        assertEquals(listOf(90.0, 95.0), sentWeights())
        assertTrue(repo.enterWeight(70.0), "the keypad's weight went out but was answered as held")
        awaitWeightSends(3)
        assertEquals(listOf(90.0, 95.0, 70.0), sentWeights())
    }

    @Test
    fun `a keypad weight typed for the lifter shown before a switch is never set for the next one`() = withCoachRepo {
        // No wait for the switch's load: only the lifter check holds the keypad's weight back.
        repo.switchLoadWaitMs = 0L
        startAt(50.0)
        // Alex's keypad: 70, typed in Alex's unit for Alex. Blake is shown before it is set.
        repo.switchUser("u-blake")
        withTimeoutUntil { repo.uiStateFlow.value.activeUser?.id == "u-blake" }
        settle()
        clear()
        assertTrue(repo.enterWeight(70.0, forLifterId = "u-alex"), "the keypad stayed open for a lifter no longer shown")
        awaitMessage(KEYPAD_LIFTER_CHANGED)
        settle()
        assertEquals(emptyList<Double>(), sentWeights())
        assertEquals(50.0, shown().first)
        // Typed for Blake, it goes out.
        assertTrue(repo.enterWeight(70.0, forLifterId = "u-blake"))
        awaitWeightSends(1)
        assertEquals(listOf(70.0), sentWeights())
    }

    @Test
    fun `a coach load no link took, put back, leaves the weight buttons waiting for the switched-to lifter's weight`() =
        withCoachRepo {
            repo.localEngine.saveExercisePref(ExercisePref("u-blake", "ex-bench", 90.0))
            repo.refreshAppState()
            // Only this test's own steps end the wait, never its bound.
            repo.switchLoadWaitMs = STALE_FOR_THIS_TEST_MS
            startAt(50.0)
            // The switch is held once it shows Blake, before it loads his 90: the dial is still Alex's 50.
            val showing = CountDownLatch(1)
            val go = CountDownLatch(1)
            repo.afterSwitchPublishedForTest = {
                repo.afterSwitchPublishedForTest = null
                showing.countDown()
                go.await(STALE_FOR_THIS_TEST_MS, TimeUnit.MILLISECONDS)
            }
            try {
                repo.switchUser("u-blake")
                assertTrue(showing.await(CoachRepoHarness.AWAIT_MS, TimeUnit.MILLISECONDS), "the switch never showed Blake")
                assertTrue(repo.switchLoadWaitingForTest(), "the switch to Blake set no wait")
                repo.localDaemon.stop()
                withTimeoutUntil { !repo.localDaemon.connected.value && !repo.uiStateFlow.value.hardwareConnected }
                // A motor was seen moments ago: one is expected, so a load no link takes is put back.
                repo.motorLinkGraceMs = STALE_FOR_THIS_TEST_MS
                repo.noteMotorLinkSeenForTest()
                val coachLoad = CoachSuggestedAction(type = "set_weight_target", weightLb = 70.0, label = "Set 70 LB")
                repo.executeCoachAction(coachLoad)
                // It moved the dial, then put it back.
                awaitMessage(MOTOR_UNREACHABLE_NOT_CHANGED)
                assertEquals(50.0, shown().first)
                // The dial is Alex's load again: Blake's buttons still wait for his.
                assertTrue(repo.switchLoadWaitingForTest(), "the coach load put back ended the wait for Blake's weight")
                settle()
                clear()
                repo.stepWeight(5.0)
                awaitMessage(switchLoadingMessage("Blake"))
                assertEquals(listOf(switchLoadingMessage("Blake")), messages())
                // No motor expected any more: the same load stays on the dial, and the wait ends with it.
                repo.motorLinkGraceMs = 0L
                repo.executeCoachAction(coachLoad)
                assertEquals(70.0, shown().first)
                assertFalse(repo.switchLoadWaitingForTest(), "a coach load kept on the dial left the wait on")
            } finally {
                go.countDown()
            }
        }

    @Test
    fun `a minus tap under load as a lifter switch shows the next lifter goes out from the motor's load`() =
        withCoachRepo {
            repo.localEngine.saveExercisePref(ExercisePref("u-blake", "ex-bench", 90.0))
            repo.refreshAppState()
            // The weight is on: no load goes out for Blake, so the dial is the load being lifted.
            reportWeightOn()
            settle()
            clear()
            val pressed = AtomicBoolean(false)
            val waiting = AtomicBoolean(false)
            val engaged = AtomicBoolean(false)
            val lifted = AtomicReference<Double>()
            repo.afterSwitchPublishedForTest = {
                repo.afterSwitchPublishedForTest = null
                waiting.set(repo.switchLoadWaitingForTest())
                engaged.set(repo.isWeightCurrentlyEngaged())
                lifted.set(repo.latestTelemetryFrame().targetWeightLb)
                repo.stepWeight(-5.0)
                pressed.set(true)
            }
            repo.switchUser("u-blake")
            withTimeoutUntil { pressed.get() }
            awaitWeightSends(1)
            assertTrue(waiting.get(), "no wait for Blake's weight was on as the tap was made")
            assertTrue(engaged.get(), "the weight didn't read on as the tap was made")
            assertEquals(listOf(lifted.get() - 5.0), sentWeights())
            assertTrue(messages().none { it.startsWith("Loading") }, "${messages()}")
        }

    @Test
    fun `a second tap on the lifter whose weight still loads keeps the weight buttons waiting`() = withCoachRepo {
        repo.localEngine.saveExercisePref(ExercisePref("u-blake", "ex-bench", 90.0))
        repo.refreshAppState()
        startAt(50.0)
        // Blake is shown, and his name tapped again: the first switch, overtaken, loads nothing; the second shows
        // Blake again (the dial still on Alex's 50) and loads his 90.
        val pressed = AtomicBoolean(false)
        repo.afterSwitchPublishedForTest = {
            repo.afterSwitchPublishedForTest = {
                repo.afterSwitchPublishedForTest = null
                repo.stepWeight(5.0)
                pressed.set(true)
            }
            repo.switchUser("u-blake")
        }
        repo.switchUser("u-blake")
        withTimeoutUntil { pressed.get() }
        awaitWeightSends(1)
        withTimeoutUntil { !repo.switchLoadWaitingForTest() }
        settle()
        assertEquals(listOf(90.0), sentWeights())
        assertEquals(listOf(switchLoadingMessage("Blake")), messages())
    }

    @Test
    fun `the wait for a switched-to lifter's weight ends once the switch finds none, and never outlasts its bound`() =
        withCoachRepo {
            // Blake has nothing remembered: once the switch is done, a tap goes out from the dial.
            startAt(50.0)
            repo.switchUser("u-blake")
            withTimeoutUntil { repo.uiStateFlow.value.activeUser?.id == "u-blake" && !repo.switchLoadWaitingForTest() }
            repo.stepWeight(5.0)
            awaitWeightSends(1)
            assertEquals(listOf(55.0), sentWeights())
            // A switch still on its way once the bound passed: a tap then goes out.
            repo.switchLoadWaitMs = 500L
            val pressed = AtomicBoolean(false)
            val waitingAtShow = AtomicBoolean(false)
            repo.afterSwitchPublishedForTest = {
                repo.afterSwitchPublishedForTest = null
                // This runs in the switch itself: only the bound can end its wait meanwhile.
                waitingAtShow.set(repo.switchLoadWaitingForTest())
                Thread.sleep(700)
                repo.stepWeight(5.0)
                pressed.set(true)
            }
            repo.switchUser("u-alex")
            withTimeoutUntil { pressed.get() }
            awaitWeightSends(2)
            assertTrue(waitingAtShow.get(), "the switch to Alex set no wait")
            assertEquals(listOf(55.0, 60.0), sentWeights())
            assertTrue(messages().none { it.startsWith("Loading") }, "${messages()}")
        }

    @Test
    fun `a +10 tap worked out before a coach load goes out sends nothing, never the old weight plus 10`() = withCoachRepo {
        repo.askCoach("add 5 pounds")
        awaitCoachReply()
        val action = repo.uiStateFlow.value.coachAction!!
        assertEquals(25.0, shown().first)
        clear()
        // The tap's step (from 25) is worked out, then the coach's 30 goes out before the tap takes the lock.
        val tap = heldTapOnAnotherThread(10.0)
        repo.executeCoachAction(action)
        awaitWeightSends(1)
        assertEquals(listOf(30.0), sentWeights())
        finishHeldTap(tap)
        awaitMessage(TAP_WEIGHT_CHANGED)
        settle()
        assertEquals(listOf(30.0), sentWeights())
        assertEquals(30.0, shown().first)
    }

    @Test
    fun `a +5 tap worked out before a routine step's weight goes out sends nothing, never the old weight plus 5`() =
        withCoachRepo {
            val alex = repo.uiStateFlow.value.users.first { it.name == "Alex" }.id
            repo.startWorkoutTemplate(
                WorkoutTemplate(
                    id = "",
                    userId = alex,
                    name = "Two steps",
                    blocks = listOf(30.0, 60.0).map { lb ->
                        WorkoutBlock(
                            blockType = "STRAIGHT_SET",
                            restSeconds = 60,
                            items = listOf(WorkoutBlockItem(exerciseId = "ex-bench", sets = 1, targetReps = 10, targetWeightLb = lb))
                        )
                    }
                )
            )
            withTimeoutUntil { repo.uiStateFlow.value.routineSteps.size == 2 && weightSends().isNotEmpty() }
            settle()
            frame(30.0)
            settle()
            clear()
            // The tap's step (from 30) is worked out, then the next step's 60 goes out before the tap takes the lock.
            val tap = heldTapOnAnotherThread(5.0)
            repo.stepRoutine(1)
            awaitWeightSends(1)
            assertEquals(listOf(60.0), sentWeights())
            finishHeldTap(tap)
            awaitMessage(TAP_WEIGHT_CHANGED)
            settle()
            assertEquals(listOf(60.0), sentWeights())
            assertEquals(60.0, shown().first)
        }

    @Test
    fun `a lowered range between pick and send reports and deduplicates the trim that actually went out`() =
        withCoachRepo {
            startAt(190.0)
            // Eccentric +25% picked under 200 lb. Before setWeightTracked builds the command, /health lowers the
            // range to 150 lb, so the command goes out at 150 lb with no extra room: 0%.
            repo.beforeSetWeightForTest = {
                repo.beforeSetWeightForTest = null
                repo.setWeightLimitsForTest(WeightLimits(5.0, 150.0))
            }
            repo.setDynamicMode("eccentric")
            awaitWeightSends(1)
            val trimmedTo0 = "Eccentric trimmed to 0% to keep the peak within 150 LB per cable."
            assertEquals(listOf("150.0 eccentric 0"), sentLoads())
            assertEquals(listOf(trimmedTo0), messages())

            // Another tap at that same top does not repeat the notice.
            repo.stepWeight(5.0)
            awaitWeightSends(2)
            assertEquals(listOf("150.0 eccentric 0", "150.0 eccentric 0"), sentLoads())
            assertEquals(listOf(trimmedTo0), messages())
        }

    @Test
    fun `the keypad skips sending when the entered load matches the load in effect, while keeping trim notices`() =
        withCoachRepo {
            repo.tapBaseSettleMs = STALE_FOR_THIS_TEST_MS
            startAt(50.0)
            val changesBefore = repo.lifterWeightChangesForTest()

            // Equal to the dial (with no unsettled send): nothing sent, launch restore / change count untouched.
            assertTrue(repo.enterWeight(50.0))
            settle()
            assertEquals(emptyList<Double>(), sentWeights())
            assertEquals(changesBefore, repo.lifterWeightChangesForTest())

            // Equal to an unsettled -5 tap (45 lb sent while the frame still shows 50 lb): nothing sent again.
            repo.stepWeight(-5.0)
            awaitWeightSends(1)
            frame(50.0)
            assertEquals(changesBefore + 1, repo.lifterWeightChangesForTest())
            assertTrue(repo.enterWeight(45.0))
            settle()
            assertEquals(listOf(45.0), sentWeights())
            assertEquals(changesBefore + 1, repo.lifterWeightChangesForTest())

            // Entering the shown 50 lb while 45 lb is still the unsettled send reverts back to 50 lb.
            assertTrue(repo.enterWeight(50.0))
            awaitWeightSends(2)
            assertEquals(listOf(45.0, 50.0), sentWeights())

            // Entering 190 lb with Eccentric +25% shown: the base goes out as entered and the extra is trimmed
            // (190 x 1.05 = 199.5), and the notice path runs once sent.
            repo.tapBaseSettleMs = 0L
            startAt(160.0, mode = "eccentric", pct = 25)
            assertTrue(repo.enterWeight(190.0))
            awaitWeightSends(1)
            assertEquals(listOf(190.0), sentWeights())
            assertEquals(listOf("Eccentric trimmed to 5% to keep the peak within 200 LB per cable."), messages())
        }

    /** A tap on another thread whose step was worked out (or not, in time), held until [go] counts down. */
    private class HeldTap(val thread: Thread, val go: CountDownLatch, val workedOut: Boolean)

    /** Starts a +[delta] tap on another thread, and returns once its step is worked out; it then waits to be let go. */
    private fun CoachRepoHarness.heldTapOnAnotherThread(delta: Double): HeldTap {
        val worked = CountDownLatch(1)
        val go = CountDownLatch(1)
        repo.afterTapReadForTest = {
            repo.afterTapReadForTest = null
            worked.countDown()
            go.await(CoachRepoHarness.AWAIT_MS, TimeUnit.MILLISECONDS)
        }
        val thread = Thread { repo.stepWeight(delta) }.also { it.start() }
        return HeldTap(thread, go, worked.await(CoachRepoHarness.AWAIT_MS, TimeUnit.MILLISECONDS))
    }

    private fun finishHeldTap(tap: HeldTap) {
        assertTrue(tap.workedOut, "the tap's step wasn't worked out")
        tap.go.countDown()
        tap.thread.join(CoachRepoHarness.AWAIT_MS)
        assertFalse(tap.thread.isAlive, "the tap never finished")
    }

    /** A +5 tap on another thread, and whether its step was worked out before the caller went on. */
    private class TapThread(val thread: Thread, val workedOut: Boolean)

    /**
     * Starts a +5 tap on another thread, and returns once its step is worked out: it then waits for the lock the
     * caller holds. Bounded, so a run on code that never marks it ends (and fails) rather than hangs.
     */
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
        withTimeoutUntil { tap.get() != null }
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
