package com.swonal.kiosk.util

import android.content.Context
import android.os.SystemClock

/**
 * The one process-wide record of whether who owns the motor may have changed without the kiosk
 * knowing how. Set before any root command or request that can change it (the Disable Stock Tonal
 * toggle, the boot hook's stock motor service commands, a hand-off to stock Tonal and its
 * fallbacks), and cleared only when that command finishes with a known result: an exit status seen,
 * or a definite reply. A timeout, a cancellation after it started, a crash, or an ambiguous reply
 * leaves it set until the next reboot (it is persisted for this boot), because the command may
 * still land. Never cleared because the state it was heading for is visible.
 *
 * While it is set, Restart and Shut Down are refused (see [PowerActionLockPolicy.resolveLock]): the
 * lifter is sent to the power switch on the back of the Tonal.
 *
 * The persisted state is read once, by [load] (on Dispatchers.IO at startup); until then it counts
 * as uncertain, and later checks use memory only. A change may start only once the record is on
 * disk: if it can't be saved, [begin] throws [MarkerNotSavedException] and the change must not run.
 * [onMarkerNotSaved] reports that (the app logs it).
 */
class OwnershipUncertainty(
    private val store: Store,
    private val onMarkerNotSaved: () -> Unit = {}
) {

    /** Where the "uncertain this boot" bit is kept across kiosk process restarts. */
    interface Store {
        fun loadUncertainThisBoot(): Boolean

        /** Returns whether it was written to disk. */
        fun saveUncertainThisBoot(uncertain: Boolean): Boolean
    }

    /** The record couldn't be saved before an ownership change, so the change wasn't started. */
    class MarkerNotSavedException : IllegalStateException(MARKER_NOT_SAVED_MESSAGE)

    /** One change in flight; [finish] it exactly once (later calls are ignored). */
    inner class Change internal constructor() {
        private var finished = false

        /** [known]: its result was seen. Otherwise the record stays set until reboot. */
        fun finish(known: Boolean) {
            synchronized(lock) {
                if (finished) return
                finished = true
                inFlight--
                if (!known) ambiguous = true
                // A clear that fails leaves the record on disk: the safe side.
                if (inFlight == 0 && ambiguous == false && store.saveUncertainThisBoot(false)) onDisk = false
            }
        }
    }

    private val lock = Any()
    private var inFlight = 0

    /** Null until [load]: an earlier process's change this boot may still land. */
    private var ambiguous: Boolean? = null

    /** Whether the store holds "uncertain" (so a new change needn't write it again). */
    private var onDisk = false

    /**
     * Reads the persisted state. Call once at startup, on Dispatchers.IO, before power actions are
     * available; later calls do nothing. Until it runs, [isUncertain] reports uncertain.
     */
    fun load() {
        if (synchronized(lock) { ambiguous != null }) return
        val persisted = store.loadUncertainThisBoot()
        synchronized(lock) {
            if (ambiguous == null) {
                ambiguous = persisted
                onDisk = persisted
            }
        }
    }

    /**
     * Records a change as started, on disk before it runs (so a crash mid-change keeps it). Off the
     * main thread. Throws [MarkerNotSavedException] if the record can't be saved: the change must
     * not start then, and this process stays uncertain until it restarts.
     */
    fun begin(): Change {
        load()
        synchronized(lock) {
            if (!onDisk) {
                if (!store.saveUncertainThisBoot(true)) {
                    ambiguous = true
                    onMarkerNotSaved()
                    throw MarkerNotSavedException()
                }
                onDisk = true
            }
            inFlight++
            return Change()
        }
    }

    /** Memory only: uncertain while a change runs, after an ambiguous one, or before [load]. */
    fun isUncertain(): Boolean = synchronized(lock) { inFlight > 0 || ambiguous != false }

    /** For a process that holds nothing on disk (tests, before the app sets the real store). */
    class InMemoryStore : Store {
        @Volatile var uncertain = false

        /** Tests: every save fails (nothing is written). */
        @Volatile var failSaves = false

        @Volatile var loads = 0
        override fun loadUncertainThisBoot(): Boolean {
            loads++
            return uncertain
        }
        override fun saveUncertainThisBoot(uncertain: Boolean): Boolean {
            if (failSaves) return false
            this.uncertain = uncertain
            return true
        }
    }

    /** SharedPreferences, tied to this boot like [DevicePower]'s locked-until-reboot marker. */
    class BootScopedPrefsStore(context: Context) : Store {
        private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        override fun loadUncertainThisBoot(): Boolean {
            if (!prefs.contains(KEY_ELAPSED)) return false
            val storedBootId = prefs.getString(KEY_BOOT_ID, "").orEmpty()
            val currentBootId = DevicePower.bootId()
            val sameBoot = if (storedBootId.isNotEmpty() && currentBootId != null) {
                storedBootId == currentBootId
            } else {
                // Uptime only grows within a boot; unsure means same boot (the safe side).
                SystemClock.elapsedRealtime() >= prefs.getLong(KEY_ELAPSED, Long.MAX_VALUE)
            }
            if (!sameBoot) prefs.edit().clear().commit()
            return sameBoot
        }

        override fun saveUncertainThisBoot(uncertain: Boolean): Boolean =
            if (uncertain) {
                prefs.edit()
                    .putString(KEY_BOOT_ID, DevicePower.bootId() ?: "")
                    .putLong(KEY_ELAPSED, SystemClock.elapsedRealtime())
                    .commit()
            } else {
                prefs.edit().clear().commit()
            }

        private companion object {
            const val PREFS = "swonal_motor_ownership"
            const val KEY_BOOT_ID = "uncertain_boot_id"
            const val KEY_ELAPSED = "uncertain_elapsed_ms"
        }
    }

    companion object {
        /** Shown when [begin] refused a change because the record couldn't be saved. */
        const val MARKER_NOT_SAVED_MESSAGE =
            "Swonal couldn't save a safety record to storage, so it didn't change Stock Tonal state. " +
                "Check free storage and try again. Until Tonal restarts, use its power switch to restart or shut down."
    }
}
