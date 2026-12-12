package com.swonal.kiosk.net

import com.swonal.kiosk.receiver.BootPlanner
import com.swonal.kiosk.receiver.DaemonPresence
import com.swonal.kiosk.receiver.MotorStateCheck
import com.swonal.kiosk.receiver.StockServiceState
import com.swonal.kiosk.util.BoundedShell
import com.swonal.kiosk.util.WeightOffConfirmation

/**
 * Switch to Stock Tonal when the Swonal daemon doesn't answer ([SwonalRepository.switchToStockMode]):
 * the kiosk gives the motor back to the stock motor service with root and opens Stock Tonal itself,
 * as the daemon's own handoff (tonal-daemon `mode_switcher.py`) would.
 *
 * Every root call goes through the `su` function the caller passes (bounded at [ROOT_TIMEOUT_MS] on
 * the Tonal), so the steps are unit-tested on the JVM. No android.* imports.
 */
object StockHandoffFallback {
    /** Upper bound for each root call: someone is waiting on the button. */
    const val ROOT_TIMEOUT_MS = 15_000L

    /**
     * Lets the stock motor service open the motor port again, as the daemon's own Stock handoff does
     * (`mode_switcher.py`). A take-over at boot leaves `/dev/ttyACM0` root-only (0600); without this,
     * Stock Tonal stays on "Getting things ready" until a reboot (seen on a V1, 12-12).
     */
    const val OPEN_MOTOR_PORT_FOR_STOCK = "chmod 0666 /dev/ttyACM0 2>/dev/null || true"

    /**
     * Opens Stock Tonal the way the daemon's handoff does: allow the kiosk's Return-to-Swonal overlay,
     * then launch the stock app. Only run once [returnedToStock] says the stock service has the motor.
     */
    const val LAUNCH_STOCK_TONAL =
        "appops set com.swonal.kiosk SYSTEM_ALERT_WINDOW allow 2>/dev/null || true; " +
            "monkey -p ${BootPlanner.STOCK_APP_PACKAGE} -c android.intent.category.LAUNCHER 1"

    /**
     * Whether the stock motor service reads enabled. [BootPlanner.RETURN_MOTOR_TO_STOCK] ends in
     * `|| true`, so its exit code is always 0 and says nothing: only this read-back counts.
     */
    fun returnedToStock(check: MotorStateCheck?): Boolean = check?.stockService == StockServiceState.ENABLED

    /**
     * Whether the kiosk may give the motor back to stock itself. A silent `/health` is not enough: a
     * daemon that crashed is silent while its supervisor restarts it, and re-enabling the stock service
     * under it can put two owners on the motor port (see swonal PR #245). So one of:
     * - the install probe positively found no daemon ([DaemonPresence.NOT_FOUND]; UNKNOWN, i.e. su failed
     *   or timed out, is not enough);
     * - the stock motor service already reads enabled ([before]), so `pm enable` changes nothing about who
     *   owns the motor, and the supervisor doesn't restart a daemon while it is. That is "Take over motor
     *   on boot" off with a daemon installed but not running.
     */
    fun mayReturnMotorToStock(daemon: DaemonPresence, before: MotorStateCheck?): Boolean =
        daemon == DaemonPresence.NOT_FOUND || returnedToStock(before)

    /**
     * Quick Preferences' weight check before Stock Tonal ([com.swonal.kiosk.ui.MainActivity]). Weight that
     * reads engaged always stops it. Otherwise it needs fresh daemon telemetry saying off
     * ([WeightOffConfirmation.Result.CONFIRMED_OFF]). No answer at all
     * ([WeightOffConfirmation.Result.NO_RESPONSE]) passes only when the install probe found no daemon
     * ([daemon] is [DaemonPresence.NOT_FOUND]): then nothing of ours can be holding resistance, and nothing
     * could ever confirm. A daemon that is installed but quiet, or a probe that failed (null or UNKNOWN),
     * keeps the check.
     */
    fun weightCheckAllowsHandoff(
        result: WeightOffConfirmation.Result,
        weightEngaged: Boolean,
        daemon: DaemonPresence?
    ): Boolean = when {
        weightEngaged -> false
        result == WeightOffConfirmation.Result.CONFIRMED_OFF -> true
        result == WeightOffConfirmation.Result.NO_RESPONSE -> daemon == DaemonPresence.NOT_FOUND
        else -> false
    }

    /** The boot hook's read-only install probe ([BootPlanner.daemonProbeCommand]). */
    fun probeDaemonInstall(su: (String) -> BoundedShell.Result): DaemonPresence {
        val result = su(BootPlanner.daemonProbeCommand())
        return BootPlanner.parseDaemonProbe(result.exitCode, result.stdout, result.timedOut)
    }

    /**
     * Re-enables the stock motor service and apps, reads the state back, and launches Stock Tonal
     * only when the stock service reads enabled. True when it does. Does nothing unless
     * [mayReturnMotorToStock].
     */
    fun returnMotorToStock(su: (String) -> BoundedShell.Result, log: (String) -> Unit): Boolean {
        val daemon = probeDaemonInstall(su)
        val before = if (daemon == DaemonPresence.NOT_FOUND) null else readMotorState(su)
        if (!mayReturnMotorToStock(daemon, before)) {
            log(
                "Daemon not answering but install probe says $daemon and the stock motor service reads " +
                    "${before?.stockService}: not re-enabling stock under a daemon that may be restarting"
            )
            return false
        }
        val enable = su(BootPlanner.RETURN_MOTOR_TO_STOCK)
        val after = readMotorState(su)
        if (!returnedToStock(after)) {
            log(
                "Stock motor service not enabled after pm enable (check=$after, enable exit=${enable.exitCode}, " +
                    "timedOut=${enable.timedOut}, stderr='${enable.stderr}'): not launching Stock Tonal"
            )
            return false
        }
        // Only now: the stock service owns the motor, so the port is opened for it, not for anyone else.
        val port = su(OPEN_MOTOR_PORT_FOR_STOCK)
        if (!port.isSuccess) log("Opening the motor port for Stock exited ${port.exitCode} (timedOut=${port.timedOut})")
        val launch = su(LAUNCH_STOCK_TONAL)
        if (!launch.isSuccess) {
            log("Stock Tonal launch exited ${launch.exitCode} (timedOut=${launch.timedOut}): '${launch.stderr}'")
        }
        return true
    }

    private fun readMotorState(su: (String) -> BoundedShell.Result): MotorStateCheck? {
        val result = su(BootPlanner.motorStateCheckCommand())
        return BootPlanner.parseMotorStateCheck(result.exitCode, result.stdout, result.timedOut)
    }
}
