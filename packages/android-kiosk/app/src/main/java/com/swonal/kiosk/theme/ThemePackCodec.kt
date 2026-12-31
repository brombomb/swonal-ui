package com.swonal.kiosk.theme

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Locale

sealed class ThemePackParseResult {
    /**
     * An accepted pack. [warnings] name optional values this app doesn't know (a font or corner style
     * from a newer app, say): each such field fell back to its default and the pack still applies.
     */
    data class Ok(val pack: ThemePack, val warnings: List<String> = emptyList()) : ThemePackParseResult()
    /**
     * A rejected pack: [reason] is one line saying why. When the contrast check failed, [failures] lists
     * every failed check ([reason] names the first three); otherwise it is empty.
     */
    data class Rejected(val reason: String, val failures: List<String> = emptyList()) : ThemePackParseResult() {
        /** Every reason, one per line: the failed contrast checks, else [reason]. */
        val reasons: List<String>
            get() = failures.ifEmpty { listOf(reason) }
    }
}

/**
 * Reads and writes theme pack JSON:
 *
 * ```
 * {"format":"swonal-theme","schemaVersion":1,"id":"graphite","name":"Graphite","version":1,
 *  "author":"swonal","dark":{"canvas":"#0F0E0C",…},"light":{…},
 *  "typography":{"family":"inter"},"shape":{"corners":"round"}}
 * ```
 *
 * The text must be strict JSON ([StrictJson]: what any JSON parser reads, the same way), and
 * `schemaVersion` and `version` plain integers (`1`, not `1.0` or `1e0`), with no lone surrogate in any
 * key or text ([LONE_SURROGATE]), so the home server's port of
 * this codec (server-app `themePackCodec.ts`) accepts exactly the same files.
 *
 * Colors are `#RRGGBB` or `#AARRGGBB` (alpha first, as Android writes them). `dark` is required and
 * `light` optional; each sets any of the [ThemeColorKey] colors. Unknown keys are ignored anywhere.
 *
 * `typography` and `shape` are optional and apply to both variants. `typography.family` is a
 * [ThemeFontFamily] id and `shape.corners` a [ThemeCorners] id; absent (or null) means Inter and
 * standard corners. A text value this app doesn't know (exact, lowercase ids) doesn't reject the pack:
 * that field uses its default and the result carries a warning, so a pack made for a newer app still
 * applies here. A value of the wrong type (`"shape": 5`, `"corners": true`) rejects it like any other
 * malformed field. [serialize] writes each section only when it isn't the default, or when it holds
 * such an unknown value (kept in [ThemePack.unknownFontFamilyId] / [ThemePack.unknownCornersId]).
 *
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

    /** The warnings [parse] can return (the value isn't echoed: it may be long or hold hidden characters). */
    const val UNKNOWN_FONT_WARNING = "typography.family is not a font this app has, so Inter is used"
    /** Any key or text in the file holding half of a UTF-16 surrogate pair (e.g. an unpaired escape). */
    const val LONE_SURROGATE = "text must not contain a lone surrogate (half of a character pair, as an unpaired escape writes)"

    const val UNKNOWN_CORNERS_WARNING = "shape.corners is not a corner style this app has, so standard corners are used"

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
        if (!StrictJson.isValid(text)) return rejected("not a JSON object")
        val root = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject
            ?: return rejected("not a JSON object")
        // Half of a surrogate pair (a broken escape, say) can't be stored or shown as text.
        if (StrictJson.hasLoneSurrogate(text) || StrictJson.hasLoneSurrogate(root)) return rejected(LONE_SURROGATE)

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
        if (!hasVisibleCharacter(name)) return rejected("name must contain a visible character")
        val version = root.int("version")
        if (version == null || version < 1) return rejected("version must be a whole number of at least 1")
        val author = when (val a = root["author"]) {
            null, JsonNull -> ""
            else -> (a as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                ?: return rejected("author must be text")
        }
        if (author.length > MAX_AUTHOR_LENGTH) return rejected("author must be at most $MAX_AUTHOR_LENGTH characters")
        if (hasHiddenCharacters(author)) return rejected("author must not contain control or text-direction characters")
        if (author.isNotEmpty() && !hasVisibleCharacter(author)) return rejected("author must contain a visible character")

        val dark = when (val v = parseVariant(root["dark"], "dark")) {
            is VariantResult.Ok -> v.colors ?: return rejected("dark is required")
            is VariantResult.Bad -> return rejected(v.reason)
        }
        val light = when (val v = parseVariant(root["light"], "light")) {
            is VariantResult.Ok -> v.colors
            is VariantResult.Bad -> return rejected(v.reason)
        }

        val warnings = mutableListOf<String>()
        val familyValue = when (val v = parseChoice(root, "typography", "family")) {
            is ChoiceResult.Bad -> return rejected(v.reason)
            is ChoiceResult.Ok -> v.value
        }
        val fontFamily = familyValue?.let { ThemeFontFamily.fromId(it) }
        if (familyValue != null && fontFamily == null) warnings += UNKNOWN_FONT_WARNING
        val cornersValue = when (val v = parseChoice(root, "shape", "corners")) {
            is ChoiceResult.Bad -> return rejected(v.reason)
            is ChoiceResult.Ok -> v.value
        }
        val corners = cornersValue?.let { ThemeCorners.fromId(it) }
        if (cornersValue != null && corners == null) warnings += UNKNOWN_CORNERS_WARNING

        val pack = ThemePack(
            id = id,
            name = name,
            version = version,
            author = author,
            dark = dark,
            light = light,
            fontFamily = fontFamily ?: ThemeFontFamily.DEFAULT,
            corners = corners ?: ThemeCorners.DEFAULT
        ).apply {
            unknownFontFamilyId = familyValue?.takeIf { fontFamily == null }
            unknownCornersId = cornersValue?.takeIf { corners == null }
        }
        val failures = ThemePackValidator.failures(pack)
        if (failures.isNotEmpty()) {
            val more = if (failures.size > 3) " (and ${failures.size - 3} more)" else ""
            return ThemePackParseResult.Rejected("contrast check failed: " + failures.take(3).joinToString("; ") + more, failures)
        }
        return ThemePackParseResult.Ok(pack, warnings)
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
            // An unknown value read from the file is written back (only a parsed, unedited pack has
            // one: copy() drops it), so a pack from a newer app round-trips unchanged.
            val family = if (pack.fontFamily != ThemeFontFamily.DEFAULT) pack.fontFamily.id else pack.unknownFontFamilyId
            family?.let { put("typography", buildJsonObject { put("family", it) }) }
            val corners = if (pack.corners != ThemeCorners.DEFAULT) pack.corners.id else pack.unknownCornersId
            corners?.let { put("shape", buildJsonObject { put("corners", it) }) }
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

    private sealed class ChoiceResult {
        /** [value] is null when the section or the field is absent (or null). */
        class Ok(val value: String?) : ChoiceResult()
        class Bad(val reason: String) : ChoiceResult()
    }

    /** `root[section][field]` as text: absent or null is Ok(null); a section that isn't an object or a field that isn't text is Bad. */
    private fun parseChoice(root: JsonObject, section: String, field: String): ChoiceResult {
        val element = root[section]
        if (element == null || element == JsonNull) return ChoiceResult.Ok(null)
        val obj = element as? JsonObject ?: return ChoiceResult.Bad("$section must be an object")
        val value = obj[field]
        if (value == null || value == JsonNull) return ChoiceResult.Ok(null)
        val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return ChoiceResult.Bad("$section.$field must be text")
        return ChoiceResult.Ok(text)
    }

    /**
     * Control characters (newlines, tabs, ...), the line and paragraph separators, and the invisible
     * format characters: zero-width space, byte-order mark, soft hyphen, word joiners, the bidi marks,
     * embeddings, overrides and isolates, and the other format characters of the Basic Multilingual
     * Plane. An explicit list (not Unicode's category table, which changes between versions), the same
     * as the server's. ZWNJ and ZWJ (U+200C, U+200D) are allowed: scripts and emoji need them.
     */
    internal fun hasHiddenCharacters(text: String): Boolean = text.any { c ->
        Character.isISOControl(c) || c == '\u00AD' || c in '\u0600'..'\u0605' || c == '\u061C' ||
            c == '\u06DD' || c == '\u070F' || c in '\u0890'..'\u0891' || c == '\u08E2' || c == '\u180E' ||
            c == '\u200B' || c in '\u200E'..'\u200F' || c in '\u2028'..'\u202E' || c in '\u2060'..'\u2064' ||
            c in '\u2066'..'\u206F' || c == '\uFEFF' || c in '\uFFF9'..'\uFFFB'
    }

    /**
     * At least one character that draws something: not whitespace, not a joiner and not a variation
     * selector (U+FE00 to U+FE0F, U+E0100 to U+E01EF), which only picks how the character before it
     * looks. All three are fine next to a visible character, as in an emoji name.
     */
    internal fun hasVisibleCharacter(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            // Kotlin's Char.isWhitespace(), as before: Java's whitespace or a space character (NBSP too).
            val invisible = Character.isWhitespace(cp) || Character.isSpaceChar(cp) || cp == 0x200C || cp == 0x200D ||
                cp in 0xFE00..0xFE0F || cp in 0xE0100..0xE01EF
            if (!invisible) return true
        }
        return false
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** A plain integer literal (`3`, not `3.0`, `3e0` or `"3"`) in Int range, else null. */
    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }?.let { StrictJson.plainInt(it.content) }

    private fun rejected(reason: String) = ThemePackParseResult.Rejected(reason)
}
