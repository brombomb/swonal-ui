package com.swonal.kiosk.net

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class LaunchRestoreClaimTest {

    /** What an exercise pick, step change or workout start does: claim the next change request. */
    private fun pick(seq: AtomicLong): Long = seq.incrementAndGet()

    @Test
    fun `nothing else happening - launch claims the next change request and restores`() {
        val seq = AtomicLong(0L)
        val restored = AtomicBoolean(false)
        assertEquals(1L, LaunchRestoreClaim.claim(0L, seq, restored))
        assertEquals(1L, seq.get())
        assertTrue(restored.get())
    }

    @Test
    fun `an exercise pick made after launch looked - the pick wins and keeps its request`() {
        val seq = AtomicLong(0L)
        val restored = AtomicBoolean(false)
        val observed = seq.get()
        val pickRequest = pick(seq)
        assertNull(LaunchRestoreClaim.claim(observed, seq, restored))
        // The pick's own change is still the latest: launch never moved the counter
        assertEquals(pickRequest, seq.get())
    }

    @Test
    fun `a lifter switch that set the flag first - launch claims nothing and never moves the counter`() {
        val seq = AtomicLong(0L)
        val restored = AtomicBoolean(false)
        val observed = seq.get()
        restored.set(true) // the switch (a takeover that claims no change request)
        assertNull(LaunchRestoreClaim.claim(observed, seq, restored))
        assertEquals(0L, seq.get())
    }

    @Test
    fun `a pick right after launch claimed - launch's request is stale`() {
        val seq = AtomicLong(0L)
        val restored = AtomicBoolean(false)
        val claimed = LaunchRestoreClaim.claim(0L, seq, restored)!!
        pick(seq)
        assertNotEquals(claimed, seq.get())
    }

    @Test
    fun `a partner rotation that set the flag and claims its own request keeps its claim`() {
        // A server rotation sets the flag, reads the counter, then claims the next request after a refresh.
        // A launch restore in between must not move the counter and make that claim fail.
        val seq = AtomicLong(0L)
        val restored = AtomicBoolean(false)
        val observedByLaunch = seq.get()
        restored.set(true)
        val atRotation = seq.get()
        assertNull(LaunchRestoreClaim.claim(observedByLaunch, seq, restored))
        assertTrue(seq.compareAndSet(atRotation, atRotation + 1))
    }

    @Test
    fun `something newer moved the counter - launch gives up for good without moving it`() {
        val seq = AtomicLong(0L)
        val restored = AtomicBoolean(false)
        val observed = seq.get()
        seq.incrementAndGet()
        assertNull(LaunchRestoreClaim.claim(observed, seq, restored))
        assertEquals(1L, seq.get())
        assertTrue(restored.get())
    }

    @Test
    fun `two restores at once - exactly one claims`() {
        val seq = AtomicLong(0L)
        val restored = AtomicBoolean(false)
        // Both looked at request 0
        val first = LaunchRestoreClaim.claim(0L, seq, restored)
        val second = LaunchRestoreClaim.claim(0L, seq, restored)
        assertEquals(1L, first)
        assertNull(second)
        // The winner's request is still the latest
        assertEquals(1L, seq.get())
    }

    @Test
    fun `a claimed attempt that failed retryably gives its claim back, and the next attempt claims again`() {
        val seq = AtomicLong(0L)
        val base = AtomicLong(0L)
        val restored = AtomicBoolean(false)
        val takenOver = AtomicBoolean(false)
        val request = LaunchRestoreClaim.claim(base.get(), seq, restored)!!
        // NO_LINK: pending again, compared against its own request from now on
        assertTrue(LaunchRestoreClaim.retryable(nothingToSend = false, sent = MotorSend.NO_LINK))
        assertTrue(LaunchRestoreClaim.release(request, seq, base, restored, takenOver))
        assertFalse(restored.get())
        assertEquals(request, base.get())
        assertEquals(request + 1, LaunchRestoreClaim.claim(base.get(), seq, restored))
    }

    @Test
    fun `a failed attempt never gives its claim back after a takeover or a newer change`() {
        val seq = AtomicLong(0L)
        val base = AtomicLong(0L)
        val restored = AtomicBoolean(false)
        val takenOver = AtomicBoolean(false)
        val request = LaunchRestoreClaim.claim(0L, seq, restored)!!
        takenOver.set(true)
        assertFalse(LaunchRestoreClaim.release(request, seq, base, restored, takenOver))
        assertTrue(restored.get())

        val seq2 = AtomicLong(0L)
        val restored2 = AtomicBoolean(false)
        val request2 = LaunchRestoreClaim.claim(0L, seq2, restored2)!!
        pick(seq2)
        assertFalse(LaunchRestoreClaim.release(request2, seq2, AtomicLong(0L), restored2, AtomicBoolean(false)))
        assertTrue(restored2.get())
    }

    @Test
    fun `only a send that never went out is retryable`() {
        assertTrue(LaunchRestoreClaim.retryable(nothingToSend = false, sent = null))
        assertTrue(LaunchRestoreClaim.retryable(nothingToSend = false, sent = MotorSend.REFUSED))
        assertFalse(LaunchRestoreClaim.retryable(nothingToSend = false, sent = MotorSend.SENT))
        assertFalse(LaunchRestoreClaim.retryable(nothingToSend = true, sent = null))
    }
}
