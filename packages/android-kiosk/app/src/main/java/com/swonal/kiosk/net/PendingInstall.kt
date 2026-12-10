package com.swonal.kiosk.net

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.delay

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
 * swaps the daemon or runs `pm install`, and cleared only once the outcome is: a failure, a lost
 * result handed to the lock-until-reboot state, or, after a committed install, the daemon confirmed
 * running from the new tree ([confirmDaemonHandoff]). A kiosk process that starts while it is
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

    /** Longest wait for the root daemon restart request. */
    const val RESTART_REQUEST_TIMEOUT_MS = 30_000L

    /**
     * @property bootId the kernel boot id when it was written ("" if unreadable)
     * @property elapsedMs uptime when it was written, for when there is no boot id
     * @property stampBefore the installed APK's stamp before `pm install`, or null if unreadable
     * @property restartDaemon whether the update swapped in a new daemon tree that must be started
     */
    data class Record(val bootId: String, val elapsedMs: Long, val stampBefore: String?, val restartDaemon: Boolean)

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
        listOf(FORMAT, record.bootId, record.elapsedMs.toString(), if (record.restartDaemon) "1" else "0", record.stampBefore.orEmpty())
            .joinToString("|")

    /** Null if [value] isn't a record; an unreadable record is treated as one with nothing known. */
    fun decode(value: String?): Record? {
        if (value == null) return null
        val parts = value.split('|')
        // Elapsed 0 with no boot id reads as this boot, and no stamp as an unknown APK: kept locked.
        if (parts.size != 5 || parts[0] != FORMAT) return Record("", 0L, null, restartDaemon = true)
        return Record(
            bootId = parts[1],
            elapsedMs = parts[2].toLongOrNull() ?: 0L,
            stampBefore = parts[4].ifEmpty { null },
            restartDaemon = parts[3] != "0"
        )
    }

    /** Same boot by boot id; without one, by uptime, which only grows within a boot (unsure counts as the same boot). */
    fun sameBoot(record: Record, currentBootId: String?, currentElapsedMs: Long): Boolean =
        if (record.bootId.isNotEmpty() && !currentBootId.isNullOrEmpty()) {
            record.bootId == currentBootId
        } else {
            currentElapsedMs >= record.elapsedMs
        }

    fun decideAtStartup(record: Record?, sameBoot: Boolean, installed: InstalledApk): Startup = when {
        record == null -> Startup.NONE
        !sameBoot -> Startup.CLEAR
        installed == InstalledApk.NEW -> Startup.HANDOFF
        else -> Startup.LOCK_UNTIL_REBOOT
    }

    /**
     * Hands a pending install over to the locked-until-reboot marker: [markLocked] persists that
     * marker (`DevicePower.markLockedUntilReboot`), and only once it reports the marker on disk is
     * [store]'s record cleared. Returns whether it was. If the marker didn't reach the disk (false,
     * or it threw), the record stays, so a later kiosk process in this boot still finds one of the
     * two and keeps the motor locked. Null [store]: nothing recorded, only the marker is written.
     */
    fun handOverToRebootLock(store: Store?, markLocked: () -> Boolean): Boolean {
        val marked = try {
            markLocked()
        } catch (e: Exception) {
            false
        }
        if (marked && store != null) runCatching { store.clear() }
        return marked
    }

    /**
     * Requests the daemon restart the root relaunch would have made ([requestRestart], at most once
     * per install on the device) if [restartDaemon], then waits until the daemon runs from the
     * current tree ([daemonTree]) and has taken the maintenance lock ([daemonLocked]). True once
     * both are seen; false if not within [timeoutMs]. Without a new daemon tree there is nothing
     * to hand off.
     */
    suspend fun confirmDaemonHandoff(
        restartDaemon: Boolean,
        requestRestart: suspend () -> Unit,
        daemonTree: suspend () -> DaemonTree,
        daemonLocked: suspend () -> Boolean,
        timeoutMs: Long = HANDOFF_TIMEOUT_MS,
        pollMs: Long = HANDOFF_POLL_MS
    ): Boolean {
        if (!restartDaemon) return true
        runCatching { requestRestart() }
        val poll = pollMs.coerceAtLeast(1)
        var waited = 0L
        while (true) {
            val tree = runCatching { daemonTree() }.getOrDefault(DaemonTree.UNKNOWN)
            if (tree == DaemonTree.CURRENT && runCatching { daemonLocked() }.getOrDefault(false)) return true
            if (waited >= timeoutMs) return false
            delay(poll)
            waited += poll
        }
    }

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

    fun store(context: Context): Store {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return object : Store {
            override fun read(): String? = prefs.getString(KEY_RECORD, null)
            override fun write(value: String): Boolean = prefs.edit().putString(KEY_RECORD, value).commit()
            override fun clear(): Boolean = prefs.edit().clear().commit()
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
