package com.swonal.kiosk.util

import com.swonal.kiosk.util.PowerActionLockPolicy.LockAnswer
import com.swonal.kiosk.util.PowerActionLockPolicy.Outcome
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A Restart / Shut Down retried while locked until reboot: the lock keeper
 * ([PowerActionLockPolicy.keepLocked], as `DevicePower.keepLockedUntilReboot` runs it) is running
 * when the attempt starts. The attempt stops it before its own first lock request, so every lock
 * reply the kiosk gets during the attempt is the attempt's own, and an error refuses.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KeeperDuringAttemptTest {

    @Test
    fun `a retry stops the keeper before its first request, so the daemon's error reaches the attempt and refuses`() = runTest {
        // Who sent each request, in order ("keeper" / "attempt" go as the URL), and the attempt's start.
        val wire = ArrayList<String>()
        // A daemon that answers every lock request with an error, after 300 ms.
        val channel = LockChannel { who, _ ->
            wire += who
            delay(300L)
            LockChannel.Sent(LockAnswer.ERROR, abandoned = false)
        }
        val keeper = launch { PowerActionLockPolicy.keepLocked { channel.request("keeper", locked = true) } }
        try {
            // The keeper has been running; one of its requests is out when the retry is tapped.
            advanceTimeBy(2_650L)
            val sentBefore = wire.size
            var stoppedAt = -1
            val outcome = PowerActionLockPolicy.resolveLock(
                action = DevicePower.Action.RESTART,
                stopKeeper = {
                    keeper.cancelAndJoin()
                    stoppedAt = wire.size
                },
                requestLock = { channel.request("attempt", locked = true) },
                swonalOwnsMotor = { true },
                weightReportedOn = { false },
                ownershipUncertain = { false },
                confirmation = RestartConfirmation { testScheduler.currentTime },
                nowMs = { testScheduler.currentTime },
                onAskToConfirmRestart = {},
                onRestartConfirmed = {}
            )
            assertTrue(sentBefore > 0, "the keeper ran before the attempt")
            assertEquals(sentBefore, stoppedAt, "the keeper stopped before the attempt's first request")
            assertEquals(listOf("attempt"), wire.drop(stoppedAt).distinct(), "only the attempt's requests during the attempt")
            assertEquals(Outcome.REFUSE, outcome)
        } finally {
            keeper.cancel()
        }
    }
}
