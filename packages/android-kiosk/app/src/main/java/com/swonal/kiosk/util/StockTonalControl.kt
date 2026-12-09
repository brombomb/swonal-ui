package com.swonal.kiosk.util

import android.content.Context
import android.content.pm.PackageManager
import com.swonal.kiosk.receiver.BootPlanner
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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

    /** What a tracked ownership change returned, and whether its result is known. */
    class Tracked<T>(val value: T, val known: Boolean)

    /**
     * Runs [change] under [ownershipUncertainty]: recorded before it starts (off the main thread),
     * cleared only if it reports a known result. A throw or a cancellation leaves it set until reboot.
     * Throws [OwnershipUncertainty.MarkerNotSavedException], without running [change], if the record
     * couldn't be saved first.
     */
    suspend fun <T> trackOwnershipChange(
        uncertainty: OwnershipUncertainty = ownershipUncertainty,
        change: suspend () -> Tracked<T>
    ): T {
        val started = withContext(Dispatchers.IO) { uncertainty.begin() }
        var known = false
        try {
            val result = change()
            known = result.known
            return result.value
        } finally {
            // Clearing writes to disk; staying set doesn't (it was persisted when it began).
            if (known) withContext(NonCancellable + Dispatchers.IO) { started.finish(true) } else started.finish(false)
        }
    }

    /** Refusal shown when a Restart / Shut Down attempt is running. */
    const val POWER_ATTEMPT_RUNNING_MESSAGE =
        "Wait for the Restart / Shut Down to finish before changing Stock Tonal state"

    /** Refusal shown for Restart / Shut Down while [ownershipUncertainty] is set. */
    const val OWNERSHIP_UNCERTAIN_MESSAGE =
        "A Stock Tonal change didn't finish in time, so Swonal can't be sure who controls the motor " +
            "until Tonal restarts. To restart or shut down, use the power switch on the back of the Tonal."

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
     * Whether a hand-off request that threw [e] has a known result: a 4xx reply (the Home Server or
     * the daemon refused it), or a request that certainly never reached its target (refused
     * connection, unknown host, or one that couldn't be built). Anything else may still take
     * effect: a read timeout after it was sent, or a 5xx such as the Home Server's 502/503/504,
     * which doesn't prove whether the daemon received it or finished.
     */
    fun handOffResultKnown(e: Throwable): Boolean =
        (e is com.swonal.kiosk.net.ApiHttpException && e.statusCode in 400..499) ||
            e is java.net.ConnectException || e is java.net.UnknownHostException ||
            e is IllegalArgumentException

    /**
     * Runs `pm disable` / `pm enable` as root, giving up after [BootPlanner.ROOT_COMMAND_TIMEOUT_MS]
     * (null then). Tracked by [trackOwnershipChange]: unless an exit status was seen (or su never
     * started), the command may still land, so ownership stays uncertain until reboot.
     */
    suspend fun applyDisabled(
        disabled: Boolean,
        uncertainty: OwnershipUncertainty = ownershipUncertainty,
        runRoot: suspend (String) -> RootShell.CommandResult? = {
            RootShell.runWithTimeout(it, BootPlanner.ROOT_COMMAND_TIMEOUT_MS)
        }
    ): RootShell.CommandResult? = trackOwnershipChange(uncertainty) {
        val result = runRoot(commandFor(disabled))
        Tracked(result, known = result != null && result.exitCode != RootShell.OUTCOME_UNKNOWN)
    }
}
