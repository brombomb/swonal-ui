package com.swonal.kiosk.net

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The accessory gate's automatic changes go out with require_disengaged (the daemon refuses them
 * while the weight is engaged or its board link is down); a lifter's pick and the change an engage
 * carries don't. A refusal names no request, so the gate counts it only for its last change.
 */
class MotorAccessoryGateRefusalTest {

    private var engaged = false
    private var automaticAllowed = true
    private var now = 10_000L

    /** Connections to the daemon: "L" (local) and "S" (server). [preferred] is used when free to choose. */
    private val open = mutableSetOf("L", "S")
    private var preferred = "L"

    /** Everything sent, in order: "ACCESSORY@route", with "!" for require_disengaged, or "ENGAGE@route". */
    private val wire = mutableListOf<String>()

    private val gate = MotorAccessoryGate(
        canSendNow = { !engaged },
        send = { accessory, route -> sendOn(route ?: preferred, accessory) },
        isRouteOpen = { it in open },
        clockMs = { now },
        sendAutomatic = { accessory, route -> sendOn(route ?: preferred, "$accessory!") },
        canSendAutomaticNow = { !engaged && automaticAllowed }
    )

    private fun sendOn(route: Any, message: String): Any? {
        if (route !in open) return null
        wire += "$message@$route"
        return route
    }

    private fun engage(): Boolean = gate.engageAfterFlush { held, route ->
        val r = route ?: preferred
        if (r !in open) return@engageAfterFlush MotorAccessoryGate.Handoff.NOT_SENT
        if (held != null) sendOn(r, held)
        val enabled = sendOn(r, "ENGAGE") != null
        MotorAccessoryGate.Handoff(r, attachmentSent = held != null, enableSent = enabled)
    }

    @Test
    fun `automatic changes are flagged, a pick and an engage's change are not`() {
        gate.sendWithChange("BAR")
        gate.apply("ROPE")
        gate.sendNow("HANDLES")
        engaged = true
        gate.apply("BAR") // held: the engage below carries it as a pick would
        engaged = false
        assertTrue(engage())
        assertEquals(listOf("BAR!@L", "ROPE!@L", "HANDLES@L", "BAR@L", "ENGAGE@L"), wire)
    }

    @Test
    fun `a held change keeps its kind until it is flushed`() {
        engaged = true
        gate.sendNow("ROPE")
        engaged = false
        gate.flush()
        engaged = true
        gate.apply("BAR")
        engaged = false
        gate.flush()
        assertEquals(listOf("ROPE@L", "BAR!@L"), wire)
    }

    @Test
    fun `only an automatic change waits for canSendAutomaticNow`() {
        automaticAllowed = false
        gate.apply("BAR")
        gate.flush()
        assertEquals("BAR", gate.pending)
        assertEquals(emptyList<String>(), wire)
        // A pick goes out as before (and replaces the held change).
        gate.sendNow("ROPE")
        assertEquals(listOf("ROPE@L"), wire)
        assertNull(gate.pending)

        gate.apply("BAR")
        automaticAllowed = true
        gate.flush()
        assertEquals(listOf("ROPE@L", "BAR!@L"), wire)
    }

    @Test
    fun `a refusal counts for the last change only if it went out flagged on that connection`() {
        // A pick is never refused.
        gate.sendNow("ROPE")
        assertNull(gate.noteRefused("L"))

        gate.sendWithChange("BAR")
        // Not on the connection it went out on: another client's command (the server relays every
        // reply to all of its clients), or an older one of this Kiosk's.
        assertNull(gate.noteRefused("S"))
        assertEquals("BAR", gate.noteRefused("L")?.accessory)
        // Once per send.
        assertNull(gate.noteRefused("L"))

        // A later pick makes a refusal moot: it is answered, if at all, by that pick's outcome.
        gate.sendWithChange("HANDLES")
        gate.sendNow("ROPE")
        assertNull(gate.noteRefused("L"))

        // Too late to be that send's.
        gate.apply("BAR")
        now += MotorAccessoryGate.REFUSAL_MATCH_MS + 1
        assertNull(gate.noteRefused("L"))
    }

    @Test
    fun `a refusal frees the route, so nothing waits behind a change that can no longer land`() {
        gate.noteReported("HANDLES", null)
        preferred = "S"
        gate.sendWithChange("BAR")
        assertEquals("S", gate.route)
        assertTrue(gate.isInFlight("BAR"))

        assertEquals(MotorAccessoryGate.Refusal("BAR", afterOther = false), gate.noteRefused("S"))
        assertNull(gate.route)
        assertFalse(gate.isInFlight("BAR"))
        // The caller owes it again: held while the weight may be on, then flagged again.
        automaticAllowed = false
        gate.apply("BAR")
        assertEquals("BAR", gate.pending)
        preferred = "L"
        automaticAllowed = true
        gate.flush()
        assertEquals(listOf("BAR!@S", "BAR!@L"), wire)
    }

    @Test
    fun `a refusal settles a change stranded by its connection closing`() {
        gate.noteReported("HANDLES", null)
        gate.sendWithChange("BAR")
        gate.sendWithChange("ROPE")
        // The connection closes before telemetry shows the rope: it may still land, so no engage.
        open -= "L"
        assertNull(gate.route)
        assertEquals("ROPE", gate.stranded)
        assertFalse(engage())

        // The refusal came in on that connection before it closed: nothing of it can still land.
        open += "L"
        assertEquals("ROPE", gate.noteRefused("L")?.accessory)
        assertNull(gate.stranded)
        assertTrue(engage())
    }

    @Test
    fun `a refusal leaves the target and a held change for the caller to decide`() {
        gate.sendWithChange("BAR")
        engaged = true
        gate.sendNow("ROPE") // held
        // The pick isn't sent yet, so the refusal is still the bar's.
        assertEquals("BAR", gate.noteRefused("L")?.accessory)
        assertEquals("ROPE", gate.pending)
        assertEquals("ROPE", gate.target)
        engaged = false
        gate.flush()
        assertEquals(listOf("BAR!@L", "ROPE@L"), wire)
    }

    @Test
    fun `a refusal behind another change telemetry hasn't shown yet says the report may predate it`() {
        gate.noteReported("BAR", null)
        // Two changes within one frame: the daemon takes the handles, a handle press engages the
        // weight, and it refuses the bar. Its last report (the bar) is from before the handles.
        gate.sendWithChange("HANDLES")
        gate.sendWithChange("BAR")
        assertEquals(MotorAccessoryGate.Refusal("BAR", afterOther = true), gate.noteRefused("L"))
        assertNull(gate.route)

        // The caller owes the bar again; telemetry then shows the handles the daemon took. That is
        // this Kiosk's own change arriving, not another client's: the bar stays held.
        automaticAllowed = false
        gate.apply("BAR")
        gate.noteReported("HANDLES", "BAR")
        gate.noteReported("HANDLES", "HANDLES")
        assertEquals("BAR", gate.pending)
        assertEquals("BAR", gate.target)
        automaticAllowed = true
        gate.flush()
        assertEquals(listOf("HANDLES!@L", "BAR!@L", "BAR!@L"), wire)

        // Behind a change telemetry already showed, or behind the same attachment, the report holds.
        gate.noteReported("BAR", "HANDLES")
        gate.sendWithChange("ROPE")
        assertEquals(MotorAccessoryGate.Refusal("ROPE", afterOther = false), gate.noteRefused("L"))
        gate.sendWithChange("HANDLES")
        gate.sendWithChange("HANDLES")
        assertEquals(MotorAccessoryGate.Refusal("HANDLES", afterOther = false), gate.noteRefused("L"))
    }
}
