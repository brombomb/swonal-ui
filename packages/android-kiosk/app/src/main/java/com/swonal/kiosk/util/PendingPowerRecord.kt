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
        /** The record, or null if there is none. Throws [java.io.IOException] if it can't be read. */
        fun read(): Stored?
        /** Overwrites the record. Returns whether it reached the disk. */
        fun write(phase: Phase): Boolean
        fun clear(): Boolean
    }

    /**
     * Startup: whether an earlier process's record means "keep the motor locked until reboot". A
     * record from another boot, or from an attempt that never got past [Phase.PREPARING], is
     * cleared and doesn't.
     *
     * A record that can't be read (an I/O error, not a missing file) may be a command still running
     * in this boot, so it does hold the motor (fail closed), and [onUnreadable] is told so the
     * lifter can be. Nothing is cleared then; the next kiosk process reads it again.
     */
    fun restore(store: Store, currentBootId: String?, nowElapsedMs: Long, onUnreadable: () -> Unit = {}): Boolean {
        val stored = try {
            store.read()
        } catch (_: java.io.IOException) {
            onUnreadable()
            return true
        } ?: return false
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

    /**
     * Removes the record after a rollback (nothing was sent), trying [attempts] times. Returns
     * whether it is gone from the disk: if not, the caller must keep holding the motor locked as if
     * the command may have run, because a later kiosk process in this boot would restore it.
     */
    fun discard(store: Store, attempts: Int = 3): Boolean {
        repeat(attempts) { if (store.clear()) return true }
        return false
    }

    /**
     * The bytes of a record file written atomically: [android.util.AtomicFile] in the app (whose
     * backup is `<base>.bak`, and `<base>.new` while a write is in progress on newer Android).
     */
    /**
     * Reads the record at [base] through [read] (`AtomicFile.readFully()` on the device). A
     * [java.io.FileNotFoundException] means "no record" only when neither [base] nor its backup
     * (`<base>.bak`, which `AtomicFile` restores before reading) exists: Android also throws it for a
     * file that exists but can't be opened, and that record may be a command still running in this
     * boot. Then this throws an [java.io.IOException], and [restore] holds the lock (fail closed).
     */
    fun readOrAbsent(base: java.io.File, read: () -> ByteArray): ByteArray? =
        try {
            read()
        } catch (e: java.io.FileNotFoundException) {
            val present = listOf(base, java.io.File(base.path + ".bak")).filter { it.exists() }
            if (present.isEmpty()) null else throw java.io.IOException("The pending-power record exists but can't be opened: ${present.joinToString { it.name }}", e)
        }

    interface RecordFile {
        val base: java.io.File
        /** The record, or null if there is none (a leftover backup is read, as AtomicFile does). */
        fun read(): ByteArray?
        /** Writes and syncs [bytes]; true once on disk. */
        fun write(bytes: ByteArray): Boolean
        /** Deletes the record and its backup. */
        fun delete()
    }

    /** The write half of [android.util.AtomicFile], so [writeAtomically] can be tested. */
    interface AtomicWriter {
        fun startWrite(): java.io.FileOutputStream
        fun finishWrite(out: java.io.FileOutputStream)
        fun failWrite(out: java.io.FileOutputStream)
    }

    /**
     * Writes [bytes] through [writer], and [sync]s them to storage itself before `finishWrite()`:
     * on Android 6, `AtomicFile.finishWrite()` ignores a failed sync, so the record could seem saved
     * while only in the page cache. A failed sync (`SyncFailedException`, an `IOException`) runs
     * `failWrite()`, which puts the previous record back, and returns false: the caller fails
     * closed. `finishWrite()`'s own sync is then redundant, and harmless.
     */
    fun writeAtomically(
        writer: AtomicWriter,
        bytes: ByteArray,
        sync: (java.io.FileDescriptor) -> Unit = { it.sync() }
    ): Boolean {
        var out: java.io.FileOutputStream? = null
        return try {
            out = writer.startWrite()
            out.write(bytes)
            out.flush()
            sync(out.fd)
            writer.finishWrite(out)
            true
        } catch (_: java.io.IOException) {
            out?.let { runCatching { writer.failWrite(it) } }
            false
        }
    }

    /**
     * The record in a [RecordFile]. Unlike `SharedPreferences.commit()` on Android 6, which can
     * report success without the file changing after an earlier failed write, [clear] checks the
     * disk: true only once neither the record nor any backup of it is left.
     *
     * [legacyRead] / [legacyClear]: the record as builds before this one kept it (in preferences,
     * without a phase), read only when there is no file, so an attempt from an older build in this
     * boot still keeps the motor locked. [legacyClear] returns whether that record is gone from the
     * disk (true if there was none); [clear] fails if it isn't.
     */
    class FileStore(
        private val file: RecordFile,
        private val bootId: () -> String?,
        private val elapsedMs: () -> Long,
        private val legacyRead: () -> Stored? = { null },
        private val legacyClear: () -> Boolean = { true }
    ) : Store {
        override fun read(): Stored? {
            val bytes = file.read() ?: return legacyRead()
            val lines = String(bytes, Charsets.UTF_8).split('\n')
            // The boot metadata (boot ID, then uptime) must be complete: a truncated or empty record
            // can't tell which boot wrote it, so it is unreadable (restore holds), never "an old
            // boot". The boot ID may be empty (it couldn't be read when written; the uptime decides
            // then). A missing or unknown phase is read as such (see [restore]).
            val elapsed = lines.getOrNull(1)?.toLongOrNull()?.takeIf { it >= 0L }
                ?: throw java.io.IOException("The pending-power record has no valid boot metadata")
            return Stored(lines[0], elapsed, lines.getOrNull(2)?.takeIf { it.isNotEmpty() })
        }

        /**
         * True only once the record is verifiably on disk: on Android 6, `AtomicFile.finishWrite()`
         * ignores failures to sync and to delete the backup, so a stale backup (say, an earlier
         * [Phase.PREPARING] record, which a later process would discard) could survive a "successful"
         * write. So after writing, the base file must read back exactly what was written, and no
         * backup may be left. Otherwise this fails, and the caller fails closed.
         */
        override fun write(phase: Phase): Boolean {
            val bytes = "${bootId().orEmpty()}\n${elapsedMs()}\n${phase.name}".toByteArray(Charsets.UTF_8)
            if (!file.write(bytes)) return false
            val readBack = try {
                file.base.readBytes()
            } catch (_: java.io.IOException) {
                return false
            }
            // leftovers() minus the base itself: no backup and no half-done write may be left.
            return readBack.contentEquals(bytes) && leftovers(file.base).drop(1).none { it.exists() }
        }

        override fun clear(): Boolean {
            file.delete()
            val legacyCleared = legacyClear()
            return legacyCleared && leftovers(file.base).none { it.exists() }
        }

        companion object {
            /** The files [android.util.AtomicFile] may leave for [base]. */
            fun leftovers(base: java.io.File): List<java.io.File> =
                listOf(base, java.io.File(base.path + ".bak"), java.io.File(base.path + ".new"))
        }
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
        /** How many of the next clears fail (the record stays). */
        @Volatile var failClears = 0
        override fun clear(): Boolean {
            if (failClears > 0) {
                failClears--
                return false
            }
            stored = null
            return true
        }
    }
}
