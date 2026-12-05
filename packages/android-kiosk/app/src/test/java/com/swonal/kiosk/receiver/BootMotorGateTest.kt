package com.swonal.kiosk.receiver

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BootMotorGateTest {

    @Test
    fun `stock handoff is allowed until boot work starts and again once it ends`() {
        val gate = BootMotorGate()
        assertTrue(gate.stockHandoffAllowed())
        gate.begin()
        assertFalse(gate.stockHandoffAllowed())
        gate.runBootWork { assertFalse(gate.stockHandoffAllowed()) }
        assertTrue(gate.stockHandoffAllowed())
    }

    @Test
    fun `launch motor settings wait for the boot handoff`() {
        val gate = BootMotorGate()
        assertTrue(gate.launchMotorSettingsAllowed())
        gate.begin()
        assertFalse(gate.launchMotorSettingsAllowed())
        gate.runBootWork { assertFalse(gate.launchMotorSettingsAllowed()) }
        assertTrue(gate.launchMotorSettingsAllowed())
    }

    @Test
    fun `a boot sequence that throws still reopens the gate`() {
        val gate = BootMotorGate()
        gate.begin()
        assertThrows(IllegalStateException::class.java) {
            gate.runBootWork { throw IllegalStateException("su exploded") }
        }
        assertTrue(gate.stockHandoffAllowed())
    }

    @Test
    fun `runBootWork returns the block's value`() {
        val gate = BootMotorGate()
        gate.begin()
        assertEquals(42, gate.runBootWork { 42 })
    }

    @Test
    fun `refusal message tells the user to retry`() {
        assertTrue("again in a minute" in BootMotorGate.STOCK_HANDOFF_REFUSED_MESSAGE)
    }
}
