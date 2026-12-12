package com.swonal.kiosk.net

import com.swonal.kiosk.receiver.BootPlanner
import com.swonal.kiosk.receiver.MotorStateCheck
import com.swonal.kiosk.receiver.StockServiceState
import com.swonal.kiosk.util.BoundedShell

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
     * Re-enables the stock motor service and apps, reads the state back, and launches Stock Tonal
     * only when the stock service reads enabled. True when it does.
     */
    fun returnMotorToStock(su: (String) -> BoundedShell.Result, log: (String) -> Unit): Boolean {
        // TODO(device check): this doesn't reset /dev/ttyACM0, which an earlier take-over left root 0600
        // (the daemon's handoff runs `chmod 0666` on it). Check on a Tonal whether the stock motor service
        // can open the port after this without a reboot.
        val enable = su(BootPlanner.RETURN_MOTOR_TO_STOCK)
        val after = readMotorState(su)
        if (!returnedToStock(after)) {
            log(
                "Stock motor service not enabled after pm enable (check=$after, enable exit=${enable.exitCode}, " +
                    "timedOut=${enable.timedOut}, stderr='${enable.stderr}'): not launching Stock Tonal"
            )
            return false
        }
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
