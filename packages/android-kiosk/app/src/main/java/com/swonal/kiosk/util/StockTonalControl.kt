package com.swonal.kiosk.util

import android.content.Context
import android.content.pm.PackageManager
import com.swonal.kiosk.receiver.BootPlanner
import com.swonal.kiosk.receiver.DaemonPresence
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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

    /**
     * Set while the kiosk is changing who owns the motor (the Disable Stock Tonal toggle, or a
     * hand-off to stock Tonal from the kiosk UI or its local API). Take it with
     * [tryClaimOwnershipChange], which admits it through [MotorAdmission], the guard a Restart /
     * Shut Down attempt is admitted through too, so the two can't overlap either way round.
     * [DevicePower.swonalOwnsMotorNow] reports "not Swonal's" while it is set.
     */
    val ownershipChangeInProgress = AtomicBoolean(false)

    /**
     * Whether who owns the motor may have changed without the kiosk knowing how (see
     * [OwnershipUncertainty]). The app replaces this with the persisted store at startup.
     */
    @Volatile
    var ownershipUncertainty = OwnershipUncertainty(OwnershipUncertainty.InMemoryStore()).apply { load() }

    /**
     * Runs [change], which may change who owns the motor, after marking ownership uncertain for the
     * rest of this boot (on disk, off the main thread). Throws
     * [OwnershipUncertainty.MarkerNotSavedException], without running [change], if the mark
     * couldn't be saved.
     */
    suspend fun <T> trackOwnershipChange(
        uncertainty: OwnershipUncertainty = ownershipUncertainty,
        change: suspend () -> T
    ): T {
        withContext(Dispatchers.IO) { uncertainty.mark() }
        return change()
    }

    /** Refusal shown when a Restart / Shut Down attempt is running. */
    const val POWER_ATTEMPT_RUNNING_MESSAGE =
        "Wait for the Restart / Shut Down to finish before changing Stock Tonal state"

    /** Refusal shown for a Restart without the daemon's answer while [ownershipUncertainty] is set. */
    const val OWNERSHIP_UNCERTAIN_MESSAGE =
        "Stock Tonal state was changed since Tonal started, so Swonal can't be sure who controls the motor " +
            "and won't restart while its motor software isn't answering. Use the power switch on the back of the Tonal."

    /** Refusal shown when another ownership change is running. */
    const val ALREADY_CHANGING_MESSAGE = "Stock Tonal state is already changing"

    /**
     * Claims [ownershipChangeInProgress] for a change of motor owner. Returns null once claimed
     * (release it with [releaseOwnershipChange]), or the refusal message to show.
     */
    fun tryClaimOwnershipChange(): String? = MotorAdmission.tryAdmitOwnershipChange()?.message

    fun releaseOwnershipChange() {
        ownershipChangeInProgress.set(false)
    }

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
     * [DaemonPresence.NOT_FOUND]. With no daemon installed there is no supervisor for an enabled
     * motor service to disarm, so the toggle gives Stock Tonal its motor back directly, as it
     * always did. With the daemon installed, or the probe unanswered, that is left to the Stock
     * handoff. When the daemon doesn't answer, [com.swonal.kiosk.net.StockHandoffFallback] uses
     * the same probe rule, and also goes ahead when the motor service already reads enabled.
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
     * What [applyDisabled] ran: [command] is the result of the `pm disable` / `pm enable` command
     * (`exitCode == 0` when it ran cleanly, null when it didn't answer within
     * [BootPlanner.ROOT_COMMAND_TIMEOUT_MS]); [daemon] is what the probe before a re-enable found
     * (null when disabling).
     */
    data class ApplyResult(val command: RootShell.CommandResult?, val daemon: DaemonPresence?)

    /**
     * Runs [DISABLE_NOW_CMD], or the read-only [BootPlanner.daemonProbeCommand] and then
     * [enableCommand], as root, each giving up after [BootPlanner.ROOT_COMMAND_TIMEOUT_MS] (so a
     * re-enable whose su never answers waits up to twice that). Marks ownership uncertain for the
     * rest of this boot first ([trackOwnershipChange]). The enable still runs after an unanswered
     * probe: it re-enables the stock apps, and leaves the motor service off.
     */
    suspend fun applyDisabled(
        disabled: Boolean,
        uncertainty: OwnershipUncertainty = ownershipUncertainty,
        runRoot: suspend (String) -> RootShell.CommandResult? = {
            RootShell.runWithTimeout(it, BootPlanner.ROOT_COMMAND_TIMEOUT_MS)
        }
    ): ApplyResult = trackOwnershipChange(uncertainty) {
        if (disabled) {
            ApplyResult(runRoot(DISABLE_NOW_CMD), daemon = null)
        } else {
            val daemon = daemonPresenceAfterProbe(runRoot(BootPlanner.daemonProbeCommand()))
            ApplyResult(runRoot(enableCommand(daemon)), daemon)
        }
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
                "in Quick Preferences, which hands it the motor through the Swonal daemon. If the daemon isn't " +
                "running, turn the Tonal off and on first so it starts again"
        DaemonPresence.UNKNOWN ->
            "Stock Tonal apps re-enabled, but root couldn't check for the Swonal daemon, so the stock motor " +
                "service stays off. Without the daemon, run 'pm enable ${BootPlanner.MCB_SERVICE_PACKAGE}' as root"
    }
}
