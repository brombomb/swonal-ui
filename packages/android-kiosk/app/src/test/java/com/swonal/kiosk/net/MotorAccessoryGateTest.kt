package com.swonal.kiosk.net

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MotorAccessoryGateTest {

    private var engaged = false
    private val sent = mutableListOf<String>()
    private val gate = MotorAccessoryGate(canSendNow = { !engaged }, send = { sent += it })

    @Test
    fun `an automatic change goes out at once while resistance is off`() {
        gate.apply("BAR")
        assertEquals(listOf("BAR"), sent)
        assertNull(gate.pending)
        assertEquals("BAR", gate.target)
    }

    @Test
    fun `an automatic change waits while engaged and goes out once resistance is off`() {
        engaged = true
        gate.apply("ROPE")
        gate.flush()
        assertEquals(emptyList<String>(), sent)
        assertEquals("ROPE", gate.pending)

        engaged = false
        gate.flush()
        gate.flush()
        assertEquals(listOf("ROPE"), sent)
        assertNull(gate.pending)
    }

    @Test
    fun `a lifter's pick replaces a held-back change, so a later flush cannot undo it`() {
        engaged = true
        gate.apply("ROPE")
        gate.sendNow("BAR")
        engaged = false
        gate.flush()
        assertEquals(listOf("BAR"), sent)
        assertEquals("BAR", gate.target)
    }

    @Test
    fun `a lifter's pick goes out even while engaged`() {
        engaged = true
        gate.sendNow("BAR")
        assertEquals(listOf("BAR"), sent)
        assertNull(gate.pending)
    }

    @Test
    fun `the latest held-back change wins and target tracks it`() {
        engaged = true
        gate.apply("ROPE")
        gate.apply("BAR")
        assertEquals("BAR", gate.target)
        engaged = false
        gate.flush()
        assertEquals(listOf("BAR"), sent)
    }

    @Test
    fun `automatic sends need a fresh frame that says resistance is off`() {
        val now = 10_000L
        val fresh = MotorAccessoryGate.TELEMETRY_FRESH_MS
        assertTrue(MotorAccessoryGate.allowsAutomaticSend(authRequired = false, engaged = false, nowMs = now, lastFrameAtMs = now - 30))
        assertTrue(MotorAccessoryGate.allowsAutomaticSend(false, false, now, now - fresh))
        // No frame yet, a stale frame, or a clock that stepped back: weight state unknown, so wait.
        assertFalse(MotorAccessoryGate.allowsAutomaticSend(false, false, now, 0L))
        assertFalse(MotorAccessoryGate.allowsAutomaticSend(false, false, now, now - fresh - 1))
        assertFalse(MotorAccessoryGate.allowsAutomaticSend(false, false, now, now + 5_000))
        // Engaged or locked.
        assertFalse(MotorAccessoryGate.allowsAutomaticSend(false, true, now, now - 30))
        assertFalse(MotorAccessoryGate.allowsAutomaticSend(true, false, now, now - 30))
    }

    @Test
    fun `a change made before any telemetry is held until the first idle frame, not sent blind`() {
        var lastFrameAt = 0L
        var frameEngaged = false
        val sends = mutableListOf<String>()
        val g = MotorAccessoryGate(
            canSendNow = { MotorAccessoryGate.allowsAutomaticSend(false, frameEngaged, 5_000L, lastFrameAt) },
            send = { sends += it }
        )
        g.apply("HANDLES")
        assertEquals(emptyList<String>(), sends)

        // First frame says another client's set is under load: still held.
        lastFrameAt = 4_990L
        frameEngaged = true
        g.flush()
        assertEquals(emptyList<String>(), sends)

        frameEngaged = false
        g.flush()
        assertEquals(listOf("HANDLES"), sends)
    }

    @Test
    fun `a daemon that came back on its HANDLES boot default gets back what it had`() {
        gate.restoreAfterReconnect(reported = "HANDLES", lastSeen = "BAR")
        assertEquals(listOf("BAR"), sent)
        assertEquals("BAR", gate.target)

        // Under load the restore waits for resistance to be off, like any automatic change.
        engaged = true
        gate.restoreAfterReconnect(reported = "HANDLES", lastSeen = "ROPE")
        assertEquals("ROPE", gate.pending)
        engaged = false
        gate.flush()
        assertEquals(listOf("BAR", "ROPE"), sent)
    }

    @Test
    fun `a reconnect leaves the daemon alone unless it lost a non-default attachment`() {
        // Nothing seen before the link went away (first connect): hydration does the first send.
        gate.restoreAfterReconnect(reported = "HANDLES", lastSeen = null)
        // It had HANDLES anyway, or it still shows what it had, or another client moved it off HANDLES.
        gate.restoreAfterReconnect(reported = "HANDLES", lastSeen = "handles")
        gate.restoreAfterReconnect(reported = "BAR", lastSeen = "BAR")
        gate.restoreAfterReconnect(reported = "ROPE", lastSeen = "BAR")
        assertEquals(emptyList<String>(), sent)
    }

    @Test
    fun `a change this Kiosk is already holding wins over the restore`() {
        engaged = true
        gate.apply("ROPE")
        gate.restoreAfterReconnect(reported = "HANDLES", lastSeen = "BAR")
        assertEquals("ROPE", gate.pending)
        engaged = false
        gate.flush()
        assertEquals(listOf("ROPE"), sent)
    }

    @Test
    fun `a restore after a lifter's pick never brings back the value the pick replaced`() {
        gate.apply("ROPE")
        gate.sendNow("BAR")
        // The daemon restarted after the pick: it last reported BAR, so BAR goes back, not ROPE.
        gate.restoreAfterReconnect(reported = "HANDLES", lastSeen = "BAR")
        assertEquals(listOf("ROPE", "BAR", "BAR"), sent)
        assertEquals("BAR", gate.target)
    }

    @Test
    fun `engaging sends a held change first, even before fresh telemetry`() {
        engaged = true
        gate.apply("BAR")
        assertEquals(emptyList<String>(), sent)
        // The lifter engages once the earlier set is off; canSendNow may still be false (no fresh frame).
        gate.flushBeforeEngage()
        assertEquals(listOf("BAR"), sent)
        assertNull(gate.pending)
        gate.flush()
        gate.flushBeforeEngage()
        assertEquals(listOf("BAR"), sent)
    }

    @Test
    fun `a pick racing a flush on another thread is never overwritten by the stale value`() {
        repeat(500) {
            val sends = java.util.Collections.synchronizedList(mutableListOf<String>())
            var on = true
            val g = MotorAccessoryGate(canSendNow = { !on }, send = { sends += it })
            g.apply("ROPE")
            on = false
            val flusher = Thread { g.flush() }
            flusher.start()
            g.sendNow("BAR")
            flusher.join()
            assertEquals("BAR", sends.last())
            assertNull(g.pending)
        }
    }
}
