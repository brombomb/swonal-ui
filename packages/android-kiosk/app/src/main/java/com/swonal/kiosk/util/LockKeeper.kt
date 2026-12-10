package com.swonal.kiosk.util

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The locked-until-reboot lock keeper ([DevicePower.keepLockedUntilReboot]): while [locked], keeps
 * re-asserting the daemon maintenance lock, every [PowerActionLockPolicy.LOCK_KEEP_RETRY_MS] until
 * the daemon acknowledges, then every [PowerActionLockPolicy.LOCK_KEEP_ACKNOWLEDGED_MS].
 *
 * It never starts while a Restart / Shut Down attempt is live ([attemptLive], one process-wide
 * check): the attempt is then the only lock writer, so every lock reply during it is the attempt's
 * own (an error refuses). That holds across activity recreation: a recreated activity's startup asks
 * for the keeper again and is turned away; the attempt restarts the keeper itself when it ends.
 * Main thread only.
 */
class LockKeeper(
    private val scope: CoroutineScope,
    private val locked: () -> Boolean,
    private val attemptLive: () -> Boolean = { MotorAdmission.powerAttemptLive() }
) {
    private var job: Job? = null

    /** Starts the keeper unless an attempt is live. Returns whether it is running. */
    fun start(request: suspend () -> PowerActionLockPolicy.LockAnswer): Boolean {
        if (attemptLive()) return false
        if (job?.isActive == true) return true
        job = scope.launch {
            while (locked()) {
                val answer = request()
                delay(
                    if (answer == PowerActionLockPolicy.LockAnswer.ACKNOWLEDGED) {
                        PowerActionLockPolicy.LOCK_KEEP_ACKNOWLEDGED_MS
                    } else {
                        PowerActionLockPolicy.LOCK_KEEP_RETRY_MS
                    }
                )
            }
        }
        return true
    }

    /** Stops the keeper and waits for any lock request it has in flight. */
    suspend fun stop() {
        job?.cancelAndJoin()
        job = null
    }
}
