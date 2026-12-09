package com.swonal.kiosk.util

/**
 * The durable record of a Restart / Shut Down attempt, kept across kiosk process restarts within a
 * boot, in two phases:
 * - [Phase.PREPARING]: written before the kiosk waits for the daemon's late reply or a veto. No
 *   power command has been dispatched, so a kiosk that died here left nothing pending: the next
 *   process discards the record (and its startup release frees the lock the attempt took).
 * - [Phase.DISPATCH_POSSIBLE]: upgraded to immediately before the root command. The command may be
 *   running, so the next process in this boot keeps the motor locked until reboot.
 *
 * A record without a phase (written before phases existed) counts as [Phase.DISPATCH_POSSIBLE],
 * and so does one whose phase can't be read: staying locked is the safe side.
 */
object PendingPowerRecord {
    enum class Phase { PREPARING, DISPATCH_POSSIBLE }

    /** What is on disk. [bootId] is empty if it couldn't be read when written. */
    data class Stored(val bootId: String, val elapsedMs: Long, val phase: String?)

    interface Store {
        fun read(): Stored?
        /** Overwrites the record. Returns whether it reached the disk. */
        fun write(phase: Phase): Boolean
        fun clear(): Boolean
    }

    /**
     * Startup: whether an earlier process's record means "keep the motor locked until reboot". A
     * record from another boot, or from an attempt that never got past [Phase.PREPARING], is
     * cleared and doesn't.
     */
    fun restore(store: Store, currentBootId: String?, nowElapsedMs: Long): Boolean {
        val stored = store.read() ?: return false
        val sameBoot = if (stored.bootId.isNotEmpty() && currentBootId != null) {
            stored.bootId == currentBootId
        } else {
            // No boot ID: uptime only grows within a boot, so a smaller uptime means a reboot.
            // (Unsure means same boot: staying locked is the safe side.)
            nowElapsedMs >= stored.elapsedMs
        }
        if (!sameBoot || stored.phase == Phase.PREPARING.name) {
            store.clear()
            return false
        }
        return true
    }

    /** Tests. */
    class InMemoryStore(var bootId: String = "boot-1", var elapsedMs: Long = 1_000L) : Store {
        @Volatile var stored: Stored? = null
        @Volatile var failWrites = false
        override fun read(): Stored? = stored
        override fun write(phase: Phase): Boolean {
            if (failWrites) return false
            stored = Stored(bootId, elapsedMs, phase.name)
            return true
        }
        override fun clear(): Boolean {
            stored = null
            return true
        }
    }
}
