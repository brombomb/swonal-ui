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
    private var now = 10_000L

    /** Connections to the daemon: "L" (local) and "S" (server). [preferred] is used when free to choose. */
    private val open = mutableSetOf("L", "S")
    private var preferred = "L"

    /** Everything sent, in order, as "ACCESSORY@route" or "ENGAGE@route". */
    private val wire = mutableListOf<String>()

    /** Just the attachments sent, in order. */
    private val sent: List<String>
        get() = wire.filterNot { it.startsWith("ENGAGE") }.map { it.substringBefore('@') }

    private val gate = MotorAccessoryGate(
        canSendNow = { !engaged },
        send = { accessory, route -> sendOn(route ?: preferred, accessory) },
        isRouteOpen = { it in open },
        clockMs = { now }
    )

    private fun sendOn(route: Any, message: String): Any? {
        if (route !in open) return null
        wire += "$message@$route"
        return route
    }

    /** Engages the way SwonalRepository does: the held change, then the enable, on one connection. */
    private fun engage(enableFails: Boolean = false): Boolean = gate.engageAfterFlush { held, route ->
        val r = route ?: preferred
        if (r !in open) return@engageAfterFlush MotorAccessoryGate.Handoff.NOT_SENT
        if (held != null) sendOn(r, held)
        val enabled = !enableFails && sendOn(r, "ENGAGE") != null
        MotorAccessoryGate.Handoff(r, attachmentSent = held != null, enableSent = enabled)
    }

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
            send = { accessory, _ -> sends += accessory; "L" },
            isRouteOpen = { true }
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
    fun `another client's pick seen in telemetry becomes the target, so nothing reverts it`() {
        gate.sendNow("HANDLES")
        gate.noteReported("HANDLES", previous = "ROPE")
        settle()
        // The web app picks BAR.
        gate.noteReported("BAR", previous = "HANDLES")
        assertEquals("BAR", gate.target)
        assertTrue(engage())
        assertEquals(listOf("HANDLES@L", "ENGAGE@L"), wire)
    }

    @Test
    fun `another client's pick that lands before this Kiosk's is ever shown is followed, not re-sent`() {
        // The Kiosk sends ROPE, the web sends BAR right after; no frame ever shows ROPE.
        gate.sendNow("ROPE")
        gate.noteReported("BAR", previous = "HANDLES")
        assertEquals("ROPE", gate.target)
        settle()
        gate.noteReported("BAR", previous = "BAR")
        assertEquals("BAR", gate.target)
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
        open.clear()
        gate.sendNow("BAR")
        assertEquals(emptyList<String>(), sent)
        assertEquals("BAR", gate.pending)

        // The link comes back without a daemon restart: its first frame reports the old ROPE, so
        // the restore does nothing, but the held pick goes out on the next idle frame.
        open += "L"
        gate.restoreAfterReconnect(reported = "ROPE", lastSeen = "ROPE")
        assertEquals(emptyList<String>(), sent)
        gate.flush()
        assertEquals(listOf("BAR"), sent)
        assertNull(gate.pending)
    }

    @Test
    fun `an automatic change that reached no link stays held and blocks the engage`() {
        open.clear()
        gate.apply("BAR")
        assertEquals("BAR", gate.pending)
        gate.flush()
        assertFalse(engage())
        assertEquals(emptyList<String>(), wire)
        assertEquals("BAR", gate.pending)
        open += "L"
        gate.flush()
        assertEquals(listOf("BAR"), sent)
        assertNull(gate.pending)
    }

    @Test
    fun `engaging sends a held change first, then the engage, on one connection`() {
        engaged = true
        gate.apply("BAR")
        assertEquals(emptyList<String>(), sent)
        assertTrue(engage())
        assertEquals(listOf("BAR@L", "ENGAGE@L"), wire)
        assertNull(gate.pending)
    }

    @Test
    fun `with no attachment set the engage goes out alone`() {
        assertTrue(engage())
        assertEquals(listOf("ENGAGE@L"), wire)
    }

    @Test
    fun `an enable follows a change still on its way on the same connection, however long it takes`() {
        // BAR went out via the server (the local link was down) and telemetry hasn't shown it.
        preferred = "S"
        gate.sendNow("BAR")
        // The local link is back, and 1.5 s and more have passed.
        preferred = "L"
        settle()
        settle()
        assertEquals("S", gate.route)
        assertTrue(engage())
        assertEquals(listOf("BAR@S", "ENGAGE@S"), wire)
        // Once telemetry shows BAR arriving, the route is free again.
        gate.noteReported("BAR", previous = "ROPE")
        assertNull(gate.route)
        assertTrue(engage())
        assertEquals("ENGAGE@L", wire.last())
    }

    @Test
    fun `later changes stay behind an earlier one on its connection too`() {
        preferred = "S"
        gate.sendNow("ROPE")
        preferred = "L"
        gate.sendNow("BAR")
        assertEquals(listOf("ROPE@S", "BAR@S"), wire)
    }

    @Test
    fun `a change to the attachment the daemon already has doesn't hold a connection`() {
        gate.noteReported("BAR", previous = "BAR")
        preferred = "S"
        gate.sendNow("BAR")
        assertNull(gate.route)
        open -= "S"
        assertNull(gate.stranded)
    }

    @Test
    fun `a same-value send then a real change don't lock out the engage after a reconnect`() {
        // The first sync sends what the motor has, then the lifter picks BAR, which shows up.
        gate.noteReported("HANDLES", previous = "HANDLES")
        gate.apply("HANDLES")
        gate.sendNow("BAR")
        gate.noteReported("BAR", previous = "HANDLES")
        assertNull(gate.route)
        // Control: the route was already free.
        assertNull(gate.stranded)
        // An ordinary local reconnect later on: the old connection closes and a new one ("L2")
        // replaces it, and the next thing the lifter does is engage.
        open -= "L"
        open += "L2"
        preferred = "L2"
        assertTrue(engage())
        assertEquals("ENGAGE@L2", wire.last())
    }

    @Test
    fun `an earlier send of the same value showing up doesn't free the route while others are queued`() {
        gate.noteReported("HANDLES", previous = "HANDLES")
        preferred = "S"
        gate.sendNow("BAR")
        gate.sendNow("HANDLES")
        gate.sendNow("BAR")
        // The frame from the first BAR: HANDLES and the second BAR are still on their way.
        gate.noteReported("BAR", previous = "HANDLES")
        assertEquals("S", gate.route)
        preferred = "L"
        assertTrue(engage())
        assertEquals("ENGAGE@S", wire.last())
    }

    @Test
    fun `a change whose connection closed before it showed up blocks the engage until it does`() {
        gate.noteReported("ROPE", previous = "ROPE")
        preferred = "S"
        gate.sendNow("BAR")
        // The Kiosk's server socket drops, but the server may already have forwarded BAR.
        open -= "S"
        preferred = "L"
        assertNull(gate.route)
        assertEquals("BAR", gate.stranded)
        assertFalse(engage())
        assertEquals(listOf("BAR@S"), wire)
        // Telemetry shows BAR: it arrived, so the engage can go.
        gate.noteReported("BAR", previous = "ROPE")
        assertNull(gate.stranded)
        assertTrue(engage())
        assertEquals(listOf("BAR@S", "ENGAGE@L"), wire)
    }

    @Test
    fun `a stranded change that never shows up needs a new pick, which isn't re-sent for it`() {
        gate.noteReported("ROPE", previous = "ROPE")
        preferred = "S"
        gate.sendNow("BAR")
        open -= "S"
        preferred = "L"
        gate.noteReported("ROPE", previous = "ROPE")
        settle()
        gate.noteReported("ROPE", previous = "ROPE")
        assertFalse(engage())
        assertEquals("BAR", gate.stranded)
        // The lifter picks again (the Kiosk now shows ROPE): that settles it.
        gate.sendNow("BAR")
        assertNull(gate.stranded)
        gate.noteReported("BAR", previous = "ROPE")
        assertTrue(engage())
        assertEquals(listOf("BAR@S", "BAR@L", "ENGAGE@L"), wire)
    }

    @Test
    fun `a lone change the daemon already reports isn't stranded when its connection closes`() {
        gate.noteReported("HANDLES", previous = "HANDLES")
        preferred = "S"
        gate.sendNow("HANDLES")
        open -= "S"
        preferred = "L"
        assertNull(gate.route)
        assertNull(gate.stranded)
        assertTrue(engage())
    }

    @Test
    fun `changes cut off together settle once the last one shows up, being on one ordered connection`() {
        gate.noteReported("HANDLES", previous = "HANDLES")
        preferred = "S"
        gate.sendNow("BAR")
        gate.sendNow("ROPE")
        open -= "S"
        preferred = "L"
        assertNull(gate.route)
        assertEquals("ROPE", gate.stranded)
        assertFalse(engage())
        // ROPE came after BAR on that connection: seeing ROPE means both arrived.
        gate.noteReported("ROPE", previous = "HANDLES")
        assertNull(gate.stranded)
        assertTrue(engage())
    }

    @Test
    fun `a different change showing up on a new connection doesn't settle a stranded one`() {
        gate.noteReported("HANDLES", previous = "HANDLES")
        preferred = "S"
        gate.sendNow("BAR")
        open -= "S"
        preferred = "L"
        // An automatic change goes out locally and shows up; BAR may still land.
        assertNull(gate.route)
        gate.apply("ROPE")
        gate.noteReported("ROPE", previous = "HANDLES")
        assertEquals("BAR", gate.stranded)
        assertFalse(engage())
    }

    @Test
    fun `a pick settles a stranded change whether or not the closure was noticed first`() {
        gate.noteReported("HANDLES", previous = "HANDLES")
        preferred = "S"
        gate.sendNow("BAR")
        // The socket closes, and the very next gate call is the lifter's pick.
        open -= "S"
        preferred = "L"
        gate.sendNow("HANDLES")
        assertNull(gate.stranded)
        assertTrue(engage())
    }

    @Test
    fun `a second cut-off change doesn't overwrite an earlier stranded one`() {
        gate.noteReported("HANDLES", previous = "HANDLES")
        preferred = "S"
        gate.sendNow("BAR")
        open -= "S"
        preferred = "L"
        assertNull(gate.route)
        assertEquals("BAR", gate.stranded)
        // An automatic ROPE goes out locally, and that connection drops too before it shows up.
        gate.apply("ROPE")
        open -= "L"
        assertNull(gate.route)
        assertEquals("BAR", gate.stranded)
        // Seeing BAR arrive doesn't settle it now: ROPE could still land after it.
        open += "L2"
        preferred = "L2"
        gate.noteReported("BAR", previous = "HANDLES")
        assertEquals("BAR", gate.stranded)
        assertFalse(engage())
        gate.sendNow("BAR")
        assertNull(gate.stranded)
    }

    @Test
    fun `an A, B, A burst cut off stays stranded until the lifter picks again`() {
        gate.noteReported("HANDLES", previous = "HANDLES")
        preferred = "S"
        gate.sendNow("BAR")
        gate.sendNow("HANDLES")
        gate.sendNow("BAR")
        open -= "S"
        preferred = "L"
        assertNull(gate.route)
        assertEquals("BAR", gate.stranded)
        // BAR showing could be the first BAR, with HANDLES and BAR still to land.
        gate.noteReported("BAR", previous = "HANDLES")
        assertEquals("BAR", gate.stranded)
        assertFalse(engage())
        gate.sendNow("BAR")
        assertNull(gate.stranded)
    }

    @Test
    fun `a change can't be split from its enable by a reconnect between the two sends`() {
        engaged = true
        gate.apply("BAR")
        // The handoff picks a connection once; if it closes before the enable, the enable isn't
        // sent anywhere else, and the change counts as sent on that connection.
        val engagedOk = gate.engageAfterFlush { held, route ->
            val r = route ?: "L"
            sendOn(r, held!!)
            open.remove(r)
            MotorAccessoryGate.Handoff(r, attachmentSent = true, enableSent = sendOn(r, "ENGAGE") != null)
        }
        assertFalse(engagedOk)
        assertEquals(listOf("BAR@L"), wire)
        assertNull(gate.pending)
        assertEquals("BAR", gate.target)
        // A retry can't enable on another connection while BAR may still land.
        open += "S"
        preferred = "S"
        assertFalse(engage())
        assertEquals("BAR", gate.stranded)
        assertEquals(listOf("BAR@L"), wire)
    }

    @Test
    fun `a failed enable keeps the change's connection as the route for the retry`() {
        engaged = true
        gate.apply("BAR")
        preferred = "S"
        assertFalse(engage(enableFails = true))
        assertEquals(listOf("BAR@S"), wire)
        assertNull(gate.pending)
        preferred = "L"
        assertTrue(engage())
        assertEquals(listOf("BAR@S", "ENGAGE@S"), wire)
    }

    @Test
    fun `a change the engage couldn't send stays held`() {
        engaged = true
        gate.apply("ROPE")
        val ok = gate.engageAfterFlush { _, _ -> MotorAccessoryGate.Handoff.NOT_SENT }
        assertFalse(ok)
        assertEquals("ROPE", gate.pending)
        assertEquals(emptyList<String>(), wire)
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
        assertTrue(gate.engageAfterFlush { held, route ->
            val r = route ?: "L"
            sendOn(r, held!!)
            other.start()
            assertTrue(started.await(2, TimeUnit.SECONDS))
            // If apply could run while the lock is held, it would finish here.
            enteredDuringEngage = applied.await(200, TimeUnit.MILLISECONDS)
            MotorAccessoryGate.Handoff(r, attachmentSent = true, enableSent = sendOn(r, "ENGAGE") != null)
        })
        assertTrue(applied.await(2, TimeUnit.SECONDS))
        other.join(2_000)
        assertFalse(other.isAlive)
        assertFalse(enteredDuringEngage)
        assertEquals(listOf("BAR@L", "ENGAGE@L"), wire)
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
    fun `an automatic change made while a slow caller ran doesn't invalidate it, a pick does`() {
        // A lifter switch reads the generation, then the routine advances (an automatic change).
        val switchRead = gate.generation
        gate.apply("BAR")
        assertTrue(gate.applyIfUnchangedSince("ROPE", switchRead))
        assertEquals(listOf("BAR", "ROPE"), sent)
        // A hand pick does.
        val again = gate.generation
        gate.sendNow("HANDLES")
        assertFalse(gate.applyIfUnchangedSince("BAR", again))
    }

    @Test
    fun `a lifter switch applies the new lifter's attachment, also when the step moved on during it`() {
        // Same step: the new lifter's default changes the attachment, or doesn't.
        assertEquals("BAR", MotorAccessoryGate.switchCommitChange("ROPE", "BAR", stepChanged = false, target = "ROPE"))
        assertNull(MotorAccessoryGate.switchCommitChange("ROPE", "ROPE", stepChanged = false, target = "HANDLES"))
        // CodeRabbit's case: A's step was BAR when the switch began; the routine advanced to a step
        // that is ROPE for A (applied) and BAR for B. Comparing with the chain start would skip it.
        assertEquals("BAR", MotorAccessoryGate.switchCommitChange("BAR", "BAR", stepChanged = true, target = "ROPE"))
        // Step moved on and the motor already has B's attachment: nothing to do.
        assertNull(MotorAccessoryGate.switchCommitChange("BAR", "ROPE", stepChanged = true, target = "rope"))
        assertNull(MotorAccessoryGate.switchCommitChange("BAR", null, stepChanged = true, target = "ROPE"))
    }

    @Test
    fun `a first sync that read the generation before a hand pick loses to it`() {
        // Hydration reads the generation, then a hand pick lands before it applies.
        val hydrationRead = gate.generation
        gate.sendNow("BAR")
        assertFalse(gate.applyIfUnchangedSince("HANDLES", hydrationRead))
        assertEquals(listOf("BAR"), sent)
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
    fun `an engage request is unresolved until a newer frame past the settle window`() {
        val engageAt = 50_000L
        val settle = MotorAccessoryGate.ENGAGE_SETTLE_MS
        // No engage request: nothing to resolve, frames or not.
        assertFalse(MotorAccessoryGate.enableUnresolved(engageAt, 0L, 0L))
        assertFalse(MotorAccessoryGate.enableUnresolved(engageAt, engageAt - 1, 0L))
        // A frame after the request, and the settle window over: resolved.
        assertFalse(MotorAccessoryGate.enableUnresolved(engageAt + settle + 1, engageAt + settle, engageAt))
        // Under the settle window (or right at its end), even with frames since: unresolved.
        assertTrue(MotorAccessoryGate.enableUnresolved(engageAt + settle - 1, engageAt + settle - 2, engageAt))
        assertTrue(MotorAccessoryGate.enableUnresolved(engageAt + settle, engageAt + settle - 2, engageAt))
        // The window over but no frame since the request (the link went quiet): unresolved.
        assertTrue(MotorAccessoryGate.enableUnresolved(engageAt + 10 * settle, engageAt - 1, engageAt))
        assertTrue(MotorAccessoryGate.enableUnresolved(engageAt + 10 * settle, engageAt, engageAt))
        assertTrue(MotorAccessoryGate.enableUnresolved(engageAt + 10 * settle, 0L, engageAt))
        // confirmsWeightOff is exactly a fresh off frame with the request resolved.
        for (now in listOf(engageAt + 100, engageAt + settle, engageAt + settle + 1, engageAt + 2 * settle)) {
            for (frame in listOf(0L, engageAt - 1, engageAt, engageAt + 50, engageAt + settle, now)) {
                val fresh = frame > 0L && now - frame in 0L..MotorAccessoryGate.TELEMETRY_FRESH_MS
                assertEquals(
                    fresh && !MotorAccessoryGate.enableUnresolved(now, frame, engageAt),
                    MotorAccessoryGate.confirmsWeightOff(false, now, frame, engageAt),
                    "now=$now frame=$frame"
                )
            }
        }
    }

    @Test
    fun `an engage request stamped after the clock was read is unresolved`() {
        val now = 50_000L
        // The caller sampled now, then an engage request and a frame (not yet showing it) were
        // stamped: the request is newer than now, so its age is negative, not settled.
        assertTrue(MotorAccessoryGate.enableUnresolved(now, now + 20, now + 10))
        assertTrue(MotorAccessoryGate.enableUnresolved(now, now + 20, now + 1))
        // confirmsWeightOff already rejects a frame newer than now, so it reads the same.
        assertFalse(MotorAccessoryGate.confirmsWeightOff(false, now, now + 20, now + 10))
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
            val g = MotorAccessoryGate(
                canSendNow = { !on },
                send = { accessory, _ -> sends += accessory; "L" },
                isRouteOpen = { true }
            )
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
