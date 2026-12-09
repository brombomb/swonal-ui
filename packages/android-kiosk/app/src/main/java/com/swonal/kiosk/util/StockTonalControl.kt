package com.swonal.kiosk.util

import android.content.Context
import android.content.pm.PackageManager
import com.swonal.kiosk.receiver.BootPlanner
import com.swonal.kiosk.receiver.StockServiceState
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Instant root-backed control to disable or re-enable the stock Tonal UI and motor service
 * packages on a rooted Tonal V1 (`pm disable` persists across reboots).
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

    private val unsettledLock = Any()

    /**
     * The stock motor service state a kiosk ownership change was heading for when the kiosk lost
     * sight of it (a root command or a daemon hand-off that timed out or was cancelled, so it may
     * still land), or [StockServiceState.UNKNOWN] if more than one target may still land. Null when
     * nothing is unsettled. In memory only.
     */
    private var unsettledTarget: StockServiceState? = null

    /** Records that a change heading for [target] may still land after the kiosk stopped waiting. */
    fun markOwnershipUnsettled(target: StockServiceState) {
        synchronized(unsettledLock) {
            val current = unsettledTarget
            unsettledTarget = if (current == null || current == target) target else StockServiceState.UNKNOWN
        }
    }

    /**
     * For a live check that just read the stock motor service as [observed]: an unsettled change is
     * settled once its target is what the check reads (landing later then changes nothing). Returns
     * true while something is still unsettled, so who owns the motor can't be trusted.
     */
    fun ownershipUnsettledAfter(observed: StockServiceState): Boolean = synchronized(unsettledLock) {
        val target = unsettledTarget ?: return@synchronized false
        if (target != StockServiceState.UNKNOWN && target == observed) {
            unsettledTarget = null
            false
        } else {
            true
        }
    }

    /** Test hook. */
    internal fun resetOwnershipUnsettledForTest() {
        synchronized(unsettledLock) { unsettledTarget = null }
    }

    /** Refusal shown when a Restart / Shut Down attempt is running. */
    const val POWER_ATTEMPT_RUNNING_MESSAGE =
        "Wait for the Restart / Shut Down to finish before changing Stock Tonal state"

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

    private val STOCK_PACKAGES = listOf(
        BootPlanner.STOCK_APP_PACKAGE,
        "com.tonal.app",
        STOCK_LAUNCHER_PACKAGE,
        BootPlanner.MCB_SERVICE_PACKAGE
    )

    val DISABLE_NOW_CMD: String = buildString {
        append("${BootPlanner.EXIT_TONAL_KIOSK} 2>/dev/null || true; ")
        append("rc=0; ")
        for (pkg in STOCK_PACKAGES) {
            append("if pm path $pkg >/dev/null 2>&1; then pm disable $pkg || rc=1; am force-stop $pkg 2>/dev/null || true; fi; ")
        }
        append("exit \$rc")
    }

    val ENABLE_NOW_CMD: String = buildString {
        append("rc=0; ")
        for (pkg in STOCK_PACKAGES) {
            append("if pm path $pkg >/dev/null 2>&1; then pm enable $pkg || rc=1; fi; ")
        }
        append("exit \$rc")
    }

    fun commandFor(disabled: Boolean): String = if (disabled) DISABLE_NOW_CMD else ENABLE_NOW_CMD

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
     * Runs `pm disable` / `pm enable` as root, giving up after [BootPlanner.ROOT_COMMAND_TIMEOUT_MS].
     * Returns null if it timed out. If its outcome couldn't be read (timed out, unreadable, or the
     * caller was cancelled), the command may still land, so the change is recorded as unsettled
     * ([markOwnershipUnsettled]) rather than as done or not done.
     */
    suspend fun applyDisabled(disabled: Boolean): RootShell.CommandResult? {
        var outcomeKnown = false
        try {
            val result = RootShell.runWithTimeout(commandFor(disabled), BootPlanner.ROOT_COMMAND_TIMEOUT_MS)
            outcomeKnown = result != null && result.exitCode != RootShell.OUTCOME_UNKNOWN
            return result
        } finally {
            if (!outcomeKnown) {
                markOwnershipUnsettled(if (disabled) StockServiceState.DISABLED else StockServiceState.ENABLED)
            }
        }
    }
}
