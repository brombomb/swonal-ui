package com.swonal.kiosk.net

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A Companion's attachment pick sent with require_disengaged ([MotorAccessoryGate.sendNowIfAllowed]):
 * it goes out now and flagged, or not at all. The gate never holds it, so it can't go out later
 * unflagged ([MotorAccessoryGate.flush], an engage), which the daemon would apply under load by
 * turning the weight off.
 */
class MotorAccessoryGateCompanionPickTest {

    private var engaged = false
    private var automaticAllowed = true
    private var now = 10_000L
    private val open = mutableSetOf("L")

    /** Everything sent, in order: "ACCESSORY@route", with "!" for require_disengaged, or "ENGAGE@route". */
    private val wire = mutableListOf<String>()

    private val gate = MotorAccessoryGate(
        canSendNow = { !engaged },
        send = { accessory, route -> sendOn(route ?: "L", accessory) },
        isRouteOpen = { it in open },
        clockMs = { now },
        sendAutomatic = { accessory, route -> sendOn(route ?: "L", "$accessory!") },
        canSendAutomaticNow = { !engaged && automaticAllowed }
    )

    private fun sendOn(route: Any, message: String): Any? {
        if (route !in open) return null
        wire += "$message@$route"
        return route
    }

    private fun engage(): Boolean = gate.engageAfterFlush { held, route ->
        val r = route ?: "L"
        if (r !in open) return@engageAfterFlush MotorAccessoryGate.Handoff.NOT_SENT
        if (held != null) sendOn(r, held)
        val enabled = sendOn(r, "ENGAGE") != null
        MotorAccessoryGate.Handoff(r, attachmentSent = held != null, enableSent = enabled)
    }

    @Test
    fun `it goes out flagged as the newest pick, replacing a held change`() {
        automaticAllowed = false
        gate.apply("BAR") // held
        automaticAllowed = true
        val generation = gate.generation
        assertTrue(gate.sendNowIfAllowed("ROPE"))
        assertEquals(listOf("ROPE!@L"), wire)
        assertEquals("ROPE", gate.target)
        assertNull(gate.pending)
        assertEquals(generation + 1, gate.generation)
        // A refusal of it is the gate's to match, like any flagged change of its own.
        assertNotNull(gate.noteRefused("L"))
    }

    @Test
    fun `it is refused and never held when it can't go out now, so it never goes out unflagged later`() {
        gate.sendNow("HANDLES")
        wire.clear()
        val generation = gate.generation
        // Telemetry doesn't confirm the weight off yet (stale frames, a just-reopened link).
        automaticAllowed = false
        assertFalse(gate.sendNowIfAllowed("ROPE"))
        assertEquals("HANDLES", gate.target)
        assertNull(gate.pending)
        assertEquals(generation, gate.generation)
        // Once it can, nothing goes out on its behalf: no flush, and an engage carries nothing.
        automaticAllowed = true
        gate.flush()
        assertTrue(engage())
        assertEquals(listOf("ENGAGE@L"), wire)
    }

    @Test
    fun `a refused Companion attachment held again automatically stays the Companion's until a pick or another attachment`() {
        automaticAllowed = false
        gate.apply("ROPE", companion = true)
        assertEquals("ROPE", gate.heldForCompanion)
        // A reconnect's resend or a declaration of the same attachment keeps it from an engage.
        gate.apply("ROPE")
        assertEquals("ROPE", gate.heldForCompanion)
        // Another attachment, or the lifter's own pick, is no longer the Companion's.
        gate.apply("BAR")
        assertNull(gate.heldForCompanion)
        gate.apply("ROPE", companion = true)
        engaged = true
        gate.sendNow("ROPE")
        assertNull(gate.heldForCompanion)
    }

    @Test
    fun `it changes nothing when no link takes it, a held change included`() {
        automaticAllowed = false
        gate.apply("BAR")
        automaticAllowed = true
        open.clear()
        assertFalse(gate.sendNowIfAllowed("ROPE"))
        assertEquals("BAR", gate.pending)
        assertEquals("BAR", gate.target)
        open += "L"
        gate.flush()
        assertEquals(listOf("BAR!@L"), wire)
    }
}
