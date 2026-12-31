package com.swonal.kiosk.theme

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** A theme pack's corner style: the factors, the limits, Classic unchanged, and which drawables use it. */
class ThemeCornersTest {

    /** Every design radius the kiosk passes to the palette's drawables today, plus the capsule ones. */
    private val designRadii = listOf(0f, 1f, 4f, 6f, 8f, 9f, 10f, 12f, 14f, 16f, 18f, 20f, 24f, 28f, 40f, 99f, 999f)

    @Test
    fun `the allow-list ids are fixed and resolve`() {
        assertEquals(listOf("sharp", "standard", "round"), ThemeCorners.values().map { it.id })
        assertEquals(ThemeCorners.STANDARD, ThemeCorners.DEFAULT)
        for (c in ThemeCorners.values()) assertEquals(c, ThemeCorners.fromId(c.id))
        for (id in listOf("Round", "ROUND", "", " sharp", "rounded", "pill", "square")) assertNull(ThemeCorners.fromId(id), id)
    }

    @Test
    fun `standard is today's radius exactly`() {
        for (r in designRadii) assertEquals(r.toRawBits(), ThemeCorners.STANDARD.radiusDp(r).toRawBits(), "$r")
        // And Classic's palette converts exactly as the drawables did before (radiusDp * dp).
        val classic = SwonalThemeTokens.resolve("dark", "#00F0FF", true)
        for (r in designRadii) for (dp in listOf(1f, 1.5f, 2f, 2.625f, 3f)) {
            assertEquals((r * dp).toRawBits(), classic.cornerRadiusPx(r, dp).toRawBits(), "$r @ $dp")
        }
    }

    @Test
    fun `sharp scales down but keeps a little rounding`() {
        assertEquals(12f * 0.35f, ThemeCorners.SHARP.radiusDp(12f))
        assertEquals(18f * 0.35f, ThemeCorners.SHARP.radiusDp(18f))
        assertEquals(2f, ThemeCorners.SHARP.radiusDp(4f)) // 1.4 -> the 2 dp floor
        assertEquals(1f, ThemeCorners.SHARP.radiusDp(1f)) // never rounder than the design
        assertEquals(0f, ThemeCorners.SHARP.radiusDp(0f))
        for (r in designRadii) {
            val s = ThemeCorners.SHARP.radiusDp(r)
            assertTrue(s <= r, "$r -> $s")
            if (r >= 6f) assertTrue(s >= 2f, "$r -> $s")
        }
    }

    @Test
    fun `round scales up to a cap and never touches a capsule`() {
        assertEquals(15f, ThemeCorners.ROUND.radiusDp(10f))
        assertEquals(18f, ThemeCorners.ROUND.radiusDp(12f))
        assertEquals(27f, ThemeCorners.ROUND.radiusDp(18f))
        assertEquals(28f, ThemeCorners.ROUND.radiusDp(20f)) // 30 -> capped
        assertEquals(99f, ThemeCorners.ROUND.radiusDp(99f)) // capsules stay as they are
        assertEquals(999f, ThemeCorners.ROUND.radiusDp(999f))
        for (r in designRadii) {
            val round = ThemeCorners.ROUND.radiusDp(r)
            assertTrue(round >= r, "$r -> $round")
            assertTrue(round <= maxOf(r, ThemeCorners.ROUND_MAX_DP), "$r -> $round")
        }
    }

    @Test
    fun `the palette carries the pack's corner style, and Classic is standard`() {
        assertEquals(ThemeCorners.STANDARD, ThemePacks.CLASSIC.corners)
        for (pack in ThemePacks.BUILT_IN) for (mode in listOf("dark", "light")) {
            val p = SwonalThemeTokens.resolve(mode, "#00F0FF", mode == "dark", pack)
            assertEquals(pack.corners, p.corners, pack.id)
            assertEquals(pack.corners.radiusDp(14f) * 2f, p.cornerRadiusPx(14f, 2f), pack.id)
        }
    }

    @Test
    fun `every themed drawable scales its radius, the warning and critical ones never do`() {
        val source = File("src/main/java/com/swonal/kiosk/theme/SwonalThemeTokens.kt").readText().replace("\r\n", "\n")
        fun body(fn: String): String {
            val start = source.indexOf("fun $fn(")
            assertTrue(start >= 0, "no $fn")
            val end = source.indexOf("\n    fun ", start + 1).let { if (it < 0) source.length else it }
            return source.substring(start, end)
        }
        val themed = listOf(
            "surfaceCardDrawable", "solidSurfaceDrawable", "secondaryBarDrawable", "elevatedPillDrawable",
            "accentPillDrawable", "accentMutedDrawable", "successPillDrawable", "recessedStripDrawable", "dialogCardDrawable",
            "panelCardDrawable"
        )
        for (fn in themed) {
            val b = body(fn)
            assertTrue(b.contains("cornerRadiusPx(radiusDp, dp)"), fn)
            assertTrue(!b.contains("radiusDp * dp"), "$fn converts a radius without the corner style")
        }
        for (fn in listOf("warningPillDrawable", "criticalBannerDrawable")) {
            val b = body(fn)
            assertTrue(b.contains("radiusDp * dp"), fn)
            assertTrue(!b.contains("cornerRadiusPx") && !b.contains("corners"), "$fn must keep today's radius in every pack")
        }
        // Every palette drawable taking a radius is in one list or the other.
        val all = Regex("""fun (\w+Drawable)\([^)]*radiusDp""").findAll(source).map { it.groupValues[1] }.toSet()
        assertEquals(all, (themed + "warningPillDrawable" + "criticalBannerDrawable").toSet())
    }

    /** CodeRabbit on #367: two main-screen drawables built outside the palette's own ones. */
    @Test
    fun `the Complete Set countdown overlay and the heart-rate pill follow the corner style`() {
        val activity = File("src/main/java/com/swonal/kiosk/ui/MainActivity.kt").readText().replace("\r\n", "\n")
        fun body(fn: String): String = functionBody(activity, fn)
        // The overlay drains over an accent pill (pack corners): same radius, or it pokes out of it.
        val countdown = body("createCountdownButtonDrawable")
        assertTrue(countdown.contains("p.accentPillDrawable(d, radiusDp, "), countdown)
        assertTrue(countdown.contains("cornerRadius = p.cornerRadiusPx(radiusDp, d)"), "the countdown overlay ignores the corner style")
        assertTrue(!countdown.contains("radiusDp * d"), countdown)
        // The idle heart-rate pill is a palette drawable cached by a key: a held corner style can apply
        // with the colors unchanged, so the key must change with the corners.
        val hr = body("renderHeartRatePill")
        assertTrue(hr.contains("p.elevatedPillDrawable("), hr)
        val key = Regex("""val tagKey = "(.*)"""").find(hr)?.groupValues?.get(1).orEmpty()
        assertTrue(key.contains("\${p.corners}"), "the heart-rate pill's cache key leaves out the corners: $key")
    }

    /** The helper above takes exactly one function, whatever kind of member follows it (Neon on #367). */
    @Test
    fun `functionBody stops at the function's own closing brace`() {
        val source = """
            |class A {
            |    private fun first(x: Int): Int {
            |        val s = "${'$'}{x}"
            |        if (x > 0) { return 1 }
            |        return 0
            |    }
            |    override fun toString(): String = "radiusDp * d"
            |    internal fun third() {}
            |}
        """.trimMargin()
        val body = functionBody(source, "first")
        assertTrue(body.startsWith("private fun first(") && body.endsWith("return 0\n    }"), body)
        assertTrue(!body.contains("toString") && !body.contains("third"), body)
    }

    /** Neon review 3 of #367: a default lambda, braces in comments and strings, and an expression body. */
    @Test
    fun `functionBody skips the parameters, comments and strings, and refuses an expression body`() {
        val source = """
            |class A {
            |    private fun withDefault(onDone: () -> Unit = {}) {
            |        // if (x) {
            |        /* } */
            |        val s = "}"
            |        val c = '}'
            |        call()
            |    }
            |    private fun expression(x: Int) = x + 1
            |    private fun next() { other() }
            |}
        """.trimMargin()
        val body = functionBody(source, "withDefault")
        assertTrue(body.contains("call()") && body.endsWith("call()\n    }"), body)
        assertTrue(!body.contains("expression"), body)
        val refused = runCatching { functionBody(source, "expression") }.exceptionOrNull()
        assertTrue(refused is AssertionError && refused.message.orEmpty().contains("expression body"), refused.toString())
    }

    /**
     * The source of the function [fn] in [source], from `private fun fn(` to its balanced closing brace,
     * not just up to the next `private fun`. The parameter list is skipped first (a default `= {}` there
     * isn't the body), an expression body (`= ...`) fails rather than running on into the next member,
     * and braces in comments, strings and char literals don't count.
     */
    private fun functionBody(source: String, fn: String): String {
        val start = source.indexOf("private fun $fn(")
        assertTrue(start >= 0, "no $fn")
        var i = skipBalanced(source, start + "private fun $fn".length, '(', ')')
        while (i < source.length && source[i] != '{' && source[i] != '=') i++
        assertTrue(i < source.length && source[i] == '{', "$fn has an expression body or none")
        val end = skipBalanced(source, i, '{', '}')
        return source.substring(start, end)
    }

    /**
     * From the [open] character at [from] to just past its matching [close], skipping `//` and `/* */`
     * comments, string literals (plain and raw) and char literals.
     */
    private fun skipBalanced(source: String, from: Int, open: Char, close: Char): Int {
        assertTrue(source[from] == open, "expected '$open' at $from")
        var depth = 0
        var i = from
        while (i < source.length) {
            when {
                source.startsWith("//", i) -> i = source.indexOf('\n', i).let { if (it < 0) source.length else it }
                source.startsWith("/*", i) -> i = source.indexOf("*/", i + 2).let { if (it < 0) source.length else it + 2 }
                source.startsWith("\"\"\"", i) -> i = source.indexOf("\"\"\"", i + 3).let { if (it < 0) source.length else it + 3 }
                source[i] == '"' || source[i] == '\'' -> {
                    val quote = source[i]
                    i++
                    while (i < source.length && source[i] != quote) i += if (source[i] == '\\') 2 else 1
                    i++
                }
                else -> {
                    if (source[i] == open) depth++
                    if (source[i] == close && --depth == 0) return i + 1
                    i++
                }
            }
        }
        throw AssertionError("unbalanced '$open' from $from")
    }
}
