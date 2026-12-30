package com.swonal.kiosk.model

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * The synced form of a Workout Screen layout: what counts as one (so a bad value is never stored or
 * pushed), and a local edit keeping what a newer kiosk or Companion set that this version can't show.
 */
class WorkoutLayoutWireTest {

    @Test
    fun `a value is a JSON object with a whole-number v and an object cards, within the size cap`() {
        listOf(
            """{"v":1,"cards":{}}""",
            """{"v":1,"cards":{"upNext":{"mode":"hidden"}}}""",
            """{"v":2,"cards":{"hr":{"mode":"chip","slot":"topBar"}},"theme":"slate"}""",
            """{"v":1,"cards":{"x":{"mode":"\ud83d\udcaa"}}}"""
        ).forEach { assertNotNull(WorkoutLayoutCodec.wireObjectOrNull(it), it) }
        listOf(
            null, "", "  ", "not json", "[]", "1", "\"x\"",
            """{"cards":{}}""",
            """{"v":"1","cards":{}}""",
            """{"v":0,"cards":{}}""",
            """{"v":1.5,"cards":{}}""",
            """{"v":1}""",
            """{"v":1,"cards":[]}""",
            """{"v":1,"cards":"upNext"}""",
            """{"v":1,"cards":{"x":"${"a".repeat(WorkoutLayoutCodec.MAX_WIRE_CHARS)}"}}""",
            // A lone surrogate (counted 6 characters by the server's JSON.stringify, 1 here): refused on both sides.
            """{"v":1,"cards":{"x":{"mode":"\ud800"}}}""",
            """{"v":1,"cards":{"\udc00":{}}}"""
        ).forEach { assertNull(WorkoutLayoutCodec.wireObjectOrNull(it), it.toString()) }
    }

    @Test
    fun `sizes are counted on the compact form, with the server cap for what is made here and headroom for a pull`() {
        // Just over the server's cap (MAX_CHARS): refused by the embedded API (as by the server), taken from a pull.
        val over = """{"v":1,"cards":{"x":"${"a".repeat(WorkoutLayoutCodec.MAX_CHARS)}"}}"""
        assertNull(WorkoutLayoutCodec.wireObjectOrNull(over, WorkoutLayoutCodec.MAX_CHARS))
        assertNotNull(WorkoutLayoutCodec.wireObjectOrNull(over))
        // Whitespace doesn't count, as JSON.stringify drops it on the server.
        val spaced = """{ "v" : 1 , "cards" : { "x" : "${"a".repeat(WorkoutLayoutCodec.MAX_CHARS - 40)}" } }""" + " ".repeat(200)
        assertNotNull(WorkoutLayoutCodec.wireObjectOrNull(spaced, WorkoutLayoutCodec.MAX_CHARS))
    }

    @Test
    fun `a synced value is stored compact and as it came, unknown parts included`() {
        val raw = """{ "v": 1, "cards": { "upNext": {"mode": "hidden"}, "futureCard": {"mode": "tiny"} } }"""
        assertEquals(
            """{"v":1,"cards":{"upNext":{"mode":"hidden"},"futureCard":{"mode":"tiny"}}}""",
            WorkoutLayoutCodec.normalizeWire(raw)
        )
        // A JSON element from a sync record: only an object is a value.
        assertNull(WorkoutLayoutCodec.normalizeWire(JsonPrimitive("""{"v":1,"cards":{}}""")))
        assertEquals("""{"v":1,"cards":{}}""", WorkoutLayoutCodec.normalizeWire(WorkoutLayoutCodec.wireObjectOrNull("""{"v":1,"cards":{}}""") as JsonObject))
    }

    @Test
    fun `a local edit keeps cards and modes this version can't show`() {
        // A newer kiosk set a card this one doesn't know, and an audio mode it doesn't offer.
        val stored = """{"v":1,"cards":{"heartRate":{"mode":"compact","slot":"topBar"},"audio":{"mode":"mini"},"upNext":{"mode":"hidden"}}}"""
        val edited = WorkoutLayoutCodec.decode(stored).with(WorkoutCard.PR_LINE, CardMode.HIDDEN)
        val encoded = WorkoutLayoutCodec.encode(edited, stored)
        val cards = WorkoutLayoutCodec.wireObjectOrNull(encoded)!!["cards"] as JsonObject
        assertEquals(setOf("prLine", "upNext", "heartRate", "audio"), cards.keys)
        assertEquals("""{"mode":"compact","slot":"topBar"}""", cards["heartRate"].toString())
        assertEquals("""{"mode":"mini"}""", cards["audio"].toString())
        assertEquals(edited, WorkoutLayoutCodec.decode(encoded))

        // Setting the card here replaces the mode this version couldn't show.
        val audioHidden = WorkoutLayoutCodec.encode(edited.with(WorkoutCard.AUDIO, CardMode.HIDDEN), stored)
        assertEquals("""{"mode":"hidden"}""", (WorkoutLayoutCodec.wireObjectOrNull(audioHidden)!!["cards"] as JsonObject)["audio"].toString())

        // A card this version reads, set back to its default, is dropped (not kept from the old value).
        val upNextBack = WorkoutLayoutCodec.encode(edited.with(WorkoutCard.UP_NEXT, CardMode.SHOWN), stored)
        assertNull((WorkoutLayoutCodec.wireObjectOrNull(upNextBack)!!["cards"] as JsonObject)["upNext"])

        // Reset (encoded without the old value) clears everything; a value of another version isn't merged.
        assertEquals("""{"v":1,"cards":{}}""", WorkoutLayoutCodec.encode(WorkoutLayout.DEFAULT))
        assertEquals(
            """{"v":1,"cards":{"prLine":{"mode":"hidden"}}}""",
            WorkoutLayoutCodec.encode(WorkoutLayout.DEFAULT.with(WorkoutCard.PR_LINE, CardMode.HIDDEN), """{"v":2,"cards":{"x":{}}}""")
        )
        assertEquals(
            """{"v":1,"cards":{"prLine":{"mode":"hidden"}}}""",
            WorkoutLayoutCodec.encode(WorkoutLayout.DEFAULT.with(WorkoutCard.PR_LINE, CardMode.HIDDEN), "corrupt")
        )
    }
}
