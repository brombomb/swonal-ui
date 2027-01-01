package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class RestOverTest {
    @Test
    fun `it counts from when the rest ran out, also when that was noticed late`() {
        val rest = RestOver()
        assertNull(rest.seconds(0L))
        rest.ranOut(agoMs = 4_000L, nowMs = 10_000L)
        assertEquals(4, rest.seconds(10_000L))
        assertEquals(75, rest.seconds(81_400L))
        rest.end()
        assertNull(rest.seconds(90_000L))
    }
}
