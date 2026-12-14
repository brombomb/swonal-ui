package com.swonal.kiosk.util

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class MotorAdmissionTest {
    @BeforeEach
    fun setUp() = reset()

    @AfterEach
    fun tearDown() = reset()

    private fun reset() {
        DevicePower.actionInProgress.set(false)
        StockTonalControl.releaseOwnershipChange()
        MotorAdmission.powerStateRestored.set(true)
        MotorAdmission.liftStartupGate()
        MotorAdmission.betweenUpdateRefusalReadsForTest = null
    }

    @Test
    fun `a hand-off request before the pending Restart state is restored is refused`() {
        // The embedded API can take a request before the activity restores it at startup.
        MotorAdmission.powerStateRestored.set(false)
        assertEquals(POWER_STATE_NOT_RESTORED_MESSAGE, StockTonalControl.tryClaimOwnershipChange())
        assertFalse(StockTonalControl.ownershipChangeInProgress.get())
        MotorAdmission.powerStateRestored.set(true)
        assertNull(StockTonalControl.tryClaimOwnershipChange())
    }

    @Test
    fun `a Stock Tonal change started first refuses a power attempt`() {
        assertNull(StockTonalControl.tryClaimOwnershipChange())
        assertEquals(MotorAdmission.Refusal.OWNERSHIP_CHANGE_RUNNING, MotorAdmission.tryAdmitPowerAction())
        // Refused without taking the power flag, so nothing asks for the maintenance lock.
        assertFalse(DevicePower.actionInProgress.get())
        StockTonalControl.releaseOwnershipChange()
        assertNull(MotorAdmission.tryAdmitPowerAction())
        assertTrue(DevicePower.actionInProgress.get())
    }

    @Test
    fun `a power attempt started first refuses a Stock Tonal change`() {
        assertNull(MotorAdmission.tryAdmitPowerAction())
        assertEquals(StockTonalControl.POWER_ATTEMPT_RUNNING_MESSAGE, StockTonalControl.tryClaimOwnershipChange())
        assertFalse(StockTonalControl.ownershipChangeInProgress.get())
        assertEquals(MotorAdmission.Refusal.POWER_ATTEMPT_RUNNING, MotorAdmission.tryAdmitPowerAction())
    }

    @Test
    fun `only one Stock Tonal change at a time`() {
        assertNull(StockTonalControl.tryClaimOwnershipChange())
        assertEquals(StockTonalControl.ALREADY_CHANGING_MESSAGE, StockTonalControl.tryClaimOwnershipChange())
    }

    @Test
    fun `racing admissions never both get in`() {
        repeat(2_000) {
            reset()
            val power = arrayOfNulls<MotorAdmission.Refusal>(1)
            val stock = arrayOfNulls<String>(1)
            val a = Thread { power[0] = MotorAdmission.tryAdmitPowerAction() }
            val b = Thread { stock[0] = StockTonalControl.tryClaimOwnershipChange() }
            a.start(); b.start(); a.join(); b.join()
            assertTrue(power[0] != null || stock[0] != null, "both admitted")
            assertTrue(power[0] == null || stock[0] == null, "both refused")
        }
    }

    @Test
    fun `a Restart or Shut Down before the startup restore is done is refused`() {
        // The restore runs off the main thread: a pending attempt from an earlier process may not be known yet.
        MotorAdmission.powerStateRestored.set(false)
        assertEquals(MotorAdmission.Refusal.POWER_STATE_NOT_RESTORED, MotorAdmission.tryAdmitPowerAction())
        assertFalse(DevicePower.actionInProgress.get())
        MotorAdmission.powerStateRestored.set(true)
        assertNull(MotorAdmission.tryAdmitPowerAction())
        assertTrue(DevicePower.actionInProgress.get())
    }

    @Test
    fun `an update while the startup restore is being applied is refused, and allowed once it is`() {
        // Installed when the process starts, before anything takes input.
        MotorAdmission.installStartupGate()
        assertEquals(UPDATE_BEFORE_RESTORE_MESSAGE, MotorAdmission.updateRefusal())
        // Nothing was pending: lifted.
        MotorAdmission.liftStartupGate()
        assertNull(MotorAdmission.updateRefusal())
        // A pending Restart / Shut Down was restored: actionInProgress refuses from here.
        DevicePower.actionInProgress.set(true)
        assertEquals("Tonal is restarting or shutting down", MotorAdmission.updateRefusal())
    }

    @Test
    fun `an update checked while the restore applies a pending power action never sees neither`() {
        MotorAdmission.installStartupGate()
        // Between the update's two reads, the restore finds a pending Restart / Shut Down (sets
        // actionInProgress) and MainActivity lifts the gate.
        MotorAdmission.betweenUpdateRefusalReadsForTest = {
            DevicePower.actionInProgress.set(true)
            MotorAdmission.liftStartupGate()
        }
        assertEquals("Tonal is restarting or shutting down", MotorAdmission.updateRefusal())
    }

    @Test
    fun `no Restart or Shut Down attempt starts before startup applied a restored hold, a retry included`() {
        MotorAdmission.installStartupGate()
        // The restore found a pending Restart / Shut Down: locked until reboot (a retry from here),
        // but MainActivity hasn't applied it yet.
        DevicePower.lockedUntilReboot.set(true)
        DevicePower.actionInProgress.set(true)
        try {
            assertEquals(POWER_ACTION_NOT_RESTORED_MESSAGE, MotorAdmission.powerTapRefusal())
            MotorAdmission.liftStartupGate()
            assertNull(MotorAdmission.powerTapRefusal(), "applied: the retry may start")
        } finally {
            DevicePower.lockedUntilReboot.set(false)
        }
    }
}
