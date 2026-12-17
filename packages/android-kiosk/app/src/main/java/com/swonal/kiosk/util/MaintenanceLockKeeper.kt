package com.swonal.kiosk.util

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Keeps re-taking tonal-daemon's motor maintenance lock while the kiosk must hold it. A daemon from
 * before its lock file (#254) holds that lock in memory only: one that restarts (or one started from
 * a new tree after an update) may come up without it, and isn't locked until the kiosk takes it again.
 */
object MaintenanceLockKeeper {
    /** How long after the daemon acknowledged the lock it is taken again, if nothing changed. */
    const val ACKED_RECHECK_MS = 5_000L

    /** How long after a lock request failed (daemon not reachable) it is tried again. */
    const val RETRY_MS = 1_000L

    /**
     * Calls [lock] (idempotent) for as long as [active] is true: [retryMs] after a failure,
     * [ackedRecheckMs] after an acknowledgement, and at once whenever [daemonConnected] changes,
     * so a daemon the kiosk sees (re)connect is locked right then, not at the next recheck.
     */
    suspend fun keep(
        active: () -> Boolean,
        lock: suspend () -> Boolean,
        daemonConnected: Flow<Boolean>?,
        ackedRecheckMs: Long = ACKED_RECHECK_MS,
        retryMs: Long = RETRY_MS
    ) = coroutineScope {
        val changed = Channel<Unit>(Channel.CONFLATED)
        // The first value is the current state, not a change.
        val watcher = daemonConnected?.let { flow ->
            launch { flow.distinctUntilChanged().drop(1).collect { changed.trySend(Unit) } }
        }
        try {
            while (active()) {
                val acked = lock()
                if (!active()) break
                withTimeoutOrNull(if (acked) ackedRecheckMs else retryMs) { changed.receive() }
            }
        } finally {
            watcher?.cancel()
        }
    }
}
