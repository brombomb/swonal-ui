package com.swonal.kiosk.theme

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Reading and writing theme pack JSON: the round trip, every way a pack is rejected, and the size cap. */
class ThemePackCodecTest {

    private val valid = """
        {
          "format": "swonal-theme",
          "schemaVersion": 1,
          "id": "slate-studio",
          "name": "Slate Studio",
          "version": 3,
          "author": "kudy",
          "dark": { "canvas": "#06090E", "surfaceSolid": "#F00C121E", "textMuted": "#9AA8BD" },
          "light": { "textPrimary": "#0B1220" }
        }
    """.trimIndent()

    private fun ok(text: String): ThemePack {
        val result = ThemePackCodec.parse(text)
        assertTrue(result is ThemePackParseResult.Ok, "expected Ok, got $result")
        return (result as ThemePackParseResult.Ok).pack
    }

    private fun rejected(text: String, reasonPart: String) {
        val result = ThemePackCodec.parse(text)
        assertTrue(result is ThemePackParseResult.Rejected, "expected a rejection, got $result")
        val reason = (result as ThemePackParseResult.Rejected).reason
        assertTrue(reason.contains(reasonPart), "reason \"$reason\" should mention \"$reasonPart\"")
    }

    /**
     * [valid] with [field] set to [json] (raw JSON), or left out when [json] is null (its line becomes
     * an ignored key, so the commas stay valid).
     */
    private fun with(field: String, json: String?): String {
        val line = Regex("""(?m)^ *"$field": .*?,?$""")
        val match = line.find(valid) ?: error("no $field line")
        val comma = if (match.value.trimEnd().endsWith(",")) "," else ""
        val replacement = if (json == null) "  \"removed-$field\": 0$comma" else "  \"$field\": $json$comma"
        return valid.replaceRange(match.range, replacement)
    }

    @Test
    fun `a valid pack parses with every field`() {
        val pack = ok(valid)
        assertEquals("slate-studio", pack.id)
        assertEquals("Slate Studio", pack.name)
        assertEquals(3, pack.version)
        assertEquals("kudy", pack.author)
        assertEquals(
            mapOf(
                ThemeColorKey.CANVAS to 0xFF06090E.toInt(),
                ThemeColorKey.SURFACE_SOLID to 0xF00C121E.toInt(),
                ThemeColorKey.TEXT_MUTED to 0xFF9AA8BD.toInt()
            ),
            pack.dark
        )
        assertEquals(mapOf(ThemeColorKey.TEXT_PRIMARY to 0xFF0B1220.toInt()), pack.light)
    }

    @Test
    fun `serialize then parse gives the same pack back`() {
        val pack = ok(valid)
        val text = ThemePackCodec.serialize(pack)
        assertNotNull(text)
        assertEquals(pack, ok(text!!))
        // And a dark-only pack with no author.
        val darkOnly = pack.copy(light = null, author = "")
        assertEquals(darkOnly, ok(ThemePackCodec.serialize(darkOnly)!!))
        assertTrue(!ThemePackCodec.serialize(darkOnly)!!.contains("\"light\""))
    }

    @Test
    fun `serialized colors are RRGGBB when opaque and AARRGGBB when not`() {
        assertEquals("#06090E", ThemePackCodec.formatHexColor(0xFF06090E.toInt()))
        assertEquals("#F00C121E", ThemePackCodec.formatHexColor(0xF00C121E.toInt()))
        assertEquals("#00000000", ThemePackCodec.formatHexColor(0))
        val text = ThemePackCodec.serialize(ok(valid))!!
        assertTrue(text.contains("\"canvas\": \"#06090E\""), text)
        assertTrue(text.contains("\"surfaceSolid\": \"#F00C121E\""), text)
    }

    @Test
    fun `hex parsing is strict`() {
        assertEquals(0xFF112233.toInt(), ThemePackCodec.parseHexColor("#112233"))
        assertEquals(0x80112233.toInt(), ThemePackCodec.parseHexColor("#80112233"))
        assertEquals(0xFFAABBCC.toInt(), ThemePackCodec.parseHexColor("#aabbcc"))
        for (bad in listOf("112233", "#123", "#1234", "#12345", "#1234567", "#123456789", "#GG0000", " #112233", "#112233 ", "#+12345", "#-12345", "", "#")) {
            assertNull(ThemePackCodec.parseHexColor(bad), "\"$bad\"")
        }
    }

    @Test
    fun `unknown keys are ignored at the top level and in a variant`() {
        // (`typography` and `shape` are known keys since fonts and corners: ThemePackTypeShapeCodecTest.)
        val text = valid
            .replace("\"author\": \"kudy\",", "\"author\": \"kudy\", \"motion\": {\"easing\": \"snappy\"}, \"density\": \"compact\", \"future\": [1, 2],")
            .replace("\"canvas\": \"#06090E\",", "\"canvas\": \"#06090E\", \"glow\": \"not even a color\", \"accent\": \"#FF0000\", \"warningText\": 12,")
        assertEquals(ok(valid), ok(text))
    }

    @Test
    fun `dark is required and light is optional`() {
        rejected(with("dark", null), "dark is required")
        rejected(with("dark", "null"), "dark is required")
        assertEquals(null, ok(with("light", null)).light)
        assertEquals(null, ok(with("light", "null")).light)
        // An empty variant is Classic's colors for that mode.
        assertEquals(emptyMap<ThemeColorKey, Int>(), ok(with("dark", "{}")).dark)
    }

    @Test
    fun `every malformed field rejects the pack`() {
        rejected("not json", "not a JSON object")
        rejected("[1, 2]", "not a JSON object")
        rejected("", "not a JSON object")
        rejected(with("format", "\"swonal-layout\""), "format")
        rejected(with("format", null), "format")
        rejected(with("schemaVersion", "2"), "schemaVersion")
        rejected(with("schemaVersion", "\"1\""), "schemaVersion")
        rejected(with("schemaVersion", null), "schemaVersion")
        rejected(with("id", "\"Slate Studio\""), "id")
        rejected(with("id", "\"-slate\""), "id")
        rejected(with("id", "\"../../etc\""), "id")
        rejected(with("id", "\"" + "a".repeat(41) + "\""), "id")
        rejected(with("id", "7"), "id")
        rejected(with("id", null), "id")
        rejected(with("name", "\"   \""), "name")
        rejected(with("name", "\"" + "n".repeat(41) + "\""), "name")
        rejected(with("name", null), "name")
        rejected(with("version", "0"), "version")
        rejected(with("version", "1.5"), "version")
        rejected(with("version", "\"3\""), "version")
        rejected(with("version", null), "version")
        rejected(with("author", "42"), "author")
        rejected(with("author", "\"" + "a".repeat(61) + "\""), "author")
        rejected(with("dark", "\"#06090E\""), "dark must be an object")
        rejected(with("light", "[]"), "light must be an object")
    }

    @Test
    fun `a built-in pack's id is reserved`() {
        for (id in ThemePacks.BUILT_IN_IDS) rejected(with("id", "\"$id\""), "belongs to a built-in pack")
    }

    @Test
    fun `control and text-direction characters in the name or author are rejected`() {
        for (bad in listOf("\\n", "\\t", "\\u0000", "\\u200E", "\\u200F", "\\u202E", "\\u2066", "\\u2069", "\\u061C")) {
            rejected(with("name", "\"Slate${bad}Studio\""), "name must not contain")
            rejected(with("author", "\"ku${bad}dy\""), "author must not contain")
        }
        // Ordinary non-ASCII text is fine.
        assertEquals("Ardoise Café ✦", ok(with("name", "\"Ardoise Café ✦\"")).name)
    }

    @Test
    fun `zero-width, separator and other invisible format characters are rejected inside a name or author`() {
        for (bad in listOf("\\u200B", "\\uFEFF", "\\u00AD", "\\u2060", "\\u2028", "\\u2029", "\\u180E", "\\u0600", "\\uFFF9")) {
            rejected(with("name", "\"Slate${bad}Studio\""), "name must not contain")
            rejected(with("author", "\"ku${bad}dy\""), "author must not contain")
        }
        // ZWNJ and ZWJ stay allowed: Persian text and emoji sequences need them.
        assertEquals("می\u200Cخواهم", ok(with("name", "\"می\\u200Cخواهم\"")).name)
        assertEquals("👩\u200D💻 Night", ok(with("name", "\"👩\\u200D💻 Night\"")).name)
    }

    @Test
    fun `a name or author with nothing visible is rejected`() {
        rejected(with("name", "\"\\u200D\""), "name must contain a visible character")
        rejected(with("name", "\"\\u200C \\u200D\""), "name must contain a visible character")
        rejected(with("author", "\"\\u200D\""), "author must contain a visible character")
        // Line separators at the edges are trimmed like other whitespace (as before); inside, rejected above.
        assertEquals("Slate", ok(with("name", "\"\\u2028Slate\\u2029\"")).name)
    }

    @Test
    fun `a variation selector alone is not a visible character, but is fine after one`() {
        // CodeRabbit on #366: U+FE0F only picks how the character before it is drawn.
        rejected(with("name", "\"\\uFE0F\""), "name must contain a visible character")
        rejected(with("name", "\"\\uFE00 \\uFE0F\""), "name must contain a visible character")
        rejected(with("author", "\"\\uFE0F\""), "author must contain a visible character")
        // The supplementary variation selectors (U+E0100 to U+E01EF) too, sent as a surrogate pair.
        rejected(with("name", "\"\\uDB40\\uDD00\""), "name must contain a visible character")
        rejected(with("author", "\"\\uDB40\\uDDEF\""), "author must contain a visible character")
        // After a visible character they stay, as in an emoji name.
        assertEquals("\u2764\uFE0F Night", ok(with("name", "\"\\u2764\\uFE0F Night\"")).name)
        assertEquals("\u845B\uDB40\uDD00", ok(with("author", "\"\\u845B\\uDB40\\uDD00\"")).author)
        // Whitespace still counts as Kotlin's isWhitespace() does: a no-break space between them is nothing visible.
        rejected(with("name", "\"\\uFE0F\\u00A0\\uFE0F\""), "name must contain a visible character")
    }

    @Test
    fun `the name and author are trimmed, so a padded name round-trips as the trimmed one`() {
        val pack = ok(with("name", "\"  Slate Studio  \"").replace("\"author\": \"kudy\"", "\"author\": \" kudy \""))
        assertEquals("Slate Studio", pack.name)
        assertEquals("kudy", pack.author)
        assertEquals(pack, ok(ThemePackCodec.serialize(pack)!!))
    }

    @Test
    fun `a missing author is allowed`() {
        assertEquals("", ok(with("author", null)).author)
    }

    @Test
    fun `any invalid color rejects the whole pack`() {
        for (bad in listOf("\"#06090\"", "\"06090E\"", "\"#06090EZ\"", "\"red\"", "6000", "null", "{}")) {
            rejected(valid.replace("\"canvas\": \"#06090E\"", "\"canvas\": $bad"), "dark.canvas must be a #RRGGBB or #AARRGGBB color")
        }
        rejected(valid.replace("\"textPrimary\": \"#0B1220\"", "\"textPrimary\": \"#0B12\""), "light.textPrimary")
    }

    @Test
    fun `a pack that fails the contrast check is rejected as a whole`() {
        // Muted text nearly the canvas color.
        rejected(valid.replace("\"textMuted\": \"#9AA8BD\"", "\"textMuted\": \"#1A2030\""), "contrast check failed")
        // A bad light variant rejects the pack even though dark is fine.
        rejected(valid.replace("\"textPrimary\": \"#0B1220\"", "\"textPrimary\": \"#C0C8D0\""), "light")
    }

    @Test
    fun `the size cap counts the bytes of the text`() {
        // Padding in an ignored key: exactly at the cap parses, one byte over is rejected.
        val opening = "{ \"pad\": \""
        fun padded(totalBytes: Int): String {
            val fixed = opening.length + 2 + valid.length - 1
            return opening + "x".repeat(totalBytes - fixed) + "\"," + valid.substring(1)
        }
        val atCap = padded(ThemePackCodec.MAX_BYTES)
        assertEquals(ThemePackCodec.MAX_BYTES, atCap.toByteArray(Charsets.UTF_8).size)
        ok(atCap)
        rejected(padded(ThemePackCodec.MAX_BYTES + 1), "64 KiB")

        // 2-byte characters: fewer than 64 Ki characters, more than 64 KiB.
        val wide = opening + "é".repeat(33_000) + "\"," + valid.substring(1)
        assertTrue(wide.length < ThemePackCodec.MAX_BYTES)
        rejected(wide, "64 KiB")
    }

    @Test
    fun `serialize refuses a pack whose text would be over the cap`() {
        val huge = ok(valid).copy(author = "a".repeat(ThemePackCodec.MAX_BYTES))
        assertNull(ThemePackCodec.serialize(huge))
    }
}
