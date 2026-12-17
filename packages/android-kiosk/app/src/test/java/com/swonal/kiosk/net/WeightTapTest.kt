package com.swonal.kiosk.net

import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The lifter's +/- weight taps ([SwonalRepository.stepWeight]): each steps from the last weight sent until a
 * frame shows it, never from a frame built before it went out; a tap no link took leaves the dial on the
 * motor's load and says so; and a mode that adds load says once when it lowers the weight sent.
 */
class WeightTapTest {

    /** The weight of every `set_weight` the daemon received, in order. */
    private fun CoachRepoHarness.sentWeights(): List<Double> = commands()
        .map { SwonalJson.parseToJsonElement(it).jsonObject }
        .filter { it["type"]?.jsonPrimitive?.content == "set_weight" }
        .map { it["weight_lb"]!!.jsonPrimitive.double }

    /** Waits until the daemon received [expected] `set_weight`s, then checks they are exactly those. */
    private suspend fun CoachRepoHarness.awaitSentWeights(vararg expected: Double) {
        withTimeoutOrNull(CoachRepoHarness.AWAIT_MS) { while (sentWeights().size < expected.size) delay(10) }
        settle()
        assertEquals(expected.toList(), sentWeights())
    }

    /** A live frame from the local daemon showing [lb] in [mode] at [pct], weight off. */
    private fun CoachRepoHarness.frame(lb: Double, mode: String = "standard", pct: Int = 0) =
        repo.handleLocalTelemetryFrame(TelemetryFrame(targetWeightLb = lb, profileMode = mode, modifierPct = pct))

    /** The dial shows [lb] (and nothing else sent while it came in counts). */
    private suspend fun CoachRepoHarness.startAt(lb: Double, mode: String = "standard", pct: Int = 0) {
        frame(lb, mode, pct)
        settle()
        clear()
        assertEquals(lb, repo.latestTelemetryFrame().targetWeightLb)
    }

    private suspend fun withTimeoutUntil(condition: () -> Boolean) {
        withTimeout(CoachRepoHarness.AWAIT_MS) { while (!condition()) delay(10) }
    }

    @Test
    fun `two quick -5 taps from 50 lb send 45 then 40, though a frame built before the first shows 50 between them`() =
        withCoachRepo {
            // However slow this runner is, the frame below counts as one built before the tap went out.
            repo.tapBaseSettleMs = STALE_FOR_THIS_TEST_MS
            startAt(50.0)
            repo.stepWeight(-5.0)
            awaitSentWeights(45.0)
            // The daemon built this frame before it had the tap: the dial reads 50 again.
            frame(50.0)
            assertEquals(50.0, repo.latestTelemetryFrame().targetWeightLb)
            repo.stepWeight(-5.0)
            awaitSentWeights(45.0, 40.0)
            assertEquals(40.0, repo.latestTelemetryFrame().targetWeightLb)
        }

    @Test
    fun `a tap steps from the motor's load once a frame settles the last tap, and never from a heavier one than shown`() =
        withCoachRepo {
            repo.tapBaseSettleMs = STALE_FOR_THIS_TEST_MS
            startAt(50.0)
            repo.stepWeight(-5.0)
            awaitSentWeights(45.0)
            frame(50.0)
            repo.stepWeight(-5.0)
            awaitSentWeights(45.0, 40.0)
            // A frame shows the last tap gone in, then another client's 80 lb: the next tap steps from 80.
            frame(40.0)
            frame(80.0)
            repo.stepWeight(5.0)
            awaitSentWeights(45.0, 40.0, 85.0)
            // Another client's lighter 30 lb right after that tap, in a frame that never showed its 85: the next
            // tap steps from 30, never from the heavier 85 the kiosk sent.
            frame(30.0)
            repo.stepWeight(5.0)
            awaitSentWeights(45.0, 40.0, 85.0, 35.0)
            // A frame that came in long enough after the tap (here: any) was built after the daemon had it: another
            // client's heavier 60 lb is the motor's load then, and the next tap steps from it.
            repo.tapBaseSettleMs = 0L
            frame(60.0)
            repo.stepWeight(5.0)
            awaitSentWeights(45.0, 40.0, 85.0, 35.0, 65.0)
        }

    @Test
    fun `a tap no link takes puts the dial back on the motor's load, says so, and is not sent later`() = withCoachRepo {
        startAt(50.0)
        val changesBefore = repo.lifterWeightChangesForTest()
        repo.localDaemon.stop()
        withTimeoutUntil { !repo.localDaemon.connected.value }
        // A motor was seen moments ago: one is expected, so the screen must keep in step with it.
        repo.noteMotorLinkSeenForTest()

        repo.stepWeight(5.0)
        awaitMessage(MOTOR_UNREACHABLE_NOT_CHANGED)
        assertEquals(50.0, repo.latestTelemetryFrame().targetWeightLb)
        // Nothing took effect: it isn't the lifter's change (a launch restore or a switch's load may still come).
        assertEquals(changesBefore, repo.lifterWeightChangesForTest())

        // Back, with a frame reading the weight off: the tap isn't owed, and the next one steps from the motor's load.
        repo.localDaemon.start()
        withTimeoutUntil { repo.localDaemon.connected.value }
        frame(50.0)
        settle()
        assertEquals(emptyList<Double>(), sentWeights())
        repo.stepWeight(5.0)
        awaitSentWeights(55.0)
    }

    @Test
    fun `a tap a load-adding mode lowers says so once, and again only after a tap it didn't lower`() = withCoachRepo {
        // Eccentric +25%: 160 lb is the most the base can be within 200 lb.
        startAt(155.0, mode = "eccentric", pct = 25)
        val capped = "This mode adds load on top, so the weight stops at 160 LB to keep the total within 200 LB."
        repo.stepWeight(5.0)
        awaitSentWeights(160.0)
        assertEquals(emptyList<String>(), messages())
        repo.stepWeight(5.0)
        repo.stepWeight(5.0)
        awaitSentWeights(160.0, 160.0, 160.0)
        assertEquals(listOf(capped), messages())
        // Down, then up past the cap again: told again.
        repo.stepWeight(-5.0)
        repo.stepWeight(5.0)
        repo.stepWeight(5.0)
        awaitSentWeights(160.0, 160.0, 160.0, 155.0, 160.0, 160.0)
        assertEquals(listOf(capped, capped), messages())
        // Another weight sent since (the keypad's 160 lb), then + at the cap: told again.
        repo.setWeight(160.0)
        repo.stepWeight(5.0)
        awaitSentWeights(160.0, 160.0, 160.0, 155.0, 160.0, 160.0, 160.0, 160.0)
        assertEquals(listOf(capped, capped, capped), messages())
    }

    private companion object {
        /** Longer than any test step takes: no frame settles a tap by its arrival time alone. */
        const val STALE_FOR_THIS_TEST_MS = 60_000L
    }
}
