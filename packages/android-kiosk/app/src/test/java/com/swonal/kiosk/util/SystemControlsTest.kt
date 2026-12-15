package com.swonal.kiosk.util

import com.swonal.kiosk.receiver.BootPlanner
import com.swonal.kiosk.receiver.DaemonPresence
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class SystemControlsTest {

    @Test
    fun `screen brightness clamps safely to 5 through 100 percent`() {
        assertEquals(5, ScreenBrightnessControl.clampPercent(-20))
        assertEquals(5, ScreenBrightnessControl.clampPercent(0))
        assertEquals(5, ScreenBrightnessControl.clampPercent(4))
        assertEquals(50, ScreenBrightnessControl.clampPercent(50))
        assertEquals(100, ScreenBrightnessControl.clampPercent(100))
        assertEquals(100, ScreenBrightnessControl.clampPercent(150))
    }

    @Test
    fun `screen brightness maps percentage to Android system 0-255 and window alpha`() {
        assertEquals(13, ScreenBrightnessControl.percentToSystemValue(5))
        assertEquals(128, ScreenBrightnessControl.percentToSystemValue(50))
        assertEquals(255, ScreenBrightnessControl.percentToSystemValue(100))

        assertEquals(0.05f, ScreenBrightnessControl.percentToWindowAlpha(0), 0.001f)
        assertEquals(0.85f, ScreenBrightnessControl.percentToWindowAlpha(85), 0.001f)
        assertEquals(1.0f, ScreenBrightnessControl.percentToWindowAlpha(120), 0.001f)

        assertEquals(5, ScreenBrightnessControl.systemValueToPercent(0))
        assertEquals(50, ScreenBrightnessControl.systemValueToPercent(128))
        assertEquals(100, ScreenBrightnessControl.systemValueToPercent(255))
    }

    @Test
    fun `system brightness root command disables auto brightness and sets exact value`() {
        val cmd = ScreenBrightnessControl.systemBrightnessCommand(75)
        assertTrue(cmd.contains("settings put system screen_brightness_mode 0"))
        assertTrue(cmd.contains("settings put system screen_brightness 191"))
    }

    @Test
    fun `stock tonal disable command covers app, launcher, and mcb service`() {
        val disableCmd = StockTonalControl.DISABLE_NOW_CMD
        assertTrue(disableCmd.contains(BootPlanner.EXIT_TONAL_KIOSK))
        assertTrue(disableCmd.contains("pm disable ${BootPlanner.STOCK_APP_PACKAGE}"))
        assertTrue(disableCmd.contains("pm disable ${BootPlanner.LEGACY_STOCK_APP_PACKAGE}"))
        assertTrue(disableCmd.contains("pm disable ${StockTonalControl.STOCK_LAUNCHER_PACKAGE}"))
        assertTrue(disableCmd.contains("pm disable ${BootPlanner.MCB_SERVICE_PACKAGE}"))
    }

    private fun enableStep(pkg: String) = "if pm path $pkg >/dev/null 2>&1; then pm enable $pkg || rc=1; fi; "

    private val enableStockUi = enableStep(BootPlanner.STOCK_APP_PACKAGE) +
        enableStep(BootPlanner.LEGACY_STOCK_APP_PACKAGE) +
        enableStep(StockTonalControl.STOCK_LAUNCHER_PACKAGE)

    @Test
    fun `stock tonal enable leaves the mcb service alone unless the daemon is positively absent`() {
        // With the daemon installed (or the probe unanswered), an enabled mcb service would stop
        // supervise-daemon.sh from restarting the daemon: see the StockTonalControl KDoc.
        for (daemon in listOf(DaemonPresence.INSTALLED, DaemonPresence.UNKNOWN)) {
            assertEquals("rc=0; ${enableStockUi}exit \$rc", StockTonalControl.enableCommand(daemon), "$daemon")
        }
        assertEquals(
            "rc=0; $enableStockUi${enableStep(BootPlanner.MCB_SERVICE_PACKAGE)}exit \$rc",
            StockTonalControl.enableCommand(DaemonPresence.NOT_FOUND)
        )
    }

    @Test
    fun `stock tonal enable re-enables the mcb service only after a probe that found no daemon`() {
        fun probe(exitCode: Int, stdout: String) = RootShell.CommandResult(exitCode, stdout, "")
        val absent = StockTonalControl.daemonPresenceAfterProbe(probe(0, "swonal-daemon-probe:absent"))
        assertEquals(DaemonPresence.NOT_FOUND, absent)
        assertTrue(StockTonalControl.enablesMotorService(absent))
        assertTrue(StockTonalControl.enableCommand(absent).contains("pm enable ${BootPlanner.MCB_SERVICE_PACKAGE}"), "absent")

        val found = probe(0, "swonal-daemon-probe:found:/data/adb/service.d/98-swonal-daemon.sh")
        assertEquals(DaemonPresence.INSTALLED, StockTonalControl.daemonPresenceAfterProbe(found))
        // not root, su could not start, su outcome unknown, probe timed out
        for (unanswered in listOf(
            probe(2, "swonal-daemon-probe:not-root"),
            probe(RootShell.EXEC_FAILED, ""),
            probe(RootShell.OUTCOME_UNKNOWN, ""),
            null
        )) {
            assertEquals(DaemonPresence.UNKNOWN, StockTonalControl.daemonPresenceAfterProbe(unanswered), "$unanswered")
        }
        for (daemon in listOf(DaemonPresence.INSTALLED, DaemonPresence.UNKNOWN)) {
            assertFalse(StockTonalControl.enablesMotorService(daemon), "$daemon")
            assertFalse(StockTonalControl.enableCommand(daemon).contains(BootPlanner.MCB_SERVICE_PACKAGE), "$daemon")
        }
    }

    private fun freshUncertainty() = OwnershipUncertainty(OwnershipUncertainty.InMemoryStore()).apply { load() }

    @Test
    fun `stock tonal re-enable probes first and picks the enable command from that probe`() = runTest {
        fun answer(stdout: String) = RootShell.CommandResult(0, stdout, "")
        val cases = listOf(
            answer("swonal-daemon-probe:absent") to DaemonPresence.NOT_FOUND,
            answer("swonal-daemon-probe:found:/data/adb/service.d/98-swonal-daemon.sh") to DaemonPresence.INSTALLED,
            RootShell.CommandResult(2, "swonal-daemon-probe:not-root", "") to DaemonPresence.UNKNOWN,
            null to DaemonPresence.UNKNOWN
        )
        for ((probeAnswer, expected) in cases) {
            val ran = mutableListOf<String>()
            val applied = StockTonalControl.applyDisabled(false, freshUncertainty()) { cmd ->
                ran += cmd
                if (ran.size == 1) probeAnswer else answer("")
            }
            assertEquals(
                listOf(BootPlanner.daemonProbeCommand(), StockTonalControl.enableCommand(expected)),
                ran,
                "probe answer $probeAnswer"
            )
            assertEquals(expected, applied.daemon, "probe answer $probeAnswer")
            assertEquals(0, applied.command?.exitCode, "probe answer $probeAnswer")
        }
    }

    @Test
    fun `stock tonal disable runs only the disable command, without a probe`() = runTest {
        val ran = mutableListOf<String>()
        val applied = StockTonalControl.applyDisabled(true, freshUncertainty()) { ran += it; RootShell.CommandResult(0, "", "") }
        assertEquals(listOf(StockTonalControl.DISABLE_NOW_CMD), ran)
        assertEquals(null, applied.daemon)
    }

    @Test
    fun `a re-enable cancelled after the probe, during pm enable, keeps ownership uncertain`() = runTest {
        val uncertainty = freshUncertainty()
        val ran = mutableListOf<String>()
        val thrown = runCatching {
            StockTonalControl.applyDisabled(false, uncertainty) { cmd ->
                ran += cmd
                if (ran.size == 1) RootShell.CommandResult(0, "swonal-daemon-probe:absent", "")
                else throw CancellationException("Settings closed")
            }
        }.exceptionOrNull()
        assertTrue(thrown is CancellationException, "got $thrown")
        assertEquals(StockTonalControl.enableCommand(DaemonPresence.NOT_FOUND), ran.last())
        assertTrue(uncertainty.isUncertain())
    }

    @Test
    fun `stock tonal enable message says when the motor service stayed off and why`() {
        assertEquals("Stock Tonal re-enabled", StockTonalControl.enabledMessage(DaemonPresence.NOT_FOUND))
        val installed = StockTonalControl.enabledMessage(DaemonPresence.INSTALLED)
        assertTrue(installed.startsWith("Stock Tonal apps re-enabled. The stock motor service stays off"), installed)
        assertTrue("through the Swonal daemon" in installed, installed)
        assertTrue("If the daemon isn't running, turn the Tonal off and on first" in installed, installed)
        val unknown = StockTonalControl.enabledMessage(DaemonPresence.UNKNOWN)
        assertTrue("couldn't check for the Swonal daemon" in unknown, unknown)
        assertTrue("pm enable ${BootPlanner.MCB_SERVICE_PACKAGE}" in unknown, unknown)
    }

    @Test
    fun `BootPlanner does not re-enable stock when stockTonalDisabled is true`() {
        val plan = BootPlanner.plan(
            daemon = com.swonal.kiosk.receiver.DaemonPresence.INSTALLED,
            takeOverMotor = false,
            keepWifiAdb = false,
            stockTonalDisabled = true
        )
        assertEquals(com.swonal.kiosk.receiver.MotorBootOutcome.TAKEN_OVER, plan.motorOutcome)
        assertTrue(BootPlanner.RETURN_MOTOR_TO_STOCK !in plan.afterKioskExit)
    }
}
