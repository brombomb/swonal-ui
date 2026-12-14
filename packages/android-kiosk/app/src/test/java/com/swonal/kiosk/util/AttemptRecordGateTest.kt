package com.swonal.kiosk.util

import com.swonal.kiosk.util.PendingPowerRecord.Phase
import com.swonal.kiosk.util.PowerActionLockPolicy.AttemptRecord
import com.swonal.kiosk.util.PowerActionLockPolicy.BeforeCommand
import com.swonal.kiosk.util.PowerActionLockPolicy.LockAnswer
import com.swonal.kiosk.util.PowerActionLockPolicy.UntilCommand
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * The dispatch gate: no command without a confirmed, durable DISPATCH_POSSIBLE record, on every
 * path, a retry while locked until reboot included. Wired as `MainActivity.runPowerAction` wires it:
 * [PowerActionLockPolicy.untilCommand] with an [AttemptRecord] over a real record file whose writes
 * go through [PendingPowerRecord.writeAtomically] (as `DevicePower`'s do).
 */
class AttemptRecordGateTest {

    private val url = "http://127.0.0.1:8765"

    /** The record on disk, and one attempt run through [PowerActionLockPolicy.untilCommand]. */
    private class Device(dir: java.io.File) {
        val file = SyncedRecordFile(dir) { it.sync() }
        val store = PendingPowerRecord.FileStore(file, bootId = { "boot-1" }, elapsedMs = { 1_000L })
        var clears = 0
        var dispatched = 0

        /** As `DevicePower.markLockedUntilReboot` / `clearLockedUntilReboot`. */
        fun attemptRecord(retryWhileLocked: Boolean) = AttemptRecord(
            retryWhileLocked = retryWhileLocked,
            write = { phase -> store.write(phase) },
            clear = { clears++; PendingPowerRecord.discard(store) }
        )

        fun failStorage() {
            file.sync = { throw java.io.SyncFailedException("sync failed") }
        }
    }

    private suspend fun run(
        device: Device,
        record: AttemptRecord,
        startWithConfirmOff: Boolean,
        weightPulseDuringPrepare: Boolean = false
    ): UntilCommand {
        // A silent daemon (the no-answer path listens to it until the command), which acknowledges
        // the confirm-off path's lock request right before the command.
        var atGate = false
        val channel = LockChannel { _, _ ->
            if (atGate) return@LockChannel LockChannel.Sent(LockAnswer.ACKNOWLEDGED, abandoned = false)
            delay(10_000L)
            LockChannel.Sent(LockAnswer.NO_ANSWER, abandoned = true)
        }
        var weightOnFrames = 0
        return PowerActionLockPolicy.untilCommand(
            startWithConfirmOff = startWithConfirmOff,
            stopKeeper = {},
            takeChannel = { channel.takeOwnership {} },
            requestLock = { owner -> owner.request(url, locked = true) },
            confirmOff = { PowerActionLockPolicy.OffConfirmation(WeightOffConfirmation.Result.CONFIRMED_OFF, weightOnFrames) },
            weightEngagedNow = { false },
            endpointChanged = { false },
            weightOnFrameSince = { mark -> weightOnFrames > mark },
            attemptWeightMark = 0,
            ownershipUncertain = { false },
            prepare = { record.prepare().also { if (weightPulseDuringPrepare) weightOnFrames++ } },
            recordDispatch = { record.recordDispatch().also { atGate = it } },
            undo = { record.undo() },
            dispatch = {
                record.dispatched()
                device.dispatched++
            }
        )
    }

    private fun assertRefused(expected: BeforeCommand, actual: UntilCommand) {
        assertTrue(actual is UntilCommand.Refused, "$actual")
        assertEquals(expected, (actual as UntilCommand.Refused).reason)
    }

    @Test
    fun `a failed rollback, then a confirm-off retry whose record syncs fail, doesn't dispatch and keeps the lock`(@TempDir dir: java.io.File) = runTest {
        val device = Device(dir)

        // A first attempt is refused right before the command, and its rollback can't clear PREPARING.
        val first = device.attemptRecord(retryWhileLocked = false)
        device.file.deleteFails = true
        assertRefused(BeforeCommand.REFUSE_WEIGHT_ON, run(device, first, startWithConfirmOff = true, weightPulseDuringPrepare = true))
        assertTrue(first.recordNotCleared)
        assertTrue(first.lockedUntilReboot, "the record is still on disk, so the lock is held")
        assertEquals(0, device.dispatched)

        // The lifter retries from the locked-until-reboot state; storage now fails every sync.
        device.failStorage()
        val retry = device.attemptRecord(retryWhileLocked = true)
        assertRefused(BeforeCommand.REFUSE_RECORD_NOT_SAVED, run(device, retry, startWithConfirmOff = true))
        assertEquals(0, device.dispatched, "no command without a saved DISPATCH_POSSIBLE record")
        assertTrue(retry.lockedUntilReboot, "the lock is held until reboot")
        // Only the first attempt's record is on disk: nothing claims a command may be running.
        assertEquals(Phase.PREPARING.name, device.store.read()?.phase)
    }

    @Test
    fun `a failed record sync on a first no-answer attempt doesn't dispatch, and holds the lock instead of rolling back`(@TempDir dir: java.io.File) = runTest {
        val device = Device(dir)
        device.failStorage()
        val record = device.attemptRecord(retryWhileLocked = false)
        assertRefused(BeforeCommand.REFUSE_RECORD_NOT_SAVED, run(device, record, startWithConfirmOff = false))
        assertEquals(0, device.dispatched)
        assertTrue(record.writeFailed)
        assertTrue(record.lockedUntilReboot, "failing storage: the lock is held until reboot")
        assertEquals(0, device.clears, "nothing is rolled back after a failed write")
    }

    @Test
    fun `a failed preparation sync on a confirm-off attempt refuses, even though the dispatch record would save`(@TempDir dir: java.io.File) = runTest {
        val device = Device(dir)
        val phasesWritten = ArrayList<Phase>()
        val record = AttemptRecord(
            retryWhileLocked = false,
            write = { phase ->
                phasesWritten += phase
                // Only the preparation write's sync fails; the dispatch record's would succeed.
                device.file.sync = if (phase == Phase.PREPARING) {
                    { throw java.io.SyncFailedException("sync failed") }
                } else {
                    { it.sync() }
                }
                device.store.write(phase)
            },
            clear = { device.clears++; PendingPowerRecord.discard(device.store) }
        )
        assertRefused(BeforeCommand.REFUSE_RECORD_NOT_SAVED, run(device, record, startWithConfirmOff = true))
        assertEquals(0, device.dispatched)
        assertEquals(listOf(Phase.PREPARING), phasesWritten, "the dispatch record is never written after a failed preparation write")
        assertTrue(record.writeFailed)
        assertTrue(record.lockedUntilReboot, "the lock is held until reboot, as for any failed record write")
        assertEquals(0, device.clears, "nothing is rolled back")
    }

    @Test
    fun `a failed dispatch-record sync on a confirm-off attempt doesn't dispatch either`(@TempDir dir: java.io.File) = runTest {
        val device = Device(dir)
        val record = device.attemptRecord(retryWhileLocked = false)
        val result = run(device, record, startWithConfirmOff = true).also { assertEquals(UntilCommand.Dispatched, it) }
        assertEquals(1, device.dispatched)
        assertEquals(Phase.DISPATCH_POSSIBLE.name, device.store.read()?.phase)
        assertFalse(record.writeFailed)

        // The same path with the dispatch record's sync failing.
        val dir2 = java.io.File(dir, "second").also { it.mkdirs() }
        val failing = Device(dir2)
        val failingRecord = AttemptRecord(
            retryWhileLocked = false,
            write = { phase ->
                if (phase == Phase.DISPATCH_POSSIBLE) failing.failStorage()
                failing.store.write(phase)
            },
            clear = { failing.clears++; PendingPowerRecord.discard(failing.store) }
        )
        assertRefused(BeforeCommand.REFUSE_RECORD_NOT_SAVED, run(failing, failingRecord, startWithConfirmOff = true))
        assertEquals(0, failing.dispatched)
        assertTrue(failingRecord.lockedUntilReboot)
        assertEquals(Phase.PREPARING.name, failing.store.read()?.phase, "the failed write put the previous record back")
        assertTrue(result is UntilCommand.Dispatched)
    }

    @Test
    fun `a rollback that succeeds after an earlier pass's failed one clears the warning, and the lock is released`() = runTest {
        var clears = 0
        val record = AttemptRecord(
            retryWhileLocked = false,
            write = { true },
            // The first clear fails (a late acknowledgement's pass), the next one succeeds.
            clear = { ++clears > 1 }
        )
        assertTrue(record.prepare())
        record.undo()
        assertTrue(record.recordNotCleared)
        assertTrue(record.lockedUntilReboot)
        assertTrue(record.prepare())
        record.undo()
        assertFalse(record.recordNotCleared, "no 'locked until reboot' warning while the lock is released")
        assertFalse(record.lockedUntilReboot)
    }
}
