package com.swonal.kiosk.util

import com.swonal.kiosk.util.WeightOffConfirmation.Result
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class WeightOffConfirmationTest {

    /** [offRun] defaults to [local]: every frame since the request reported off. */
    private fun eval(local: Long, engaged: Boolean, timedOut: Boolean, offRun: Long = local) =
        WeightOffConfirmation.evaluate(local, offRun, engaged, timedOut)

    @Test
    fun `cached or default off frames never confirm off`() {
        // No local telemetry since the request: keep waiting, then give up without confirming.
        assertNull(eval(local = 0, engaged = false, timedOut = false))
        assertEquals(Result.NO_RESPONSE, eval(local = 0, engaged = false, timedOut = true))
        // A couple of frames isn't enough either.
        assertNull(eval(local = 2, engaged = false, timedOut = false))
        assertEquals(Result.NO_RESPONSE, eval(local = 2, engaged = false, timedOut = true))
    }

    @Test
    fun `fresh off telemetry from the local daemon confirms off`() {
        assertEquals(Result.CONFIRMED_OFF, eval(local = 3, engaged = false, timedOut = false))
        assertEquals(Result.CONFIRMED_OFF, eval(local = 40, engaged = false, timedOut = true))
    }

    @Test
    fun `anything still reported engaged is never confirmed off`() {
        assertNull(eval(local = 30, engaged = true, timedOut = false))
        assertEquals(Result.STILL_ENGAGED, eval(local = 90, engaged = true, timedOut = true))
        assertEquals(Result.STILL_ENGAGED, eval(local = 0, engaged = true, timedOut = true))
    }

    @Test
    fun `only consecutive off frames received after the request count`() {
        // engaged, engaged, off: three fresh frames but only one off.
        assertNull(eval(local = 3, offRun = 1, engaged = false, timedOut = false))
        assertEquals(Result.NO_RESPONSE, eval(local = 3, offRun = 1, engaged = false, timedOut = true))
        // A long off run that started before the request: only the frames since count.
        assertNull(eval(local = 2, offRun = 50, engaged = false, timedOut = false))
        // Three off frames in a row after the request.
        assertEquals(Result.CONFIRMED_OFF, eval(local = 5, offRun = 3, engaged = false, timedOut = false))
    }
}
