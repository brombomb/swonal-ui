package com.swonal.kiosk.util

import android.content.Context
import android.os.SystemClock
import android.widget.Toast
import com.swonal.kiosk.receiver.BootPlanner
import com.swonal.kiosk.receiver.DaemonPresence
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async

/**
 * Restart / Shut Down for the Tonal V1 (Quick Preferences → Power), run as root via [RootShell].
 *
 * Callers must block engaging and confirm resistance is off first (see
 * `SwonalRepository.holdEngageBlockForPowerAction` and `disableWeightAndConfirmOff`). The one
 * exception is a Restart tapped again while the daemon gives no answer at all, for longer than a
 * supervised daemon restart takes, the weight doesn't read on, and a live check shows Swonal owns
 * the motor ([PowerActionLockPolicy]): nothing can confirm then, and the daemon tries to turn
 * resistance off when the reboot starts it again.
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

    /**
     * A Restart whose lock request got no answer waits here for its second tap
     * ([PowerActionLockPolicy]). Process-wide, so the tap still reaches it after the activity is
     * recreated.
     */
    val restartConfirmation = RestartConfirmation { SystemClock.elapsedRealtime() }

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

    private const val RECORD_FILE = "pending_power_record"

    /** [PendingPowerRecord] in an [android.util.AtomicFile] (the [PendingPowerRecord.FileStore] says why). */
    private class AtomicRecordFile(override val base: java.io.File) : PendingPowerRecord.RecordFile {
        private val atomic = android.util.AtomicFile(base)

        /** Null only if there is no record; any other read failure throws (the record holds: see restore). */
        override fun read(): ByteArray? = PendingPowerRecord.readOrAbsent(base) { atomic.readFully() }
        private val writer = object : PendingPowerRecord.AtomicWriter {
            override fun startWrite(): java.io.FileOutputStream = atomic.startWrite()
            override fun finishWrite(out: java.io.FileOutputStream) = atomic.finishWrite(out)
            override fun failWrite(out: java.io.FileOutputStream) = atomic.failWrite(out)
        }
        override fun write(bytes: ByteArray): Boolean = PendingPowerRecord.writeAtomically(writer, bytes)
        override fun delete() = atomic.delete()
    }

    private fun recordStore(context: Context): PendingPowerRecord.Store {
        // Builds before this one kept the record in preferences, without a phase.
        val legacy = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return PendingPowerRecord.FileStore(
            file = AtomicRecordFile(java.io.File(context.filesDir, RECORD_FILE)),
            bootId = { bootId() },
            elapsedMs = { SystemClock.elapsedRealtime() },
            legacyRead = {
                if (!legacy.contains(KEY_ELAPSED)) {
                    null
                } else {
                    PendingPowerRecord.Stored(
                        legacy.getString(KEY_BOOT_ID, "").orEmpty(),
                        legacy.getLong(KEY_ELAPSED, Long.MAX_VALUE),
                        null
                    )
                }
            },
            legacyClear = {
                // After a failed commit() the preferences' in-memory view no longer has the record,
                // though the disk may: so one failure counts for the rest of this process.
                when {
                    legacyClearFailed.get() -> false
                    !legacy.contains(KEY_ELAPSED) -> true
                    else -> legacy.edit().clear().commit().also { if (!it) legacyClearFailed.set(true) }
                }
            }
        )
    }

    /** A legacy record's removal failed in this process (see [recordStore]). */
    private val legacyClearFailed = AtomicBoolean(false)

    /**
     * Set while the motor stays locked until the next reboot: a power command was issued and may
     * still take the device down. [actionInProgress] is set too. Restart / Shut Down may be retried
     * from this state (the lock stays held), but nothing releases the lock.
     */
    val lockedUntilReboot = AtomicBoolean(false)

    private val restoredThisProcess = AtomicBoolean(false)

    /** Kernel boot ID: unique per boot and readable by apps. Null if it can't be read. */
    internal fun bootId(): String? =
        runCatching { java.io.File("/proc/sys/kernel/random/boot_id").readText().trim() }
            .getOrNull()?.takeIf { it.isNotEmpty() }

    /**
     * Remembers, across kiosk process restarts, that the motor lock is held for this attempt
     * ([PendingPowerRecord]): [PendingPowerRecord.Phase.PREPARING] before the kiosk waits for a late
     * reply or veto (a later process discards it), [PendingPowerRecord.Phase.DISPATCH_POSSIBLE]
     * immediately before the command (a later process keeps the motor locked until reboot). Written
     * synchronously, so a crash mid-command can't lose it. Returns whether it reached the disk.
     * [installLocked]: an install keeps the motor locked until reboot in the same record (see
     * [recordWrite]).
     */
    fun markLockedUntilReboot(
        context: Context,
        phase: PendingPowerRecord.Phase,
        installLocked: () -> Boolean = { false }
    ): Boolean {
        lockedUntilReboot.set(true)
        return recordWrite(recordStore(context), phase, installLocked)
    }

    /**
     * An install's lock until reboot (AppUpdateManager: an unsettled install, an unconfirmed daemon
     * handoff): [PendingPowerRecord.Phase.DISPATCH_POSSIBLE], so every later kiosk process in this
     * boot keeps the motor locked. Returns whether it reached the disk.
     */
    fun markLockedUntilReboot(context: Context): Boolean = markLockedUntilReboot(context, INSTALL_LOCK_PHASE)

    /** The phase of an install's reboot lock ([markLockedUntilReboot]): never one a later process discards. */
    internal val INSTALL_LOCK_PHASE = PendingPowerRecord.Phase.DISPATCH_POSSIBLE

    /**
     * [PendingPowerRecord.Store.write].
     * Never [PendingPowerRecord.Phase.PREPARING] (a later process discards that) while
     * [installLocked]: a Restart / Shut Down shares the record with an install's reboot lock. Read
     * under [recordLock], so the check and the write are one step: an install sets its flag before it
     * writes, so either this sees the flag, or the install's own write comes after this one.
     */
    internal fun recordWrite(
        store: PendingPowerRecord.Store,
        phase: PendingPowerRecord.Phase,
        installLocked: () -> Boolean = { false }
    ): Boolean = synchronized(recordLock) {
        runCatching { store.write(if (installLocked()) INSTALL_LOCK_PHASE else phase) }.getOrDefault(false)
    }

    /**
     * One writer of the record file at a time: a Restart / Shut Down and an install's reboot lock
     * share it, from different threads, and [android.util.AtomicFile] isn't safe for concurrent writers.
     */
    private val recordLock = Any()
    private val lockKeeper = LockKeeper(scope, locked = { lockedUntilReboot.get() })

    /**
     * While locked until reboot, keeps re-asserting the daemon maintenance lock (idempotent): a daemon
     * from before its lock file (#254) holds it in memory only, so it is lost if that daemon restarts,
     * and it isn't taken yet if the daemon wasn't reachable when the kiosk restored this state.
     * Retries 1 s after a request that wasn't acknowledged, and 5 s after one that was (not at once on
     * a reconnect). Stops by itself once [lockedUntilReboot] is cleared.
     * Does nothing while a Restart / Shut Down attempt is live ([LockKeeper]): the attempt is the
     * only lock writer then, even if the activity is recreated, and restarts the keeper when it ends.
     * Main thread only.
     */
    fun keepLockedUntilReboot(daemonUrl: String) {
        lockKeeper.start { com.swonal.kiosk.net.AppUpdateManager.requestDaemonMaintenanceLock(daemonUrl, locked = true) }
    }

    /** Stops [keepLockedUntilReboot] and waits for any lock request it has in flight. Main thread only. */
    suspend fun stopLockKeeper() = lockKeeper.stop()

    /**
     * Forgets the marker: nothing was sent, or the command failed quickly, so nothing is pending.
     * Returns whether the record is gone from the disk ([PendingPowerRecord.discard]). If it isn't,
     * [lockedUntilReboot] stays set and the caller must keep holding the motor locked (a later
     * kiosk process in this boot would restore the record).
     */
    fun clearLockedUntilReboot(context: Context, installLocked: () -> Boolean = { false }): Boolean =
        clearRecord(recordStore(context), installLocked)

    /**
     * [clearLockedUntilReboot] on [store]. Refused (false: keep holding) while [installLocked], whose
     * record it is then too, read under [recordLock] with the clear: an install that sets its flag
     * after the first read writes its record after this clear, and [lockedUntilReboot] is set again
     * if the flag shows up by the end, so the install's lock holds in memory and on disk.
     */
    internal fun clearRecord(store: PendingPowerRecord.Store, installLocked: () -> Boolean = { false }): Boolean =
        synchronized(recordLock) {
            if (installLocked()) return@synchronized false
            val cleared = PendingPowerRecord.discard(store)
            if (!cleared) return@synchronized false
            lockedUntilReboot.set(false)
            if (installLocked()) {
                lockedUntilReboot.set(true)
                return@synchronized false
            }
            true
        }

    /** Shown when [clearLockedUntilReboot] couldn't remove the record after a rollback. */
    const val RECORD_NOT_CLEARED_MESSAGE =
        "Couldn't clear the Restart record, so the motor stays locked until Tonal restarts."

    /**
     * Call at startup, before anything may release the maintenance lock (does disk I/O: see
     * [restoreAtStartup]). If an earlier kiosk process left the lock held for this boot with a
     * command possibly dispatched, mark it locked again so nothing releases it, and return true. A
     * marker from an earlier boot, or from an attempt that died while still preparing
     * ([PendingPowerRecord]), is deleted: the startup release then frees the lock that attempt took.
     * A record that can't be read, or any other failure here, holds the lock too (fail closed) and
     * sets [restoreFailed]; nothing is thrown, so the state is decided when this returns.
     */
    fun restoreLockedUntilReboot(context: Context): Boolean =
        try {
            restoreOnce(context)
        } finally {
            // Power actions and Stock Tonal changes are refused until now (see MotorAdmission).
            MotorAdmission.powerStateRestored.set(true)
        }

    /** The startup restore couldn't read the pending-power record, so it holds the lock (fail closed). */
    val restoreFailed = AtomicBoolean(false)

    /**
     * Set when the startup restore held a lock until reboot. The record is shared by Restart / Shut Down
     * and an update's reboot lock, so such a lock's origin is unknown: the kiosk words its refusals for
     * an update's until it has checked the daemon trees (`AppUpdateManager.lockedUntilRebootMessage`).
     */
    val lockRestoredAtStartup = AtomicBoolean(false)

    /** Shown when [restoreFailed]. */
    const val RECORD_UNREADABLE_MESSAGE =
        "Swonal couldn't read its power-action record from storage, so weight stays locked until Swonal " +
            "can read it again. Tap Restart in Settings, or use the power switch on the back of the Tonal."

    private fun restoreOnce(context: Context): Boolean {
        // Once per process: later (a recreated activity) the in-memory state is the truth, owned by
        // the first restore or a running attempt, and re-reading the marker could race that
        // attempt's rollback (reading it just before the rollback clears it).
        if (!restoredThisProcess.compareAndSet(false, true)) return false
        val holds = try {
            PendingPowerRecord.restore(recordStore(context), bootId(), SystemClock.elapsedRealtime()) {
                restoreFailed.set(true)
            }
        } catch (e: Exception) {
            android.util.Log.e("SwonalPower", "Couldn't restore the pending-power record; holding the motor lock", e)
            restoreFailed.set(true)
            true
        }
        if (!holds) return false
        lockRestoredAtStartup.set(true)
        lockedUntilReboot.set(true)
        actionInProgress.set(true)
        return true
    }

    private var startupRestore: kotlinx.coroutines.Deferred<Boolean>? = null

    /**
     * [restoreLockedUntilReboot] on [Dispatchers.IO], started once per process and shared, so a
     * recreated activity awaits the same result (true: the lock is held until reboot). Main thread
     * only. Until it completes, power actions and Stock Tonal changes are refused ([MotorAdmission]).
     */
    fun restoreAtStartup(context: Context): kotlinx.coroutines.Deferred<Boolean> =
        startupRestore ?: scope.async {
            kotlinx.coroutines.withContext(Dispatchers.IO) { restoreLockedUntilReboot(context.applicationContext) }
        }.also { startupRestore = it }

    /** A Restart / Shut Down tap while an earlier attempt is still running. */
    const val ATTEMPT_IN_PROGRESS_MESSAGE =
        "Tonal is still working on the last Restart / Shut Down. Wait for its message before tapping again."

    private var attemptInProgressToast: Toast? = null

    /**
     * Shows [ATTEMPT_IN_PROGRESS_MESSAGE], replacing the previous one, so repeated taps can't queue
     * up toasts. Main thread only.
     */
    fun showAttemptInProgress(context: Context) {
        attemptInProgressToast?.cancel()
        attemptInProgressToast = Toast.makeText(context.applicationContext, ATTEMPT_IN_PROGRESS_MESSAGE, Toast.LENGTH_LONG)
            .also { it.show() }
    }

    /** Hides [showAttemptInProgress]'s toast, e.g. before the Restart warning toast. Main thread only. */
    fun cancelAttemptInProgressToast() {
        attemptInProgressToast?.cancel()
        attemptInProgressToast = null
    }

    /** Bound on each root command of [swonalOwnsMotorNow]. */
    const val OWNERSHIP_CHECK_TIMEOUT_MS = 10_000L

    /**
     * Live, read-only root check that Swonal owns the motor now
     * ([PowerActionLockPolicy.swonalOwnsMotor]) and that [daemonUrl] is the endpoint its daemon
     * binds ([DaemonEndpoint]); false if it can't tell (su refused, timed out, the output was
     * unexpected, an endpoint override, or a running daemon not listening there on IPv4).
     */
    suspend fun swonalOwnsMotorNow(daemonUrl: String): Boolean {
        // A toggle or hand-off changing the owner right now, or the boot motor work (which, with
        // takeover off, may enable stock's motor service after this check): can't tell.
        if (ownerMayBeChanging()) return false
        // Silence only means "the motor daemon isn't running" on the endpoint it binds: not with
        // a Diagnostics override, or a deployed config that binds another port (DaemonEndpoint).
        if (!DaemonEndpoint.isAuthoritative(daemonUrl)) return false
        val probe = RootShell.runWithTimeout(BootPlanner.daemonProbeCommand(), OWNERSHIP_CHECK_TIMEOUT_MS)
            ?: return false
        val daemon = BootPlanner.parseDaemonProbe(probe.exitCode, probe.stdout)
        if (daemon != DaemonPresence.INSTALLED) return false
        val state = RootShell.runWithTimeout(BootPlanner.motorStateCheckCommand(), OWNERSHIP_CHECK_TIMEOUT_MS)
            ?: return false
        val check = BootPlanner.parseMotorStateCheck(state.exitCode, state.stdout) ?: return false
        if (!PowerActionLockPolicy.swonalOwnsMotor(daemon, check)) return false
        val listener = RootShell.runWithTimeout(DaemonEndpoint.listenerCommand(), OWNERSHIP_CHECK_TIMEOUT_MS)
            ?: return false
        if (!DaemonEndpoint.listenerAllowsPort(listener.exitCode, listener.stdout, DaemonEndpoint.authoritativePort)) return false
        return !ownerMayBeChanging()
    }

    private fun ownerMayBeChanging(): Boolean =
        StockTonalControl.ownershipChangeInProgress.get() ||
            StockTonalControl.ownershipUncertainty.isUncertain() ||
            !com.swonal.kiosk.receiver.BootMotorGate.shared.stockHandoffAllowed()

    /** This boot's locked-until-reboot record as read from disk ([rebootMarker]). */
    enum class RebootMarker { MARKED, NOT_MARKED, UNKNOWN }

    /**
     * Whether this boot's locked-until-reboot record is on disk, read as [restoreLockedUntilReboot]
     * reads it, without changing anything: [RebootMarker.UNKNOWN] when the read fails (an I/O error,
     * or any other exception). Not [lockedUntilReboot]: that is set in memory before the record is
     * written, also when writing it then fails.
     *
     * Its one caller is the startup install recovery
     * ([com.swonal.kiosk.net.PendingInstall.decideAtStartup]), where only [RebootMarker.MARKED] lets a
     * committed install's record be cleared with no daemon handoff, on the strength of this record. An
     * unknown marker never clears it: a record not yet handed over gets the handoff, which keeps the
     * motor locked until the new daemon is confirmed (or until reboot), and a handed-over one stays
     * locked until reboot. If the startup restore already holds a lock until reboot, the recovery runs
     * no handoff and keeps the record for a later process
     * ([com.swonal.kiosk.net.PendingInstall.runsHandoffAtStartup]).
     */
    fun rebootMarker(context: Context): RebootMarker =
        markerThisBoot(recordStore(context), bootId(), SystemClock.elapsedRealtime())

    /** [rebootMarker] on [store], with this boot's [currentBootId] and uptime [nowElapsedMs]. */
    internal fun markerThisBoot(
        store: PendingPowerRecord.Store,
        currentBootId: String?,
        nowElapsedMs: Long
    ): RebootMarker {
        // Not a suspend function, so nothing here can throw a CancellationException.
        val stored = try {
            store.read()
        } catch (_: Exception) {
            return RebootMarker.UNKNOWN
        } ?: return RebootMarker.NOT_MARKED
        val sameBoot = if (stored.bootId.isNotEmpty() && currentBootId != null) {
            stored.bootId == currentBootId
        } else {
            nowElapsedMs >= stored.elapsedMs
        }
        return if (sameBoot && stored.phase != PendingPowerRecord.Phase.PREPARING.name) RebootMarker.MARKED
        else RebootMarker.NOT_MARKED
    }

    /** Whether [markerThisBoot] reads [RebootMarker.MARKED]; a failed read is not marked. */
    internal fun markedThisBoot(store: PendingPowerRecord.Store, currentBootId: String?, nowElapsedMs: Long): Boolean =
        markerThisBoot(store, currentBootId, nowElapsedMs) == RebootMarker.MARKED

    const val LOCKED_UNTIL_REBOOT_MESSAGE =
        "Weight is locked until Tonal restarts. Tap Restart in Settings, or hold the power button."

    /** Runs the root command; null if the device is still up after [COMMAND_TIMEOUT_MS]. */
    suspend fun perform(action: Action): RootShell.CommandResult? =
        RootShell.runWithTimeout(action.command, COMMAND_TIMEOUT_MS)
}
