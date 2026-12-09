package com.swonal.kiosk.util

import android.content.Context
import android.content.pm.PackageManager
import com.swonal.kiosk.receiver.BootPlanner
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
     * Runs `pm disable` / `pm enable` as root, giving up after [BootPlanner.ROOT_COMMAND_TIMEOUT_MS]
     * (null then). Marks ownership uncertain for the rest of this boot first ([trackOwnershipChange]).
     */
    suspend fun applyDisabled(
        disabled: Boolean,
        uncertainty: OwnershipUncertainty = ownershipUncertainty,
        runRoot: suspend (String) -> RootShell.CommandResult? = {
            RootShell.runWithTimeout(it, BootPlanner.ROOT_COMMAND_TIMEOUT_MS)
        }
    ): RootShell.CommandResult? = trackOwnershipChange(uncertainty) { runRoot(commandFor(disabled)) }
}
