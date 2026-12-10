package com.swonal.kiosk.util

import java.util.concurrent.atomic.AtomicBoolean

/**
 * The one admission guard for the two kiosk operations that must never overlap: a Restart / Shut
 * Down attempt ([DevicePower.actionInProgress]) and a change of who owns the motor
 * ([StockTonalControl.ownershipChangeInProgress]: the Disable Stock Tonal toggle, or a hand-off to
 * stock Tonal from the kiosk UI or its local API). Both are admitted under one lock, only while
 * neither is running, so whichever starts first refuses the other: a Stock Tonal change refuses a
 * power attempt before it asks for the maintenance lock, and a power attempt refuses a Stock Tonal
 * change until it is over (or, once its command was sent, until the reboot).
 *
 * Releasing needs no lock: each operation clears its own flag when it ends.
 *
 * Until [DevicePower.restoreLockedUntilReboot] has run in this process (off the main thread, see
 * [DevicePower.restoreAtStartup]), a Stock Tonal change and a Restart / Shut Down are refused: a
 * pending Restart / Shut Down from an earlier kiosk process may not be restored yet, and the
 * embedded API can take requests before the activity that restores it opens.
 */
object MotorAdmission {
    enum class Refusal(val message: String) {
        POWER_ATTEMPT_RUNNING(StockTonalControl.POWER_ATTEMPT_RUNNING_MESSAGE),
        OWNERSHIP_CHANGE_RUNNING(StockTonalControl.ALREADY_CHANGING_MESSAGE),
        POWER_STATE_NOT_RESTORED(POWER_STATE_NOT_RESTORED_MESSAGE)
    }

    /** Set by [DevicePower.restoreLockedUntilReboot] once it has run in this process. */
    val powerStateRestored = AtomicBoolean(false)

    private val lock = Any()

    /** Admits a Restart / Shut Down attempt (sets [DevicePower.actionInProgress]), or says why not. */
    /**
     * Whether a Restart / Shut Down attempt is running (a first attempt or a retry), process-wide.
     * While it is, nothing else writes the maintenance lock: the lock keeper doesn't start
     * ([LockKeeper]), even from a recreated activity.
     */
    fun powerAttemptLive(): Boolean = DevicePower.primaryInFlight.get() || DevicePower.retryInFlight.get()

    fun tryAdmitPowerAction(): Refusal? = synchronized(lock) {
        when {
            // The startup restore runs off the main thread: until it's done, a pending Restart /
            // Shut Down from an earlier kiosk process may not be known yet.
            !powerStateRestored.get() -> Refusal.POWER_STATE_NOT_RESTORED
            DevicePower.actionInProgress.get() -> Refusal.POWER_ATTEMPT_RUNNING
            StockTonalControl.ownershipChangeInProgress.get() -> Refusal.OWNERSHIP_CHANGE_RUNNING
            else -> {
                DevicePower.actionInProgress.set(true)
                null
            }
        }
    }

    /**
     * Admits a change of motor owner (sets [StockTonalControl.ownershipChangeInProgress]; clear it
     * with [StockTonalControl.releaseOwnershipChange]), or says why not.
     */
    fun tryAdmitOwnershipChange(): Refusal? = synchronized(lock) {
        when {
            !powerStateRestored.get() -> Refusal.POWER_STATE_NOT_RESTORED
            StockTonalControl.ownershipChangeInProgress.get() -> Refusal.OWNERSHIP_CHANGE_RUNNING
            DevicePower.actionInProgress.get() -> Refusal.POWER_ATTEMPT_RUNNING
            else -> {
                StockTonalControl.ownershipChangeInProgress.set(true)
                null
            }
        }
    }

    /** Shown when a Restart / Shut Down tap is refused because a Stock Tonal change is running. */
    fun powerRefusedForOwnershipChange(failureVerb: String): String =
        "Wait for the Stock Tonal change to finish before you $failureVerb"
}

/** Shown when a Stock Tonal change comes in before the kiosk restored its Restart / Shut Down state. */
const val POWER_STATE_NOT_RESTORED_MESSAGE = "Swonal is still starting up. Try the Stock Tonal change again in a moment."

/** Shown when a Restart / Shut Down is tapped before the kiosk restored its Restart / Shut Down state. */
const val POWER_ACTION_NOT_RESTORED_MESSAGE = "Swonal is still starting up. Try again in a moment."
