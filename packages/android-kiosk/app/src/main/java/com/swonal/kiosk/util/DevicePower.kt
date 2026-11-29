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
     * Process-wide, so a recreated activity can't start a second action or release the motor
     * lock at startup while one is pending. Set until the action is aborted or its command fails;
     * a successful command never returns (the device goes down).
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
            command = "sync; svc power reboot || reboot",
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

    suspend fun perform(action: Action): RootShell.CommandResult = RootShell.run(action.command)
}
