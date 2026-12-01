package com.swonal.kiosk.util

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DevicePowerWarningTest {

    @Test
    fun `power menu warning says Restart retracts the cables and to let go of the handles`() {
        val warning = DevicePower.RETRACT_WARNING
        assertTrue(warning.startsWith("Restart retracts the cables"))
        assertTrue(warning.contains("Let go of the handles"))
        assertTrue(warning.contains("stand clear"))
        // Shut Down didn't move the cables on the device: the warning must not claim it does.
        assertFalse(warning.contains("Shut Down"))
    }

    @Test
    fun `restart toast repeats the stand clear warning`() {
        assertTrue(DevicePower.Action.RESTART.progressMessage.contains(DevicePower.STAND_CLEAR))
    }

    @Test
    fun `shut down toast says the screen goes off, how to wake it, and that the motor stays powered`() {
        val msg = DevicePower.Action.SHUT_DOWN.progressMessage
        assertTrue(msg.startsWith("Shutting down the screen"))
        assertTrue(msg.contains("Tap it to turn it back on"))
        assertTrue(msg.contains("motor stays powered"))
        assertTrue(msg.contains("power switch"))
        assertFalse(msg.contains("Press the power button"))
        assertFalse(msg.contains(DevicePower.STAND_CLEAR))
    }
}
