package com.swonal.kiosk.theme

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Strict JSON (RFC 8259) for theme pack files, matching server-app's `strictJson.ts` exactly, so the
 * kiosk and the home server accept the same files.
 *
 * kotlinx.serialization's reader is lenient in ways a browser's JSON isn't: it takes unquoted values
 * (`{"a": abc}`), raw newlines in strings, `01` and `1e` as numbers. [isValid] checks the text first,
 * so the codec only reads what any JSON parser reads, the same way: whitespace is space, tab, line
 * feed and carriage return; no comments or trailing commas; strings without raw control characters
 * and only the standard escapes; numbers as `-?(0|[1-9][0-9]*)(.[0-9]+)?([eE][+-]?[0-9]+)?`; nesting
 * at most [MAX_DEPTH] deep; nothing after the value. A repeated key is allowed and the last one wins
 * (as kotlinx and JavaScript both do).
 *
 * [canonical] is the form the theme library compares to tell a re-upload of the same pack from a
 * changed one: compact, keys sorted (by UTF-16 code units), numbers as written, strings escaped only
 * where JSON requires it.
 */
object StrictJson {
    /** Deeper nesting than any theme pack needs; a deeper text is not a theme pack. */
    const val MAX_DEPTH = 32

    private val INTEGER = Regex("^-?(?:0|[1-9][0-9]*)$")

    fun isValid(text: String): Boolean = Checker(text).run()

    /** [literal] (a JSON number as written) as an Int when it is a plain integer in Int range, else null. */
    fun plainInt(literal: String): Int? = if (INTEGER.matches(literal)) literal.toIntOrNull() else null

    /** Whether [text] holds a high surrogate not followed by a low one, or a low one not after a high one. */
    fun hasLoneSurrogate(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c.isHighSurrogate()) {
                if (i + 1 >= text.length || !text[i + 1].isLowSurrogate()) return true
                i += 2
                continue
            }
            if (c.isLowSurrogate()) return true
            i++
        }
        return false
    }

    /** Whether any key or string anywhere in [element] holds a lone surrogate (escapes decoded). */
    fun hasLoneSurrogate(element: JsonElement): Boolean = when (element) {
        is JsonObject -> element.any { (k, v) -> hasLoneSurrogate(k) || hasLoneSurrogate(v) }
        is JsonArray -> element.any { hasLoneSurrogate(it) }
        JsonNull -> false
        is JsonPrimitive -> element.isString && hasLoneSurrogate(element.content)
    }

    fun canonical(element: JsonElement): String = StringBuilder().also { appendCanonical(it, element) }.toString()

    private fun appendCanonical(out: StringBuilder, element: JsonElement) {
        when (element) {
            is JsonObject -> {
                out.append('{')
                element.keys.sorted().forEachIndexed { i, key ->
                    if (i > 0) out.append(',')
                    appendString(out, key)
                    out.append(':')
                    appendCanonical(out, element.getValue(key))
                }
                out.append('}')
            }
            is JsonArray -> {
                out.append('[')
                element.forEachIndexed { i, item ->
                    if (i > 0) out.append(',')
                    appendCanonical(out, item)
                }
                out.append(']')
            }
            JsonNull -> out.append("null")
            is JsonPrimitive -> if (element.isString) appendString(out, element.content) else out.append(element.content)
        }
    }

    /** Quoted, escaping only `"`, `\` and control characters below U+0020 (as kotlinx and `strictJson.ts` write them). */
    fun appendString(out: StringBuilder, s: String) {
        out.append('"')
        for (c in s) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\t' -> out.append("\\t")
                '\n' -> out.append("\\n")
                '\u000C' -> out.append("\\f")
                '\r' -> out.append("\\r")
                else -> if (c < ' ') {
                    out.append("\\u00").append(HEX[c.code shr 4]).append(HEX[c.code and 0xF])
                } else {
                    out.append(c)
                }
            }
        }
        out.append('"')
    }

    private const val HEX = "0123456789abcdef"

    private class Checker(private val s: String) {
        private var i = 0

        fun run(): Boolean {
            skipWs()
            if (!value(1)) return false
            skipWs()
            return i == s.length
        }

        private fun skipWs() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\t' || s[i] == '\n' || s[i] == '\r')) i++
        }

        private fun value(depth: Int): Boolean {
            if (i >= s.length) return false
            return when (s[i]) {
                '{' -> obj(depth)
                '[' -> array(depth)
                '"' -> string()
                't' -> word("true")
                'f' -> word("false")
                'n' -> word("null")
                else -> number()
            }
        }

        private fun obj(depth: Int): Boolean {
            if (depth > MAX_DEPTH) return false
            i++ // {
            skipWs()
            if (i < s.length && s[i] == '}') { i++; return true }
            while (true) {
                skipWs()
                if (i >= s.length || s[i] != '"' || !string()) return false
                skipWs()
                if (i >= s.length || s[i] != ':') return false
                i++
                skipWs()
                if (!value(depth + 1)) return false
                skipWs()
                if (i >= s.length) return false
                when (s[i]) {
                    ',' -> i++
                    '}' -> { i++; return true }
                    else -> return false
                }
            }
        }

        private fun array(depth: Int): Boolean {
            if (depth > MAX_DEPTH) return false
            i++ // [
            skipWs()
            if (i < s.length && s[i] == ']') { i++; return true }
            while (true) {
                skipWs()
                if (!value(depth + 1)) return false
                skipWs()
                if (i >= s.length) return false
                when (s[i]) {
                    ',' -> i++
                    ']' -> { i++; return true }
                    else -> return false
                }
            }
        }

        private fun string(): Boolean {
            i++ // opening quote
            while (i < s.length) {
                val c = s[i]
                when {
                    c == '"' -> { i++; return true }
                    c < ' ' -> return false
                    c == '\\' -> {
                        if (i + 1 >= s.length) return false
                        when (s[i + 1]) {
                            '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> i += 2
                            'u' -> {
                                if (i + 6 > s.length) return false
                                for (k in i + 2 until i + 6) if (s[k] !in '0'..'9' && s[k] !in 'a'..'f' && s[k] !in 'A'..'F') return false
                                i += 6
                            }
                            else -> return false
                        }
                    }
                    else -> i++
                }
            }
            return false
        }

        private fun word(w: String): Boolean {
            if (!s.startsWith(w, i)) return false
            i += w.length
            return true
        }

        private fun digits(): Int {
            val start = i
            while (i < s.length && s[i] in '0'..'9') i++
            return i - start
        }

        private fun number(): Boolean {
            if (s[i] == '-') i++
            if (i >= s.length) return false
            if (s[i] == '0') {
                i++
            } else if (s[i] in '1'..'9') {
                digits()
            } else {
                return false
            }
            if (i < s.length && s[i] == '.') {
                i++
                if (digits() == 0) return false
            }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                if (digits() == 0) return false
            }
            return true
        }
    }
}
