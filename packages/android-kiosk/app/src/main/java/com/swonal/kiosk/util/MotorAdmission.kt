package com.swonal.kiosk.util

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
 */
object MotorAdmission {
    enum class Refusal(val message: String) {
        POWER_ATTEMPT_RUNNING(StockTonalControl.POWER_ATTEMPT_RUNNING_MESSAGE),
        OWNERSHIP_CHANGE_RUNNING(StockTonalControl.ALREADY_CHANGING_MESSAGE)
    }

    private val lock = Any()

    /** Admits a Restart / Shut Down attempt (sets [DevicePower.actionInProgress]), or says why not. */
    fun tryAdmitPowerAction(): Refusal? = synchronized(lock) {
        when {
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
