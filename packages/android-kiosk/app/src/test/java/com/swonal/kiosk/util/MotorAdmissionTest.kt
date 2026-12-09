package com.swonal.kiosk.util

import com.swonal.kiosk.receiver.StockServiceState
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
        StockTonalControl.resetOwnershipUnsettledForTest()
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
    fun `an unsettled change keeps ownership untrusted until a live check reads its target`() {
        assertFalse(StockTonalControl.ownershipUnsettledAfter(StockServiceState.DISABLED))
        // A hand-off to stock (enable) that timed out: a check still reading disabled can't trust it.
        StockTonalControl.markOwnershipUnsettled(StockServiceState.ENABLED)
        assertTrue(StockTonalControl.ownershipUnsettledAfter(StockServiceState.DISABLED))
        assertTrue(StockTonalControl.ownershipUnsettledAfter(StockServiceState.UNKNOWN))
        assertFalse(StockTonalControl.ownershipUnsettledAfter(StockServiceState.ENABLED))
        assertFalse(StockTonalControl.ownershipUnsettledAfter(StockServiceState.DISABLED))
    }

    @Test
    fun `two unsettled changes heading opposite ways never settle from a check`() {
        StockTonalControl.markOwnershipUnsettled(StockServiceState.DISABLED)
        StockTonalControl.markOwnershipUnsettled(StockServiceState.ENABLED)
        assertTrue(StockTonalControl.ownershipUnsettledAfter(StockServiceState.ENABLED))
        assertTrue(StockTonalControl.ownershipUnsettledAfter(StockServiceState.DISABLED))
    }
}
