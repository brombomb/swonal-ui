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
     * of its own), so the lock is kept until the device reboots ([lockedUntilReboot]).
     */
    val actionInProgress = AtomicBoolean(false)

    /** Guards a retry from the locked-until-reboot state against double taps. */
    val retryInFlight = AtomicBoolean(false)

    /**
     * Set for the whole of a first (non-retry) attempt. A retry is refused while it is set, so a
     * quick failure of the first attempt can't release the lock underneath a retry.
     */
    val primaryInFlight = AtomicBoolean(false)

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
    private const val KEY_BOOT_ID = "locked_until_reboot_boot_id"
    private const val KEY_ELAPSED = "locked_until_reboot_elapsed_ms"

    /**
     * Set while the motor stays locked until the next reboot: a power command was issued and may
     * still take the device down. [actionInProgress] is set too. Restart / Shut Down may be retried
     * from this state (the lock stays held), but nothing releases the lock.
     */
    val lockedUntilReboot = AtomicBoolean(false)

    /** Kernel boot ID: unique per boot and readable by apps. Null if it can't be read. */
    private fun bootId(): String? =
        runCatching { java.io.File("/proc/sys/kernel/random/boot_id").readText().trim() }
            .getOrNull()?.takeIf { it.isNotEmpty() }

    /**
     * Remembers, across kiosk process restarts, that the motor lock must stay held until the next
     * reboot. Written synchronously, before the command runs, so a crash mid-command can't lose it.
     */
    fun markLockedUntilReboot(context: Context) {
        lockedUntilReboot.set(true)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_BOOT_ID, bootId() ?: "")
            .putLong(KEY_ELAPSED, SystemClock.elapsedRealtime())
            .commit()
    }

    /** Forgets the marker: the command failed quickly, so nothing is pending. */
    fun clearLockedUntilReboot(context: Context) {
        lockedUntilReboot.set(false)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    /**
     * Call at startup, before anything may release the maintenance lock. If an earlier kiosk process
     * left the lock held for this boot, mark it locked again so nothing releases it, and return true.
     * A marker from an earlier boot is deleted.
     */
    fun restoreLockedUntilReboot(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_ELAPSED)) return false
        val storedBootId = prefs.getString(KEY_BOOT_ID, "").orEmpty()
        val storedElapsed = prefs.getLong(KEY_ELAPSED, Long.MAX_VALUE)
        val currentBootId = bootId()
        val sameBoot = if (storedBootId.isNotEmpty() && currentBootId != null) {
            storedBootId == currentBootId
        } else {
            // No boot ID: uptime only grows within a boot, so a smaller uptime means a reboot.
            // (Unsure means same boot: staying locked is the safe side.)
            SystemClock.elapsedRealtime() >= storedElapsed
        }
        if (!sameBoot) {
            prefs.edit().clear().commit()
            return false
        }
        lockedUntilReboot.set(true)
        actionInProgress.set(true)
        return true
    }

    const val LOCKED_UNTIL_REBOOT_MESSAGE =
        "Weight is locked until Tonal restarts. Tap Restart in Settings, or hold the power button."

    /** Runs the root command; null if the device is still up after [COMMAND_TIMEOUT_MS]. */
    suspend fun perform(action: Action): RootShell.CommandResult? =
        RootShell.runWithTimeout(action.command, COMMAND_TIMEOUT_MS)
}
