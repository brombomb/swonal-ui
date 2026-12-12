package com.swonal.kiosk.util

import android.content.Context
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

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
            progressMessage = "Restarting Tonal… $STAND_CLEAR",
            failureVerb = "restart"
        ),

        /**
         * Power off through init (`sys.powerctl`), which syncs and unmounts first. Android 6's
         * `svc power` has no `shutdown` subcommand. On a V1 this turns off Android only: the cables
         * didn't move, a tap on the screen boots it again, and the motor board stays powered (only the
         * Tonal's power switch turns that off).
         */
        SHUT_DOWN(
            command = "sync; reboot -p",
            progressMessage = "Shutting down the screen… $SHUT_DOWN_NOTE",
            failureVerb = "shut down"
        )
    }

    /**
     * A Restart drops the motor board's USB link and the board re-initializes: on a V1 that pulled
     * the cables in hard for about 10 s right after the Restart began, with the weight on or off.
     * Shut Down didn't move them (it turns off Android only; see [Action.SHUT_DOWN]).
     */
    const val RETRACT_WARNING =
        "Restart retracts the cables for about 10 s. Let go of the handles and stand clear."

    /** Repeated in the Restart progress toast, just before the Tonal goes down. */
    const val STAND_CLEAR = "Stand clear: the cables retract."

    /** Shut Down progress toast: what it really turns off on a V1, and how to get it back. */
    const val SHUT_DOWN_NOTE =
        "Tap it to turn it back on. The motor stays powered: use the power switch to turn the Tonal fully off."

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
     * Returns whether it reached the disk. If it didn't, this process still holds the lock
     * ([lockedUntilReboot] is set), but a later kiosk process won't restore it: a caller must keep
     * any other record that keeps the motor locked.
     */
    fun markLockedUntilReboot(context: Context): Boolean {
        lockedUntilReboot.set(true)
        return recordMarker(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE), bootId(), SystemClock.elapsedRealtime())
    }

    /**
     * Set while the last marker write didn't reach the disk. `commit()` puts the values in the
     * in-memory map even when the disk write fails, so this process could read a marker that a
     * later one won't find.
     */
    private val markerUnconfirmed = AtomicBoolean(false)

    /** [writeMarker], remembering whether it reached the disk ([markerUnconfirmed]). */
    internal fun recordMarker(prefs: android.content.SharedPreferences, bootId: String?, elapsedMs: Long): Boolean {
        val written = runCatching { writeMarker(prefs, bootId, elapsedMs) }.getOrDefault(false)
        markerUnconfirmed.set(!written)
        return written
    }

    /** Writes the marker [restoreLockedUntilReboot] reads; returns `commit()`'s result. */
    internal fun writeMarker(prefs: android.content.SharedPreferences, bootId: String?, elapsedMs: Long): Boolean =
        prefs.edit()
            .putString(KEY_BOOT_ID, bootId ?: "")
            .putLong(KEY_ELAPSED, elapsedMs)
            .commit()

    private var lockKeeper: Job? = null

    /**
     * While locked until reboot, keeps re-asserting the daemon maintenance lock (idempotent): the
     * daemon holds it in memory only, so it is lost if the daemon restarts, or not yet taken if the
     * daemon wasn't reachable when the kiosk restored this state. Retries every second until the
     * daemon acknowledges, then every 5 s, and at once whenever [daemonConnected] (the kiosk's link
     * to the local daemon) changes ([MaintenanceLockKeeper]). Stops by itself once
     * [lockedUntilReboot] is cleared. Main thread only.
     */
    fun keepLockedUntilReboot(daemonUrl: String, daemonConnected: Flow<Boolean>? = null) {
        if (lockKeeper?.isActive == true) return
        lockKeeper = scope.launch {
            MaintenanceLockKeeper.keep(
                active = { lockedUntilReboot.get() },
                lock = { com.swonal.kiosk.net.AppUpdateManager.setDaemonMaintenanceLock(daemonUrl, locked = true) },
                daemonConnected = daemonConnected
            )
        }
    }

    /** Stops [keepLockedUntilReboot] and waits for any lock request it has in flight. Main thread only. */
    suspend fun stopLockKeeper() {
        lockKeeper?.cancelAndJoin()
        lockKeeper = null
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

    /**
     * Whether this boot's locked-until-reboot marker is on disk, read as [restoreLockedUntilReboot]
     * reads it but changing nothing. Not [lockedUntilReboot]: that is set in memory before the marker
     * is written, also when writing it then fails. False while this process's last write of it
     * failed, though the in-memory map may hold it ([markerUnconfirmed]).
     */
    fun markedLockedUntilReboot(context: Context): Boolean =
        markedOnDisk(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE), bootId(), SystemClock.elapsedRealtime())

    /** [markedLockedUntilReboot] on [prefs]: [markedThisBoot], unless the last marker write failed. */
    internal fun markedOnDisk(prefs: android.content.SharedPreferences, currentBootId: String?, nowElapsedMs: Long): Boolean =
        !markerUnconfirmed.get() && markedThisBoot(prefs, currentBootId, nowElapsedMs)

    /** [markedLockedUntilReboot] on [prefs], with this boot's [currentBootId] and uptime [nowElapsedMs]. */
    internal fun markedThisBoot(prefs: android.content.SharedPreferences, currentBootId: String?, nowElapsedMs: Long): Boolean {
        if (!prefs.contains(KEY_ELAPSED)) return false
        val storedBootId = prefs.getString(KEY_BOOT_ID, "").orEmpty()
        return if (storedBootId.isNotEmpty() && currentBootId != null) {
            storedBootId == currentBootId
        } else {
            nowElapsedMs >= prefs.getLong(KEY_ELAPSED, Long.MAX_VALUE)
        }
    }

    const val LOCKED_UNTIL_REBOOT_MESSAGE =
        "Weight is locked until Tonal restarts. Tap Restart in Settings, or hold the power button."

    /** Runs the root command; null if the device is still up after [COMMAND_TIMEOUT_MS]. */
    suspend fun perform(action: Action): RootShell.CommandResult? =
        RootShell.runWithTimeout(action.command, COMMAND_TIMEOUT_MS)
}
