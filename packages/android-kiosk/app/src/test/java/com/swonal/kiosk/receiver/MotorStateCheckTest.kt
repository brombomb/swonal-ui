package com.swonal.kiosk.receiver

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import com.swonal.kiosk.util.BoundedShell
import com.swonal.kiosk.util.hasPosixSh
import com.swonal.kiosk.util.requireHostCapability
import java.io.File

/** The boot hook records what it measured after its motor command, not what it planned. */
class MotorStateCheckTest {

    private val expectedTakeover = BootPlanner.TAKE_OVER_MOTOR
    private val enableStock = BootPlanner.RETURN_MOTOR_TO_STOCK

    // Android 6 toolbox `ls -l` (as seen on a Tonal V1) and toybox `ls -l` (link count column)
    private val toolboxRootOnly = "crw------- root     root     166,   0 2026-11-28 10:00 ttyACM0"
    private val toyboxRootOnly = "crw------- 1 root root 166,   0 2026-11-28 10:00 /dev/ttyACM0"

    private fun output(stock: String, port: String, done: Boolean = true) =
        "swonal-motor-check:stock=$stock\nswonal-motor-check:port=$port\n" + if (done) "swonal-motor-check:done" else ""

    private fun parse(stdout: String, exitCode: Int = 0, timedOut: Boolean = false) =
        BootPlanner.parseMotorStateCheck(exitCode, stdout, timedOut)

    @Test
    fun `plan names its motor command only when it has one`() {
        for (adb in listOf(true, false)) {
            val takeOver = BootPlanner.plan(DaemonPresence.INSTALLED, takeOverMotor = true, keepWifiAdb = adb)
            assertEquals(expectedTakeover, takeOver.motorCommand)
            assertEquals(takeOver.afterKioskExit.last(), takeOver.motorCommand)
            for (daemon in DaemonPresence.values()) {
                val off = BootPlanner.plan(daemon, takeOverMotor = false, keepWifiAdb = adb)
                assertEquals(enableStock, off.motorCommand)
                assertEquals(off.afterKioskExit.last(), off.motorCommand)
            }
            assertNull(BootPlanner.plan(DaemonPresence.NOT_FOUND, true, adb).motorCommand)
            assertNull(BootPlanner.plan(DaemonPresence.UNKNOWN, true, adb).motorCommand)
        }
    }

    @Test
    fun `check command is read-only and only answers as root`() {
        val cmd = BootPlanner.motorStateCheckCommand()
        assertTrue(cmd.startsWith("if [ \"\$(id -u)\" != \"0\" ]"), cmd)
        for (writer in listOf("pm disable", "pm enable", "chown", "chmod", "force-stop", "setprop")) {
            assertFalse(writer in cmd, "$writer in $cmd")
        }
        assertTrue("pm list packages -d" in cmd && "com.riptlabs.mcb.service" in cmd && "/dev/ttyACM0" in cmd, cmd)
    }

    @Test
    fun `parses both ls formats and the stock service state`() {
        for (line in listOf(toolboxRootOnly, toyboxRootOnly)) {
            assertEquals(MotorStateCheck(StockServiceState.DISABLED, portRootOnly = true), parse(output("disabled", line)))
        }
        assertEquals(MotorStateCheck(StockServiceState.ENABLED, true), parse(output("enabled", toolboxRootOnly)))
        assertEquals(MotorStateCheck(StockServiceState.UNKNOWN, true), parse(output("unknown", toolboxRootOnly)))
        assertEquals(MotorStateCheck(StockServiceState.UNKNOWN, true), parse(output("bogus", toolboxRootOnly)))
        // stock handoff leaves the port world-writable; a system-owned port isn't the daemon's either
        assertEquals(
            MotorStateCheck(StockServiceState.DISABLED, false),
            parse(output("disabled", "crw-rw-rw- root     root     166,   0 2026-11-28 10:00 ttyACM0"))
        )
        assertEquals(
            MotorStateCheck(StockServiceState.DISABLED, false),
            parse(output("disabled", "crw------- system   system   166,   0 2026-11-28 10:00 ttyACM0"))
        )
        assertEquals(MotorStateCheck(StockServiceState.DISABLED, false), parse(output("disabled", "missing")))
        assertEquals(MotorStateCheck(StockServiceState.DISABLED, false), parse(output("disabled", "")))
    }

    @Test
    fun `a check that failed, timed out, was cut short or wasn't root is no answer`() {
        assertNull(parse(output("disabled", toolboxRootOnly), timedOut = true))
        assertNull(parse(output("disabled", toolboxRootOnly), exitCode = 1))
        assertNull(parse(output("disabled", toolboxRootOnly, done = false)))
        assertNull(parse("swonal-motor-check:not-root", exitCode = 2))
        assertNull(parse("", exitCode = -1))
        assertNull(parse(""))
    }

    /** Runs the real check command in host `sh` with stand-ins for `id` and `pm` (no /dev/ttyACM0 on the host). */
    private fun runCheckWithFakes(dir: File, uid: String, disabled: List<String>, enabled: List<String>): BoundedShell.Result {
        fun script(name: String, body: String) = File(dir, name).apply { writeText("#!/bin/sh\n$body\n"); setExecutable(true) }
        script("id", "echo $uid")
        script(
            "pm",
            "case \"\$3\" in -d) printf '%s\\n' ${disabled.joinToString(" ") { "'package:$it'" }} ;; " +
                "-e) printf '%s\\n' ${enabled.joinToString(" ") { "'package:$it'" }} ;; esac"
        )
        val path = "${dir.absolutePath}:${System.getenv("PATH")}"
        return BoundedShell.run(arrayOf("env", "PATH=$path", "sh", "-c", BootPlanner.motorStateCheckCommand()), 10_000)
    }

    @Test
    fun `real check command reports the stock service state as root and refuses otherwise`(@TempDir dir: File) {
        requireHostCapability(hasPosixSh(), "needs a POSIX /bin/sh")
        val mcb = "com.riptlabs.mcb.service"
        val disabled = runCheckWithFakes(dir, "0", disabled = listOf("com.other", mcb), enabled = listOf("com.other2"))
        assertEquals(MotorStateCheck(StockServiceState.DISABLED, portRootOnly = false), parse(disabled.stdout, disabled.exitCode))
        val enabled = runCheckWithFakes(dir, "0", disabled = listOf("com.other"), enabled = listOf(mcb))
        assertEquals(MotorStateCheck(StockServiceState.ENABLED, false), parse(enabled.stdout, enabled.exitCode))
        // a package whose name only contains the service name must not match
        val lookalike = runCheckWithFakes(dir, "0", disabled = listOf("$mcb.extra"), enabled = listOf("x$mcb"))
        assertEquals(MotorStateCheck(StockServiceState.UNKNOWN, false), parse(lookalike.stdout, lookalike.exitCode))
        val notRoot = runCheckWithFakes(dir, "2000", disabled = listOf(mcb), enabled = emptyList())
        assertEquals(2, notRoot.exitCode)
        assertNull(parse(notRoot.stdout, notRoot.exitCode))
    }

    @Test
    fun `takeover is recorded only when the stock service is disabled and the port is root-only`() {
        val planned = MotorBootOutcome.TAKEN_OVER
        val notConfirmed = MotorBootOutcome.TAKEOVER_NOT_CONFIRMED
        assertEquals(planned, BootPlanner.confirmOutcome(planned, MotorStateCheck(StockServiceState.DISABLED, true)))
        assertEquals(notConfirmed, BootPlanner.confirmOutcome(planned, MotorStateCheck(StockServiceState.ENABLED, true)))
        assertEquals(notConfirmed, BootPlanner.confirmOutcome(planned, MotorStateCheck(StockServiceState.UNKNOWN, true)))
        assertEquals(notConfirmed, BootPlanner.confirmOutcome(planned, MotorStateCheck(StockServiceState.DISABLED, false)))
        assertEquals(notConfirmed, BootPlanner.confirmOutcome(planned, null))
    }

    @Test
    fun `return to stock is recorded only when the stock service is enabled`() {
        val planned = MotorBootOutcome.RETURNED_TO_STOCK
        val notConfirmed = MotorBootOutcome.RETURN_TO_STOCK_NOT_CONFIRMED
        // port permissions are not part of returning to stock (the kiosk leaves them alone)
        assertEquals(planned, BootPlanner.confirmOutcome(planned, MotorStateCheck(StockServiceState.ENABLED, true)))
        assertEquals(planned, BootPlanner.confirmOutcome(planned, MotorStateCheck(StockServiceState.ENABLED, false)))
        assertEquals(notConfirmed, BootPlanner.confirmOutcome(planned, MotorStateCheck(StockServiceState.DISABLED, false)))
        assertEquals(notConfirmed, BootPlanner.confirmOutcome(planned, MotorStateCheck(StockServiceState.UNKNOWN, false)))
        assertEquals(notConfirmed, BootPlanner.confirmOutcome(planned, null))
    }

    @Test
    fun `outcomes without a motor command pass through unchanged`() {
        for (o in listOf(MotorBootOutcome.SKIPPED_DAEMON_NOT_FOUND, MotorBootOutcome.SKIPPED_ROOT_UNAVAILABLE)) {
            assertEquals(o, BootPlanner.confirmOutcome(o, null))
        }
    }

    @Test
    fun `not-confirmed notices say what to check and don't claim success`() {
        val takeover = BootPlanner.notice(MotorBootOutcome.TAKEOVER_NOT_CONFIRMED, DaemonPresence.INSTALLED)
        assertNotNull(takeover)
        assertTrue("NOT CONFIRMED" in takeover!!.title, takeover.title)
        assertTrue("ls -l /dev/ttyACM0" in takeover.body && "within 30 s" in takeover.body, takeover.body)
        val stock = BootPlanner.notice(MotorBootOutcome.RETURN_TO_STOCK_NOT_CONFIRMED, DaemonPresence.INSTALLED)
        assertNotNull(stock)
        assertTrue("NOT CONFIRMED" in stock!!.title, stock.title)
        assertTrue("pm enable com.riptlabs.mcb.service" in stock.body, stock.body)
    }
}
