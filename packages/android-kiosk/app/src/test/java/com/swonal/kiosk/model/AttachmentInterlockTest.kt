package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class AttachmentInterlockTest {

    @Test
    fun `a skipped attachment refuses weight on until the daemon reports it`() {
        val lock = AttachmentInterlock()
        lock.onAttachmentSkipped("BAR", reported = "HANDLES")
        assertEquals("Select the bar attachment before turning the weight on.", lock.weightOnRefusal("HANDLES"))

        lock.onTelemetry("HANDLES")
        assertEquals("BAR", lock.required)

        lock.onTelemetry("bar")
        assertNull(lock.required)
        assertNull(lock.weightOnRefusal("HANDLES"))
    }

    @Test
    fun `nothing is required when the daemon already has the skipped attachment`() {
        val lock = AttachmentInterlock()
        lock.onAttachmentSkipped("HANDLES", reported = "HANDLES")
        assertNull(lock.required)
        assertNull(lock.weightOnRefusal("HANDLES"))
    }

    @Test
    fun `a later change replaces or clears the requirement`() {
        val lock = AttachmentInterlock()
        lock.onAttachmentSkipped("BAR", reported = "HANDLES")
        // Another skipped change: its own attachment is what's needed now.
        lock.onAttachmentSkipped("ROPE", reported = "HANDLES")
        assertEquals("ROPE", lock.required)
        // A skipped change to an exercise that is not in the library: nothing known to wait for.
        lock.onAttachmentSkipped(null, reported = "HANDLES")
        assertNull(lock.required)

        lock.onAttachmentSkipped("BAR", reported = "HANDLES")
        lock.clear()
        assertNull(lock.weightOnRefusal("HANDLES"))
    }

    @Test
    fun `the message names the attachment readably`() {
        val lock = AttachmentInterlock()
        lock.onAttachmentSkipped("ANKLE_STRAP", reported = "HANDLES")
        assertEquals("Select the ankle strap attachment before turning the weight on.", lock.weightOnRefusal("HANDLES"))
    }
}
