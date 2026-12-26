package com.swonal.kiosk.theme

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The library's PUT rules, canonical comparison, and what the picker lists and a profile shows. */
class ThemeLibraryRulesTest {

    private fun record(id: String, version: Int = 1, name: String = id, json: String? = pack(id, version, name), deleted: Boolean = false) =
        LibraryThemeRecord(id, version, name, "", json, deleted, "2026-12-12T00:00:00.000Z", 1L)

    private fun pack(id: String, version: Int = 1, name: String = id) =
        """{"format":"swonal-theme","schemaVersion":1,"id":"$id","name":"$name","version":$version,"dark":{}}"""

    @Test
    fun `decide follows the library rules`() {
        val live = record("a", version = 2, json = """{"b":1, "a":2}""")
        assertEquals(ThemePutDecision.Create, ThemeLibraryRules.decide(null, 1, "{}", 0))
        assertEquals(ThemePutDecision.Full, ThemeLibraryRules.decide(null, 1, "{}", 24))
        assertEquals(ThemePutDecision.Replace, ThemeLibraryRules.decide(live, 3, "{}", 24))
        assertEquals(ThemePutDecision.Unchanged, ThemeLibraryRules.decide(live, 2, """{"a":2,"b":1}""", 24))
        assertTrue(ThemeLibraryRules.decide(live, 2, """{"a":2,"b":2}""", 1) is ThemePutDecision.Conflict)
        assertTrue(ThemeLibraryRules.decide(live, 1, """{"a":2,"b":1}""", 1) is ThemePutDecision.Conflict)
        val tomb = live.copy(deleted = true, json = null)
        assertEquals(
            ThemePutDecision.Conflict(ThemeLibraryRules.deletedConflict("a", 2)),
            ThemeLibraryRules.decide(tomb, 2, "{}", 0)
        )
        assertEquals(ThemePutDecision.Replace, ThemeLibraryRules.decide(tomb, 3, "{}", 0))
        assertEquals(ThemePutDecision.Full, ThemeLibraryRules.decide(tomb, 3, "{}", 24))
    }

    @Test
    fun `the canonical form ignores formatting and key order, and keeps numbers as written`() {
        assertEquals(
            """{"a":"x\u0001","b":[1.0,true,null]}""",
            ThemeLibraryRules.canonicalOf("""{"b": [1.0, true, null], "a": "y", "a": "x\u0001"}""")
        )
        assertEquals(ThemeLibraryRules.canonicalOf("""{"a":1,"b":{"d":2,"c":3}}"""), ThemeLibraryRules.canonicalOf("{ \"b\" : {\"c\":3,\"d\":2},\n\"a\":1 }"))
        assertTrue(ThemeLibraryRules.canonicalOf("""{"a":1}""") != ThemeLibraryRules.canonicalOf("""{"a":1.0}"""))
        assertNull(ThemeLibraryRules.canonicalOf("""{"a": abc}"""))
    }

    @Test
    fun `the picker lists the built-ins, then live library themes by name, unusable ones included`() {
        val entries = listOf(
            record("zeta", name = "alpha"),
            record("beta", name = "Beta"),
            record("gone", deleted = true, json = null),
            record("broken", name = "Broken", json = """{"format":"nope"}""")
        ).mapNotNull { ThemeLibraryEntry.of(it) }
        assertEquals(3, entries.size, "a tombstone is not an entry")
        val choices = ThemeChoices.pickerChoices(entries)
        assertEquals(listOf("classic", "graphite", "midnight", "high-contrast", "zeta", "beta", "broken"), choices.map { it.id })
        assertTrue(choices.take(4).all { it.builtIn && it.pack != null })
        val broken = choices.last()
        assertNull(broken.pack)
        assertEquals("format must be \"swonal-theme\"", broken.error)
    }

    @Test
    fun `the picker shows and sorts by the checked pack's name and author, not the record's`() {
        // The record's own name and author can disagree with its pack (a hand-edited row, another server).
        val right = LibraryThemeRecord(
            "right", 1, "Wrong", "X",
            """{"format":"swonal-theme","schemaVersion":1,"id":"right","name":"Right","author":"Y","version":1,"dark":{}}""",
            false, "2026-12-12T00:00:00.000Z", 1L
        )
        val entries = listOf(right, record("sunny", name = "Sunny")).mapNotNull { ThemeLibraryEntry.of(it) }
        val library = ThemeChoices.pickerChoices(entries).filter { !it.builtIn }
        assertEquals(listOf("right", "sunny"), library.map { it.id })
        assertEquals("Right" to "Y", library.first().name to library.first().author)
        // One that couldn't load has no pack: the record's name is all there is.
        val broken = ThemeChoices.pickerChoices(listOfNotNull(ThemeLibraryEntry.of(record("broken", name = "Broken", json = "{}")))).last()
        assertEquals("Broken", broken.name)
    }

    @Test
    fun `tapping a choice compares with the stored id, so Classic clears a dead choice`() {
        assertTrue(ThemeChoices.isCurrentChoice("classic", null))
        assertTrue(ThemeChoices.isCurrentChoice("dawn", "dawn"))
        // A profile on a deleted theme shows Classic, but tapping Classic is still a change.
        assertTrue(!ThemeChoices.isCurrentChoice("classic", "deleted-one"))
        assertTrue(!ThemeChoices.isCurrentChoice("midnight", "deleted-one"))
    }

    @Test
    fun `a profile's stored id resolves to a built-in, a usable library theme, or Classic`() {
        val entries = listOf(record("dawn"), record("broken", json = "{}")).mapNotNull { ThemeLibraryEntry.of(it) }
        assertEquals("midnight", ThemeChoices.resolve("midnight", entries).id)
        assertEquals("dawn", ThemeChoices.resolve("dawn", entries).id)
        assertEquals("classic", ThemeChoices.resolve("broken", entries).id)
        assertEquals("classic", ThemeChoices.resolve("deleted-one", entries).id)
        assertEquals("classic", ThemeChoices.resolve(null, entries).id)
        assertEquals("classic", ThemeChoices.resolve("  ", entries).id)
    }
}
