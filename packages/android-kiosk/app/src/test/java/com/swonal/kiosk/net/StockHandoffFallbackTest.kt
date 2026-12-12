package com.swonal.kiosk.net

import com.swonal.kiosk.receiver.BootPlanner
import com.swonal.kiosk.util.BoundedShell
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The kiosk's own switch to Stock Tonal when the daemon doesn't answer. */
class StockHandoffFallbackTest {

    private val ok = BoundedShell.Result(0, "", "", timedOut = false)
    private val timedOut = BoundedShell.Result(-1, "", "", timedOut = true)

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
        val su = FakeSu { if (it == BootPlanner.motorStateCheckCommand()) check("enabled") else ok }
        assertTrue(run(su))
        assertEquals(
            listOf(BootPlanner.RETURN_MOTOR_TO_STOCK, BootPlanner.motorStateCheckCommand(), StockHandoffFallback.LAUNCH_STOCK_TONAL),
            su.commands
        )
    }

    @Test
    fun `pm enable exiting 0 is not success when the stock service still reads disabled`() {
        // RETURN_MOTOR_TO_STOCK ends in `|| true`: it exits 0 even when `pm enable` failed.
        for (after in listOf(check("disabled"), check("unknown"), timedOut, BoundedShell.Result(2, "swonal-motor-check:not-root", "", false))) {
            val su = FakeSu { if (it == BootPlanner.motorStateCheckCommand()) after else ok }
            assertFalse(run(su), "$after")
            assertFalse(StockHandoffFallback.LAUNCH_STOCK_TONAL in su.commands, "launched Stock Tonal after $after")
        }
    }

    @Test
    fun `a failed launch still reports the motor returned to stock`() {
        val su = FakeSu {
            when (it) {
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
}
