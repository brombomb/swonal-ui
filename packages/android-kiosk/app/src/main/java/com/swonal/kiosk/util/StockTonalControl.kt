package com.swonal.kiosk.util

import android.content.Context
import android.content.pm.PackageManager
import com.swonal.kiosk.receiver.BootPlanner
import com.swonal.kiosk.receiver.DaemonPresence

/**
 * Instant root-backed control to disable or re-enable Stock Tonal on a rooted Tonal V1
 * (`pm disable` persists across reboots).
 *
 * Disabling covers the stock UI packages and the stock motor service. Re-enabling covers the
 * stock UI packages, and the motor service ([BootPlanner.MCB_SERVICE_PACKAGE]) only when a root
 * probe positively finds no Swonal daemon install. With the daemon installed (or the probe
 * unanswered) the motor service is left to the step that actually hands Stock Tonal the motor
 * (the daemon's switch to Stock mode, or the boot hook when "Take over motor on boot" is off):
 * enabling it while the daemon owns the motor makes `supervise-daemon.sh` treat the motor as
 * Stock Tonal's and stop restarting the daemon after it exits.
 */
object StockTonalControl {
    const val STOCK_LAUNCHER_PACKAGE = "com.tonal.tonallauncher"

    private val STOCK_UI_PACKAGES = listOf(
        BootPlanner.STOCK_APP_PACKAGE,
        BootPlanner.LEGACY_STOCK_APP_PACKAGE,
        STOCK_LAUNCHER_PACKAGE
    )

    val DISABLE_NOW_CMD: String = buildString {
        append("${BootPlanner.EXIT_TONAL_KIOSK} 2>/dev/null || true; ")
        append("rc=0; ")
        for (pkg in STOCK_UI_PACKAGES + BootPlanner.MCB_SERVICE_PACKAGE) {
            append("if pm path $pkg >/dev/null 2>&1; then pm disable $pkg || rc=1; am force-stop $pkg 2>/dev/null || true; fi; ")
        }
        append("exit \$rc")
    }

    /**
     * True when re-enabling also enables the stock motor service: only when [daemon] is
     * [DaemonPresence.NOT_FOUND]. Without a daemon the Stock Tonal UI switch (which goes through
     * the daemon) can't hand Stock Tonal its motor back, and with "Take over motor on boot" on
     * neither does the boot hook.
     */
    fun enablesMotorService(daemon: DaemonPresence): Boolean = daemon == DaemonPresence.NOT_FOUND

    /** Re-enables the stock UI packages, plus the stock motor service when [enablesMotorService]. */
    fun enableCommand(daemon: DaemonPresence): String = buildString {
        val packages = if (enablesMotorService(daemon)) {
            STOCK_UI_PACKAGES + BootPlanner.MCB_SERVICE_PACKAGE
        } else {
            STOCK_UI_PACKAGES
        }
        append("rc=0; ")
        for (pkg in packages) {
            append("if pm path $pkg >/dev/null 2>&1; then pm enable $pkg || rc=1; fi; ")
        }
        append("exit \$rc")
    }

    /**
     * Checks Android's package state for the stock Tonal UI app, falling back to [fallbackPref]
     * if the package is not installed on this device (e.g., emulator/dev tablet).
     */
    fun isStockTonalDisabled(context: Context, fallbackPref: Boolean): Boolean {
        return try {
            val state = context.packageManager.getApplicationEnabledSetting(BootPlanner.STOCK_APP_PACKAGE)
            state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
                state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER ||
                state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED
        } catch (_: IllegalArgumentException) {
            // Package not installed on this device
            fallbackPref
        } catch (_: Throwable) {
            fallbackPref
        }
    }

    /**
     * What [applyDisabled] ran: [command] is the result of the root command (`exitCode == 0` when it
     * ran cleanly); [daemon] is what the probe before a re-enable found (null when disabling).
     */
    data class ApplyResult(val command: RootShell.CommandResult, val daemon: DaemonPresence?)

    /**
     * Runs [DISABLE_NOW_CMD], or the read-only [BootPlanner.daemonProbeCommand] (bounded by
     * [BootPlanner.ROOT_COMMAND_TIMEOUT_MS]) and then [enableCommand], as root on
     * [kotlinx.coroutines.Dispatchers.IO].
     */
    suspend fun applyDisabled(disabled: Boolean): ApplyResult {
        if (disabled) return ApplyResult(RootShell.run(DISABLE_NOW_CMD), daemon = null)
        val daemon = daemonPresenceAfterProbe(
            RootShell.runWithTimeout(BootPlanner.daemonProbeCommand(), BootPlanner.ROOT_COMMAND_TIMEOUT_MS)
        )
        return ApplyResult(RootShell.run(enableCommand(daemon)), daemon)
    }

    /** Reads the result of [BootPlanner.daemonProbeCommand]; null means the probe timed out. */
    fun daemonPresenceAfterProbe(probe: RootShell.CommandResult?): DaemonPresence =
        BootPlanner.parseDaemonProbe(
            probe?.exitCode ?: RootShell.OUTCOME_UNKNOWN,
            probe?.stdout.orEmpty(),
            timedOut = probe == null
        )

    /** Message after a successful re-enable that probed [daemon]. */
    fun enabledMessage(daemon: DaemonPresence): String = when (daemon) {
        DaemonPresence.NOT_FOUND -> "Stock Tonal re-enabled"
        DaemonPresence.INSTALLED ->
            "Stock Tonal apps re-enabled. The stock motor service stays off until you choose Stock Tonal UI " +
                "in Quick Preferences, which hands it the motor through the running Swonal daemon"
        DaemonPresence.UNKNOWN ->
            "Stock Tonal apps re-enabled, but root couldn't check for the Swonal daemon, so the stock motor " +
                "service stays off. Without the daemon, run 'pm enable ${BootPlanner.MCB_SERVICE_PACKAGE}' as root"
    }
}
