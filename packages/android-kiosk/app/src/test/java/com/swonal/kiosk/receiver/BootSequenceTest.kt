package com.swonal.kiosk.receiver

import com.swonal.kiosk.util.BoundedShell
import kotlinx.coroutines.launch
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

    /** A Restart while the daemon isn't answering, with the second tap 1 s after it's asked for. */
    private fun silenceRestartOutcome(
        uncertainty: com.swonal.kiosk.util.OwnershipUncertainty
    ): com.swonal.kiosk.util.PowerActionLockPolicy.Outcome {
        var outcome: com.swonal.kiosk.util.PowerActionLockPolicy.Outcome? = null
        kotlinx.coroutines.test.runTest {
            val confirmation = com.swonal.kiosk.util.RestartConfirmation { testScheduler.currentTime }
            outcome = com.swonal.kiosk.util.PowerActionLockPolicy.resolveLock(
                action = com.swonal.kiosk.util.DevicePower.Action.RESTART,
                stopKeeper = {},
                requestLock = { com.swonal.kiosk.util.PowerActionLockPolicy.LockAnswer.NO_ANSWER },
                swonalOwnsMotor = { true },
                weightReportedOn = { false },
                ownershipUncertain = { uncertainty.isUncertain() },
                confirmation = confirmation,
                nowMs = { testScheduler.currentTime },
                onAskToConfirmRestart = {
                    launch {
                        kotlinx.coroutines.delay(1_000L)
                        confirmation.answer()
                    }
                },
                onRestartConfirmed = {}
            )
        }
        return outcome!!
    }

    @Test
    fun `a normal boot leaves the silence-based Restart available, a boot hook that timed out doesn't`() {
        for (takeOver in listOf(true, false)) {
            val motorCommand = if (takeOver) BootPlanner.TAKE_OVER_MOTOR else BootPlanner.RETURN_MOTOR_TO_STOCK
            val base = responder(check = if (takeOver) checkTakenOver else checkStock)
            // A definitive exit status, even a failing one: it finished before the kiosk launched.
            for (exit in listOf(ok, failed)) {
                val normal = FakeHost(takeOver, respond = { if (it == motorCommand) exit else base(it) })
                BootSequence(normal).run()
                assertTrue(normal.events.contains("su:$motorCommand"), "takeOver=$takeOver: ${normal.events}")
                assertEquals(
                    com.swonal.kiosk.util.PowerActionLockPolicy.Outcome.RESTART_WITHOUT_CONFIRMATION,
                    silenceRestartOutcome(normal.ownershipUncertainty),
                    "takeOver=$takeOver exit=${exit.exitCode}"
                )
            }
            // Timed out, or its outcome couldn't be read: it may still be running.
            val unknown = BoundedShell.Result(com.swonal.kiosk.util.RootShell.OUTCOME_UNKNOWN, "", "", false)
            for (notDefinitive in listOf(timedOut, unknown)) {
                val stuck = FakeHost(takeOver, respond = { if (it == motorCommand) notDefinitive else base(it) })
                BootSequence(stuck).run()
                assertTrue(stuck.ownershipUncertainty.isUncertain(), "takeOver=$takeOver: ${stuck.events}")
                assertEquals(stuck.ownershipStore.currentBoot, stuck.ownershipStore.recordedBoot, "on disk for this boot")
                assertEquals(
                    com.swonal.kiosk.util.PowerActionLockPolicy.Outcome.REFUSE_OWNERSHIP_UNCERTAIN,
                    silenceRestartOutcome(stuck.ownershipUncertainty),
                    "takeOver=$takeOver"
                )
            }
        }
    }

    @Test
    fun `a kiosk death between the boot command dispatch and its result leaves the boot uncertain`() {
        val store = com.swonal.kiosk.util.OwnershipUncertainty.InMemoryStore()
        var seenByNextProcess: Boolean? = null
        val base = responder(check = checkTakenOver)
        val host = FakeHost(true, ownershipStore = store, respond = { command ->
            if (command == BootPlanner.TAKE_OVER_MOTOR) {
                // Dispatched, no result yet: a process started now (after this one died) reads the disk.
                seenByNextProcess = com.swonal.kiosk.util.OwnershipUncertainty(store).apply { load() }.isUncertain()
                ok
            } else {
                base(command)
            }
        })
        BootSequence(host).run()
        assertEquals(true, seenByNextProcess)
        // That process converted the leftover record into the sticky mark for this boot.
        assertEquals(store.currentBoot, store.recordedBoot)
    }

    @Test
    fun `a boot command whose pending record can't be saved isn't dispatched, and the boot still finishes`() {
        for (takeOver in listOf(true, false)) {
            val motorCommand = if (takeOver) BootPlanner.TAKE_OVER_MOTOR else BootPlanner.RETURN_MOTOR_TO_STOCK
            val store = com.swonal.kiosk.util.OwnershipUncertainty.InMemoryStore().apply { failSaves = true }
            val host = FakeHost(takeOver, ownershipStore = store, respond = responder(check = checkStock))
            BootSequence(host).run()
            assertFalse(host.events.contains("su:$motorCommand"), "takeOver=$takeOver: ${host.events}")
            assertTrue(host.events.contains("su:${BootPlanner.motorStateCheckCommand()}"), "takeOver=$takeOver: ${host.events}")
            assertEquals(LAUNCH, host.events.last())
        }
    }

    @Test
    fun `the silence-based Restart is refused while the boot motor work runs`() {
        val gate = BootMotorGate.shared
        gate.begin()
        try {
            // The live ownership check says "can't tell" during boot work, before any root command.
            var owns: Boolean? = null
            kotlinx.coroutines.runBlocking { owns = com.swonal.kiosk.util.DevicePower.swonalOwnsMotorNow(com.swonal.kiosk.net.SwonalPreferences.DEFAULT_DAEMON_URL) }
            assertEquals(false, owns)
            var outcome: com.swonal.kiosk.util.PowerActionLockPolicy.Outcome? = null
            var asked = 0
            kotlinx.coroutines.test.runTest {
                outcome = com.swonal.kiosk.util.PowerActionLockPolicy.resolveLock(
                    action = com.swonal.kiosk.util.DevicePower.Action.RESTART,
                    stopKeeper = {},
                    requestLock = { com.swonal.kiosk.util.PowerActionLockPolicy.LockAnswer.NO_ANSWER },
                    swonalOwnsMotor = { com.swonal.kiosk.util.DevicePower.swonalOwnsMotorNow(com.swonal.kiosk.net.SwonalPreferences.DEFAULT_DAEMON_URL) },
                    weightReportedOn = { false },
                    ownershipUncertain = { false },
                    confirmation = com.swonal.kiosk.util.RestartConfirmation { testScheduler.currentTime },
                    nowMs = { testScheduler.currentTime },
                    onAskToConfirmRestart = { asked++ },
                    onRestartConfirmed = {}
                )
            }
            assertEquals(com.swonal.kiosk.util.PowerActionLockPolicy.Outcome.REFUSE, outcome)
            assertEquals(0, asked)
        } finally {
            gate.runBootWork { }
        }
    }

    @Test
    fun `a boot hook motor command that throws still marks ownership uncertain`() {
        val host = FakeHost(takeOverMotor = true) { command ->
            when (command) {
                BootPlanner.EXIT_TONAL_KIOSK -> ok
                BootPlanner.daemonProbeCommand() -> probeInstalled
                BootPlanner.TAKE_OVER_MOTOR -> throw IllegalStateException("su exploded")
                else -> ok
            }
        }
        assertThrows(IllegalStateException::class.java) { BootSequence(host).run() }
        assertTrue(host.ownershipUncertainty.isUncertain())
        assertEquals(LAUNCH, host.events.last())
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
    fun `daemon probe retries when Magisk su times out and recovers on subsequent attempt`() {
        var attempts = 0
        val host = FakeHost(takeOverMotor = true) { command ->
            when (command) {
                BootPlanner.daemonProbeCommand() -> {
                    attempts++
                    if (attempts == 1) timedOut else probeInstalled
                }
                BootPlanner.motorStateCheckCommand() -> checkTakenOver
                else -> ok
            }
        }
        BootSequence(host).run()
        assertEquals(2, attempts)
        assertEquals(MotorBootOutcome.TAKEN_OVER, host.recorded, host.events.toString())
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
