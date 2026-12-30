package com.swonal.kiosk.heartrate

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HeartRateAutoReconnectTest {

    private class FakeMonitor : HrAutoMonitor {
        override var isIdle = true
        override var onSequenceFinished: ((HrSequenceResult) -> Unit)? = null
        override var onUserDisconnected: ((ownerUserId: String?) -> Unit)? = null
        var ready = true
        var accepts = true
        val connects = mutableListOf<String?>()
        var sleepPauses = 0
        val lifterChanges = mutableListOf<String>()

        override fun isReadyForBackgroundConnect() = ready
        override fun autoConnect(address: String?, name: String?, ownerUserId: String?): Boolean {
            if (!accepts) return false
            connects += ownerUserId
            return true
        }
        override fun pauseForSleep() {
            sleepPauses++
        }
        override fun onActiveLifterChanged(userId: String) {
            lifterChanges += userId
        }

        fun finish(owner: String, success: Boolean, userInitiated: Boolean = false) {
            val failure = if (success) null else HrFailure(HrFailureKind.NOT_FOUND)
            onSequenceFinished?.invoke(HrSequenceResult(userInitiated, owner, success, failure))
        }
    }

    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(StandardTestDispatcher(scheduler))
    private val monitor = FakeMonitor()
    private val user = MutableStateFlow<String?>("alex")
    private val asleep = MutableStateFlow(false)
    private var screenOn = true
    private var weight = false
    private val sensors = mutableMapOf("alex" to ("AA" to "Watch A"), "sam" to ("BB" to "Watch B"))
    private val disconnected = mutableSetOf<String>()

    private fun start() = HeartRateAutoReconnect(
        monitor = monitor,
        activeUserIdFlow = user,
        activeUserId = { user.value },
        asleepFlow = asleep,
        screenOn = { screenOn },
        rememberedSensor = { sensors[it] },
        userDisconnected = { it in disconnected },
        setUserDisconnected = { uid, off -> if (off) disconnected += uid else disconnected -= uid },
        weightEngaged = { weight },
        scope = scope,
        clock = { scheduler.currentTime },
        log = {}
    ).start().also { pass() }

    /** Past every trigger delay and the cooldown. */
    private fun pass(ms: Long = 60_000L) {
        scheduler.advanceTimeBy(ms)
        scheduler.runCurrent()
    }

    private fun switchTo(id: String) {
        user.value = id
        pass()
    }

    private fun sleepAndWake() {
        asleep.value = true
        pass()
        asleep.value = false
        pass()
    }

    @AfterEach
    fun tearDown() = scope.cancel()

    @Test
    fun `connects at start, on a profile switch and on wake, each for the active lifter`() {
        start()
        assertEquals(listOf<String?>("alex"), monitor.connects)
        switchTo("sam")
        sleepAndWake()
        assertEquals(listOf<String?>("alex", "sam", "sam"), monitor.connects)
        assertEquals(listOf("alex", "sam"), monitor.lifterChanges)
    }

    @Test
    fun `going to sleep stops the search and drops a pending one`() {
        start()
        user.value = "sam"
        pass(100)
        asleep.value = true
        pass()
        assertEquals(1, monitor.sleepPauses)
        assertEquals(listOf<String?>("alex"), monitor.connects)
    }

    @Test
    fun `nothing starts with the display off, the weight on, the monitor busy or Bluetooth not ready`() {
        screenOn = false
        start()
        screenOn = true
        weight = true
        sleepAndWake()
        weight = false
        monitor.isIdle = false
        switchTo("sam")
        monitor.isIdle = true
        monitor.ready = false
        switchTo("alex")
        assertEquals(emptyList<String?>(), monitor.connects)
    }

    @Test
    fun `Disconnect is saved for that lifter only, until a manual connect works`() {
        start()
        monitor.onUserDisconnected?.invoke("alex")
        assertEquals(setOf("alex"), disconnected)
        sleepAndWake()
        switchTo("sam")
        switchTo("alex")
        assertEquals(listOf<String?>("alex", "sam"), monitor.connects)

        monitor.finish("alex", success = false, userInitiated = true)
        sleepAndWake()
        assertEquals(listOf<String?>("alex", "sam"), monitor.connects)

        monitor.finish("alex", success = true, userInitiated = true)
        sleepAndWake()
        assertEquals(listOf<String?>("alex", "sam", "alex"), monitor.connects)
    }

    @Test
    fun `a restart still respects Disconnect`() {
        disconnected += "alex"
        start()
        assertEquals(emptyList<String?>(), monitor.connects)
    }

    @Test
    fun `gives up after three failures, counted per lifter across switches`() {
        start()
        repeat(3) { round ->
            monitor.finish("alex", success = false)
            switchTo("sam")
            if (round < 2) monitor.finish("sam", success = false)
            switchTo("alex")
        }
        monitor.connects.clear()
        sleepAndWake()
        assertEquals(emptyList<String?>(), monitor.connects)
        switchTo("sam")
        assertEquals(listOf<String?>("sam"), monitor.connects)
    }

    @Test
    fun `a watch that changes its address during a failing try keeps its failure count`() {
        start()
        monitor.finish("alex", success = false)
        sleepAndWake()
        monitor.finish("alex", success = false)
        sleepAndWake()
        sensors["alex"] = "CC" to "Watch A"
        monitor.finish("alex", success = false)
        sleepAndWake()
        assertEquals(3, monitor.connects.size)
    }

    @Test
    fun `a try the monitor refused starts no cooldown`() {
        start()
        fun quickSleepAndWake() {
            asleep.value = true
            pass(100)
            asleep.value = false
            pass(2_000)
        }
        monitor.accepts = false
        quickSleepAndWake()
        monitor.accepts = true
        quickSleepAndWake()
        assertEquals(listOf<String?>("alex", "alex"), monitor.connects)
    }

    @Test
    fun `the cooldown is per lifter`() {
        start()
        // Each switch waits past the profile delay, well inside the 30 s cooldown.
        user.value = "sam"
        pass(2_000)
        user.value = "alex"
        pass(2_000)
        user.value = "sam"
        pass(2_000)
        // Alex's last try was a minute before the switch back, so it runs; Sam's was 4 s before.
        assertEquals(listOf<String?>("alex", "sam", "alex"), monitor.connects)
    }
}
