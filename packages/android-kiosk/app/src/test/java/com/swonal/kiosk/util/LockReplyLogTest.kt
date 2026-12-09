package com.swonal.kiosk.util

import com.swonal.kiosk.util.PowerActionLockPolicy.LockAnswer
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LockReplyLogTest {
    @Test
    fun `only replies since the mark count, and no answer isn't a reply`() = runTest {
        val log = LockReplyLog()
        log.record { LockAnswer.ERROR }
        val mark = log.mark()
        assertNull(log.replySince(mark))
        log.record { LockAnswer.NO_ANSWER }
        assertNull(log.replySince(mark))
        log.record { LockAnswer.ACKNOWLEDGED }
        assertEquals(LockAnswer.ACKNOWLEDGED, log.replySince(mark))
    }

    @Test
    fun `an error since the mark wins over any acknowledgement, before or after it`() = runTest {
        val log = LockReplyLog()
        val mark = log.mark()
        log.record { LockAnswer.ERROR }
        log.record { LockAnswer.ACKNOWLEDGED }
        assertEquals(LockAnswer.ERROR, log.replySince(mark))
        val later = log.mark()
        log.record { LockAnswer.ACKNOWLEDGED }
        assertEquals(LockAnswer.ACKNOWLEDGED, log.replySince(later), "an error before the mark doesn't count")
        log.record { LockAnswer.ERROR }
        assertEquals(LockAnswer.ERROR, log.replySince(later))
    }

    @Test
    fun `waiting for requests still out returns once they finish`() = runTest {
        val log = LockReplyLog()
        log.awaitNoneOut()
        val request = async { log.record { delay(3_000L); LockAnswer.NO_ANSWER } }
        runCurrent()
        val waiter = async { log.awaitNoneOut() }
        advanceTimeBy(2_999L)
        runCurrent()
        assertFalse(waiter.isCompleted)
        advanceTimeBy(2L)
        runCurrent()
        assertTrue(waiter.isCompleted)
        request.await()
    }
}
