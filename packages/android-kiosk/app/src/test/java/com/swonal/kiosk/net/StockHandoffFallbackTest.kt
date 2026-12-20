package com.swonal.kiosk.net

import com.swonal.kiosk.receiver.BootPlanner
import com.swonal.kiosk.receiver.DaemonPresence
import com.swonal.kiosk.util.BoundedShell
import com.swonal.kiosk.util.WeightOffConfirmation
import com.swonal.kiosk.util.hasPosixSh
import com.swonal.kiosk.util.requireHostCapability
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** The kiosk's own switch to Stock Tonal when the daemon doesn't answer. */
class StockHandoffFallbackTest {

    private val ok = BoundedShell.Result(0, "", "", timedOut = false)
    private val timedOut = BoundedShell.Result(-1, "", "", timedOut = true)
    private val probeAbsent = BoundedShell.Result(0, "swonal-daemon-probe:absent", "", false)
    private val probeInstalled =
        BoundedShell.Result(0, "swonal-daemon-probe:found:/data/swonal/packages/tonal-daemon/src/main.py", "", false)

    private val portOpen = BoundedShell.Result(
        0,
        "swonal-stock-port:port=crw-rw-rw- root     root     166,   0 2026-12-12 09:00 ttyACM0",
        "",
        false
    )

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
                StockHandoffFallback.OPEN_MOTOR_PORT_FOR_STOCK -> portOpen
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
                StockHandoffFallback.OPEN_MOTOR_PORT_FOR_STOCK -> portOpen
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
    fun `an enabled stock service is not a handoff unless the motor port reads open`() {
        val answers = listOf(
            BoundedShell.Result(0, "swonal-stock-port:stock-not-enabled", "", false),
            BoundedShell.Result(0, "swonal-stock-port:missing", "", false),
            BoundedShell.Result(0, "swonal-stock-port:port=crw------- root     root     166,   0 2026-12-12 09:00 ttyACM0", "", false),
            BoundedShell.Result(2, "swonal-stock-port:not-root", "", false),
            timedOut,
            ok
        )
        for (answer in answers) {
            val su = FakeSu {
                when (it) {
                    BootPlanner.daemonProbeCommand() -> probeAbsent
                    BootPlanner.motorStateCheckCommand() -> check("enabled")
                    StockHandoffFallback.OPEN_MOTOR_PORT_FOR_STOCK -> answer
                    else -> ok
                }
            }
            assertFalse(run(su), "$answer")
            assertFalse(StockHandoffFallback.LAUNCH_STOCK_TONAL in su.commands, "launched Stock Tonal after $answer")
        }
    }

    @Test
    fun `reads the port answer in toolbox and toybox form and never guesses open`() {
        fun p(code: Int, out: String, t: Boolean = false) = StockHandoffFallback.parsePortHandoff(code, out, t)
        val open = StockHandoffFallback.PortHandoff.OPEN
        assertEquals(open, p(0, "swonal-stock-port:port=crw-rw-rw- root     root     166,   0 2026-12-12 09:00 ttyACM0"))
        assertEquals(open, p(0, "swonal-stock-port:port=crw-rw-rw- 1 root root 166, 0 2026-12-12 09:00 /dev/ttyACM0\n"))
        assertEquals(StockHandoffFallback.PortHandoff.NOT_OPEN, p(0, "swonal-stock-port:port=crw-rw---- system system 166, 0 ttyACM0"))
        assertEquals(StockHandoffFallback.PortHandoff.NOT_OPEN, p(0, "swonal-stock-port:port="))
        assertEquals(StockHandoffFallback.PortHandoff.STOCK_NOT_ENABLED, p(0, "swonal-stock-port:stock-not-enabled"))
        assertEquals(StockHandoffFallback.PortHandoff.MISSING, p(0, "swonal-stock-port:missing"))
        assertEquals(StockHandoffFallback.PortHandoff.UNKNOWN, p(0, "swonal-stock-port:port=crw-rw-rw- root root", t = true))
        assertEquals(StockHandoffFallback.PortHandoff.UNKNOWN, p(1, "swonal-stock-port:port=crw-rw-rw- root root"))
        assertEquals(StockHandoffFallback.PortHandoff.UNKNOWN, p(2, "swonal-stock-port:not-root"))
        assertEquals(StockHandoffFallback.PortHandoff.UNKNOWN, p(0, ""))
    }

    /**
     * Runs the real port command in host `sh` against [port], with stand-ins on PATH: `id` (root), a `pm`
     * that answers the stock motor service's state from [stockStates] one call at a time, `chmod`/`chown`
     * that only record their arguments (the real ones never run) and an `ls` that prints a 0666 line.
     */
    private fun runPortCommand(dir: File, port: String, vararg stockStates: String): Pair<StockHandoffFallback.PortHandoff, List<String>> {
        val bin = File(dir, "bin").apply { mkdirs() }
        val log = File(dir, "calls.log")
        val states = File(dir, "states").apply { writeText(stockStates.joinToString("\n", postfix = "\n")) }
        fun script(name: String, body: String) = File(bin, name).apply { writeText("#!/bin/sh\n$body\n"); setExecutable(true) }
        script("id", "echo 0")
        script(
            "pm",
            "s=\$(head -n 1 '${states.absolutePath}'); tail -n +2 '${states.absolutePath}' > '${states.absolutePath}.t'; " +
                "mv '${states.absolutePath}.t' '${states.absolutePath}'; echo \"pm \$s\" >> '${log.absolutePath}'; " +
                "echo package:com.example.other; " +
                "if [ \"\$s\" = enabled ]; then echo package:${BootPlanner.MCB_SERVICE_PACKAGE}; fi"
        )
        script("chmod", "echo \"chmod \$*\" >> '${log.absolutePath}'")
        script("chown", "echo \"chown \$*\" >> '${log.absolutePath}'")
        script("ls", "echo 'crw-rw-rw- root     root     166,   0 2026-12-12 09:00 ttyACM0'")
        val cmd = StockHandoffFallback.openMotorPortForStockCommand(port)
        val result = BoundedShell.run(arrayOf("env", "PATH=${bin.absolutePath}:${System.getenv("PATH")}", "sh", "-c", cmd), 10_000)
        val calls = if (log.exists()) log.readLines() else emptyList()
        return StockHandoffFallback.parsePortHandoff(result.exitCode, result.stdout, result.timedOut) to calls
    }

    @Test
    fun `the port is opened only while the stock service reads enabled, and put back root-only if it stops`(@TempDir dir: File) {
        requireHostCapability(hasPosixSh(), "needs a POSIX /bin/sh")
        // A character device every host has; chmod and chown are stand-ins, so nothing touches it.
        val port = "/dev/null"

        val (open, openCalls) = runPortCommand(File(dir, "open"), port, "enabled", "enabled")
        assertEquals(StockHandoffFallback.PortHandoff.OPEN, open)
        assertEquals(listOf("pm enabled", "chmod 0666 $port", "pm enabled"), openCalls)

        // Ran late: the daemon took the motor back (stock service disabled) before this got to run.
        val (late, lateCalls) = runPortCommand(File(dir, "late"), port, "disabled")
        assertEquals(StockHandoffFallback.PortHandoff.STOCK_NOT_ENABLED, late)
        assertEquals(listOf("pm disabled"), lateCalls, "touched the port while stock didn't have the motor")

        // The daemon disabled the stock service between the first read and the chmod: root-only goes back.
        val (raced, racedCalls) = runPortCommand(File(dir, "raced"), port, "enabled", "disabled")
        assertEquals(StockHandoffFallback.PortHandoff.STOCK_NOT_ENABLED, raced)
        assertEquals(listOf("pm enabled", "chmod 0666 $port", "pm disabled", "chown 0:0 $port", "chmod 0600 $port"), racedCalls)

        val (missing, missingCalls) = runPortCommand(File(dir, "missing"), File(dir, "no-such-port").absolutePath, "enabled", "enabled")
        assertEquals(StockHandoffFallback.PortHandoff.MISSING, missing)
        assertFalse(missingCalls.any { it.startsWith("chmod") })
    }

    @Test
    fun `the port command refuses unsafe paths`() {
        for (bad in listOf("/dev/ttyACM0; reboot", "/dev/../x", "relative")) {
            assertThrows(IllegalArgumentException::class.java, { StockHandoffFallback.openMotorPortForStockCommand(bad) }, bad)
        }
    }

    @Test
    fun `the Return-to-Swonal overlay starts before Stock Tonal opens`() {
        val launch = StockHandoffFallback.LAUNCH_STOCK_TONAL
        val overlay = launch.indexOf("am startservice com.swonal.kiosk/.service.StockOverlayService")
        val monkey = launch.indexOf("monkey -p")
        assertTrue(overlay in 0 until monkey, launch)
    }

    @Test
    fun `a stock-mode API answer counts only when it says the switch happened`() {
        fun accepted(json: String) = StockHandoffFallback.stockApiAccepted(Json.parseToJsonElement(json).jsonObject)
        assertTrue(accepted("""{"ok":true,"mode":"STOCK"}"""))
        assertTrue(accepted("""{"status":"success","mode":"STOCK","detail":""}"""))
        // the embedded route's answer when its daemon switch failed
        assertFalse(accepted("""{"ok":false,"mode":"STOCK"}"""))
        assertFalse(accepted("""{"status":"error","message":"x"}"""))
        assertFalse(accepted("""{"status":"offline"}"""))
        assertFalse(accepted("""{"ok":"true"}"""))
        assertFalse(accepted("""{"mode":"STOCK"}"""))
        assertFalse(accepted("{}"))
    }

    @Test
    fun `the repository keeps a negative stock-mode API answer`() {
        val repo = File("src/main/java/com/swonal/kiosk/net/SwonalRepository.kt").readText()
        val fn = repo.substring(repo.indexOf("suspend fun switchToStockMode()"))
            .let { it.substring(0, it.indexOf("fun switchToCustomMode()")) }
        assertTrue(fn.contains("StockHandoffFallback.stockApiAccepted(api.switchToStockMode())"))
        assertFalse(fn.contains("api.switchToStockMode(); true"))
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
                StockHandoffFallback.OPEN_MOTOR_PORT_FOR_STOCK -> portOpen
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
        // A Windows checkout with core.autocrlf has CRLF line ends; the match below spans a line break
        val main = File("src/main/java/com/swonal/kiosk/ui/MainActivity.kt").readText().replace("\r\n", "\n")
        val handoff = main.substring(main.indexOf("private fun launchStockTonalUi()"))
            .let { it.substring(0, it.indexOf("repo.switchToStockMode()")) }
        assertTrue(handoff.contains("StockHandoffFallback.weightCheckAllowsHandoff("))
        assertTrue(handoff.contains("Result.NO_RESPONSE) {\n                    repo.probeDaemonInstall()"))
        assertFalse(handoff.contains("!= com.swonal.kiosk.util.WeightOffConfirmation.Result.CONFIRMED_OFF"))
    }
}
