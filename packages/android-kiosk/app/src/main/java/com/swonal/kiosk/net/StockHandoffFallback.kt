package com.swonal.kiosk.net

import com.swonal.kiosk.receiver.BootPlanner
import com.swonal.kiosk.receiver.DaemonPresence
import com.swonal.kiosk.receiver.MotorStateCheck
import com.swonal.kiosk.receiver.StockServiceState
import com.swonal.kiosk.util.BoundedShell
import com.swonal.kiosk.util.WeightOffConfirmation
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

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

    private const val PORT_PREFIX = "swonal-stock-port:"

    /** What [OPEN_MOTOR_PORT_FOR_STOCK] reports. Only [OPEN] lets Stock Tonal reach the motor. */
    enum class PortHandoff {
        /** The port is a character device that everyone may read and write (0666). */
        OPEN,

        /** The stock motor service didn't read enabled, before or after the chmod: port left or put back root-only. */
        STOCK_NOT_ENABLED,

        /** No motor port device. */
        MISSING,

        /** The chmod ran but the port doesn't read 0666. */
        NOT_OPEN,

        /** Root failed, timed out or answered something else. */
        UNKNOWN
    }

    /**
     * Lets the stock motor service open the motor port again, as the daemon's own Stock handoff does
     * (`mode_switcher.py`). A take-over at boot leaves `/dev/ttyACM0` root-only (0600); without this,
     * Stock Tonal stays on "Getting things ready" until a reboot (seen on a V1, 12-12).
     *
     * One root shell, so a call that ran late (`su` past [ROOT_TIMEOUT_MS]) can't open the port under a
     * daemon that has taken the motor back since: the port is opened only while the stock motor service
     * reads enabled, and read again after the chmod. Everything that takes the motor from stock (the
     * daemon's return to custom mode, start-daemon.sh, the boot hook's take-over) disables that service
     * *before* it makes the port root-only. So if the second read still says enabled, that chmod 0600 is
     * still to come; if it says disabled, this command puts root-only back itself. It then prints the
     * port's `ls -l` line, so the caller knows whether Stock can use it ([parsePortHandoff]).
     *
     * [port] is only set by tests.
     */
    fun openMotorPortForStockCommand(port: String = BootPlanner.MOTOR_PORT): String {
        require(port.matches(Regex("^/[A-Za-z0-9_./-]+$")) && !port.contains("..")) { "Unsafe port: $port" }
        val stockEnabled = "pm list packages -e | grep -qx 'package:${BootPlanner.MCB_SERVICE_PACKAGE}'"
        val daemonRunning =
            "for p in /proc/[0-9]*; do " +
                "pid=\${p#/proc/}; [ \"\$pid\" = \"\$\$\" ] && continue; [ \"\$pid\" = \"\$PPID\" ] && continue; " +
                "c=\$(tr '\\0' ' ' < \"\$p/cmdline\" 2>/dev/null) || continue; " +
                "case \"\$c\" in *' -c '*|*'-c '*) continue ;; *'python3 -m src.main'*) echo '${PORT_PREFIX}daemon-running'; exit 0 ;; esac; " +
                "done"
        return "if [ \"\$(id -u)\" != \"0\" ]; then echo '${PORT_PREFIX}not-root'; exit 2; fi; " +
            "$daemonRunning; " +
            "if ! $stockEnabled; then echo '${PORT_PREFIX}stock-not-enabled'; exit 0; fi; " +
            "if [ ! -c $port ]; then echo '${PORT_PREFIX}missing'; exit 0; fi; " +
            "chmod 0666 $port; " +
            "if ! $stockEnabled; then chown 0:0 $port; chmod 0600 $port; " +
            "echo '${PORT_PREFIX}stock-not-enabled'; exit 0; fi; " +
            "echo \"${PORT_PREFIX}port=\$(ls -l $port)\""
    }

    val OPEN_MOTOR_PORT_FOR_STOCK = openMotorPortForStockCommand()

    /** Reads [OPEN_MOTOR_PORT_FOR_STOCK]'s answer. Anything unexpected is [PortHandoff.UNKNOWN], never [PortHandoff.OPEN]. */
    fun parsePortHandoff(exitCode: Int, stdout: String, timedOut: Boolean): PortHandoff {
        if (timedOut || exitCode != 0) return PortHandoff.UNKNOWN
        val line = stdout.lineSequence().map { it.trim() }.firstOrNull { it.startsWith(PORT_PREFIX) }
            ?.removePrefix(PORT_PREFIX) ?: return PortHandoff.UNKNOWN
        return when {
            line == "stock-not-enabled" -> PortHandoff.STOCK_NOT_ENABLED
            line == "missing" -> PortHandoff.MISSING
            // `ls -l` in Android 6 toolbox or toybox form: the mode is the first field either way.
            line.startsWith("port=") ->
                if (line.removePrefix("port=").trim().startsWith("crw-rw-rw-")) PortHandoff.OPEN else PortHandoff.NOT_OPEN
            else -> PortHandoff.UNKNOWN
        }
    }

    /**
     * Opens Stock Tonal the way the daemon's handoff does: allow the kiosk's Return-to-Swonal overlay and
     * start it (from this root shell, before Stock opens, so the way back doesn't depend on the Activity
     * that asked surviving until this returns), then launch the stock app. Only run once
     * [returnedToStock] says the stock service has the motor and [OPEN_MOTOR_PORT_FOR_STOCK] opened the port.
     */
    const val LAUNCH_STOCK_TONAL =
        "appops set com.swonal.kiosk SYSTEM_ALERT_WINDOW allow 2>/dev/null || true; " +
            "am startservice com.swonal.kiosk/.service.StockOverlayService && " +
            "monkey -p ${BootPlanner.STOCK_APP_PACKAGE} -c android.intent.category.LAUNCHER 1"

    /**
     * Whether a stock-mode API answer ([SwonalApiClient.switchToStockMode]) says the switch happened. The
     * kiosk's embedded route answers HTTP 200 with `"ok": false` when its daemon switch failed, so a JSON
     * answer alone means nothing: only `"ok": true` (embedded route) or `"status": "success"` (the daemon,
     * through a server) counts.
     */
    fun stockApiAccepted(answer: JsonObject): Boolean {
        val ok = (answer["ok"] as? JsonPrimitive)
            ?.takeIf { !it.isString }?.content
        val status = (answer["status"] as? JsonPrimitive)
            ?.takeIf { it.isString }?.content
        return ok == "true" || status == "success"
    }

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
     * Re-enables the stock motor service and apps, reads the state back, opens the motor port for it, and
     * launches Stock Tonal only when the stock service reads enabled and the port reads open. True when
     * both do. Does nothing unless [mayReturnMotorToStock].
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
        val portResult = su(OPEN_MOTOR_PORT_FOR_STOCK)
        val port = parsePortHandoff(portResult.exitCode, portResult.stdout, portResult.timedOut)
        if (port != PortHandoff.OPEN) {
            // The stock service is enabled but can't reach the motor: Stock Tonal would sit on "Getting things
            // ready", so this is not a handoff. Nothing of ours holds the motor either way.
            log(
                "Motor port not opened for Stock ($port, exit=${portResult.exitCode}, timedOut=${portResult.timedOut}, " +
                    "stdout='${portResult.stdout.trim()}'): not launching Stock Tonal"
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
