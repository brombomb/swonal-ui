package com.swonal.kiosk.net

import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.WeightLimits
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The lifter's +/- weight taps ([SwonalRepository.stepWeight]): until a frame that came in long enough after the
 * last weight sent settles it, a tap is stepped from both that weight and the load shown, and the lighter goes
 * out, so a frame built before the send never undoes it and nothing steps up past a lighter load shown; a tap no
 * link took leaves the dial on the motor's load and says so; and a mode that adds load says once when its extra is
 * trimmed to fit (the base is kept).
 */
class WeightTapTest {

    /** The weight of every `set_weight` the daemon received, in order. */
    private fun CoachRepoHarness.sentWeights(): List<Double> = commands()
        .map { SwonalJson.parseToJsonElement(it).jsonObject }
        .filter { it["type"]?.jsonPrimitive?.content == "set_weight" }
        .map { it["weight_lb"]!!.jsonPrimitive.double }

    /** The profile and modifier of the last `set_weight` the daemon received. */
    private fun CoachRepoHarness.lastSentMode(): Pair<String, Int> = commands()
        .map { SwonalJson.parseToJsonElement(it).jsonObject }
        .last { it["type"]?.jsonPrimitive?.content == "set_weight" }
        .let { it["profile"]!!.jsonPrimitive.content to it["modifier_pct"]!!.jsonPrimitive.int }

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

    private suspend fun withTimeoutUntil(timeoutMs: Long = CoachRepoHarness.AWAIT_MS, condition: () -> Boolean) {
        withTimeout(timeoutMs) { while (!condition()) delay(10) }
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
    fun `a tap never steps up from the last weight sent past a lighter load shown, and steps from the load shown once a frame settles it`() =
        withCoachRepo {
            repo.tapBaseSettleMs = STALE_FOR_THIS_TEST_MS
            startAt(50.0)
            repo.stepWeight(-5.0)
            awaitSentWeights(45.0)
            frame(50.0)
            repo.stepWeight(-5.0)
            awaitSentWeights(45.0, 40.0)
            // Another client's lighter 30 lb right after that tap: the next tap steps from 30, never from the 40 sent.
            frame(30.0)
            repo.stepWeight(5.0)
            awaitSentWeights(45.0, 40.0, 35.0)
            // A quick + tap after a frame built before the last tap went out: lighter than tapped (35 again, not 40),
            // never heavier.
            frame(30.0)
            repo.stepWeight(5.0)
            awaitSentWeights(45.0, 40.0, 35.0, 35.0)
            // +5 then -5 (40, then 35), then a frame built before the 40 (showing 35, the last weight sent) and one
            // built between them (40): the next +5 is 40 (35 + 5), not 45. Showing the last weight sent doesn't
            // settle it: the motor still has 35 to take.
            repo.stepWeight(5.0)
            repo.stepWeight(-5.0)
            awaitSentWeights(45.0, 40.0, 35.0, 35.0, 40.0, 35.0)
            frame(35.0)
            frame(40.0)
            repo.stepWeight(5.0)
            awaitSentWeights(45.0, 40.0, 35.0, 35.0, 40.0, 35.0, 40.0)
            assertEquals(40.0, repo.latestTelemetryFrame().targetWeightLb)
            // A frame late enough after the tap (here: any) was built after the daemon had it: another client's
            // heavier 60 lb is the motor's load then, and the next tap steps from it.
            repo.tapBaseSettleMs = 0L
            frame(60.0)
            repo.stepWeight(5.0)
            awaitSentWeights(45.0, 40.0, 35.0, 35.0, 40.0, 35.0, 40.0, 65.0)
        }

    @Test
    fun `a tap no link takes puts the dial back and says so, and a dropped link's last send is never stepped from`() = withCoachRepo {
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
        // As long as the harness gives a first connect: a loaded runner can take seconds to open the socket.
        withTimeoutUntil(RECONNECT_MS) { repo.localDaemon.connected.value }
        frame(50.0)
        settle()
        assertEquals(emptyList<Double>(), sentWeights())
        repo.stepWeight(5.0)
        awaitSentWeights(55.0)
        assertEquals(changesBefore + 1, repo.lifterWeightChangesForTest())

        // That send's link drops for longer than the no-motor grace: the dial moves with each tap, as with no Tonal,
        // from the load shown (60, then 65), never again from the 55 the dropped link took.
        repo.localDaemon.stop()
        withTimeoutUntil { !repo.localDaemon.connected.value }
        repo.motorLinkGraceMs = 0L
        repo.stepWeight(5.0)
        assertEquals(60.0, repo.latestTelemetryFrame().targetWeightLb)
        repo.stepWeight(5.0)
        assertEquals(65.0, repo.latestTelemetryFrame().targetWeightLb)
        assertEquals(listOf(55.0), sentWeights())
    }

    @Test
    fun `a tap whose mode extra no longer fits trims it and says so once, and again after a tap it didn't trim`() = withCoachRepo {
        // Eccentric +25% within 200 lb: up to 160 the extra fits; above, the base goes on up (Tonal's own rule)
        // and the extra is trimmed.
        startAt(155.0, mode = "eccentric", pct = 25)
        fun trimmed(pct: Int) = "Eccentric trimmed to $pct% to keep the peak within 200 LB per cable."
        repo.stepWeight(5.0)
        awaitSentWeights(160.0)
        assertEquals("eccentric" to 25, lastSentMode())
        assertEquals(emptyList<String>(), messages())
        // 165 x 1.21 = 199.65
        repo.stepWeight(5.0)
        awaitSentWeights(160.0, 165.0)
        assertEquals("eccentric" to 21, lastSentMode())
        assertEquals(listOf(trimmed(21)), messages())
        // Down: the 25% asked comes back, nothing trimmed, nothing said; up again: told again.
        repo.stepWeight(-5.0)
        awaitSentWeights(160.0, 165.0, 160.0)
        assertEquals("eccentric" to 25, lastSentMode())
        repo.stepWeight(5.0)
        awaitSentWeights(160.0, 165.0, 160.0, 165.0)
        assertEquals(listOf(trimmed(21), trimmed(21)), messages())
    }

    @Test
    fun `a tap sends the load it picked, never a heavier one the range allows by the time it goes out`() = withCoachRepo {
        repo.tapBaseSettleMs = STALE_FOR_THIS_TEST_MS
        // A 150 lb range: Eccentric +25% stops at 120 lb.
        repo.setWeightLimitsForTest(WeightLimits(5.0, 150.0))
        startAt(115.0, mode = "eccentric", pct = 25)
        repo.stepWeight(5.0)
        awaitSentWeights(120.0)
        // Another client's 145 lb Standard right after it: +5 makes both 150 lb in all, and the tap picks the
        // send's Eccentric 120 lb. The range grows to 200 lb before it goes out.
        frame(145.0)
        repo.afterTapReadForTest = {
            repo.afterTapReadForTest = null
            repo.setWeightLimitsForTest(WeightLimits.DEFAULT)
        }
        repo.stepWeight(5.0)
        // The send's Eccentric, its base up 5 with the extra trimmed to fit 150 lb (125 x 1.2 = 150): the same 150 in
        // all, never the 125 x 1.25 the grown range would allow.
        awaitSentWeights(120.0, 125.0)
        assertEquals("eccentric" to 20, lastSentMode())
        // Nothing said: the 200 lb range by the send doesn't explain a 20% trim.
        assertEquals(emptyList<String>(), messages())
    }

    @Test
    fun `a tap picks the chains send trimmed to 34 percent over 60_45 lb Standard using daemon base rounding`() = withCoachRepo {
        repo.tapBaseSettleMs = STALE_FOR_THIS_TEST_MS
        repo.setWeightLimitsForTest(WeightLimits(5.0, 60.45))
        startAt(35.0, mode = "chains", pct = 51)
        repo.stepWeight(5.0)
        awaitSentWeights(40.0)
        // Standard 60.45 rounds to 60.5 lb peak at the daemon, while 40 lb chains 51% has a 60.4 lb peak.
        frame(60.0)
        repo.stepWeight(5.0)
        // From the send: 45 lb chains trimmed to 34% peaks at 60.3 lb, under Standard's 60.5
        awaitSentWeights(40.0, 45.0)
        assertEquals("chains" to 34, lastSentMode())
    }

    @Test
    fun `a tap refuses a second normalization that would raise its picked load when the range grows`() = withCoachRepo {
        repo.setWeightLimitsForTest(WeightLimits(5.0, 60.3))
        startAt(60.0)
        repo.afterTapReadForTest = {
            repo.afterTapReadForTest = null
            repo.setWeightLimitsForTest(WeightLimits.DEFAULT)
        }
        repo.stepWeight(5.0)
        settle()
        assertEquals(emptyList<Double>(), sentWeights())
        assertEquals(60.0, repo.latestTelemetryFrame().targetWeightLb)

        // A rising minimum before send cannot pull a -5 tap up above what it picked either.
        startAt(10.0)
        repo.afterTapReadForTest = {
            repo.afterTapReadForTest = null
            repo.setWeightLimitsForTest(WeightLimits(15.0, 200.0))
        }
        repo.stepWeight(-5.0)
        settle()
        assertEquals(emptyList<Double>(), sentWeights())
        assertEquals(10.0, repo.latestTelemetryFrame().targetWeightLb)
    }

    @Test
    fun `a tap capped lower when the range shrinks before send trims the extra and reports it once`() =
        withCoachRepo {
            startAt(100.0, mode = "eccentric", pct = 25)
            repo.afterTapReadForTest = {
                repo.afterTapReadForTest = null
                repo.setWeightLimitsForTest(WeightLimits(5.0, 100.0))
            }
            repo.stepWeight(5.0)
            // 105 picked; the 100 lb range by the send holds the base at 100 with no room for the extra.
            awaitSentWeights(100.0)
            assertEquals("eccentric" to 0, lastSentMode())
            val expected = "Eccentric trimmed to 0% to keep the peak within 100 LB per cable."
            assertEquals(listOf(expected), messages())
            // Tapping +5 again at the same top suppresses the repeat notice.
            repo.stepWeight(5.0)
            awaitSentWeights(100.0, 100.0)
            assertEquals(listOf(expected), messages())
        }

    @Test
    fun `a tap capped lower in Standard when the range shrinks before send emits no mode cap notice`() = withCoachRepo {
        startAt(100.0)
        repo.afterTapReadForTest = {
            repo.afterTapReadForTest = null
            repo.setWeightLimitsForTest(WeightLimits(5.0, 100.0))
        }
        repo.stepWeight(5.0)
        awaitSentWeights(100.0)
        assertEquals(emptyList<String>(), messages())
    }

    @Test
    fun `a tap picks the lighter load by the motor's own peak, not the half-pound totals shown`() = withCoachRepo {
        repo.tapBaseSettleMs = STALE_FOR_THIS_TEST_MS
        startAt(46.5, mode = "eccentric", pct = 25)
        repo.stepWeight(-5.0)
        awaitSentWeights(41.5)
        // Another client's 50.5 lb Standard right after it. -5 from each: Standard 45.5 lb, or Eccentric 36.5 lb +25%,
        // also 45.5 lb in half pounds but a 45.6 lb peak at the motor (365 + 91 tenths).
        frame(50.5)
        repo.stepWeight(-5.0)
        awaitSentWeights(41.5, 45.5)
        assertEquals("standard", repo.latestTelemetryFrame().profileMode)
    }

    @Test
    fun `a tap the range only rounds in Standard says nothing about a mode's added load`() = withCoachRepo {
        // A range that tops out between half pounds: +5 from 60 lb steps to its 60.2 lb top, sent as that top (on the
        // motor's 0.1 lb grid, so the daemon takes it).
        repo.setWeightLimitsForTest(WeightLimits(5.0, 60.2))
        startAt(60.0)
        repo.stepWeight(5.0)
        awaitSentWeights(60.2)
        assertEquals(emptyList<String>(), messages())
    }

    @Test
    fun `a tap steps from a send in an experimental mode turned off since in Standard, never refused`() = withCoachRepo {
        repo.tapBaseSettleMs = STALE_FOR_THIS_TEST_MS
        assertTrue(repo.setExperimentalModesEnabled(true))
        settle()
        startAt(15.0, mode = "bell_eccentric", pct = 25)
        repo.stepWeight(5.0)
        awaitSentWeights(20.0)
        // A 50 lb Standard frame (built before that send, or another client's), then experimental modes turned off:
        // Standard is shown, so nothing is resent. +5 goes from the 20 lb sent, in Standard: 25, not 55.
        frame(50.0)
        assertTrue(repo.setExperimentalModesEnabled(false))
        settle()
        clear()
        repo.stepWeight(5.0)
        awaitSentWeights(25.0)
        assertEquals("standard" to 0, lastSentMode())
        assertEquals(emptyList<String>(), messages())
    }

    @Test
    fun `a send in an experimental mode turned off since is weighed as it would go out, in Standard`() =
        withCoachRepo {
            repo.tapBaseSettleMs = STALE_FOR_THIS_TEST_MS
            assertTrue(repo.setExperimentalModesEnabled(true))
            settle()
            startAt(95.0, mode = "bell_eccentric", pct = 25)
            repo.stepWeight(5.0)
            awaitSentWeights(100.0)
            // A 110 lb Standard frame (built before that send, or another client's), then experimental modes turned off.
            frame(110.0)
            assertTrue(repo.setExperimentalModesEnabled(false))
            settle()
            clear()
            // +5: 105 lb Standard from the send, as it would go out now, not 115 lb from the dial. Never heavier than
            // the step from either.
            repo.stepWeight(5.0)
            awaitSentWeights(105.0)
            assertEquals("standard" to 0, lastSentMode())
        }

    @Test
    fun `a tap on a dial in an experimental mode turned off since is refused, however recent the last send`() =
        withCoachRepo {
            repo.tapBaseSettleMs = STALE_FOR_THIS_TEST_MS
            // The setting alone, both ways, with no sync to the daemon: the dial still shows Bell Eccentric once it is
            // off (as while the daemon keeps the mode under load, or before the opt-out's resend lands).
            repo.prefs.experimentalModesEnabled = true
            startAt(15.0, mode = "bell_eccentric", pct = 25)
            repo.stepWeight(5.0)
            awaitSentWeights(20.0)
            frame(20.0, mode = "bell_eccentric", pct = 25)
            repo.prefs.experimentalModesEnabled = false
            clear()
            // Not 25 lb Standard from the send: the dial's own mode is refused, as it always was.
            repo.stepWeight(5.0)
            settle()
            assertEquals(emptyList<Double>(), sentWeights())
            assertTrue(messages().any { it.startsWith("Experimental resistance modes are disabled") }, "${messages()}")
            assertEquals(20.0, repo.latestTelemetryFrame().targetWeightLb)
            assertEquals("bell_eccentric", repo.latestTelemetryFrame().profileMode)
        }

    @Test
    fun `a pre-send local frame buffered before a tap and handled late never settles that tap`() = withCoachRepo {
        repo.start()
        try {
            repo.tapBaseSettleMs = 250L
            sendLocalFrame(50.0)
            withTimeoutUntil { repo.latestTelemetryFrame().targetWeightLb == 50.0 }
            clear()

            val blockerArrived = CountDownLatch(1)
            val releaseBlocker = CountDownLatch(1)
            val bufferedHandled = CountDownLatch(1)
            repo.afterFrameArrivedForTest = { f ->
                when (f.targetWeightLb) {
                    49.0 -> {
                        blockerArrived.countDown()
                        releaseBlocker.await(CoachRepoHarness.AWAIT_MS, TimeUnit.MILLISECONDS)
                    }
                    50.0 -> bufferedHandled.countDown()
                }
            }

            // Hold the collector on 49 lb, then let the daemon deliver a 50 lb frame into the buffer before the tap.
            sendLocalFrame(49.0)
            assertTrue(blockerArrived.await(CoachRepoHarness.AWAIT_MS, TimeUnit.MILLISECONDS))
            sendLocalFrame(50.0)
            withTimeoutUntil { repo.localDaemon.lastLocalTelemetry.value?.targetWeightLb == 50.0 }

            // -5 from the 50 lb dial sends 45 lb after the buffered 50 lb frame was already received.
            repo.stepWeight(-5.0)
            awaitSentWeights(45.0)

            // Wait past tapBaseSettleMs so the collector's own clock would falsely settle the 45 lb send.
            delay(350L)
            releaseBlocker.countDown()
            assertTrue(bufferedHandled.await(CoachRepoHarness.AWAIT_MS, TimeUnit.MILLISECONDS))
            // Wait until handleTelemetryFrame finishes publishing the 50 lb frame.
            withTimeoutUntil { repo.latestTelemetryFrame().targetWeightLb == 50.0 }

            // The buffered pre-send 50 lb frame didn't settle the 45 lb send, so the second -5 sends 40 lb.
            repo.stepWeight(-5.0)
            awaitSentWeights(45.0, 40.0)
        } finally {
            repo.afterFrameArrivedForTest = null
            repo.stop()
        }
    }

    private companion object {
        /** Longer than any test step takes: no frame settles a tap by its arrival time alone. */
        const val STALE_FOR_THIS_TEST_MS = 60_000L

        /** The harness's own wait for the first connect ([withCoachRepo]). */
        const val RECONNECT_MS = 15_000L
    }
}
