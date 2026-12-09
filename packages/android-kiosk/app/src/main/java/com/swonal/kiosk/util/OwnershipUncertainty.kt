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
 */
class OwnershipUncertainty(private val store: Store) {

    /** Where the "uncertain this boot" bit is kept across kiosk process restarts. */
    interface Store {
        fun loadUncertainThisBoot(): Boolean
        fun saveUncertainThisBoot(uncertain: Boolean)
    }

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
                if (inFlight == 0 && ambiguous == false) store.saveUncertainThisBoot(false)
            }
        }
    }

    private val lock = Any()
    private var inFlight = 0

    /** Loaded on first use: an earlier process's change this boot may still land. */
    private var ambiguous: Boolean? = null

    private fun loadedAmbiguous(): Boolean =
        ambiguous ?: store.loadUncertainThisBoot().also { ambiguous = it }

    /** Records a change as started, persisted before it runs (so a crash mid-change keeps it). */
    fun begin(): Change = synchronized(lock) {
        val wasSet = inFlight > 0 || loadedAmbiguous()
        inFlight++
        if (!wasSet) store.saveUncertainThisBoot(true)
        Change()
    }

    fun isUncertain(): Boolean = synchronized(lock) { inFlight > 0 || loadedAmbiguous() }

    /** For a process that holds nothing on disk (tests, before the app sets the real store). */
    class InMemoryStore : Store {
        @Volatile var uncertain = false
        override fun loadUncertainThisBoot() = uncertain
        override fun saveUncertainThisBoot(uncertain: Boolean) {
            this.uncertain = uncertain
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

        override fun saveUncertainThisBoot(uncertain: Boolean) {
            if (uncertain) {
                prefs.edit()
                    .putString(KEY_BOOT_ID, DevicePower.bootId() ?: "")
                    .putLong(KEY_ELAPSED, SystemClock.elapsedRealtime())
                    .commit()
            } else {
                prefs.edit().clear().commit()
            }
        }

        private companion object {
            const val PREFS = "swonal_motor_ownership"
            const val KEY_BOOT_ID = "uncertain_boot_id"
            const val KEY_ELAPSED = "uncertain_elapsed_ms"
        }
    }
}
