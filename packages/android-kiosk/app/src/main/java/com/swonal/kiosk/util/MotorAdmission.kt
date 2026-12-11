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

    private val startupGate = AtomicBoolean(false)

    /**
     * The startup gate: "a Restart / Shut Down from an earlier kiosk process may be pending".
     * Installed synchronously when the app process starts (SwonalApp.onCreate), before anything can
     * take input, and lifted ([liftStartupGate]) only once the startup restore's result has been
     * applied (MainActivity: the engage block and lock keeper are in place, or nothing was
     * pending). While it is installed, engaging weight (SwonalRepository.isEngageBlockedForPowerAction)
     * and starting an update ([updateRefusal]) are refused; WEIGHT OFF never is. If the restore
     * fails, it stays installed (fail closed).
     */
    fun installStartupGate() = startupGate.set(true)

    /** See [installStartupGate]. */
    fun liftStartupGate() = startupGate.set(false)

    fun startupGateInstalled(): Boolean = startupGate.get()

    /**
     * Why a Restart / Shut Down tap can't start an attempt at all yet, or null. Checked before
     * either kind of attempt (a first attempt, or a retry while locked until reboot): until startup
     * has applied the restored state (the engage block and lock keeper for a restored hold), no
     * attempt starts, so none sends a lock request ahead of it. A restored hold sets
     * `lockedUntilReboot` before the gate is lifted, so a retry is never let through by that alone.
     */
    fun powerTapRefusal(): String? = if (startupGate.get()) POWER_ACTION_NOT_RESTORED_MESSAGE else null

    /**
     * Why an app update can't take the motor maintenance lock now, or null. Called after the update
     * set its own flag (`AppUpdateManager.isUpdateInProgress`): a Restart / Shut Down sets its flag
     * before checking that one, so they can never both hold the lock.
     *
     * The startup gate is read first. The restore sets `actionInProgress` before the gate is lifted
     * (MainActivity lifts it only once the restore has completed), so a lifted gate means a restored
     * power action is already visible to the second read. The other order could miss both: the
     * update reads `actionInProgress` unset, the restore sets it and the gate is lifted, then the
     * update reads the gate lifted and goes ahead.
     */
    fun updateRefusal(): String? {
        val gated = startupGate.get()
        betweenUpdateRefusalReadsForTest?.invoke()
        val busy = DevicePower.actionInProgress.get()
        return when {
            busy -> "Tonal is restarting or shutting down"
            gated -> UPDATE_BEFORE_RESTORE_MESSAGE
            else -> null
        }
    }

    /** Tests only: runs between [updateRefusal]'s two reads, to force an interleaving there. */
    @Volatile
    internal var betweenUpdateRefusalReadsForTest: (() -> Unit)? = null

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

/** Shown when an update is started before the kiosk applied its startup Restart / Shut Down state. */
const val UPDATE_BEFORE_RESTORE_MESSAGE = "Swonal is still starting up. Try the update again in a moment."

/** Shown when weight is engaged before the kiosk applied its startup Restart / Shut Down state. */
const val ENGAGE_BEFORE_RESTORE_MESSAGE = "Swonal is still starting up, so weight stays off. Try again in a moment."

/**
 * Shown when the startup restore couldn't be applied at all: the startup gate stays installed, so
 * Restart / Shut Down, engaging and updates stay refused until Tonal is power-cycled.
 */
const val STARTUP_RESTORE_FAILED_MESSAGE =
    "Swonal couldn't finish restoring its Restart / Shut Down state, so weight and updates stay locked. " +
        "Use the power switch on the back of the Tonal."

/** Shown when a Restart / Shut Down is tapped before the kiosk restored its Restart / Shut Down state. */
const val POWER_ACTION_NOT_RESTORED_MESSAGE = "Swonal is still starting up. Try again in a moment."
