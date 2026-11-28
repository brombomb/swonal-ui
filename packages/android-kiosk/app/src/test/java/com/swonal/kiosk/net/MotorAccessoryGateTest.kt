package com.swonal.kiosk.net

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MotorAccessoryGateTest {

    private var engaged = false
    private var linkUp = true
    private var now = 1_000L
    private val sent = mutableListOf<String>()
    private val gate = MotorAccessoryGate(
        canSendNow = { !engaged },
        send = { if (linkUp) { sent += it; true } else false },
        clock = { now }
    )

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
            send = { sends += it; true }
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
        // The daemon reported BAR (another client's pick, or ours long ago), then restarted.
        gate.restoreAfterReconnect(reported = "HANDLES", lastSeen = "BAR", lastSeenAtMs = 900L)
        assertEquals(listOf("BAR"), sent)
        assertEquals("BAR", gate.target)

        // Under load the restore waits for resistance to be off, like any automatic change.
        now = 5_000L
        engaged = true
        gate.restoreAfterReconnect(reported = "HANDLES", lastSeen = "ROPE", lastSeenAtMs = 6_000L)
        assertEquals("ROPE", gate.pending)
        engaged = false
        gate.flush()
        assertEquals(listOf("BAR", "ROPE"), sent)
    }

    @Test
    fun `a pick made while the link was down wins over what the daemon had before`() {
        // Last frame before the drop said ROPE at t=1000. The lifter taps BAR at t=3000 while the
        // link is down, so it can't be delivered. The restarted daemon then shows HANDLES.
        now = 3_000L
        gate.sendNow("BAR")
        gate.restoreAfterReconnect(reported = "HANDLES", lastSeen = "ROPE", lastSeenAtMs = 1_000L)
        assertEquals(listOf("BAR", "BAR"), sent)
        assertEquals("BAR", gate.target)
    }

    @Test
    fun `an older pick of this Kiosk loses to what the daemon reported after it`() {
        now = 1_000L
        gate.sendNow("ROPE")
        // Another client switched the daemon to BAR at t=2000; then it restarted on HANDLES.
        gate.restoreAfterReconnect(reported = "HANDLES", lastSeen = "BAR", lastSeenAtMs = 2_000L)
        assertEquals(listOf("ROPE", "BAR"), sent)
    }

    @Test
    fun `a reconnect sends nothing when the daemon still has the newest intent`() {
        // First connection ever, nothing picked: hydration does the first send.
        gate.restoreAfterReconnect(reported = "HANDLES", lastSeen = null, lastSeenAtMs = 0L)
        // It had HANDLES anyway, or it shows something other than the boot default.
        gate.restoreAfterReconnect(reported = "HANDLES", lastSeen = "handles", lastSeenAtMs = 900L)
        gate.restoreAfterReconnect(reported = "BAR", lastSeen = "BAR", lastSeenAtMs = 900L)
        gate.restoreAfterReconnect(reported = "ROPE", lastSeen = "BAR", lastSeenAtMs = 900L)
        assertEquals(emptyList<String>(), sent)
    }

    @Test
    fun `a change this Kiosk is already holding wins over the restore`() {
        engaged = true
        gate.apply("ROPE")
        gate.restoreAfterReconnect(reported = "HANDLES", lastSeen = "BAR", lastSeenAtMs = 5_000L)
        assertEquals("ROPE", gate.pending)
        engaged = false
        gate.flush()
        assertEquals(listOf("ROPE"), sent)
    }

    @Test
    fun `a pick made while no link is up is kept and goes out on the next idle frame`() {
        linkUp = false
        gate.sendNow("BAR")
        assertEquals(emptyList<String>(), sent)
        assertEquals("BAR", gate.pending)

        // The link comes back without a daemon restart: its first frame reports the old ROPE, so
        // the restore does nothing, but the held pick goes out on the next idle frame.
        linkUp = true
        gate.restoreAfterReconnect(reported = "ROPE", lastSeen = "ROPE", lastSeenAtMs = 500L)
        assertEquals(emptyList<String>(), sent)
        gate.flush()
        assertEquals(listOf("BAR"), sent)
        assertNull(gate.pending)
    }

    @Test
    fun `an automatic change that reached no link stays held, and a failed flush keeps it`() {
        linkUp = false
        gate.apply("BAR")
        assertEquals("BAR", gate.pending)
        gate.flush()
        // Engaging must wait: the change couldn't be delivered.
        assertFalse(gate.flushBeforeEngage())
        assertEquals("BAR", gate.pending)
        linkUp = true
        gate.flush()
        assertEquals(listOf("BAR"), sent)
        assertNull(gate.pending)
    }

    @Test
    fun `engaging is allowed once nothing is held or the held change was delivered`() {
        assertTrue(gate.flushBeforeEngage())
        engaged = true
        gate.apply("ROPE")
        assertTrue(gate.flushBeforeEngage())
        assertEquals(listOf("ROPE"), sent)
    }

    @Test
    fun `a slow caller's result is dropped if the lifter picked something since it began`() {
        val since = gate.generation
        gate.sendNow("BAR")
        assertFalse(gate.applyIfUnchangedSince("HANDLES", since))
        assertEquals(listOf("BAR"), sent)
        assertEquals("BAR", gate.target)

        val again = gate.generation
        assertTrue(gate.applyIfUnchangedSince("ROPE", again))
        assertEquals(listOf("BAR", "ROPE"), sent)
    }

    @Test
    fun `automatic sends wait out the settle window after an engage request`() {
        val now = 50_000L
        val frame = now - 20
        val settle = MotorAccessoryGate.ENGAGE_SETTLE_MS
        assertFalse(MotorAccessoryGate.allowsAutomaticSend(false, false, now, frame, lastEngageRequestAtMs = now - 10))
        assertFalse(MotorAccessoryGate.allowsAutomaticSend(false, false, now, frame, lastEngageRequestAtMs = now - settle))
        assertTrue(MotorAccessoryGate.allowsAutomaticSend(false, false, now, frame, lastEngageRequestAtMs = now - settle - 1))
        assertTrue(MotorAccessoryGate.allowsAutomaticSend(false, false, now, frame, lastEngageRequestAtMs = 0L))
    }

    @Test
    fun `a held change counts as new when it is finally sent, so a restart restores it`() {
        // Held at t=1000 during a set; the daemon keeps reporting HANDLES until t=4000.
        engaged = true
        gate.apply("BAR")
        now = 5_000L
        engaged = false
        gate.flush()
        assertEquals(listOf("BAR"), sent)
        // The send was lost with the socket and the daemon restarted on HANDLES; its last change
        // before that was at t=4000, older than the delivery at t=5000, so BAR goes again.
        gate.restoreAfterReconnect(reported = "HANDLES", lastSeen = "HANDLES", lastSeenAtMs = 4_000L)
        assertEquals(listOf("BAR", "BAR"), sent)
    }

    @Test
    fun `the monotonic clock never goes backwards`() {
        val a = MotorAccessoryGate.monotonicNowMs()
        val b = MotorAccessoryGate.monotonicNowMs()
        assertTrue(b >= a)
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
            val g = MotorAccessoryGate(canSendNow = { !on }, send = { sends += it; true })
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
