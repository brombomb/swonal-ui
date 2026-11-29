package com.swonal.kiosk.util

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Restart / Shut Down for the Tonal V1 (Quick Preferences → Power), run as root via [RootShell].
 *
 * Callers must block engaging and confirm resistance is off first (see
 * `SwonalRepository.holdEngageBlockForPowerAction` and `disableWeightAndConfirmOff`).
 */
object DevicePower {

    /**
     * Process-wide, so a recreated activity can't start a second action, and neither it nor an app
     * update can release the motor lock, while one is pending. Set until the action is aborted,
     * its command fails or times out ([COMMAND_TIMEOUT_MS]), or the device is still up
     * [STILL_UP_TIMEOUT_MS] after the command reported success; a working command never returns
     * (the device goes down).
     */
    val actionInProgress = AtomicBoolean(false)

    /** Runs power actions outside any activity's lifecycle, so recreating the activity can't cancel one. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    enum class Action(
        /** Root shell command. Neither returns on success: the device goes down. */
        val command: String,
        val progressMessage: String,
        val failureVerb: String
    ) {
        /** Framework reboot (`PowerManager.reboot`), falling back to init's reboot. */
        RESTART(
            // Android 6's `svc power reboot` can swallow a framework error and exit 0, so init's
            // reboot runs anyway if the framework hasn't taken the device down within 10 s.
            command = "sync; svc power reboot; sleep 10; reboot",
            progressMessage = "Restarting Tonal…",
            failureVerb = "restart"
        ),

        /**
         * Power off through init (`sys.powerctl`), which syncs and unmounts first. Android 6's
         * `svc power` has no `shutdown` subcommand. Turn it back on with the power button.
         */
        SHUT_DOWN(
            command = "sync; reboot -p",
            progressMessage = "Shutting down Tonal… Press the power button to turn it back on.",
            failureVerb = "shut down"
        )
    }

    /** How long the device may stay up after a command reports success before it counts as failed. */
    const val STILL_UP_TIMEOUT_MS = 60_000L

    /**
     * A working command never exits (the device goes down first), and one that fails quietly can
     * block forever (`svc power reboot` waits on the framework; `reboot` loops on pause()). Covers a
     * slow Android 6 framework shutdown (~50 s) plus Restart's 10 s fallback, with room to spare.
     */
    const val COMMAND_TIMEOUT_MS = 90_000L

    /** Runs the root command; null if the device is still up after [COMMAND_TIMEOUT_MS]. */
    suspend fun perform(action: Action): RootShell.CommandResult? =
        RootShell.runWithTimeout(action.command, COMMAND_TIMEOUT_MS)
}
