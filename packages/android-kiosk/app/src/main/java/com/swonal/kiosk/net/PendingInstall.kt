package com.swonal.kiosk.net

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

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

        /** From an earlier boot: no `pm install` survives a reboot, and the boot started the daemon on disk. */
        CLEAR,

        /** The new APK runs: finish the daemon handoff ([confirmDaemonHandoff]) before releasing the lock. */
        HANDOFF,

        /**
         * The old APK (or one that can't be read) runs, in the same boot: the update's process died
         * before its outcome was settled, and `pm install` may still be running. Lock until reboot.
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
     * With the old or an unreadable APK, it stays locked until reboot, and the install may still commit.
     */
    fun decideAtStartup(record: Record?, sameBoot: Boolean, installed: InstalledApk): Startup = when {
        record == null -> Startup.NONE
        !sameBoot -> Startup.CLEAR
        installed == InstalledApk.NEW -> if (record.handedOver) Startup.CLEAR else Startup.HANDOFF
        else -> Startup.LOCK_UNTIL_REBOOT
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
     * nothing recorded, only the marker is written.
     */
    fun handOverToRebootLock(store: Store?, markLocked: () -> Boolean): Boolean {
        val marked = try {
            markLocked()
        } catch (e: Exception) {
            false
        }
        if (marked && store != null) {
            runCatching {
                val record = decode(store.read())
                if (record != null && !record.handedOver) store.write(encode(record.copy(handedOver = true)))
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
     * can't hold it up. Returns whether the marker was saved.
     */
    suspend fun lockUntilRebootAfterHandoff(
        holdLocked: () -> Unit,
        saveMarker: suspend () -> Boolean,
        stopKeeper: suspend () -> Unit,
        finished: () -> Unit
    ): Boolean {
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
    class ReleaseGate {
        @Volatile
        private var running: Job? = null

        /** Returns once no release is running. */
        suspend fun await() {
            running?.join()
        }

        /**
         * Publishes the release first, so a power action that claims the lock from then on waits for
         * it, then runs [prepare] (stopping the handoff's own re-locking) and checks [powerActionOwns]:
         * a power action that claimed the lock before that is left the lock. Otherwise [unlock] is
         * tried up to [attempts] times, [retryMs] apart. [settle] then acts on the outcome, and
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
                    powerActionOwns() -> Release.LEFT_TO_POWER_ACTION
                    unlockWithRetries(unlock, attempts, retryMs) -> Release.RELEASED
                    else -> Release.NOT_ACKNOWLEDGED
                }
                settle(outcome)
                return outcome
            } finally {
                finished()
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
    fun buildDaemonTreeCommand(daemonDir: String = DaemonBundleInstaller.DAEMON_DIR): String =
        "a=src; b=.main; n=0; other=0; " +
            "for c in /proc/[0-9]*/cmdline; do " +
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
        runCatching { store.write(encode(Record(bootId.orEmpty(), elapsedMs, stampBefore, restartDaemon))) }.getOrDefault(false)

    fun currentBootId(): String? =
        runCatching { java.io.File("/proc/sys/kernel/random/boot_id").readText().trim() }
            .getOrNull()?.takeIf { it.isNotEmpty() }

    fun currentElapsedMs(): Long = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(Long.MAX_VALUE)
}
