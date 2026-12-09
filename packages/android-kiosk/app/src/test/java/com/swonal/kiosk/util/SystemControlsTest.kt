package com.swonal.kiosk.util

import com.swonal.kiosk.receiver.BootPlanner
import com.swonal.kiosk.receiver.DaemonPresence
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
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

    @Test
    fun `stock tonal enable message says when the motor service stayed off and why`() {
        assertEquals("Stock Tonal re-enabled", StockTonalControl.enabledMessage(DaemonPresence.NOT_FOUND))
        val installed = StockTonalControl.enabledMessage(DaemonPresence.INSTALLED)
        assertTrue(installed.startsWith("Stock Tonal apps re-enabled. The stock motor service stays off"), installed)
        assertTrue("running Swonal daemon" in installed, installed)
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
