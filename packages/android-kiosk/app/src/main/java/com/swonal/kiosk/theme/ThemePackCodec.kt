package com.swonal.kiosk.theme

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.util.Locale

sealed class ThemePackParseResult {
    data class Ok(val pack: ThemePack) : ThemePackParseResult()
    data class Rejected(val reason: String) : ThemePackParseResult()
}

/**
 * Reads and writes theme pack JSON:
 *
 * ```
 * {"format":"swonal-theme","schemaVersion":1,"id":"graphite","name":"Graphite","version":1,
 *  "author":"swonal","dark":{"canvas":"#0F0E0C",…},"light":{…}}
 * ```
 *
 * Colors are `#RRGGBB` or `#AARRGGBB` (alpha first, as Android writes them). `dark` is required and
 * `light` optional; each sets any of the [ThemeColorKey] colors. Unknown keys are ignored anywhere.
 * A pack fails as a whole: over [MAX_BYTES], a missing or malformed field, an id a built-in pack uses,
 * control or bidi characters in the name or author, any invalid color, or any failed
 * [ThemePackValidator] check rejects it. The name and author are trimmed of surrounding spaces when
 * read, so a parsed pack (and anything serialized from it) has none.
 */
object ThemePackCodec {
    const val FORMAT = "swonal-theme"
    const val SCHEMA_VERSION = 1

    /** The size cap, on the UTF-8 bytes of the JSON text (what is stored and shared). */
    const val MAX_BYTES = 64 * 1024
    const val MAX_NAME_LENGTH = 40
    const val MAX_AUTHOR_LENGTH = 60

    private val ID_PATTERN = Regex("^[a-z0-9][a-z0-9-]{0,39}$")
    private val HEX_PATTERN = Regex("^#(?:[0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})$")
    private val json = Json { prettyPrint = true }

    /** [text] as a color if it is exactly `#RRGGBB` (opaque) or `#AARRGGBB`, else null. */
    fun parseHexColor(text: String): Int? {
        if (!HEX_PATTERN.matches(text)) return null
        val digits = text.substring(1)
        val value = digits.toLong(16)
        return if (digits.length == 6) (0xFF000000L or value).toInt() else value.toInt()
    }

    /** `#RRGGBB` for an opaque color, else `#AARRGGBB`. */
    fun formatHexColor(color: Int): String =
        if ((color ushr 24) == 0xFF) {
            String.format(Locale.US, "#%06X", color and 0x00FFFFFF)
        } else {
            String.format(Locale.US, "#%08X", color)
        }

    fun parse(text: String): ThemePackParseResult {
        // Every character is at least one UTF-8 byte, so a long text is over the cap without encoding it.
        if (text.length > MAX_BYTES || text.toByteArray(Charsets.UTF_8).size > MAX_BYTES) {
            return rejected("larger than 64 KiB")
        }
        val root = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject
            ?: return rejected("not a JSON object")

        if (root.string("format") != FORMAT) return rejected("format must be \"$FORMAT\"")
        if (root.int("schemaVersion") != SCHEMA_VERSION) return rejected("schemaVersion must be $SCHEMA_VERSION")

        val id = root.string("id")
        if (id == null || !ID_PATTERN.matches(id)) {
            return rejected("id must be 1-40 lowercase letters, digits or dashes, starting with a letter or digit")
        }
        if (id in ThemePacks.BUILT_IN_IDS) return rejected("id \"$id\" belongs to a built-in pack")
        val name = root.string("name")?.trim()
        if (name.isNullOrEmpty() || name.length > MAX_NAME_LENGTH) return rejected("name must be 1-$MAX_NAME_LENGTH characters")
        if (hasHiddenCharacters(name)) return rejected("name must not contain control or text-direction characters")
        val version = root.int("version")
        if (version == null || version < 1) return rejected("version must be a whole number of at least 1")
        val author = when (val a = root["author"]) {
            null, JsonNull -> ""
            else -> (a as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                ?: return rejected("author must be text")
        }
        if (author.length > MAX_AUTHOR_LENGTH) return rejected("author must be at most $MAX_AUTHOR_LENGTH characters")
        if (hasHiddenCharacters(author)) return rejected("author must not contain control or text-direction characters")

        val dark = when (val v = parseVariant(root["dark"], "dark")) {
            is VariantResult.Ok -> v.colors ?: return rejected("dark is required")
            is VariantResult.Bad -> return rejected(v.reason)
        }
        val light = when (val v = parseVariant(root["light"], "light")) {
            is VariantResult.Ok -> v.colors
            is VariantResult.Bad -> return rejected(v.reason)
        }

        val pack = ThemePack(id = id, name = name, version = version, author = author, dark = dark, light = light)
        val failures = ThemePackValidator.failures(pack)
        if (failures.isNotEmpty()) {
            val more = if (failures.size > 3) " (and ${failures.size - 3} more)" else ""
            return rejected("contrast check failed: " + failures.take(3).joinToString("; ") + more)
        }
        return ThemePackParseResult.Ok(pack)
    }

    /** [pack] as pretty-printed JSON, or null when that would be over [MAX_BYTES]. */
    fun serialize(pack: ThemePack): String? {
        val obj = buildJsonObject {
            put("format", FORMAT)
            put("schemaVersion", SCHEMA_VERSION)
            put("id", pack.id)
            put("name", pack.name)
            put("version", pack.version)
            put("author", pack.author)
            put("dark", variantJson(pack.dark))
            pack.light?.let { put("light", variantJson(it)) }
        }
        val text = json.encodeToString(JsonObject.serializer(), obj)
        return text.takeIf { it.toByteArray(Charsets.UTF_8).size <= MAX_BYTES }
    }

    private fun variantJson(colors: Map<ThemeColorKey, Int>): JsonObject = buildJsonObject {
        ThemeColorKey.values().forEach { key ->
            colors[key]?.let { put(key.jsonKey, formatHexColor(it)) }
        }
    }

    private sealed class VariantResult {
        /** [colors] is null when the variant is absent. */
        class Ok(val colors: Map<ThemeColorKey, Int>?) : VariantResult()
        class Bad(val reason: String) : VariantResult()
    }

    private fun parseVariant(element: JsonElement?, field: String): VariantResult {
        if (element == null || element == JsonNull) return VariantResult.Ok(null)
        val obj = element as? JsonObject ?: return VariantResult.Bad("$field must be an object of colors")
        val colors = LinkedHashMap<ThemeColorKey, Int>()
        for ((jsonKey, value) in obj) {
            val key = ThemeColorKey.fromJsonKey(jsonKey) ?: continue
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            val color = text?.let { parseHexColor(it) }
                ?: return VariantResult.Bad("$field.$jsonKey must be a #RRGGBB or #AARRGGBB color")
            colors[key] = color
        }
        return VariantResult.Ok(colors)
    }

    /** Control characters (newlines, tabs, ...) and the bidi marks, embeddings, overrides and isolates. */
    private fun hasHiddenCharacters(text: String): Boolean = text.any { c ->
        Character.isISOControl(c) || c == '\u061C' || c == '\u200E' || c == '\u200F' ||
            c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069'
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

    private fun rejected(reason: String) = ThemePackParseResult.Rejected(reason)
}
