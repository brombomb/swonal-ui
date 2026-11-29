package com.swonal.kiosk.util

import android.content.Context
import android.os.SystemClock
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
     * update can release the motor lock, while one is pending. Cleared only if the attempt is
     * aborted before the command, or the command fails quickly ([QUICK_FAILURE_MS]). Once the
     * command is really running, a timed-out su client doesn't stop it (Magisk runs it in a shell
     * of its own), so the lock is kept until the device reboots ([markLockedUntilReboot]).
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

    /**
     * A working command never exits (the device goes down first), and one that fails quietly can
     * block forever (`svc power reboot` waits on the framework; `reboot` loops on pause()). Covers a
     * slow Android 6 framework shutdown (~50 s) plus Restart's 10 s fallback, with room to spare.
     */
    const val COMMAND_TIMEOUT_MS = 90_000L

    /**
     * A non-zero exit this fast means su refused or the command was rejected outright, so nothing is
     * still pending. Restart can't fail any later and still be quick: it sleeps 10 s before its fallback.
     */
    const val QUICK_FAILURE_MS = 5_000L

    private const val PREFS = "swonal_power_action"
    private const val KEY_LOCKED_BOOT = "locked_until_reboot_boot_ms"

    /** Wall-clock time of this boot; the same for the whole boot, different after a reboot. */
    private fun bootTimeMs(): Long = System.currentTimeMillis() - SystemClock.elapsedRealtime()

    /** Remembers (across kiosk process restarts) that the motor lock must stay held until the next reboot. */
    fun markLockedUntilReboot(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_LOCKED_BOOT, bootTimeMs()).apply()
    }

    /**
     * Call at startup, before anything may release the maintenance lock. If an earlier kiosk process
     * left the lock held for this boot, mark an action as in progress again so nothing releases it.
     * Returns true in that case.
     */
    fun restoreLockedUntilReboot(context: Context): Boolean {
        val stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_LOCKED_BOOT, 0L)
        // Same boot if the boot time matches (allowing for clock adjustments); otherwise it's stale.
        val sameBoot = stored > 0L && kotlin.math.abs(bootTimeMs() - stored) < 120_000L
        if (sameBoot) actionInProgress.set(true)
        return sameBoot
    }

    /** Runs the root command; null if the device is still up after [COMMAND_TIMEOUT_MS]. */
    suspend fun perform(action: Action): RootShell.CommandResult? =
        RootShell.runWithTimeout(action.command, COMMAND_TIMEOUT_MS)
}
