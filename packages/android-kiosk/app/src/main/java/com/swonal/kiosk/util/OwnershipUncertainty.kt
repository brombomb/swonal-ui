package com.swonal.kiosk.util

import android.content.Context
import android.os.SystemClock

/**
 * The one process-wide record of whether who owns the motor may have changed this boot without
 * the kiosk being sure how. It is sticky for the boot: [mark] durably records the current boot
 * before any command or request that can change the owner (the Disable Stock Tonal toggle, a
 * hand-off to stock Tonal and its fallbacks), and after a boot hook motor command whose outcome
 * wasn't definitive. Nothing clears it during the boot. A record from another boot simply means
 * "not uncertain": it is never deleted, only overwritten by the next [mark].
 *
 * While it is set, the Restart that goes ahead without the daemon's answer is refused (see
 * [PowerActionLockPolicy.resolveLock]): the lifter is sent to the power switch on the back of the
 * Tonal. Paths where the daemon answers don't look at it.
 *
 * Store access is serialized behind one lock and happens on Dispatchers.IO: [load] once at
 * startup, [mark] before each change. [isUncertain] reads memory only, never blocks, and reports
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
    }

    /** The record couldn't be saved before an ownership change, so the change wasn't started. */
    class MarkerNotSavedException : IllegalStateException(MARKER_NOT_SAVED_MESSAGE)

    /** Serializes every store access, so a [load] can't overwrite what a concurrent [mark] set. */
    private val storeLock = Any()

    /** Null until [load] or [mark]: an earlier process's change this boot may count. */
    @Volatile
    private var uncertain: Boolean? = null

    /** Reads the record. Call once at startup, on Dispatchers.IO; later calls do nothing. */
    fun load() {
        synchronized(storeLock) {
            if (uncertain == null) uncertain = store.markedThisBoot()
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

    /** Memory only, never blocks: uncertain once marked this boot, or before [load]. */
    fun isUncertain(): Boolean = uncertain != false

    /** For a process that holds nothing on disk (tests, before the app sets the real store). */
    class InMemoryStore : Store {
        /** This boot's ID, and the one the record holds (null: no record). */
        @Volatile var currentBoot = "boot-1"
        @Volatile var recordedBoot: String? = null

        /** Tests: every save fails (nothing is written). */
        @Volatile var failSaves = false

        @Volatile var loads = 0

        override fun markedThisBoot(): Boolean {
            loads++
            return recordedBoot == currentBoot
        }

        override fun markThisBoot(): Boolean {
            if (failSaves) return false
            recordedBoot = currentBoot
            return true
        }
    }

    /** SharedPreferences, tied to this boot like [DevicePower]'s locked-until-reboot marker. */
    class BootScopedPrefsStore(context: Context) : Store {
        private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        override fun markedThisBoot(): Boolean {
            if (!prefs.contains(KEY_ELAPSED)) return false
            val storedBootId = prefs.getString(KEY_BOOT_ID, "").orEmpty()
            val currentBootId = DevicePower.bootId()
            return if (storedBootId.isNotEmpty() && currentBootId != null) {
                storedBootId == currentBootId
            } else {
                // Uptime only grows within a boot; unsure means same boot (the safe side).
                SystemClock.elapsedRealtime() >= prefs.getLong(KEY_ELAPSED, Long.MAX_VALUE)
            }
        }

        override fun markThisBoot(): Boolean =
            prefs.edit()
                .putString(KEY_BOOT_ID, DevicePower.bootId() ?: "")
                .putLong(KEY_ELAPSED, SystemClock.elapsedRealtime())
                .commit()

        private companion object {
            const val PREFS = "swonal_motor_ownership"
            const val KEY_BOOT_ID = "uncertain_boot_id"
            const val KEY_ELAPSED = "uncertain_elapsed_ms"
        }
    }

    companion object {
        /** Shown when [mark] refused a change because the record couldn't be saved. */
        const val MARKER_NOT_SAVED_MESSAGE =
            "Swonal couldn't save a safety record to storage, so it didn't change Stock Tonal state. " +
                "Check free storage and try again."
    }
}
