package com.swonal.kiosk.theme

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The optional `typography` and `shape` sections of a theme pack file: defaults, warnings, rejections, round trip. */
class ThemePackTypeShapeCodecTest {

    private fun pack(extra: String = ""): String = """
        {
          "format": "swonal-theme",
          "schemaVersion": 1,
          "id": "slate-studio",
          "name": "Slate Studio",
          "version": 1,
          "dark": { "canvas": "#06090E" }$extra
        }
    """.trimIndent()

    private fun ok(text: String): ThemePackParseResult.Ok {
        val result = ThemePackCodec.parse(text)
        assertTrue(result is ThemePackParseResult.Ok, "expected Ok, got $result")
        return result as ThemePackParseResult.Ok
    }

    private fun rejected(text: String, reason: String) {
        val result = ThemePackCodec.parse(text)
        assertTrue(result is ThemePackParseResult.Rejected, "expected a rejection, got $result")
        assertEquals(reason, (result as ThemePackParseResult.Rejected).reason)
    }

    @Test
    fun `both sections parse`() {
        val r = ok(pack(""", "typography": { "family": "atkinson-hyperlegible-next" }, "shape": { "corners": "round" }"""))
        assertEquals(ThemeFontFamily.ATKINSON_HYPERLEGIBLE_NEXT, r.pack.fontFamily)
        assertEquals(ThemeCorners.ROUND, r.pack.corners)
        assertEquals(emptyList<String>(), r.warnings)
        for (family in ThemeFontFamily.values()) {
            assertEquals(family, ok(pack(""", "typography": { "family": "${family.id}" }""")).pack.fontFamily)
        }
        for (corners in ThemeCorners.values()) {
            assertEquals(corners, ok(pack(""", "shape": { "corners": "${corners.id}" }""")).pack.corners)
        }
    }

    @Test
    fun `absent, null or empty sections mean Inter and standard corners, with no warning`() {
        for (extra in listOf(
            "",
            """, "typography": null, "shape": null""",
            """, "typography": {}, "shape": {}""",
            """, "typography": { "family": null }, "shape": { "corners": null }"""
        )) {
            val r = ok(pack(extra))
            assertEquals(ThemeFontFamily.INTER, r.pack.fontFamily, extra)
            assertEquals(ThemeCorners.STANDARD, r.pack.corners, extra)
            assertEquals(emptyList<String>(), r.warnings, extra)
        }
    }

    @Test
    fun `an unknown value falls back to the default with a warning and the pack still applies`() {
        val r = ok(pack(""", "typography": { "family": "comic-sans" }, "shape": { "corners": "squircle" }"""))
        assertEquals(ThemeFontFamily.INTER, r.pack.fontFamily)
        assertEquals(ThemeCorners.STANDARD, r.pack.corners)
        assertEquals(listOf(ThemePackCodec.UNKNOWN_FONT_WARNING, ThemePackCodec.UNKNOWN_CORNERS_WARNING), r.warnings)
        // The colors still apply.
        assertEquals(mapOf(ThemeColorKey.CANVAS to 0xFF06090E.toInt()), r.pack.dark)

        // Ids are exact: other case, spaces or an empty string are unknown values too, and a known
        // value next to an unknown one keeps its own.
        for (value in listOf("Inter", " inter", "", "ROUND")) {
            val font = ok(pack(""", "typography": { "family": "$value" }, "shape": { "corners": "round" }"""))
            assertEquals(ThemeFontFamily.INTER, font.pack.fontFamily, value)
            assertEquals(ThemeCorners.ROUND, font.pack.corners, value)
            assertEquals(listOf(ThemePackCodec.UNKNOWN_FONT_WARNING), font.warnings, value)
        }
        val corners = ok(pack(""", "typography": { "family": "barlow" }, "shape": { "corners": "Sharp" }"""))
        assertEquals(ThemeFontFamily.BARLOW, corners.pack.fontFamily)
        assertEquals(ThemeCorners.STANDARD, corners.pack.corners)
        assertEquals(listOf(ThemePackCodec.UNKNOWN_CORNERS_WARNING), corners.warnings)
    }

    @Test
    fun `an unknown value is kept and written back, so a pack from a newer app round-trips`() {
        val text = pack(""", "typography": { "family": "future-sans" }, "shape": { "corners": "squircle" }""")
        val first = ok(text)
        assertEquals("future-sans", first.pack.unknownFontFamilyId)
        assertEquals("squircle", first.pack.unknownCornersId)
        val written = ThemePackCodec.serialize(first.pack)!!
        val root = Json.parseToJsonElement(written).jsonObject
        assertEquals("future-sans", (root["typography"] as JsonObject)["family"]!!.jsonPrimitive.content)
        assertEquals("squircle", (root["shape"] as JsonObject)["corners"]!!.jsonPrimitive.content)
        val again = ok(written)
        assertEquals(first, again)
        assertEquals("future-sans", again.pack.unknownFontFamilyId)
        assertEquals("squircle", again.pack.unknownCornersId)
        // A known value is never stored as unknown.
        assertEquals(null, ok(pack(""", "typography": { "family": "barlow" }""")).pack.unknownFontFamilyId)
        // Any edit (copy) drops the unknown values, so a choice is never overwritten by one, even
        // choosing the default explicitly.
        val chosen = ThemePackCodec.serialize(first.pack.copy(fontFamily = ThemeFontFamily.BARLOW))!!
        assertTrue(chosen.contains("\"family\": \"barlow\"") && !chosen.contains("future-sans") && !chosen.contains("squircle"))
        val inter = first.pack.copy(fontFamily = ThemeFontFamily.INTER, corners = ThemeCorners.STANDARD)
        assertEquals(null, inter.unknownFontFamilyId)
        assertFalse(ThemePackCodec.serialize(inter)!!.contains("typography"))
    }

    @Test
    fun `a warning never echoes the value`() {
        val r = ok(pack(""", "typography": { "family": "evil‮name" }"""))
        assertEquals(listOf(ThemePackCodec.UNKNOWN_FONT_WARNING), r.warnings)
        assertFalse(r.warnings.single().contains("evil"))
    }

    @Test
    fun `wrong types reject the pack as a whole`() {
        rejected(pack(""", "typography": "inter""""), "typography must be an object")
        rejected(pack(""", "typography": 5"""), "typography must be an object")
        rejected(pack(""", "typography": ["inter"]"""), "typography must be an object")
        rejected(pack(""", "typography": { "family": 1 }"""), "typography.family must be text")
        rejected(pack(""", "typography": { "family": true }"""), "typography.family must be text")
        rejected(pack(""", "typography": { "family": { "id": "inter" } }"""), "typography.family must be text")
        rejected(pack(""", "shape": 5"""), "shape must be an object")
        rejected(pack(""", "shape": "round""""), "shape must be an object")
        rejected(pack(""", "shape": { "corners": 1.5 }"""), "shape.corners must be text")
        rejected(pack(""", "shape": { "corners": ["round"] }"""), "shape.corners must be text")
    }

    @Test
    fun `unknown keys inside the sections are ignored`() {
        val r = ok(pack(""", "typography": { "family": "barlow", "size": 3, "weight": "bold" }, "shape": { "corners": "sharp", "density": "compact" }"""))
        assertEquals(ThemeFontFamily.BARLOW, r.pack.fontFamily)
        assertEquals(ThemeCorners.SHARP, r.pack.corners)
        assertEquals(emptyList<String>(), r.warnings)
    }

    @Test
    fun `serialize writes each section only when it isn't the default, and round trips`() {
        val base = ok(pack()).pack
        val plain = ThemePackCodec.serialize(base)!!
        assertFalse(plain.contains("typography"))
        assertFalse(plain.contains("shape"))

        for (family in ThemeFontFamily.values()) for (corners in ThemeCorners.values()) {
            val p = base.copy(fontFamily = family, corners = corners)
            val text = ThemePackCodec.serialize(p)!!
            val root = Json.parseToJsonElement(text).jsonObject
            if (family == ThemeFontFamily.INTER) {
                assertFalse(root.containsKey("typography"), "$family")
            } else {
                assertEquals(family.id, (root["typography"] as JsonObject)["family"]!!.jsonPrimitive.content)
            }
            if (corners == ThemeCorners.STANDARD) {
                assertFalse(root.containsKey("shape"), "$corners")
            } else {
                assertEquals(corners.id, (root["shape"] as JsonObject)["corners"]!!.jsonPrimitive.content)
            }
            assertEquals(ThemePackParseResult.Ok(p), ThemePackCodec.parse(text), "$family / $corners")
        }
    }

    @Test
    fun `the schema version stays 1`() {
        assertEquals(1, ThemePackCodec.SCHEMA_VERSION)
        assertTrue(ThemePackCodec.serialize(ok(pack()).pack.copy(corners = ThemeCorners.ROUND))!!.contains("\"schemaVersion\": 1"))
    }
}
