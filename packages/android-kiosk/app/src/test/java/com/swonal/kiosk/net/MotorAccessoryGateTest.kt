package com.swonal.kiosk.net

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MotorAccessoryGateTest {

    private var engaged = false
    private var linkUp = true
    private val sent = mutableListOf<String>()
    private var now = 10_000L
    private val gate = MotorAccessoryGate(
        canSendNow = { !engaged },
        send = { if (linkUp) { sent += it; true } else false },
        clockMs = { now }
    )

    /** Lets this Kiosk's last send settle without telemetry showing it. */
    private fun settle() { now += MotorAccessoryGate.SEND_RESOLVE_MS + 1 }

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
    fun `a lifter's pick made under load waits until resistance is off`() {
        engaged = true
        gate.sendNow("BAR")
        assertEquals(emptyList<String>(), sent)
        assertEquals("BAR", gate.pending)
        assertEquals("BAR", gate.target)
        gate.flush()
        assertEquals(emptyList<String>(), sent)

        engaged = false
        gate.flush()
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
    fun `a daemon that came back on its HANDLES boot default gets this Kiosk's attachment back`() {
        gate.sendNow("BAR")
        gate.restoreAfterReconnect(reported = "HANDLES", lastSeen = "BAR")
        assertEquals(listOf("BAR", "BAR"), sent)

        // Under load the restore waits for resistance to be off, like any automatic change.
        engaged = true
        gate.restoreAfterReconnect(reported = "HANDLES", lastSeen = "BAR")
        assertEquals("BAR", gate.pending)
        engaged = false
        gate.flush()
        assertEquals(listOf("BAR", "BAR", "BAR"), sent)
    }

    @Test
    fun `with no attachment of its own the Kiosk restores what the daemon had`() {
        gate.restoreAfterReconnect(reported = "HANDLES", lastSeen = "BAR")
        assertEquals(listOf("BAR"), sent)
        assertEquals("BAR", gate.target)
    }

    @Test
    fun `stale frames can't make a restore bring back an attachment the lifter replaced`() {
        // BAR, then an automatic ROPE, then the lifter taps BAR straight back. Frames from before
        // either change still say BAR, then ROPE; the daemon restarts before it takes the last BAR.
        gate.sendNow("BAR")
        gate.apply("ROPE")
        gate.sendNow("BAR")
        gate.restoreAfterReconnect(reported = "HANDLES", lastSeen = "ROPE")
        assertEquals(listOf("BAR", "ROPE", "BAR", "BAR"), sent)
        assertEquals("BAR", gate.target)
    }

    @Test
    fun `a restore doesn't count as a change for slow callers`() {
        gate.sendNow("ROPE")
        val since = gate.generation
        gate.restoreAfterReconnect(reported = "HANDLES", lastSeen = "ROPE")
        assertEquals(since, gate.generation)
        assertTrue(gate.applyIfUnchangedSince("BAR", since))
        assertEquals(listOf("ROPE", "ROPE", "BAR"), sent)
    }

    @Test
    fun `a send telemetry shows is settled at once`() {
        gate.sendNow("BAR")
        assertTrue(gate.sendInFlight)
        gate.noteReported("ROPE", previous = "ROPE")
        assertTrue(gate.sendInFlight)
        gate.noteReported("BAR", previous = "ROPE")
        assertFalse(gate.sendInFlight)
        assertEquals("BAR", gate.target)
    }

    @Test
    fun `another client's pick seen in telemetry becomes the target, so nothing reverts it`() {
        gate.sendNow("HANDLES")
        gate.noteReported("HANDLES", previous = "ROPE")
        settle()
        // The web app picks BAR.
        gate.noteReported("BAR", previous = "HANDLES")
        assertEquals("BAR", gate.target)
        val link = mutableListOf<String>()
        assertTrue(gate.engageAfterFlush(sendHeld = { link += it; true }) { link += "ENGAGE" })
        assertEquals(listOf("ENGAGE"), link)
        assertEquals(listOf("HANDLES"), sent)
    }

    @Test
    fun `another client's pick that lands before this Kiosk's is never shown is followed, not re-sent`() {
        // The Kiosk sends ROPE, the web sends BAR right after; no frame ever shows ROPE.
        gate.sendNow("ROPE")
        gate.noteReported("BAR", previous = "HANDLES")
        assertEquals("ROPE", gate.target)
        settle()
        gate.noteReported("BAR", previous = "BAR")
        assertEquals("BAR", gate.target)
        assertFalse(gate.sendInFlight)
        val link = mutableListOf<String>()
        assertTrue(gate.engageAfterFlush(sendHeld = { link += it; true }) { link += "ENGAGE" })
        assertEquals(listOf("ENGAGE"), link)
        // A reconnect that doesn't show a restart sends nothing either.
        gate.restoreAfterReconnect(reported = "BAR", lastSeen = "BAR")
        assertEquals(listOf("ROPE"), sent)
    }

    @Test
    fun `a send that never arrived is shown as the motor's real attachment, not re-sent`() {
        gate.sendNow("BAR")
        settle()
        gate.noteReported("ROPE", previous = "ROPE")
        assertEquals("ROPE", gate.target)
        gate.restoreAfterReconnect(reported = "ROPE", lastSeen = "ROPE")
        assertEquals(listOf("BAR"), sent)
    }

    @Test
    fun `the slower link catching up just after this Kiosk's change isn't taken for another client`() {
        gate.sendNow("ROPE")
        gate.noteReported("ROPE", previous = "BAR")
        gate.sendNow("BAR")
        gate.noteReported("BAR", previous = "ROPE")
        // The server's copy still shows the older ROPE transition.
        gate.noteReported("ROPE", previous = "HANDLES")
        assertEquals("BAR", gate.target)
    }

    @Test
    fun `a held change gives way to a pick another client makes after it`() {
        gate.sendNow("ROPE")
        gate.noteReported("ROPE", previous = "BAR")
        settle()
        engaged = true
        gate.apply("BAR")
        assertEquals("BAR", gate.pending)
        // Same value repeated: no change, so the hold stays.
        gate.noteReported("ROPE", previous = "ROPE")
        assertEquals("BAR", gate.pending)
        // The web app switches to HANDLES (the daemon drops the load first).
        engaged = false
        gate.noteReported("HANDLES", previous = "ROPE")
        assertNull(gate.pending)
        assertEquals("HANDLES", gate.target)
        gate.flush()
        assertEquals(listOf("ROPE"), sent)
    }

    @Test
    fun `a restart seen on a new connection doesn't drop a held change`() {
        engaged = true
        gate.apply("BAR")
        gate.restoreAfterReconnect(reported = "HANDLES", lastSeen = "ROPE")
        gate.noteReported("HANDLES", previous = null)
        assertEquals("BAR", gate.pending)
    }

    @Test
    fun `a reconnect sends nothing when the daemon still has the newest intent`() {
        // First connection ever, nothing picked: hydration does the first send.
        gate.restoreAfterReconnect(reported = "HANDLES", lastSeen = null)
        // It had HANDLES anyway, or it shows something other than the boot default.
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
    fun `a pick made while no link is up is kept and goes out on the next idle frame`() {
        linkUp = false
        gate.sendNow("BAR")
        assertEquals(emptyList<String>(), sent)
        assertEquals("BAR", gate.pending)

        // The link comes back without a daemon restart: its first frame reports the old ROPE, so
        // the restore does nothing, but the held pick goes out on the next idle frame.
        linkUp = true
        gate.restoreAfterReconnect(reported = "ROPE", lastSeen = "ROPE")
        assertEquals(emptyList<String>(), sent)
        gate.flush()
        assertEquals(listOf("BAR"), sent)
        assertNull(gate.pending)
    }

    @Test
    fun `an automatic change that reached no link stays held and blocks the engage`() {
        linkUp = false
        gate.apply("BAR")
        assertEquals("BAR", gate.pending)
        gate.flush()
        var engageSent = false
        assertFalse(gate.engageAfterFlush { engageSent = true })
        assertFalse(engageSent)
        assertEquals("BAR", gate.pending)
        linkUp = true
        gate.flush()
        assertEquals(listOf("BAR"), sent)
        assertNull(gate.pending)
    }

    @Test
    fun `engaging sends a held change first, then the engage, even before fresh telemetry`() {
        engaged = true
        gate.apply("BAR")
        assertEquals(emptyList<String>(), sent)
        assertTrue(gate.engageAfterFlush { sent += "ENGAGE" })
        assertEquals(listOf("BAR", "ENGAGE"), sent)
        assertNull(gate.pending)
        // Nothing held and BAR shown: only the enable goes out.
        gate.noteReported("BAR", previous = "ROPE")
        assertTrue(gate.engageAfterFlush { sent += "ENGAGE" })
        assertEquals(listOf("BAR", "ENGAGE", "ENGAGE"), sent)
    }

    @Test
    fun `with no attachment set the engage goes out alone`() {
        assertTrue(gate.engageAfterFlush { sent += "ENGAGE" })
        assertEquals(listOf("ENGAGE"), sent)
    }

    @Test
    fun `an engage waits while this Kiosk's last change may still be on the other link`() {
        // BAR went out via the server and isn't in telemetry yet; the enable would go out locally.
        gate.sendNow("BAR")
        val local = mutableListOf<String>()
        var engageSent = false
        assertFalse(gate.engageAfterFlush(sendHeld = { local += it; true }) { engageSent = true })
        assertFalse(engageSent)
        assertEquals(emptyList<String>(), local)
        // Once telemetry shows BAR, the engage goes ahead with nothing re-sent.
        gate.noteReported("BAR", previous = "ROPE")
        assertTrue(gate.engageAfterFlush(sendHeld = { local += it; true }) { local += "ENGAGE" })
        assertEquals(listOf("ENGAGE"), local)
    }

    @Test
    fun `an engage stops waiting once the last change had time to show up`() {
        gate.sendNow("BAR")
        settle()
        var engageSent = false
        assertTrue(gate.engageAfterFlush { engageSent = true })
        assertTrue(engageSent)
        assertEquals(listOf("BAR"), sent)
    }

    @Test
    fun `the held change goes out on the engage's link, and a failure there refuses the engage`() {
        engaged = true
        gate.apply("BAR")
        val sameLink = mutableListOf<String>()
        assertTrue(gate.engageAfterFlush(sendHeld = { sameLink += it; true }) { sameLink += "ENGAGE" })
        assertEquals(listOf("BAR", "ENGAGE"), sameLink)
        assertEquals(emptyList<String>(), sent)

        settle()
        gate.apply("ROPE")
        assertFalse(gate.engageAfterFlush(sendHeld = { false }) { sameLink += "ENGAGE" })
        assertEquals("ROPE", gate.pending)
        assertEquals(listOf("BAR", "ENGAGE"), sameLink)
    }

    @Test
    fun `nothing can be sent between the pre-engage flush and the engage`() {
        engaged = true
        gate.apply("BAR")
        // Another thread's automatic change made while the engage runs has to wait for the lock,
        // so it can only land after the engage (and then it is held, since the weight is going on).
        val started = CountDownLatch(1)
        val applied = CountDownLatch(1)
        val other = Thread {
            started.countDown()
            gate.apply("ROPE")
            applied.countDown()
        }
        var enteredDuringEngage = false
        assertTrue(gate.engageAfterFlush {
            other.start()
            assertTrue(started.await(2, TimeUnit.SECONDS))
            // If apply could run while the lock is held, it would finish here.
            enteredDuringEngage = applied.await(200, TimeUnit.MILLISECONDS)
            sent += "ENGAGE"
        })
        assertTrue(applied.await(2, TimeUnit.SECONDS))
        other.join(2_000)
        assertFalse(other.isAlive)
        assertFalse(enteredDuringEngage)
        assertEquals(listOf("BAR", "ENGAGE"), sent)
        assertEquals("ROPE", gate.pending)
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
    fun `weight-off confirmation ignores the lock but needs fresh telemetry and the settle window`() {
        val engageAt = 50_000L
        val settle = MotorAccessoryGate.ENGAGE_SETTLE_MS
        assertTrue(MotorAccessoryGate.confirmsWeightOff(false, engageAt + settle + 1, engageAt + settle, engageAt))
        // A second tap while the first enable may still be landing: not confirmed.
        assertFalse(MotorAccessoryGate.confirmsWeightOff(false, engageAt + 400, engageAt + 380, engageAt))
        // No telemetry, stale telemetry, or engaged: not confirmed.
        assertFalse(MotorAccessoryGate.confirmsWeightOff(false, engageAt, 0L))
        assertFalse(MotorAccessoryGate.confirmsWeightOff(false, engageAt, engageAt - MotorAccessoryGate.TELEMETRY_FRESH_MS - 1))
        assertFalse(MotorAccessoryGate.confirmsWeightOff(true, engageAt, engageAt - 10))
        // allowsAutomaticSend adds the lock.
        assertFalse(MotorAccessoryGate.allowsAutomaticSend(true, false, engageAt, engageAt - 10))
        assertTrue(MotorAccessoryGate.allowsAutomaticSend(false, false, engageAt, engageAt - 10))
    }

    @Test
    fun `automatic sends after an engage request need a newer frame and the settle window`() {
        val engageAt = 50_000L
        val settle = MotorAccessoryGate.ENGAGE_SETTLE_MS
        // Within the settle window: wait, even with a fresh frame.
        assertFalse(MotorAccessoryGate.allowsAutomaticSend(false, false, engageAt + 100, engageAt + 50, engageAt))
        // Past the window but the last frame predates the engage (frames stopped): wait.
        assertFalse(MotorAccessoryGate.allowsAutomaticSend(false, false, engageAt + settle + 1, engageAt - 1, engageAt))
        // Past the window with a frame from after the engage that says off: go.
        assertTrue(MotorAccessoryGate.allowsAutomaticSend(false, false, engageAt + settle + 1, engageAt + settle, engageAt))
        // No engage requested at all: only freshness counts.
        assertTrue(MotorAccessoryGate.allowsAutomaticSend(false, false, engageAt, engageAt - 20, 0L))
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
