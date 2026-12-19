package com.swonal.kiosk.net

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/** Which tree the running tonal-daemon was started from ([PendingInstall.buildDaemonTreeCommand]). */
internal enum class DaemonTree {
    /** Every running daemon process runs from [DaemonBundleInstaller.DAEMON_DIR]. */
    CURRENT,

    /** A daemon process runs from somewhere else (e.g. the previous tree, now `tonal-daemon.bak`). */
    OTHER,

    /** No daemon process was found, or root couldn't tell. */
    UNKNOWN
}

/**
 * The durable record of an APK install whose outcome isn't settled yet. Written before the update
 * swaps the daemon or runs `pm install`, and cleared only once the outcome is: a failure, after a
 * committed install the daemon confirmed running from the new tree ([confirmDaemonHandoff]), the new
 * APK found running after a hand-over to the lock-until-reboot state ([handOverToRebootLock]), or a
 * reboot. A kiosk process that starts while it is
 * there (the update's own process died, or the new APK replaced it) settles it first
 * ([decideAtStartup]) and doesn't release the motor maintenance lock until then.
 */
internal object PendingInstall {
    private const val PREFS = "swonal_pending_install"
    private const val KEY_RECORD = "record"
    private const val FORMAT = "v1"

    /** Serializes the record's writes and conditional clears in this process ([clearIfUnchanged]). */
    private val storeLock = Any()

    /**
     * Set once this process keeps the motor locked until reboot for an install (an unsettled one, an
     * unconfirmed handoff, or an unlock the daemon never acknowledged). A Restart / Shut Down that
     * didn't take the device down then leaves that lock alone ([powerActionCleanup]). A new process
     * starts with it cleared, and restores the lock from the persisted marker.
     */
    val installRebootLock = AtomicBoolean(false)

    /** How long a relaunched kiosk waits for the daemon to run from the new tree before it keeps the motor locked until reboot. */
    const val HANDOFF_TIMEOUT_MS = 2 * 60_000L

    /** How often it checks meanwhile. */
    const val HANDOFF_POLL_MS = 2_000L

    /** Longest wait for one root command of the handoff (the restart request, a tree probe), within what is left of [HANDOFF_TIMEOUT_MS]. */
    const val RESTART_REQUEST_TIMEOUT_MS = 30_000L

    /**
     * @property bootId the kernel boot id when it was written ("" if unreadable)
     * @property elapsedMs uptime when it was written, for when there is no boot id
     * @property stampBefore the installed APK's stamp before `pm install`, or null if unreadable
     * @property restartDaemon whether the update swapped in a new daemon tree that must be started
     * @property handedOver the motor is locked until reboot for it ([handOverToRebootLock]); the record
     *   stays as the evidence that the install may still commit
     */
    data class Record(
        val bootId: String,
        val elapsedMs: Long,
        val stampBefore: String?,
        val restartDaemon: Boolean,
        val handedOver: Boolean = false
    )

    /** Where the record is kept (SharedPreferences on the device; a map in tests). */
    interface Store {
        fun read(): String?
        fun write(value: String): Boolean
        fun clear(): Boolean
    }

    /** What a starting kiosk does with a record it finds. */
    enum class Startup {
        /** No record: nothing pending. */
        NONE,

        /**
         * Nothing left to settle: a record from an earlier boot (no `pm install` survives a reboot, and
         * the boot started the daemon on disk), or the new APK runs and either this boot's reboot marker
         * is on disk (it keeps the motor locked) or the record was already handed over to the reboot
         * lock and the marker was read as not marked for this boot. A handed-over record whose marker
         * can't be read is [LOCK_UNTIL_REBOOT] instead.
         */
        CLEAR,

        /** The new APK runs: finish the daemon handoff ([confirmDaemonHandoff]) before releasing the lock. */
        HANDOFF,

        /**
         * The old APK (or one that can't be read) runs, in the same boot: the update's process died
         * before its outcome was settled, and `pm install` may still be running. Lock until reboot.
         * Also the new APK with a handed-over record whose reboot marker can't be read: the install
         * committed, and the lock until reboot it was handed over to is kept (writing its marker is tried again).
         */
        LOCK_UNTIL_REBOOT
    }

    fun encode(record: Record): String =
        listOf(
            FORMAT, record.bootId, record.elapsedMs.toString(), if (record.restartDaemon) "1" else "0", record.stampBefore.orEmpty(),
            if (record.handedOver) "1" else "0"
        ).joinToString("|")

    /** Null if [value] isn't a record; an unreadable record is treated as one with nothing known. */
    fun decode(value: String?): Record? {
        if (value == null) return null
        val parts = value.split('|')
        // Elapsed 0 with no boot id reads as this boot, and no stamp as an unknown APK: kept locked.
        // A 5-field record predates handedOver.
        if (parts.size !in 5..6 || parts[0] != FORMAT) return Record("", 0L, null, restartDaemon = true)
        return Record(
            bootId = parts[1],
            elapsedMs = parts[2].toLongOrNull() ?: 0L,
            stampBefore = parts[4].ifEmpty { null },
            restartDaemon = parts[3] != "0",
            handedOver = parts.getOrNull(5) == "1"
        )
    }

    /**
     * True if [raw] is stored but doesn't parse as a record. Not for null (no record) or
     * [UNREADABLE] (the read itself failed: nothing was seen, so nothing is rewritten).
     */
    fun isMalformed(raw: String?): Boolean {
        if (raw == null || raw === UNREADABLE) return false
        val parts = raw.split('|')
        return parts.size !in 5..6 || parts[0] != FORMAT
    }

    /**
     * A malformed record names no boot and decodes with uptime 0, so it would read as this boot
     * after every reboot and lock the motor each time. Startup replaces it with a well-formed record
     * of an unknown install in this boot ([bootId], [elapsedMs], no APK stamp): this boot still
     * keeps the motor locked until reboot, and the next boot drops it as an earlier boot's, as for
     * any record. Written only if the store still holds [raw] (serialized with [write]). Returns the
     * record to decide on: the new one, or [raw] if it isn't malformed or the write failed (then this
     * boot stays locked, and the next start tries again).
     */
    fun restampMalformed(store: Store, raw: String?, bootId: String?, elapsedMs: Long): String? {
        if (!isMalformed(raw)) return raw
        val fresh = encode(Record(bootId.orEmpty(), elapsedMs, stampBefore = null, restartDaemon = true))
        val written = synchronized(storeLock) {
            runCatching { store.read() == raw && store.write(fresh) }.getOrDefault(false)
        }
        return if (written) fresh else raw
    }

    /**
     * Whether Settings' Sync Local Daemon must be refused for the stored record [raw] (as read, or
     * [UNREADABLE] if the read failed). A record of this boot means an install that hasn't settled,
     * whose original tree may be only in `tonal-daemon.bak`, which the sync's forced deploy deletes
     * when its marker doesn't match, whatever the tree check said. An unreadable or malformed record
     * counts as one of this boot. A record of an earlier boot doesn't: that boot's reboot ended the
     * install, and the startup recovery clears it ([Startup.CLEAR]).
     */
    fun blocksDaemonSync(raw: String?, currentBootId: String?, currentElapsedMs: Long): Boolean {
        if (raw == null) return false
        if (raw === UNREADABLE || isMalformed(raw)) return true
        val record = decode(raw) ?: return true
        return sameBoot(record, currentBootId, currentElapsedMs)
    }

    /** Same boot by boot id; without one, by uptime, which only grows within a boot (unsure counts as the same boot). */
    fun sameBoot(record: Record, currentBootId: String?, currentElapsedMs: Long): Boolean =
        if (record.bootId.isNotEmpty() && !currentBootId.isNullOrEmpty()) {
            record.bootId == currentBootId
        } else {
            currentElapsedMs >= record.elapsedMs
        }

    /**
     * A handed-over record ([Record.handedOver]) with the new APK running is settled: the install
     * committed, and the persisted marker keeps the motor locked until reboot, so there is no handoff.
     * The same when the motor is already [rebootLocked] (`DevicePower`'s marker for this boot was
     * restored): a process replaced after saving that marker but before marking the record handed
     * over must not restart the daemon (its replacement would run unlocked until the lock is taken
     * again); it only waits for the reboot. With the old or an unreadable APK, it stays locked until
     * reboot, and the install may still commit.
     *
     * [markerUnknown]: this boot's marker couldn't be read (so [rebootLocked] is false). A handed-over
     * record then isn't cleared on the strength of a marker nobody could see: it stays, locked until
     * reboot (which writes the marker again). A record not handed over gets the handoff, as without one.
     */
    fun decideAtStartup(
        record: Record?,
        sameBoot: Boolean,
        installed: InstalledApk,
        rebootLocked: Boolean = false,
        markerUnknown: Boolean = false
    ): Startup = when {
        record == null -> Startup.NONE
        !sameBoot -> Startup.CLEAR
        installed == InstalledApk.NEW -> when {
            rebootLocked -> Startup.CLEAR
            record.handedOver -> if (markerUnknown) Startup.LOCK_UNTIL_REBOOT else Startup.CLEAR
            else -> Startup.HANDOFF
        }
        else -> Startup.LOCK_UNTIL_REBOOT
    }

    /**
     * Whether the startup recovery runs a [Startup.HANDOFF] now. Not while this process already holds a
     * lock until reboot ([lockedUntilReboot]): the startup restore read this boot's marker, which the
     * recovery's own read then couldn't, or couldn't read the record at all; or an earlier handoff in
     * this process wasn't confirmed and couldn't write the marker. That lock, its keeper and
     * the engage block hold in this process until reboot; the record is kept, untouched, so a later
     * kiosk process of this boot that doesn't hold the lock runs the full handoff (restart, tree check,
     * lock), and the next boot clears it. A handoff run under the held lock could only end in a release
     * that clears the record, which would leave a later process nothing to check.
     */
    fun runsHandoffAtStartup(lockedUntilReboot: Boolean): Boolean = !lockedUntilReboot

    /**
     * Settles an install whose result was lost: [handOver] moves the motor lock to the reboot lock,
     * then [keepArmed] starts re-arming the relaunch fallback. Both run to the end even if the caller
     * is cancelled meanwhile (the update screen can cancel during `pm install`): a hand-over that
     * switches threads would otherwise resume into the cancelled caller and throw before the
     * re-arming starts, leaving only the one-shot alarm while the install may still commit.
     * [keepArmed] runs even if [handOver] throws.
     */
    suspend fun settleUnsettledInstall(handOver: suspend () -> Unit, keepArmed: () -> Unit) = withContext(NonCancellable) {
        try {
            handOver()
        } finally {
            keepArmed()
        }
    }

    /**
     * Stands for a record that couldn't be read at all ([readForStartup]); decodes as one with nothing
     * known. Its own instance, compared by identity: a store that holds the same text is malformed.
     */
    internal val UNREADABLE: String = String("unreadable".toCharArray())

    /** How many times startup recovery tries to read the record ([readForStartup]). */
    const val READ_ATTEMPTS = 3

    /** Wait between those reads. */
    const val READ_RETRY_MS = 200L

    /**
     * Reads the record for startup recovery. A read that throws is retried up to [attempts] times,
     * [retryMs] apart. If every read fails, it returns [UNREADABLE], never null: that decodes as a
     * record with nothing known, so the startup decision keeps the motor locked until reboot and the
     * relaunch fallback armed ([decideAtStartup], [relaunchAlarmMayBeCancelled]) instead of reading
     * it as no record, which would release the lock while an install may still commit. Null only when
     * a read succeeded and found no record.
     */
    suspend fun readForStartup(store: Store, attempts: Int = READ_ATTEMPTS, retryMs: Long = READ_RETRY_MS): String? {
        repeat(attempts) { attempt ->
            try {
                return store.read()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (attempt < attempts - 1) delay(retryMs)
            }
        }
        return UNREADABLE
    }

    /**
     * Whether a freshly started kiosk may cancel an update's relaunch fallback alarm: only once its
     * startup decision shows no install can still replace this process, and none in this process
     * is running ([updateInProgress]) or unsettled ([installMayCommit]).
     */
    fun relaunchAlarmMayBeCancelled(decision: Startup, updateInProgress: Boolean, installMayCommit: Boolean): Boolean =
        decision != Startup.LOCK_UNTIL_REBOOT && !updateInProgress && !installMayCommit

    /**
     * Hands a pending install over to the locked-until-reboot marker: [markLocked] persists that
     * marker (`DevicePower.markLockedUntilReboot`), and only once it reports the marker on disk is
     * [store]'s record marked [Record.handedOver]. Returns whether it was. The record isn't cleared:
     * it is the evidence that the install may still commit and replace this process, so a later
     * kiosk process in this boot keeps the relaunch fallback alarm armed ([decideAtStartup]). If the
     * marker didn't reach the disk (false, or it threw), the record stays as it was, so a later kiosk
     * process in this boot still finds one of the two and keeps the motor locked. Null [store]:
     * nothing recorded, only the marker is written. A malformed record isn't marked (see below).
     */
    fun handOverToRebootLock(store: Store?, markLocked: () -> Boolean): Boolean {
        val marked = try {
            markLocked()
        } catch (e: Exception) {
            false
        }
        if (marked && store != null) {
            synchronized(storeLock) {
                runCatching {
                    val raw = store.read()
                    // Not a malformed value: it decodes as a record with nothing known, and saving that
                    // would make it a valid record that reads as every later boot's, so it is left as it
                    // is, for startup to re-stamp ([restampMalformed]).
                    val record = if (isMalformed(raw)) null else decode(raw)
                    if (record != null && !record.handedOver) store.write(encode(record.copy(handedOver = true)))
                }
            }
        }
        return marked
    }

    /**
     * The daemon handoff wasn't confirmed: keeps the motor locked until reboot. In this order:
     * [holdLocked] sets the in-memory lock state (and starts the reboot lock keeper), [saveMarker]
     * hands the pending install over to the durable marker ([handOverToRebootLock]), and only then
     * [stopKeeper] stops the handoff's lock keeper and [finished] ends the handoff (also if the stop
     * throws). The marker is saved before the keeper is stopped, so a keeper request still in flight
     * can't hold it up. [installRebootLock] is set first. Returns whether the marker was saved.
     */
    suspend fun lockUntilRebootAfterHandoff(
        holdLocked: () -> Unit,
        saveMarker: suspend () -> Boolean,
        stopKeeper: suspend () -> Unit,
        finished: () -> Unit,
        installRebootLock: AtomicBoolean = PendingInstall.installRebootLock
    ): Boolean {
        installRebootLock.set(true)
        holdLocked()
        val marked = saveMarker()
        try {
            stopKeeper()
        } finally {
            finished()
        }
        return marked
    }

    /**
     * Requests the daemon restart the root relaunch would have made ([requestRestart], at most once
     * per install on the device) if [restartDaemon], then waits until the daemon runs from the
     * current tree ([daemonTree]) and has taken the maintenance lock ([daemonLocked]). True once
     * both are seen. Without a new daemon tree there is nothing to hand off: true at once.
     *
     * One deadline, [timeoutMs] from the start by [nowMs], covers all of it: the restart request,
     * every probe and lock request, and the waits between them. Each call gets the budget left as
     * its own limit (the callers pass it on to `su` and HTTP), and is cancelled when that runs out.
     * False once the budget is spent without both being seen.
     */
    suspend fun confirmDaemonHandoff(
        restartDaemon: Boolean,
        requestRestart: suspend (budgetMs: Long) -> Unit,
        daemonTree: suspend (budgetMs: Long) -> DaemonTree,
        daemonLocked: suspend (budgetMs: Long) -> Boolean,
        timeoutMs: Long = HANDOFF_TIMEOUT_MS,
        pollMs: Long = HANDOFF_POLL_MS,
        nowMs: () -> Long = { System.nanoTime() / 1_000_000L }
    ): Boolean {
        if (!restartDaemon) return true
        val deadline = nowMs() + timeoutMs
        fun left() = deadline - nowMs()
        within(left(), Unit) { requestRestart(it) }
        val poll = pollMs.coerceAtLeast(1)
        while (true) {
            val tree = within(left(), DaemonTree.UNKNOWN) { daemonTree(it) }
            if (tree == DaemonTree.CURRENT && within(left(), false) { daemonLocked(it) }) return true
            val wait = minOf(poll, left())
            if (wait <= 0) return false
            delay(wait)
        }
    }

    /**
     * Runs [block] with [budgetMs] as its limit, cancelling it when that runs out; [fallback] if the
     * budget is already spent, runs out, or [block] fails. The caller's own cancellation propagates.
     */
    private suspend fun <T : Any> within(budgetMs: Long, fallback: T, block: suspend (Long) -> T): T {
        if (budgetMs <= 0) return fallback
        return try {
            withTimeoutOrNull(budgetMs) { block(budgetMs) } ?: fallback
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fallback
        }
    }

    /** How a confirmed handoff's release of the maintenance lock ended ([ReleaseGate.release]). */
    enum class Release {
        /** A Restart / Shut Down claimed the lock first: the lock and kiosk engaging are left to it. */
        LEFT_TO_POWER_ACTION,

        /** The daemon acknowledged the unlock. */
        RELEASED,

        /** No unlock was acknowledged: the daemon may still be locked. */
        NOT_ACKNOWLEDGED
    }

    /**
     * The handoff's release of the motor maintenance lock, which a Restart / Shut Down waits for
     * ([await]) before it takes the lock. All on the main thread.
     */
    class ReleaseGate(private val installRebootLock: AtomicBoolean = PendingInstall.installRebootLock) {
        @Volatile
        private var running: Job? = null

        /**
         * Set when this release left the lock to a power action that claimed it first
         * ([Release.LEFT_TO_POWER_ACTION]): from then on that power action owns the lock and the
         * engage block, and must release them itself if it doesn't take the device down, also while
         * the handoff is still finishing ([powerActionCleanup]). Scoped to that one release: cleared
         * when it ends, together with [finished] (no suspension between them), so a later handoff in
         * this process starts with nothing delegated.
         */
        @Volatile
        var leftToPowerAction = false
            private set

        /** Returns once no release is running. */
        suspend fun await() {
            running?.join()
        }

        /**
         * Publishes the release first, so a power action that claims the lock from then on waits for
         * it, then runs [prepare] (stopping the handoff's own re-locking) and checks [powerActionOwns]:
         * a power action that claimed the lock before that is left the lock ([leftToPowerAction], set
         * before anything suspends). Otherwise [unlock] is tried up to [attempts] times, [retryMs]
         * apart; if none is acknowledged, [installRebootLock] is set before [settle] keeps the motor
         * locked until reboot. [settle] then acts on the outcome, and
         * [finished] runs, both before a waiting power action goes on.
         */
        suspend fun release(
            prepare: suspend () -> Unit,
            powerActionOwns: () -> Boolean,
            unlock: suspend () -> Boolean,
            finished: () -> Unit,
            attempts: Int = UNLOCK_ATTEMPTS,
            retryMs: Long = UNLOCK_RETRY_MS,
            settle: suspend (Release) -> Unit
        ): Release {
            val job = Job()
            running = job
            try {
                prepare()
                val outcome = when {
                    powerActionOwns() -> Release.LEFT_TO_POWER_ACTION.also { leftToPowerAction = true }
                    unlockWithRetries(unlock, attempts, retryMs) -> Release.RELEASED
                    else -> Release.NOT_ACKNOWLEDGED.also { installRebootLock.set(true) }
                }
                settle(outcome)
                return outcome
            } finally {
                finished()
                // This release's delegation ends with it: a later handoff hasn't delegated anything.
                leftToPowerAction = false
                running = null
                job.complete()
            }
        }

        private suspend fun unlockWithRetries(unlock: suspend () -> Boolean, attempts: Int, retryMs: Long): Boolean {
            repeat(attempts) { attempt ->
                val acknowledged = try {
                    unlock()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    false
                }
                if (acknowledged) return true
                if (attempt < attempts - 1) delay(retryMs)
            }
            return false
        }
    }

    /**
     * Orders the startup recovery's decision ([Startup]) against an update's admission and its final
     * unlock, so no update starts while the recovery reads the record, and none unlocks under the
     * recovery's lock until reboot ([Startup.LOCK_UNTIL_REBOOT]). All three steps run under one
     * [Mutex]:
     * - [decide] checks that no update or handoff is running ([busy]), reads the record and decides,
     *   and sets [installRebootLock] before the gate opens if the decision locks until reboot;
     * - [admitUpdate] admits an update only while [installRebootLock] is clear;
     * - [finishUpdate] sends the update's unlock only while [installRebootLock] is clear, and marks
     *   the update finished before the gate opens, so a later [decide] sees it gone.
     * So the record [decide] reads is never a running update's own, and no update runs, or unlocks,
     * under the lock it decides. [installRebootLock] stays set for the rest of this process; the
     * persisted marker carries the lock across processes. An update refused after its admission
     * (by `MotorAdmission`, say) clears its in-progress flag outside the gate: it never took the lock.
     */
    class RebootLockClaim(private val installRebootLock: AtomicBoolean = PendingInstall.installRebootLock) {
        private val gate = Mutex()

        /**
         * Unless [busy], [read]s and decides under the gate, setting [installRebootLock] if
         * [locksUntilReboot] says so; null if [busy] (an update or handoff runs: the record is left to it).
         */
        suspend fun <T : Any> decide(busy: () -> Boolean, locksUntilReboot: (T) -> Boolean, read: suspend () -> T): T? =
            gate.withLock {
                if (busy()) return@withLock null
                read().also { if (locksUntilReboot(it)) installRebootLock.set(true) }
            }

        /** An update's admission: [tryAdmit] (its in-progress flag) runs only if the motor isn't locked until reboot. */
        suspend fun admitUpdate(recoveryRunning: () -> Boolean, tryAdmit: () -> Boolean): UpdateAdmission = gate.withLock {
            when {
                installRebootLock.get() -> UpdateAdmission.LOCKED_UNTIL_REBOOT
                // A startup recovery that decided under this gate may still be about to start its
                // handoff (it claims the lock only after the gate opens): never two owners.
                recoveryRunning() -> UpdateAdmission.RECOVERY_RUNNING
                tryAdmit() -> UpdateAdmission.ADMITTED
                else -> UpdateAdmission.ALREADY_RUNNING
            }
        }

        /** An update's end: [unlock] unless the motor is locked until reboot, then always [finished]. */
        suspend fun finishUpdate(unlock: suspend () -> Unit, finished: () -> Unit) {
            gate.withLock {
                try {
                    if (!installRebootLock.get()) unlock()
                } finally {
                    finished()
                }
            }
        }
    }

    /** What [RebootLockClaim.admitUpdate] decided. */
    enum class UpdateAdmission { ADMITTED, ALREADY_RUNNING, LOCKED_UNTIL_REBOOT, RECOVERY_RUNNING }

    /** What a Restart / Shut Down that didn't take the device down does with the lock and the engage block. */
    enum class PowerCleanup {
        /** The motor stays locked until reboot: the lock, the engage block and `actionInProgress` are kept. */
        HOLD_UNTIL_REBOOT,

        /** A daemon handoff that wasn't left to it releases them: only `actionInProgress` is cleared. */
        LEAVE_TO_HANDOFF,

        /** It releases the daemon lock and the engage block itself. */
        RELEASE
    }

    /**
     * Decides [PowerCleanup] when a Restart / Shut Down ends without taking the device down.
     * [ownRebootLock]: its command may still take the device down. [installRebootLock]: an install
     * locked the motor until reboot in this process, also if that happened while the power action
     * waited or ran. A running handoff keeps the cleanup unless it left the lock to the power action
     * ([leftToPowerAction]): then the power action finishes it, also when it aborts.
     */
    fun powerActionCleanup(
        ownRebootLock: Boolean,
        installRebootLock: Boolean,
        handoffInProgress: Boolean,
        leftToPowerAction: Boolean
    ): PowerCleanup = when {
        ownRebootLock || installRebootLock -> PowerCleanup.HOLD_UNTIL_REBOOT
        handoffInProgress && !leftToPowerAction -> PowerCleanup.LEAVE_TO_HANDOFF
        else -> PowerCleanup.RELEASE
    }

    /**
     * Whether a Restart / Shut Down whose command failed quickly may clear the reboot lock it set:
     * not on a retry (an earlier command may still be pending), and not while an install keeps the
     * motor locked until reboot ([installRebootLock]), which shares the same marker and keeper.
     */
    fun powerActionMayClearRebootLock(retry: Boolean, installRebootLock: Boolean): Boolean = !retry && !installRebootLock

    /**
     * Starts a job only if none is running: a second start while it runs gets the running one. For
     * the startup recovery ([AppUpdateManager.recoverPendingInstall]), which every activity creation
     * starts, so a recreated activity can't leave an earlier recovery running beside a new one.
     */
    class SingleFlight {
        @Volatile
        var current: Job? = null
            private set

        @Synchronized
        fun start(launch: () -> Job): Job {
            current?.let { if (it.isActive) return it }
            return launch().also { current = it }
        }
    }

    /** What [buildDaemonTreeProbeCommand] found ([treeProbeAnswer]). */
    enum class TreeProbe {
        /** `tonal-daemon` is in place. */
        PRESENT,

        /** `tonal-daemon` is gone and `tonal-daemon.bak` is there, as a swap or rollback cut off between its renames leaves them. */
        MISSING,

        /** No answer in time, an error, neither tree, or anything else: nothing is confirmed. */
        UNKNOWN
    }

    /** Reads [buildDaemonTreeProbeCommand]'s result (null: no answer in time). */
    fun treeProbeAnswer(probe: com.swonal.kiosk.util.RootShell.CommandResult?): TreeProbe =
        when (probe?.takeIf { it.isSuccess }?.stdout?.trim()) {
            "present" -> TreeProbe.PRESENT
            "missing" -> TreeProbe.MISSING
            else -> TreeProbe.UNKNOWN
        }

    /** Root command for [treeProbeAnswer]: prints `present`, `missing` or `none`. */
    fun buildDaemonTreeProbeCommand(): String =
        "if [ -d \"${DaemonBundleInstaller.DAEMON_DIR}\" ]; then echo present; " +
            "elif [ -d \"${DaemonBundleInstaller.DAEMON_BACKUP_DIR}\" ]; then echo missing; else echo none; fi"

    /** Longest wait for [buildDaemonTreeProbeCommand]. */
    const val DAEMON_TREE_PROBE_TIMEOUT_MS = 10_000L

    /**
     * Clears the record only if it is still [inspected] (the raw record the caller read), so a stale
     * cleanup can't erase a newer install's record. Serialized with [write] in this process. True if
     * it was cleared.
     */
    fun clearIfUnchanged(store: Store, inspected: String?): Boolean = synchronized(storeLock) {
        runCatching { store.read() == inspected && store.clear() }.getOrDefault(false)
    }

    /** How many times the handoff asks the daemon to release the maintenance lock. */
    const val UNLOCK_ATTEMPTS = 3

    /** Wait between those requests. */
    const val UNLOCK_RETRY_MS = 1_000L

    /**
     * Root command that runs the daemon restart of [AppUpdateManager.buildRelaunchCommand] unless a
     * relaunch already ran for this install ([AppUpdateManager.RELAUNCH_ONCE_DIR]), so the daemon is
     * restarted once whichever way the kiosk came back.
     */
    fun buildDaemonRestartOnceCommand(): String =
        "if mkdir \"${AppUpdateManager.RELAUNCH_ONCE_DIR}\" 2>/dev/null || [ ! -d \"${AppUpdateManager.RELAUNCH_ONCE_DIR}\" ]; then " +
            "${DaemonBundleInstaller.POST_INSTALL_RESTART_SNIPPET}; fi; exit 0"

    /**
     * Root command that prints `current` if every running daemon process (`python3 -m src.main`)
     * has [DaemonBundleInstaller.DAEMON_DIR] as its working directory, `other` if one runs from
     * elsewhere (a daemon started before the swap runs from the renamed previous tree), and
     * `unknown` if none is found. The module name is split in two shell words, so this command's
     * own arguments never match.
     */
    fun buildDaemonTreeCommand(
        daemonDir: String = DaemonBundleInstaller.DAEMON_DIR,
        procDir: String = "/proc"
    ): String =
        "a=src; b=.main; n=0; other=0; " +
            "for c in $procDir/[0-9]*/cmdline; do " +
            "grep -qF \"\$a\$b\" \"\$c\" 2>/dev/null || continue; grep -qF python \"\$c\" 2>/dev/null || continue; " +
            "w=\$(readlink \"\${c%/cmdline}/cwd\" 2>/dev/null) || continue; [ -n \"\$w\" ] || continue; " +
            "n=\$((n + 1)); [ \"\$w\" = \"$daemonDir\" ] || other=1; done; " +
            "if [ \"\$n\" -eq 0 ]; then echo unknown; elif [ \"\$other\" -eq 1 ]; then echo other; else echo current; fi"

    fun parseDaemonTree(stdout: String?): DaemonTree = when (stdout?.trim()) {
        "current" -> DaemonTree.CURRENT
        "other" -> DaemonTree.OTHER
        else -> DaemonTree.UNKNOWN
    }

    /**
     * The record's store. Creating it does no I/O: the SharedPreferences are opened on first use,
     * which callers do on [kotlinx.coroutines.Dispatchers.IO].
     */
    fun store(context: Context): Store {
        val appContext = context.applicationContext
        val prefs = lazy { appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
        return object : Store {
            override fun read(): String? = prefs.value.getString(KEY_RECORD, null)
            override fun write(value: String): Boolean = prefs.value.edit().putString(KEY_RECORD, value).commit()
            override fun clear(): Boolean = prefs.value.edit().clear().commit()
        }
    }

    /** Writes the record synchronously; false if it couldn't be stored. */
    fun write(store: Store, stampBefore: String?, restartDaemon: Boolean, bootId: String?, elapsedMs: Long): Boolean =
        synchronized(storeLock) {
            runCatching { store.write(encode(Record(bootId.orEmpty(), elapsedMs, stampBefore, restartDaemon))) }.getOrDefault(false)
        }

    fun currentBootId(): String? =
        runCatching { java.io.File("/proc/sys/kernel/random/boot_id").readText().trim() }
            .getOrNull()?.takeIf { it.isNotEmpty() }

    fun currentElapsedMs(): Long = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(Long.MAX_VALUE)
}
