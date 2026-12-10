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
import org.junit.jupiter.api.Assertions.assertFalse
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

    @Test
    fun `a recreated activity can't restart the keeper while a retry is live, so the daemon's error still refuses`() = runTest {
        val wire = ArrayList<String>()
        val channel = LockChannel { who, _ ->
            wire += who
            delay(300L)
            LockChannel.Sent(LockAnswer.ERROR, abandoned = false)
        }
        // Startup restored a pending-power record, so the keeper runs (as DevicePower runs it).
        val keeper = LockKeeper(backgroundScope, locked = { true })
        assertTrue(keeper.start { channel.request("keeper", locked = true) })
        advanceTimeBy(2_650L)
        // The lifter retries: runPowerAction marks the attempt live, process-wide.
        DevicePower.retryInFlight.set(true)
        try {
            var stoppedAt = -1
            var recreatedStarted = true
            var recreatedLater = true
            val outcome = PowerActionLockPolicy.resolveLock(
                action = DevicePower.Action.RESTART,
                stopKeeper = {
                    keeper.stop()
                    stoppedAt = wire.size
                    // The activity is recreated now: its startup asks for the keeper again.
                    recreatedStarted = keeper.start { channel.request("recreated keeper", locked = true) }
                },
                requestLock = {
                    // And again while the attempt's request is out.
                    recreatedLater = keeper.start { channel.request("recreated keeper", locked = true) }
                    channel.request("attempt", locked = true)
                },
                swonalOwnsMotor = { true },
                weightReportedOn = { false },
                ownershipUncertain = { false },
                confirmation = RestartConfirmation { testScheduler.currentTime },
                nowMs = { testScheduler.currentTime },
                onAskToConfirmRestart = {},
                onRestartConfirmed = {}
            )
            advanceTimeBy(10_000L)
            assertFalse(recreatedStarted, "the keeper doesn't start while the attempt is live")
            assertFalse(recreatedLater, "the keeper doesn't start while the attempt is live")
            assertEquals(listOf("attempt"), wire.drop(stoppedAt).distinct(), "the attempt is the only lock writer")
            assertEquals(Outcome.REFUSE, outcome)
            // Once the attempt ends, the keeper may start again.
            DevicePower.retryInFlight.set(false)
            assertTrue(keeper.start { channel.request("keeper", locked = true) })
        } finally {
            DevicePower.retryInFlight.set(false)
            keeper.stop()
        }
    }
}
