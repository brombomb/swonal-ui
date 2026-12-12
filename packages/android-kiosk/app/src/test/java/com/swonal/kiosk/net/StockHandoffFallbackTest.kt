package com.swonal.kiosk.net

import com.swonal.kiosk.receiver.BootPlanner
import com.swonal.kiosk.receiver.DaemonPresence
import com.swonal.kiosk.util.BoundedShell
import com.swonal.kiosk.util.WeightOffConfirmation
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** The kiosk's own switch to Stock Tonal when the daemon doesn't answer. */
class StockHandoffFallbackTest {

    private val ok = BoundedShell.Result(0, "", "", timedOut = false)
    private val timedOut = BoundedShell.Result(-1, "", "", timedOut = true)
    private val probeAbsent = BoundedShell.Result(0, "swonal-daemon-probe:absent", "", false)
    private val probeInstalled =
        BoundedShell.Result(0, "swonal-daemon-probe:found:/data/swonal/packages/tonal-daemon/src/main.py", "", false)

    private fun check(stock: String) = BoundedShell.Result(
        0,
        "swonal-motor-check:stock=$stock\nswonal-motor-check:port=missing\nswonal-motor-check:done",
        "",
        false
    )

    /** Answers root commands from [respond] and records them in order. */
    private class FakeSu(private val respond: (String) -> BoundedShell.Result) : (String) -> BoundedShell.Result {
        val commands = mutableListOf<String>()
        override fun invoke(command: String): BoundedShell.Result {
            commands += command
            return respond(command)
        }
    }

    private fun run(su: FakeSu): Boolean = StockHandoffFallback.returnMotorToStock(su) { }

    @Test
    fun `launches Stock Tonal only after the stock service reads enabled`() {
        val su = FakeSu {
            when (it) {
                BootPlanner.daemonProbeCommand() -> probeAbsent
                BootPlanner.motorStateCheckCommand() -> check("enabled")
                else -> ok
            }
        }
        assertTrue(run(su))
        assertEquals(
            listOf(
                BootPlanner.daemonProbeCommand(),
                BootPlanner.RETURN_MOTOR_TO_STOCK,
                BootPlanner.motorStateCheckCommand(),
                StockHandoffFallback.OPEN_MOTOR_PORT_FOR_STOCK,
                StockHandoffFallback.LAUNCH_STOCK_TONAL
            ),
            su.commands
        )
    }

    @Test
    fun `pm enable exiting 0 is not success when the stock service still reads disabled`() {
        // RETURN_MOTOR_TO_STOCK ends in `|| true`: it exits 0 even when `pm enable` failed.
        for (after in listOf(check("disabled"), check("unknown"), timedOut, BoundedShell.Result(2, "swonal-motor-check:not-root", "", false))) {
            val su = FakeSu {
                when (it) {
                    BootPlanner.daemonProbeCommand() -> probeAbsent
                    BootPlanner.motorStateCheckCommand() -> after
                    else -> ok
                }
            }
            assertFalse(run(su), "$after")
            assertFalse(StockHandoffFallback.LAUNCH_STOCK_TONAL in su.commands, "launched Stock Tonal after $after")
            assertFalse(StockHandoffFallback.OPEN_MOTOR_PORT_FOR_STOCK in su.commands, "opened the motor port after $after")
        }
    }

    @Test
    fun `a failed launch still reports the motor returned to stock`() {
        val su = FakeSu {
            when (it) {
                BootPlanner.daemonProbeCommand() -> probeAbsent
                BootPlanner.motorStateCheckCommand() -> check("enabled")
                StockHandoffFallback.LAUNCH_STOCK_TONAL -> BoundedShell.Result(1, "", "monkey: not found", false)
                else -> ok
            }
        }
        assertTrue(run(su))
    }

    @Test
    fun `launch mirrors the daemon's handoff`() {
        val launch = StockHandoffFallback.LAUNCH_STOCK_TONAL
        assertTrue(launch.contains("monkey -p ${BootPlanner.STOCK_APP_PACKAGE} -c android.intent.category.LAUNCHER 1"))
        assertTrue(launch.contains("appops set com.swonal.kiosk SYSTEM_ALERT_WINDOW allow"))
        assertFalse(launch.contains("pm "), "launch must not change package state")
    }

    @Test
    fun `an installed daemon that is silent never gets the stock service re-enabled under it`() {
        // e.g. crashed, with its supervisor about to restart it; and a probe that failed is no answer either
        val unknown = BoundedShell.Result(2, "swonal-daemon-probe:not-root", "", false)
        for (probe in listOf(probeInstalled, unknown, timedOut)) {
            for (stock in listOf("disabled", "unknown")) {
                val su = FakeSu {
                    when (it) {
                        BootPlanner.daemonProbeCommand() -> probe
                        BootPlanner.motorStateCheckCommand() -> check(stock)
                        else -> ok
                    }
                }
                assertFalse(run(su), "probe=$probe stock=$stock")
                assertEquals(listOf(BootPlanner.daemonProbeCommand(), BootPlanner.motorStateCheckCommand()), su.commands)
            }
        }
    }

    @Test
    fun `an installed daemon with the stock service already enabled can still open Stock Tonal`() {
        // "Take over motor on boot" off: the boot hook re-enabled stock and the daemon isn't running.
        val su = FakeSu {
            when (it) {
                BootPlanner.daemonProbeCommand() -> probeInstalled
                BootPlanner.motorStateCheckCommand() -> check("enabled")
                else -> ok
            }
        }
        assertTrue(run(su))
        assertTrue(StockHandoffFallback.LAUNCH_STOCK_TONAL in su.commands)
    }

    @Test
    fun `may return to stock only when no daemon is installed or stock already has the motor`() {
        val enabled = BootPlanner.parseMotorStateCheck(0, check("enabled").stdout)
        val disabled = BootPlanner.parseMotorStateCheck(0, check("disabled").stdout)
        assertTrue(StockHandoffFallback.mayReturnMotorToStock(DaemonPresence.NOT_FOUND, null))
        assertTrue(StockHandoffFallback.mayReturnMotorToStock(DaemonPresence.NOT_FOUND, disabled))
        assertTrue(StockHandoffFallback.mayReturnMotorToStock(DaemonPresence.INSTALLED, enabled))
        assertFalse(StockHandoffFallback.mayReturnMotorToStock(DaemonPresence.INSTALLED, disabled))
        assertFalse(StockHandoffFallback.mayReturnMotorToStock(DaemonPresence.INSTALLED, null))
        assertFalse(StockHandoffFallback.mayReturnMotorToStock(DaemonPresence.UNKNOWN, disabled))
        assertFalse(StockHandoffFallback.mayReturnMotorToStock(DaemonPresence.UNKNOWN, null))
    }

    @Test
    fun `quick preferences passes an unconfirmed disengage only when no daemon is installed`() {
        fun allows(result: WeightOffConfirmation.Result, engaged: Boolean, daemon: DaemonPresence?) =
            StockHandoffFallback.weightCheckAllowsHandoff(result, engaged, daemon)
        val noResponse = WeightOffConfirmation.Result.NO_RESPONSE
        assertTrue(allows(WeightOffConfirmation.Result.CONFIRMED_OFF, false, null))
        assertTrue(allows(noResponse, false, DaemonPresence.NOT_FOUND))
        // installed but quiet, or no answer from the probe: keep the check
        assertFalse(allows(noResponse, false, DaemonPresence.INSTALLED))
        assertFalse(allows(noResponse, false, DaemonPresence.UNKNOWN))
        assertFalse(allows(noResponse, false, null))
        // weight that reads engaged always stops it
        assertFalse(allows(noResponse, true, DaemonPresence.NOT_FOUND))
        assertFalse(allows(WeightOffConfirmation.Result.CONFIRMED_OFF, true, null))
        assertFalse(allows(WeightOffConfirmation.Result.STILL_ENGAGED, false, DaemonPresence.NOT_FOUND))
    }

    @Test
    fun `quick preferences uses that check and probes only on no response`() {
        val main = File("src/main/java/com/swonal/kiosk/ui/MainActivity.kt").readText()
        val handoff = main.substring(main.indexOf("private fun launchStockTonalUi()"))
            .let { it.substring(0, it.indexOf("repo.switchToStockMode()")) }
        assertTrue(handoff.contains("StockHandoffFallback.weightCheckAllowsHandoff("))
        assertTrue(handoff.contains("Result.NO_RESPONSE) {\n                    repo.probeDaemonInstall()"))
        assertFalse(handoff.contains("!= com.swonal.kiosk.util.WeightOffConfirmation.Result.CONFIRMED_OFF"))
    }
}
