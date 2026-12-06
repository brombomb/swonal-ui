package com.swonal.kiosk.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RootBacklightIoTest {

    private fun ok(stdout: String) = BoundedShell.Result(0, stdout, "", timedOut = false)

    @Test
    fun `parses the node listing`() {
        val nodes = RootBacklightIo.parseListing(
            ok(
                "SWBL|/sys/class/leds/lcd-backlight/brightness|10|255\n" +
                    "SWBL|/sys/class/backlight/panel0/brightness||\n" +
                    "SWBL_END"
            )
        )
        assertEquals(
            listOf(
                BacklightNode("/sys/class/leds/lcd-backlight/brightness", 10, 255),
                BacklightNode("/sys/class/backlight/panel0/brightness", null, null)
            ),
            nodes
        )
        assertEquals(emptyList<BacklightNode>(), RootBacklightIo.parseListing(ok("SWBL_END")))
    }

    @Test
    fun `a failed, cut short or non-root listing is null, not empty`() {
        assertNull(RootBacklightIo.parseListing(BoundedShell.Result(1, "", "Permission denied", timedOut = false)))
        assertNull(RootBacklightIo.parseListing(BoundedShell.Result(-1, "SWBL_END", "", timedOut = true)))
        assertNull(RootBacklightIo.parseListing(ok("SWBL|/sys/class/leds/lcd-backlight/brightness|10|255")))
        assertNull(RootBacklightIo.parseListing(BoundedShell.Result(2, "SWBL_NOT_ROOT", "", timedOut = false)))
    }

    @Test
    fun `parses write and restore results`() {
        assertEquals(BacklightWrite(10, 0), RootBacklightIo.parseWrite(ok("SWBL|10|0")))
        assertEquals(BacklightWrite(null, null), RootBacklightIo.parseWrite(ok("SWBL||")))
        assertNull(RootBacklightIo.parseWrite(BoundedShell.Result(1, "SWBL|10|0", "", timedOut = false)))
        assertEquals(255, RootBacklightIo.parseRestore(ok("SWBL|255")))
        assertNull(RootBacklightIo.parseRestore(ok("")))
    }

    @Test
    fun `commands only take plain sysfs brightness paths and positive values`() {
        assertTrue(RootBacklightIo.isSafePath(BacklightOffPolicy.LED_BACKLIGHT))
        assertTrue(RootBacklightIo.isSafePath("/sys/class/backlight/panel-0.1/brightness"))
        assertFalse(RootBacklightIo.isSafePath("/sys/class/leds/x'; reboot; '/brightness"))
        assertFalse(RootBacklightIo.isSafePath("/sys/class/../../data/brightness"))
        assertFalse(RootBacklightIo.isSafePath("/data/local/tmp/brightness"))
        assertNull(RootBacklightIo.writeZeroCommand("/data/local/tmp/brightness"))
        assertNull(RootBacklightIo.restoreCommand(BacklightOffPolicy.LED_BACKLIGHT, 0))
    }

    @Test
    fun `commands refuse to run unless root and list both candidate kinds`() {
        val list = RootBacklightIo.listCommand()
        assertTrue(list.startsWith("if [ \"\$(id -u)\" != \"0\" ]"))
        assertTrue(list.contains(BacklightOffPolicy.LED_BACKLIGHT))
        assertTrue(list.contains(BacklightOffPolicy.BACKLIGHT_CLASS_GLOB))
        val restore = RootBacklightIo.restoreCommand(BacklightOffPolicy.LED_BACKLIGHT, 10)!!
        assertTrue(restore.contains("= 0 ]; then echo 10 >"), "restore writes only when the node reads 0")
    }

    @Test
    fun `io returns null when su fails and reads directly without root`() {
        val io = RootBacklightIo(
            su = { BoundedShell.Result(1, "", "denied", timedOut = false) },
            readFile = { "  42\n" }
        )
        assertNull(io.listNodes())
        assertNull(io.writeZero(BacklightOffPolicy.LED_BACKLIGHT))
        assertNull(io.restoreIfZero(BacklightOffPolicy.LED_BACKLIGHT, 10))
        assertEquals(42, io.readDirect(BacklightOffPolicy.LED_BACKLIGHT))
        val denied = RootBacklightIo(readFile = { throw java.io.IOException("EACCES") })
        assertNull(denied.readDirect(BacklightOffPolicy.LED_BACKLIGHT))
    }
}
