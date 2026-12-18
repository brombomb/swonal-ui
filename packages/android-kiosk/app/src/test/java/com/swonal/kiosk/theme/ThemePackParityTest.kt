package com.swonal.kiosk.theme

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The shared theme pack fixtures (`packages/theme-packs/fixtures/`), which server-app's TypeScript
 * port reads too (`tests/themePackParity.test.ts`). `expectations.json` is hand-written: accepted or
 * not, a reason substring and the warnings. `results.json` is this codec's full answer for every
 * fixture (reason, every failed check, warnings, and what serialize writes for an accepted pack); the
 * TypeScript side must give exactly the same. Regenerate it with `UPDATE_THEME_PACK_FILES=1` after a
 * deliberate codec change (see [ThemePackSharedFilesTest]).
 */
class ThemePackParityTest {

    private val dir = File("../../theme-packs")
    private val fixtures = File(dir, "fixtures")
    private val update = System.getenv("UPDATE_THEME_PACK_FILES") == "1"

    private fun expectations(): List<JsonObject> =
        Json.parseToJsonElement(File(fixtures, "expectations.json").readText()).jsonObject.getValue("fixtures").jsonArray.map { it.jsonObject }

    private fun strings(items: List<String>) = buildJsonArray { items.forEach { add(JsonPrimitive(it)) } }

    private fun result(file: String, text: String): JsonObject = when (val r = ThemePackCodec.parse(text)) {
        is ThemePackParseResult.Ok -> buildJsonObject {
            put("file", file)
            put("ok", true)
            put("warnings", strings(r.warnings))
            put("serialized", ThemePackCodec.serialize(r.pack))
        }
        is ThemePackParseResult.Rejected -> buildJsonObject {
            put("file", file)
            put("ok", false)
            put("reason", r.reason)
            put("failures", strings(r.failures))
        }
    }

    @Test
    fun `every fixture is listed, and each one does what expectations json says`() {
        val listed = expectations().map { it.getValue("file").jsonPrimitive.content }
        val onDisk = fixtures.listFiles().orEmpty().map { it.name }
            .filter { it.endsWith(".json") && it != "expectations.json" && it != "results.json" }
        assertEquals(onDisk.sorted(), listed.sorted(), "fixtures on disk and in expectations.json")
        assertTrue(listed.size >= 100, "${listed.size} fixtures")

        expectations().forEach { e ->
            val file = e.getValue("file").jsonPrimitive.content
            val r = ThemePackCodec.parse(File(fixtures, file).readText(Charsets.UTF_8))
            val ok = e.getValue("ok").jsonPrimitive.boolean
            if (ok) {
                assertTrue(r is ThemePackParseResult.Ok, "$file should be accepted, got $r")
                val expected = e["warnings"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
                assertEquals(expected, (r as ThemePackParseResult.Ok).warnings, "$file warnings")
            } else {
                assertTrue(r is ThemePackParseResult.Rejected, "$file should be rejected, got $r")
                val reason = (r as ThemePackParseResult.Rejected).reason
                val part = e.getValue("reason").jsonPrimitive.content
                assertTrue(reason.contains(part), "$file: \"$reason\" should contain \"$part\"")
            }
        }
    }

    @Test
    fun `results json is this codec's exact answer for every fixture`() {
        val results = buildJsonArray {
            expectations().map { it.getValue("file").jsonPrimitive.content }.sorted().forEach { file ->
                add(result(file, File(fixtures, file).readText(Charsets.UTF_8)))
            }
        }
        val text = escapeLoneSurrogates(Json { prettyPrint = true }.encodeToString(JsonArray.serializer(), results)) + "\n"
        val out = File(fixtures, "results.json")
        if (update) out.writeText(text) else assertEquals(
            text,
            if (out.exists()) out.readText() else "(missing)",
            "results.json is stale: regenerate it with UPDATE_THEME_PACK_FILES=1 after a deliberate codec change"
        )
    }

    /** A lone surrogate (one fixture has one) as a JSON escape, so the UTF-8 file keeps it. */
    private fun escapeLoneSurrogates(text: String): String = buildString {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val paired = (c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) ||
                (c.isLowSurrogate() && i > 0 && text[i - 1].isHighSurrogate())
            if (c.isSurrogate() && !paired) append(String.format(java.util.Locale.US, "\\u%04x", c.code)) else append(c)
            i++
        }
    }

    @Test
    fun `each built-in file under another id parses, and serializes back byte for byte`() {
        File(dir, "builtins").listFiles().orEmpty().sortedBy { it.name }.forEach { f ->
            val id = f.name.removeSuffix(".json")
            val text = f.readText().replace("\"id\": \"$id\"", "\"id\": \"copy-of-$id\"").removeSuffix("\n")
            val r = ThemePackCodec.parse(text)
            assertTrue(r is ThemePackParseResult.Ok, "${f.name}: $r")
            assertEquals(text, ThemePackCodec.serialize((r as ThemePackParseResult.Ok).pack))
            // And under its own id it is reserved.
            assertEquals(
                "id \"$id\" belongs to a built-in pack",
                (ThemePackCodec.parse(f.readText()) as ThemePackParseResult.Rejected).reason
            )
        }
    }

    @Test
    fun `the strict JSON check agrees with the fixtures that are and aren't JSON`() {
        expectations().forEach { e ->
            val file = e.getValue("file").jsonPrimitive.content
            val notJson = e["reason"]?.jsonPrimitive?.contentOrNull == "not a JSON object" && !file.startsWith("not-an-object")
            val text = File(fixtures, file).readText(Charsets.UTF_8)
            if (file.startsWith("size-")) return@forEach
            assertEquals(!notJson, StrictJson.isValid(text), file)
        }
    }
}
