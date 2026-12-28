package com.swonal.kiosk.util

import com.swonal.kiosk.model.DaemonHealth
import com.swonal.kiosk.util.DeepSleepCoordinator.Entered
import com.swonal.kiosk.util.DeepSleepCoordinator.Phase
import com.swonal.kiosk.util.DeepSleepCoordinator.SleepReply
import com.swonal.kiosk.util.DeepSleepCoordinator.WakeReply
import com.swonal.kiosk.util.DeepSleepCoordinator.Woken
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Deep sleep's order and failure paths on the kiosk ([DeepSleepCoordinator]), against a fake daemon and screen. */
@OptIn(ExperimentalCoroutinesApi::class)
class DeepSleepCoordinatorTest {

    private class FakeOps(private val scope: TestScope) : DeepSleepCoordinator.Ops {
        val calls = mutableListOf<String>()
        var offered = true
        var sleepReply: SleepReply = SleepReply.Asleep
        var sleepTakesMs = 0L
        val wakeReplies = ArrayDeque<WakeReply>()
        var weightOff = true
        val offReadings = ArrayDeque<Boolean>()
        var screenOn = true
        var screenOffWorks = true
        var screenOffTakesMs = 0L
        val inFront = ArrayDeque<Boolean>()
        var asleep = false
        val phases = mutableListOf<Phase>()
        var cpuAwake = false

        override suspend fun offered() = offered
        override suspend fun sleepMotor(): SleepReply {
            calls += "sleep"
            delay(sleepTakesMs)
            return sleepReply
        }
        /** What each wake told the daemon: that no screen-off is coming. */
        val staysOn = mutableListOf<Boolean>()

        override suspend fun wakeMotor(screenStaysOn: Boolean): WakeReply {
            assertTrue(asleep, "engages are refused while waking")
            calls += "wake"
            staysOn += screenStaysOn
            return wakeReplies.removeFirstOrNull() ?: WakeReply.Awake
        }
        override suspend fun freshWeightOff(): Boolean {
            assertTrue(asleep, "engages are refused until the weight reads off")
            return offReadings.removeFirstOrNull() ?: weightOff
        }
        /** Set: the screen-off command fails outright (no root). */
        var screenOffFails = false

        override suspend fun turnScreenOff(): Boolean {
            calls += "screenOff"
            if (screenOffFails) return false
            // As on Android: the command returns, and the screen goes off a little later.
            if (screenOffWorks) scope.launch {
                delay(screenOffTakesMs)
                screenOn = false
            }
            return true
        }
        override suspend fun turnScreenOn() {
            calls += "screenOn"
            screenOn = true
        }
        override fun isKioskInFront() = inFront.removeFirstOrNull() ?: true
        override fun isScreenOn() = screenOn
        override fun keepCpuAwake(awake: Boolean) { cpuAwake = awake }
        override fun onPhase(phase: Phase) {
            asleep = phase != Phase.AWAKE
            phases += phase
        }
        override fun nowMs() = scope.currentTime
    }

    @Test
    fun `the motor sleeps before the screen goes off, and stays asleep until the wake`() = runTest {
        val ops = FakeOps(this)
        val deep = DeepSleepCoordinator(ops)
        assertEquals(Entered.Asleep, deep.enter())
        assertEquals(listOf("sleep", "screenOff"), ops.calls)
        assertEquals(Phase.ASLEEP, deep.phase)
        assertTrue(ops.asleep && ops.cpuAwake)

        ops.screenOn = true
        assertEquals(Woken.Awake, deep.wake())
        assertEquals(Phase.AWAKE, deep.phase)
        assertFalse(ops.asleep || ops.cpuAwake)
        assertEquals(listOf(Phase.ENTERING, Phase.ASLEEP, Phase.WAKING, Phase.AWAKE), ops.phases)
    }

    @Test
    fun `a refusal, or a daemon without deep sleep, never turns the screen off`() = runTest {
        val ops = FakeOps(this).apply { sleepReply = SleepReply.Refused("busy") }
        val deep = DeepSleepCoordinator(ops)
        assertEquals(Entered.MotorAwake("busy"), deep.enter())
        assertEquals(listOf("sleep"), ops.calls)
        ops.offered = false
        assertTrue(deep.enter() is Entered.MotorAwake)
        assertEquals(listOf("sleep"), ops.calls)
        assertEquals(Phase.AWAKE, deep.phase)
        assertFalse(ops.asleep || ops.cpuAwake)
    }

    @Test
    fun `no answer to the sleep request wakes the motor, as it may have gone to sleep`() = runTest {
        val ops = FakeOps(this).apply { sleepReply = SleepReply.Unknown("timeout") }
        assertEquals(Entered.MotorAwake("timeout"), DeepSleepCoordinator(ops).enter())
        assertEquals(listOf("sleep", "wake"), ops.calls)
        assertFalse(ops.asleep)
    }

    @Test
    fun `a screen that stays on wakes the motor`() = runTest {
        val ops = FakeOps(this).apply { screenOffWorks = false }
        val deep = DeepSleepCoordinator(ops)
        assertEquals(Entered.MotorAwake("the screen stayed on"), deep.enter())
        assertEquals(listOf("sleep", "screenOff", "wake"), ops.calls)
        assertFalse(ops.cpuAwake)

        ops.wakeReplies += WakeReply.Failed("no board")
        repeat(100) { ops.wakeReplies += WakeReply.NotYet("the motor reports FAULT") }
        assertEquals(Entered.WakeFailed("no board"), deep.enter()) // the first reason, not the later FAULT
        assertEquals(Phase.AWAKE, deep.phase)
    }

    @Test
    fun `a tap while the motor goes to sleep skips the screen-off and wakes it`() = runTest {
        val ops = FakeOps(this).apply { sleepTakesMs = 800L }
        val deep = DeepSleepCoordinator(ops)
        val entered = async { deep.enter() }
        runCurrent()
        assertEquals(Phase.ENTERING, deep.phase)
        assertEquals(Woken.Awake, deep.wake())
        assertEquals(Entered.Asleep, entered.await())
        assertEquals(listOf("sleep", "wake"), ops.calls)
        assertEquals(Phase.AWAKE, deep.phase)
    }

    @Test
    fun `a tap while the screen is going off turns it back on before the motor wakes`() = runTest {
        val ops = FakeOps(this).apply { screenOffTakesMs = 300L }
        val deep = DeepSleepCoordinator(ops)
        val entered = async { deep.enter() }
        runCurrent()
        assertEquals(listOf("sleep", "screenOff"), ops.calls)
        assertEquals(Woken.Awake, deep.wake())
        entered.await()
        assertEquals(listOf("sleep", "screenOff", "screenOn", "wake"), ops.calls)
    }

    @Test
    fun `another app in front is never darkened, and the motor doesn't stay asleep under it`() = runTest {
        val ops = FakeOps(this).apply { inFront += false }
        val deep = DeepSleepCoordinator(ops)
        assertTrue(deep.enter() is Entered.MotorAwake)
        assertEquals(emptyList<String>(), ops.calls)
        ops.inFront += listOf(true, false) // it came up while the motor went to sleep
        assertTrue(deep.enter() is Entered.MotorAwake)
        assertEquals(listOf("sleep", "wake"), ops.calls)
    }

    @Test
    fun `late telemetry, or a wake that fails at first, is tried again`() = runTest {
        val ops = FakeOps(this)
        val deep = DeepSleepCoordinator(ops)
        deep.enter()
        ops.offReadings += false
        ops.wakeReplies += WakeReply.Failed("Motor bridge unavailable")
        assertEquals(Woken.Awake, deep.wake())
        assertEquals(3, ops.calls.count { it == "wake" })
    }

    @Test
    fun `a wake waits for a daemon that is restarting or reconnecting`() = runTest {
        val ops = FakeOps(this)
        val deep = DeepSleepCoordinator(ops)
        deep.enter()
        ops.wakeReplies += listOf(WakeReply.NotYet("no answer"), WakeReply.NotYet("FAULT"), WakeReply.Awake)
        assertEquals(Woken.Awake, deep.wake())
        assertEquals(3, ops.calls.count { it == "wake" })
    }

    @Test
    fun `a wake that never comes good fails with its reason`() = runTest {
        val ops = FakeOps(this)
        val deep = DeepSleepCoordinator(ops)
        deep.enter()
        repeat(100) { ops.wakeReplies += WakeReply.NotYet("the motor reports FAULT") }
        assertEquals(Woken.Failed("the motor reports FAULT"), deep.wake())
        assertTrue(currentTime <= 13_000L)

        ops.wakeReplies.clear()
        deep.enter()
        ops.weightOff = false
        assertTrue(deep.wake() is Woken.Failed)
        assertFalse(ops.cpuAwake)
    }

    @Test
    fun `a wake runs on when its activity goes away`() = runTest {
        val ops = FakeOps(this)
        val deep = DeepSleepCoordinator(ops)
        deep.enter()
        ops.wakeReplies += WakeReply.NotYet("restarting")
        val job = launch { deep.wake() }
        runCurrent()
        job.cancel()
        job.join()
        assertEquals(Phase.AWAKE, deep.phase)
        assertFalse(ops.asleep)
    }

    @Test
    fun `asking for a wake that is already running gets that wake's outcome`() = runTest {
        val ops = FakeOps(this)
        val deep = DeepSleepCoordinator(ops)
        deep.enter()
        ops.wakeReplies += WakeReply.Failed("no board")
        repeat(100) { ops.wakeReplies += WakeReply.NotYet("the motor reports FAULT") }
        val first = async { deep.wake() }
        runCurrent()
        val second = async { deep.wake() }
        assertEquals(Woken.Failed("no board"), first.await())
        assertEquals(Woken.Failed("no board"), second.await())
        assertTrue(ops.wakeReplies.size > 70) // one wake, not two in a row
    }

    @Test
    fun `a motor handed over to Stock while asleep is no failed wake`() = runTest {
        val ops = FakeOps(this).apply { weightOff = false }
        val deep = DeepSleepCoordinator(ops)
        deep.enter()
        ops.wakeReplies += DeepSleepPolicy.wakeReply(200, "STOCK_MODE", null)
        assertEquals(Woken.Awake, deep.wake())
        assertFalse(ops.cpuAwake)
        assertEquals(WakeReply.NothingToWake, DeepSleepPolicy.wakeReply(200, "ACTIVE_WEIGHT_ON", null))
    }

    @Test
    fun `a wake says no screen-off is coming only while none was sent`() = runTest {
        // No answer to the sleep request, and another app coming up meanwhile: no screen-off was sent.
        val unanswered = FakeOps(this).apply { sleepReply = SleepReply.Unknown("timeout") }
        DeepSleepCoordinator(unanswered).enter()
        assertEquals(listOf(true), unanswered.staysOn)

        val covered = FakeOps(this).apply { inFront += listOf(true, false) }
        DeepSleepCoordinator(covered).enter()
        assertEquals(listOf(true), covered.staysOn)

        // A tap before the screen-off went out.
        val early = FakeOps(this).apply { sleepTakesMs = 800L }
        val earlyDeep = DeepSleepCoordinator(early)
        val earlyEntered = async { earlyDeep.enter() }
        runCurrent()
        earlyDeep.wake()
        earlyEntered.await()
        assertEquals(listOf(true), early.staysOn)
    }

    @Test
    fun `a wake after the screen-off went out lets the daemon wait for it`() = runTest {
        // A tap once the screen is off, and one while it is still going off.
        val asleep = FakeOps(this)
        val deep = DeepSleepCoordinator(asleep)
        deep.enter()
        deep.wake()
        assertEquals(listOf(false), asleep.staysOn)
        // The next sleep starts afresh.
        asleep.sleepReply = SleepReply.Unknown("timeout")
        asleep.screenOn = true
        deep.enter()
        assertEquals(listOf(false, true), asleep.staysOn)

        // The screen still reads on: the daemon woke the motor and turned it back on before the kiosk
        // saw it go off, or it never went off. Either way it ends awake.
        val stayed = FakeOps(this).apply { screenOffWorks = false }
        assertEquals(Entered.MotorAwake("the screen stayed on"), DeepSleepCoordinator(stayed).enter())
        assertEquals(listOf(false), stayed.staysOn)
    }

    @Test
    fun `a screen-off that could not be sent wakes at once, and tells the daemon none is coming`() = runTest {
        val ops = FakeOps(this).apply { screenOffFails = true }
        val started = currentTime
        assertEquals(
            Entered.MotorAwake("the screen couldn't be turned off"),
            DeepSleepCoordinator(ops).enter()
        )
        assertEquals(listOf(true), ops.staysOn)
        assertTrue(currentTime - started < 2_000L, "no wait for a screen-off that never went out")
    }

    @Test
    fun `a screen that starts while going to sleep wakes it only if its cover is gone`() = runTest {
        val ops = FakeOps(this).apply { sleepTakesMs = 800L }
        val deep = DeepSleepCoordinator(ops)
        assertFalse(deep.wakeOnStart(coverUp = false))
        val entered = async { deep.enter() }
        runCurrent()
        assertFalse(deep.wakeOnStart(coverUp = true), "the same screen, still covered")
        assertTrue(deep.wakeOnStart(coverUp = false), "a new activity: nothing covers it")
        entered.await()
    }

    @Test
    fun `a failed wake is kept until a screen takes it, once`() = runTest {
        val ops = FakeOps(this)
        val deep = DeepSleepCoordinator(ops)
        deep.enter()
        repeat(40) { ops.wakeReplies += WakeReply.Failed("no motor") }
        deep.wake()
        assertEquals("no motor", deep.takeFailure())
        assertEquals(null, deep.takeFailure())
    }

    @Test
    fun `offered only by a daemon that has it, on a V1 with verified firmware`() {
        val good = DaemonHealth(sleepModes = listOf("deep"), machineModel = "tonal1", firmwareVerifiedBy = "last_cold_start")
        assertTrue(DeepSleepPolicy.offered(good))
        assertFalse(DeepSleepPolicy.offered(null))
        assertFalse(DeepSleepPolicy.offered(DaemonHealth()))
        assertFalse(DeepSleepPolicy.offered(good.copy(sleepModes = emptyList())))
        assertFalse(DeepSleepPolicy.offered(good.copy(machineModel = "tonal2")))
        assertFalse(DeepSleepPolicy.offered(good.copy(firmwareVerifiedBy = "none")))
        assertFalse(DeepSleepPolicy.offered(good.copy(firmwareVerifiedBy = null)))
    }

    @Test
    fun `daemon replies are read strictly`() {
        assertEquals(SleepReply.Asleep, DeepSleepPolicy.sleepReply(200, "SLEEPING", null))
        assertEquals(SleepReply.Refused("busy"), DeepSleepPolicy.sleepReply(409, null, "busy"))
        assertTrue(DeepSleepPolicy.sleepReply(404, null, null) is SleepReply.Refused) // an older daemon
        assertTrue(DeepSleepPolicy.sleepReply(200, "IDLE_WEIGHT_OFF", null) is SleepReply.Unknown)
        assertTrue(DeepSleepPolicy.sleepReply(null, null, null) is SleepReply.Unknown)
        assertEquals(WakeReply.Awake, DeepSleepPolicy.wakeReply(200, "IDLE_WEIGHT_OFF", null))
        assertTrue(DeepSleepPolicy.wakeReply(200, "FAULT", null) is WakeReply.NotYet)
        assertTrue(DeepSleepPolicy.wakeReply(200, "SOMETHING_NEW", null) is WakeReply.NotYet)
        assertTrue(DeepSleepPolicy.wakeReply(null, null, null) is WakeReply.NotYet)
        assertEquals(WakeReply.Failed("no port"), DeepSleepPolicy.wakeReply(503, null, "no port"))
    }
}
