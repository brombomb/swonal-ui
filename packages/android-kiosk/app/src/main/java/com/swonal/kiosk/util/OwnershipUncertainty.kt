package com.swonal.kiosk.util

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock

/**
 * The one process-wide record of whether who owns the motor may have changed this boot without
 * the kiosk being sure how. It is sticky for the boot: [mark] durably records the current boot
 * before any command or request that can change the owner (the Disable Stock Tonal toggle, a
 * hand-off to stock Tonal and its fallbacks). Nothing clears it during the boot. A record from
 * another boot simply means "not uncertain": it is never deleted, only overwritten by the next
 * [mark].
 *
 * The boot hook's motor command uses a separate record: [beginBootWork] durably writes "boot motor
 * work pending" before it is dispatched, and [finishBootWork] removes it only after a definitive
 * exit status (the one narrow clear), or converts it into the sticky mark otherwise. A pending
 * record this process didn't write (an earlier kiosk process died during the boot work) is read
 * by [load] as uncertain and converted into the sticky mark too.
 *
 * While it is set, the Restart that goes ahead without the daemon's answer is refused (see
 * [PowerActionLockPolicy.resolveLock]): the lifter is sent to the power switch on the back of the
 * Tonal. Paths where the daemon answers don't look at it.
 *
 * Store access is serialized behind one lock and happens on Dispatchers.IO: [load] once at
 * startup, [mark] before each change, [beginBootWork] / [finishBootWork] around the boot command. [isUncertain] reads memory only, never blocks, and reports
 * uncertain until [load] (or a [mark]) has run.
 */
class OwnershipUncertainty(
    private val store: Store,
    private val onMarkerNotSaved: () -> Unit = {}
) {

    /** Where the "uncertain this boot" record is kept across kiosk process restarts. */
    interface Store {
        /** Whether the record is for the current boot. Never deletes anything. */
        fun markedThisBoot(): Boolean

        /** Records the current boot, overwriting any earlier one. Returns whether it reached the disk. */
        fun markThisBoot(): Boolean

        /** Whether a "boot motor work pending" record is for the current boot. Never deletes anything. */
        fun bootWorkPendingThisBoot(): Boolean

        /** Records boot motor work as pending for the current boot. Returns whether it reached the disk. */
        fun markBootWorkPending(): Boolean

        /** Removes the pending record. Returns whether that reached the disk. */
        fun clearBootWorkPending(): Boolean
    }

    /** The record couldn't be saved before an ownership change, so the change wasn't started. */
    class MarkerNotSavedException : IllegalStateException(MARKER_NOT_SAVED_MESSAGE)

    /** Serializes every store access, so a [load] can't overwrite what a concurrent [mark] set. */
    private val storeLock = Any()

    /** Null until [load] or [mark]: an earlier process's change this boot may count. */
    @Volatile
    private var uncertain: Boolean? = null

    /** This process wrote the pending record and its command hasn't finished. */
    @Volatile
    private var bootWorkInFlight = false

    /**
     * Reads the records. Call once at startup, on Dispatchers.IO; later calls do nothing. A pending
     * boot-work record this process didn't write means an earlier process died during the boot
     * command: uncertain, and converted into the sticky mark.
     */
    fun load() {
        synchronized(storeLock) {
            if (uncertain != null) return
            val leftover = !bootWorkInFlight && store.bootWorkPendingThisBoot()
            if (leftover) {
                if (!store.markThisBoot()) onMarkerNotSaved()
                uncertain = true
            } else {
                uncertain = store.markedThisBoot()
            }
        }
    }

    /**
     * Before the boot hook dispatches its motor command: durably records it as pending. Throws
     * [MarkerNotSavedException] if that can't be saved: the command must not be dispatched then.
     */
    fun beginBootWork() {
        synchronized(storeLock) {
            if (!store.markBootWorkPending()) {
                onMarkerNotSaved()
                throw MarkerNotSavedException()
            }
            bootWorkInFlight = true
        }
    }

    /**
     * After the boot motor command. [definitive]: it exited with a status, so the pending record is
     * removed. Otherwise it may still be running: the pending record becomes the sticky mark, and is
     * removed only once that mark is committed. If the mark can't be saved, the pending record stays,
     * so a later process still starts uncertain. Never throws.
     */
    fun finishBootWork(definitive: Boolean) {
        synchronized(storeLock) {
            if (definitive) {
                // A removal that fails leaves the record: a later process reads it as uncertain.
                if (!store.clearBootWorkPending()) uncertain = true
            } else {
                uncertain = true
                if (store.markThisBoot()) {
                    store.clearBootWorkPending()
                } else {
                    onMarkerNotSaved()
                }
            }
            bootWorkInFlight = false
        }
    }

    /**
     * Marks ownership uncertain for the rest of this boot, on disk first. Off the main thread.
     * Throws [MarkerNotSavedException] if the record can't be saved: a change about to start must
     * not start then. Either way this process stays uncertain until it restarts.
     */
    fun mark() {
        synchronized(storeLock) {
            val saved = store.markThisBoot()
            uncertain = true
            if (!saved) {
                onMarkerNotSaved()
                throw MarkerNotSavedException()
            }
        }
    }

    /**
     * Memory only, never blocks: uncertain once marked this boot, while boot work runs, or before
     * [load]. Reads the boot-work flag first: boot work that ends between the two reads sets the
     * sticky flag before it clears its own, so the second read still sees it.
     */
    fun isUncertain(): Boolean = bootWorkInFlight || uncertain != false

    /** For a process that holds nothing on disk (tests, before the app sets the real store). */
    class InMemoryStore : Store {
        /** This boot's ID, and the one the record holds (null: no record). */
        @Volatile var currentBoot = "boot-1"
        @Volatile var recordedBoot: String? = null

        /** The boot a "boot motor work pending" record is for (null: none). */
        @Volatile var pendingBoot: String? = null

        /** Tests: every save fails (nothing is written). */
        @Volatile var failSaves = false

        /** Tests: only the sticky mark's save fails. */
        @Volatile var failStickyMarks = false

        @Volatile var loads = 0

        override fun markedThisBoot(): Boolean {
            loads++
            return recordedBoot == currentBoot
        }

        override fun markThisBoot(): Boolean {
            if (failSaves || failStickyMarks) return false
            recordedBoot = currentBoot
            return true
        }

        override fun bootWorkPendingThisBoot(): Boolean = pendingBoot == currentBoot

        override fun markBootWorkPending(): Boolean {
            if (failSaves) return false
            pendingBoot = currentBoot
            return true
        }

        override fun clearBootWorkPending(): Boolean {
            if (failSaves) return false
            pendingBoot = null
            return true
        }
    }

    /**
     * SharedPreferences, tied to this boot like [DevicePower]'s locked-until-reboot marker.
     *
     * On Android 6 a preferences file that exists but can't be read or parsed loads as an empty
     * map, which would read as "no marker". So a store that loaded no keys looks at the file
     * itself ([unreadable]): no file (confirmed absent by `stat`, [pathState]) is no marker, an
     * empty map written by an earlier build (its clear removed every key) is readable, and anything
     * else (unreadable, not an empty map, or a file whose existence can't be told) is unreadable,
     * so both markers read as set for this boot (uncertain, fail closed). Every write
     * from this build also stores [KEY_WRITTEN], so it never leaves an empty map, and a write to a
     * store that is unreadable at that moment also writes the "uncertain this boot" mark, so the
     * write can't replace an unreadable file's mark with a readable "no mark".
     */
    class BootScopedPrefsStore internal constructor(
        private val prefs: SharedPreferences,
        private val readFile: () -> String?,
        private val bootId: () -> String? = { DevicePower.bootId() },
        private val elapsedMs: () -> Long = { SystemClock.elapsedRealtime() }
    ) : Store {
        constructor(context: Context) : this(
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE),
            prefsFileText(context.applicationContext)
        )

        override fun markedThisBoot(): Boolean = thisBoot(KEY_BOOT_ID, KEY_ELAPSED)

        override fun markThisBoot(): Boolean = written(prefs.edit()).mark(KEY_BOOT_ID, KEY_ELAPSED).commit()

        override fun bootWorkPendingThisBoot(): Boolean = thisBoot(KEY_PENDING_BOOT_ID, KEY_PENDING_ELAPSED)

        override fun markBootWorkPending(): Boolean =
            written(prefs.edit()).mark(KEY_PENDING_BOOT_ID, KEY_PENDING_ELAPSED).commit()

        override fun clearBootWorkPending(): Boolean =
            written(prefs.edit()).remove(KEY_PENDING_BOOT_ID).remove(KEY_PENDING_ELAPSED).commit()

        private fun SharedPreferences.Editor.mark(bootIdKey: String, elapsedKey: String): SharedPreferences.Editor =
            putString(bootIdKey, bootId() ?: "").putLong(elapsedKey, elapsedMs())

        /**
         * [KEY_WRITTEN], and on a store that is unreadable now also the "uncertain this boot" mark:
         * the commit replaces the whole file with the loaded (empty) map plus this edit.
         */
        private fun written(edit: SharedPreferences.Editor): SharedPreferences.Editor {
            edit.putBoolean(KEY_WRITTEN, true)
            return if (unreadableNow()) edit.mark(KEY_BOOT_ID, KEY_ELAPSED) else edit
        }

        // Loaded first (getAll waits for the load, which also restores a backup file), then the
        // file is looked at.
        private fun unreadableNow(): Boolean = unreadable(prefs.all.size, readFile)

        private fun thisBoot(bootIdKey: String, elapsedKey: String): Boolean {
            if (unreadableNow()) return true
            if (!prefs.contains(elapsedKey)) return false
            val storedBootId = prefs.getString(bootIdKey, "").orEmpty()
            val currentBootId = bootId()
            return if (storedBootId.isNotEmpty() && currentBootId != null) {
                storedBootId == currentBootId
            } else {
                // Uptime only grows within a boot; unsure means same boot (the safe side).
                elapsedMs() >= prefs.getLong(elapsedKey, Long.MAX_VALUE)
            }
        }

        internal companion object {
            const val PREFS = "swonal_motor_ownership"
            const val KEY_WRITTEN = "store_written"
            const val KEY_BOOT_ID = "uncertain_boot_id"
            const val KEY_ELAPSED = "uncertain_elapsed_ms"
            const val KEY_PENDING_BOOT_ID = "boot_work_pending_boot_id"
            const val KEY_PENDING_ELAPSED = "boot_work_pending_elapsed_ms"

            /**
             * Whether a store that loaded [loadedKeys] keys can't be trusted. [readFile] returns the
             * file's text, null if there is no file, and throws if it exists but can't be read.
             */
            fun unreadable(loadedKeys: Int, readFile: () -> String?): Boolean {
                if (loadedKeys > 0) return false
                val text = try {
                    readFile()
                } catch (e: java.io.IOException) {
                    return true
                } ?: return false
                return !isEmptyMapXml(text)
            }

            /** An empty map as SharedPreferences writes it (`<map />` after the XML declaration). */
            fun isEmptyMapXml(text: String): Boolean {
                var body = text.trim()
                if (body.startsWith("<?xml")) {
                    val end = body.indexOf("?>")
                    if (end < 0) return false
                    body = body.substring(end + 2).trim()
                }
                return body == "<map />" || body == "<map/>" || body == "<map></map>"
            }

            /** What a path is: there, confirmed absent (`ENOENT`), or unknown (any other error). */
            enum class PathState { PRESENT, ABSENT, UNKNOWN }

            /**
             * The text of [primary], else of [backup], or null only when both are confirmed absent.
             * A path whose state can't be told (an inaccessible directory, say) throws, as an
             * unreadable file does: [unreadable] then counts the store as uncertain.
             */
            fun fileText(
                primary: String,
                backup: String,
                state: (String) -> PathState,
                read: (String) -> String
            ): String? {
                for (path in listOf(primary, backup)) {
                    when (state(path)) {
                        PathState.PRESENT -> return read(path)
                        PathState.ABSENT -> Unit
                        PathState.UNKNOWN -> throw java.io.IOException("Can't tell whether $path exists")
                    }
                }
                return null
            }

            /**
             * `stat` the path. Not [java.io.File.exists]: on Android 6 it returns false for every
             * failure, so an inaccessible directory would read as "no file".
             */
            fun pathState(path: String): PathState =
                try {
                    android.system.Os.stat(path)
                    PathState.PRESENT
                } catch (e: android.system.ErrnoException) {
                    if (e.errno == android.system.OsConstants.ENOENT) PathState.ABSENT else PathState.UNKNOWN
                }

            /** The file's text (or its backup's), null only if both are confirmed absent ([fileText]). */
            fun prefsFileText(context: Context): () -> String? = {
                val dir = java.io.File(context.applicationInfo.dataDir, "shared_prefs")
                fileText(
                    primary = java.io.File(dir, "$PREFS.xml").path,
                    backup = java.io.File(dir, "$PREFS.xml.bak").path,
                    state = ::pathState,
                    read = { java.io.File(it).readText() }
                )
            }
        }
    }

    companion object {
        /** Shown when [mark] refused a change because the record couldn't be saved. */
        const val MARKER_NOT_SAVED_MESSAGE =
            "Swonal couldn't save a safety record to storage, so it didn't change Stock Tonal state. " +
                "Check free storage and try again."
    }
}
