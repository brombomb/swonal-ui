package com.swonal.kiosk.util

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DevicePowerWarningTest {

    @Test
    fun `power menu warning tells the user to let go of the handles`() {
        val warning = DevicePower.RETRACT_WARNING
        assertTrue(warning.contains("retract the cables"))
        assertTrue(warning.contains("Let go of the handles"))
        assertTrue(warning.contains("stand clear"))
    }

    @Test
    fun `restart and shut down toasts repeat the stand clear warning`() {
        for (action in DevicePower.Action.values()) {
            assertTrue(action.progressMessage.contains(DevicePower.STAND_CLEAR), action.name)
        }
    }

    @Test
    fun `shut down toast still says how to turn the Tonal back on`() {
        assertTrue(DevicePower.Action.SHUT_DOWN.progressMessage.endsWith("Press the power button to turn it back on."))
    }
}
