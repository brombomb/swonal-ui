package com.swonal.kiosk.receiver

import com.swonal.kiosk.util.BoundedShell
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BootSequenceTest {

    private val ok = BoundedShell.Result(0, "", "", timedOut = false)
    private val failed = BoundedShell.Result(1, "", "denied", timedOut = false)
    private val timedOut = BoundedShell.Result(-1, "", "", timedOut = true)

    private val probeInstalled = BoundedShell.Result(0, "swonal-daemon-probe:found:/data/adb/service.d/98-swonal-daemon.sh", "", false)
    private val probeAbsent = BoundedShell.Result(0, "swonal-daemon-probe:absent", "", false)
    private val checkTakenOver = BoundedShell.Result(
        0,
        "swonal-motor-check:stock=disabled\nswonal-motor-check:port=crw------- root root 166, 0 2026-11-28 12:45 /dev/ttyACM0\nswonal-motor-check:done",
        "",
        false
    )
    private val checkStock = BoundedShell.Result(
        0,
        "swonal-motor-check:stock=enabled\nswonal-motor-check:port=crw-rw---- system system 166, 0 2026-11-28 12:45 /dev/ttyACM0\nswonal-motor-check:done",
        "",
        false
    )

    /** Records every call in order; root commands answer from [respond]. */
    private class FakeHost(
        override val takeOverMotor: Boolean,
        override val keepWifiAdb: Boolean = true,
        val ownershipStore: com.swonal.kiosk.util.OwnershipUncertainty.InMemoryStore =
            com.swonal.kiosk.util.OwnershipUncertainty.InMemoryStore(),
        private val respond: (String) -> BoundedShell.Result
    ) : BootSequence.Host {
        val events = mutableListOf<String>()
        var recorded: MotorBootOutcome? = null
        override val ownershipUncertainty =
            com.swonal.kiosk.util.OwnershipUncertainty(ownershipStore).apply { load() }

        override fun launchKiosk() {
            events += LAUNCH
        }

        override fun su(command: String): BoundedShell.Result {
            events += "su:$command"
            return respond(command)
        }

        override fun pause(ms: Long) {
            events += "pause:$ms"
        }

        override fun clearBootMotorOutcome() {
            events += "clear"
        }

        override fun recordBootMotorOutcome(outcome: MotorBootOutcome, daemon: DaemonPresence) {
            events += "record:$outcome"
            recorded = outcome
        }

        override fun info(message: String) {}
        override fun warn(message: String) {}
        override fun error(message: String) {}
    }

    private fun responder(
        exitKiosk: BoundedShell.Result = ok,
        probe: BoundedShell.Result = probeInstalled,
        check: BoundedShell.Result = checkTakenOver
    ): (String) -> BoundedShell.Result = { command ->
        when (command) {
            BootPlanner.EXIT_TONAL_KIOSK -> exitKiosk
            BootPlanner.daemonProbeCommand() -> probe
            BootPlanner.motorStateCheckCommand() -> check
            else -> ok
        }
    }

    @Test
    fun `a motor command that timed out leaves ownership uncertain until reboot, one that finished doesn't`() {
        for (takeOver in listOf(true, false)) {
            val motorCommand = if (takeOver) BootPlanner.TAKE_OVER_MOTOR else BootPlanner.RETURN_MOTOR_TO_STOCK
            val base = responder(check = if (takeOver) checkTakenOver else checkStock)
            val stuck = FakeHost(takeOver, respond = { if (it == motorCommand) timedOut else base(it) })
            BootSequence(stuck).run()
            assertTrue(stuck.ownershipUncertainty.isUncertain(), "takeOver=$takeOver: ${stuck.events}")
            val done = FakeHost(takeOver, respond = { if (it == motorCommand) failed else base(it) })
            BootSequence(done).run()
            assertFalse(done.ownershipUncertainty.isUncertain(), "takeOver=$takeOver: ${done.events}")
        }
    }

    @Test
    fun `a motor command whose ownership record can't be saved isn't run, and ownership stays uncertain`() {
        for (takeOver in listOf(true, false)) {
            val motorCommand = if (takeOver) BootPlanner.TAKE_OVER_MOTOR else BootPlanner.RETURN_MOTOR_TO_STOCK
            val store = com.swonal.kiosk.util.OwnershipUncertainty.InMemoryStore().apply { failSaves = true }
            val host = FakeHost(takeOver, respond = responder(check = checkStock), ownershipStore = store)
            BootSequence(host).run()
            assertFalse(host.events.contains("su:$motorCommand"), "takeOver=$takeOver: ${host.events}")
            assertTrue(host.ownershipUncertainty.isUncertain(), "takeOver=$takeOver")
            // The check still runs and the kiosk still launches.
            assertTrue(host.events.contains("su:${BootPlanner.motorStateCheckCommand()}"), "takeOver=$takeOver: ${host.events}")
            assertTrue(host.events.last() == LAUNCH, "takeOver=$takeOver: ${host.events}")
        }
    }

    @Test
    fun `kiosk is launched last, after the motor command and its check, in every case`() {
        for (takeOver in listOf(true, false)) for (probe in listOf(probeInstalled, probeAbsent, timedOut)) {
            for (exitKiosk in listOf(ok, failed, timedOut)) {
                val host = FakeHost(takeOver, respond = responder(exitKiosk, probe, if (takeOver) checkTakenOver else checkStock))
                BootSequence(host).run()
                val label = "takeOver=$takeOver probe=$probe exitKiosk=$exitKiosk: ${host.events}"
                assertEquals(LAUNCH, host.events.last(), label)
                val lastRoot = host.events.indexOfLast { it.startsWith("su:") }
                val record = host.events.indexOfFirst { it.startsWith("record:") }
                assertTrue(lastRoot < record && record < host.events.lastIndex, label)
            }
        }
    }

    @Test
    fun `defaults with the daemon installed run the steps in this order`() {
        val host = FakeHost(takeOverMotor = true, respond = responder())
        BootSequence(host).run()
        assertEquals(
            listOf(
                "clear",
                "su:${BootPlanner.EXIT_TONAL_KIOSK}",
                "pause:${BootPlanner.KIOSK_EXIT_SETTLE_MS}",
                LAUNCH,
                "su:${BootPlanner.daemonProbeCommand()}",
                "su:${BootPlanner.KEEP_WIFI_ADB}",
                "su:${BootPlanner.TAKE_OVER_MOTOR}",
                "su:${BootPlanner.motorStateCheckCommand()}",
                "record:${MotorBootOutcome.TAKEN_OVER}",
                LAUNCH
            ),
            host.events
        )
    }

    @Test
    fun `relaunch after leaving Tonal's kiosk waits for Tonal's launcher to settle first`() {
        // Seen on a V1: a relaunch 0.4 s after EXIT_KIOSK ended up under Android's home screen,
        // which Tonal's launcher opened 0.1 s later.
        assertTrue(BootPlanner.KIOSK_EXIT_SETTLE_MS in 1_000L..3_000L)
        val host = FakeHost(takeOverMotor = false, respond = responder(check = checkStock))
        BootSequence(host).run()
        val exit = host.events.indexOf("su:${BootPlanner.EXIT_TONAL_KIOSK}")
        assertEquals(
            listOf("pause:${BootPlanner.KIOSK_EXIT_SETTLE_MS}", LAUNCH),
            host.events.subList(exit + 1, exit + 3)
        )
        assertEquals(MotorBootOutcome.RETURNED_TO_STOCK, host.recorded)
    }

    @Test
    fun `no early relaunch when leaving Tonal's kiosk failed, but still one at the end`() {
        for (exitKiosk in listOf(failed, timedOut)) {
            val host = FakeHost(takeOverMotor = true, respond = responder(exitKiosk = exitKiosk))
            BootSequence(host).run()
            assertEquals(1, host.events.count { it == LAUNCH }, host.events.toString())
            assertFalse(host.events.any { it.startsWith("pause:") }, host.events.toString())
            assertEquals(LAUNCH, host.events.last())
        }
    }

    @Test
    fun `kiosk is still launched when a step throws`() {
        val host = FakeHost(takeOverMotor = true) { command ->
            if (command == BootPlanner.daemonProbeCommand()) throw IllegalStateException("su exploded") else ok
        }
        assertThrows(IllegalStateException::class.java) { BootSequence(host).run() }
        assertEquals(LAUNCH, host.events.last())
        assertFalse(host.events.any { it.startsWith("record:") })
    }

    private companion object {
        const val LAUNCH = "launch"
    }
}
