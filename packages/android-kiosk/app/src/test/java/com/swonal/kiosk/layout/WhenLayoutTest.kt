package com.swonal.kiosk.layout

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** `when` in a layout file: what is read, what is only warned about, and that it moves nothing. */
class WhenLayoutTest {

    private val standard = File("src/main/assets/layouts/standard.json").readText()
    private val flow = File("src/main/assets/layouts/flow.json").readText()

    private fun ok(text: String) = when (val r = ScreenLayoutCodec.parse(text)) {
        is LayoutParseResult.Ok -> r
        is LayoutParseResult.Rejected -> throw AssertionError(r.problems.joinToString("\n"))
    }

    /** [text] with a `when` on every place that names [widget]. */
    private fun ruled(text: String, widget: String, rule: String = "\"even-lift\""): String {
        assertTrue("\"$widget\"" in text, widget)
        return text.replace("\"$widget\"", """{ "widget": "$widget", "when": $rule }""")
    }

    private fun file(upper: String = """["exercise"]""", lower: String, extra: String = "", moments: String = "") =
        """{ "format": "swonal-layout", "schemaVersion": 1, "id": "t", "name": "T", "version": 1, "screens": { "workout": {
           "weightControl": { "style": "classic", "place": "middle" },
           "areas": { "top": ["lifter", "menu", "status"], "upper": $upper, "edges": "cable-bars", "lower": $lower$extra }$moments } } }"""

    private val rows = """"weight-steps", ["reps", "log-set", "finish"], "modes", "attachment", "navigate", "rest""""

    @Test
    fun `a condition or a list of them is read on an optional widget in the rows`() {
        val one = ok(file(lower = """[$rows, { "widget": "heart-rate", "when": "even-lift" }]"""))
        assertEquals(mapOf(LayoutWidget.HEART_RATE to setOf(WhenCondition.EVEN_LIFT)), one.layout.rules)
        assertEquals(ok(file(lower = """[$rows, "heart-rate"]""")).warnings, one.warnings)
        val list = ok(file(lower = """[$rows]""", extra = """, "bottom": [{ "widget": "heart-rate", "when": ["arms-off", "arms-moving"] }]"""))
        assertEquals(setOf(WhenCondition.ARMS_OFF, WhenCondition.ARMS_MOVING), list.layout.rules[LayoutWidget.HEART_RATE])
        assertEquals(emptyMap<Any, Any>(), ok(file(lower = """[$rows, { "widget": "heart-rate", "when": null }]""")).layout.rules)
    }

    @Test
    fun `a condition this swonal doesn't know shows the widget and is named`() {
        fun read(rule: String) = ok(file(lower = """[$rows, { "widget": "heart-rate", "when": $rule }]"""))
        val plain = ok(file(lower = """[$rows, "heart-rate"]"""))
        val typo = read("\"even-lifts\"")
        assertEquals(emptyMap<Any, Any>(), typo.layout.rules)
        assertEquals(
            listOf(
                "`areas`, `lower`: this swonal doesn't know the condition `even-lifts` in `when` on `heart-rate`, " +
                    "so the widget is always shown. Did you mean `even-lift`?"
            ),
            typo.warnings - plain.warnings.toSet()
        )
        // One unknown in a list: shown.
        val list = read("""["even-lift", "rest-over"]""")
        assertEquals(emptyMap<Any, Any>(), list.layout.rules)
        assertTrue(list.warnings.any { "`rest-over`" in it && "Did you mean" !in it })
    }

    /** So that a later swonal can add "not" or "one of these" without its layouts being refused here. */
    @Test
    fun `a condition written in a newer form shows the widget`() {
        val plain = ok(file(lower = """[$rows, "heart-rate"]"""))
        listOf("""{ "not": "arms-off" }""", """["even-lift", { "not": "arms-off" }]""", """["even-lift", ["arms-off", "arms-moving"]]""").forEach {
            val r = ok(file(lower = """[$rows, { "widget": "heart-rate", "when": $it }]"""))
            assertEquals(emptyMap<Any, Any>(), r.layout.rules, it)
            assertEquals(
                listOf("`areas`, `lower`: `when` on `heart-rate` has a condition in a form this swonal doesn't know, so the widget is always shown."),
                r.warnings - plain.warnings.toSet(), it
            )
        }
    }

    @Test
    fun `an empty list or anything but names is a problem`() {
        listOf(
            "[]", "7", "true", "[1]", """["even-lift", 2]""", """[1, { "not": "arms-off" }]""", """[true, []]"""
        ).forEach {
            val r = ScreenLayoutCodec.parse(file(lower = """[$rows, { "widget": "heart-rate", "when": $it }]"""))
            assertEquals(
                listOf(
                    "`areas`, `lower`: `when` on `heart-rate` must be a condition's name, such as \"even-lift\", or a list of names. " +
                        "Fix it, or remove `when`."
                ),
                (r as LayoutParseResult.Rejected).problems, it
            )
        }
    }

    @Test
    fun `SAFETY a required widget, a panel and the other areas keep no rule, and say so`() {
        fun ignored(expected: String, text: String) {
            val r = ok(text)
            assertEquals(emptyMap<Any, Any>(), r.layout.rules)
            assertTrue(expected in r.warnings, r.warnings.toString())
        }
        // Even a value that would be a problem elsewhere never refuses the file here.
        ignored(
            "`areas`, `lower`: `when` on `weight-steps` was ignored: a widget a layout has to have is always shown.",
            file(lower = """[{ "widget": "weight-steps", "when": [] }, ["reps", "log-set", "finish"], "modes", "attachment", "navigate", "rest"]""")
        )
        ignored(
            "`areas`, `lower`, panel \"More\": `when` on `records` was ignored: a widget in a panel is always shown.",
            file(lower = """[$rows, { "panel": "More", "opens": [{ "widget": "records", "when": "even-lift" }] }]""")
        )
        ignored(
            "`areas`, `lower`: `when` on a panel was ignored: its button is always shown.",
            file(lower = """[$rows, { "panel": "More", "when": "even-lift", "opens": ["records"] }]""")
        )
        ignored(
            "`areas`, `edges`: `when` on `cable-bars` was ignored: it only works in `upper`, `lower` and `bottom`.",
            file(lower = "[$rows]").replace("\"cable-bars\"", """{ "widget": "cable-bars", "when": "even-lift" }""")
        )
        ignored(
            "`areas`, `top`: `when` on `audio` was ignored: it only works in `upper`, `lower` and `bottom`.",
            file(lower = "[$rows]").replace(
                """"menu", "status"""", """"menu", "status", { "widget": "audio", "version": "button", "when": "even-lift" }"""
            )
        )
        ignored(
            "`areas`, `left`: `when` on `finish` was ignored: a widget a layout has to have is always shown.",
            file(
                lower = """["weight-steps", ["reps", "log-set"], "modes", "attachment", "navigate", "rest"]""",
                extra = """, "left": [{ "widget": "finish", "when": "even-lift" }]"""
            )
        )
    }

    @Test
    fun `different rules for one widget show it, with a warning`() {
        val r = ok(
            file(
                lower = """[$rows, { "widget": "heart-rate", "when": "even-lift" }]""",
                moments = """, "moments": { "ready": { "lower": [$rows, "heart-rate"] } }"""
            )
        )
        assertEquals(emptyMap<Any, Any>(), r.layout.rules)
        assertTrue(r.warnings.any { it.startsWith("`heart-rate` has a different `when`") })
    }

    @Test
    fun `a widget with a rule in a row and none in a panel is shown, with a warning`() {
        val r = ok(
            file(
                lower = """[$rows, { "widget": "heart-rate", "when": "even-lift" }]""",
                moments = """, "moments": { "ready": { "lower": [$rows, { "panel": "More", "opens": ["heart-rate"] }] } }"""
            )
        )
        assertEquals(emptyMap<Any, Any>(), r.layout.rules)
        assertTrue(r.warnings.any { it.startsWith("`heart-rate` has a different `when`") }, r.warnings.toString())
    }

    @Test
    fun `SAFETY a rule changes neither how the screen is drawn nor the room it takes`() {
        // Today's own screen: its parts, and a widget inside one of today's boxes.
        listOf(standard, flow).forEach { text ->
            val plain = ScreenArrangement.of(ok(text).layout)
            val widgets = LayoutWidget.values().filter {
                it.level == LayoutLevel.Optional && it != LayoutWidget.CABLE_BARS && "\"${it.id}\"" in text
            }
            assertTrue(widgets.size > 5)
            val changed = widgets.fold(text) { t, w -> ruled(t, w.id) }
            val r = ok(changed)
            assertEquals(ok(text).warnings, r.warnings)
            val drawn = ScreenArrangement.of(r.layout)
            val rules = widgets.associateWith { setOf(WhenCondition.EVEN_LIFT) }
            when (plain) {
                is ScreenArrangement.Result.Parts -> {
                    assertEquals(emptyMap<Any, Any>(), plain.rules)
                    assertEquals(plain.copy(rules = rules), drawn)
                }
                is ScreenArrangement.Result.Built -> {
                    assertEquals(emptyMap<Any, Any>(), plain.rules)
                    assertEquals(plain.copy(rules = rules), drawn)
                    assertEquals(
                        ScreenArrangement.neededHeightDp(plain.plan),
                        ScreenArrangement.neededHeightDp((drawn as ScreenArrangement.Result.Built).plan)
                    )
                }
                is ScreenArrangement.Result.NotYet -> throw AssertionError(plain.reason)
            }
        }
    }

    @Test
    fun `balance alone can have a rule in the strip it shares with speed`() {
        val drawn = ScreenArrangement.of(ok(ruled(standard, "symmetry")).layout) as ScreenArrangement.Result.Parts
        assertEquals(mapOf(LayoutWidget.SYMMETRY to setOf(WhenCondition.EVEN_LIFT)), drawn.rules)
        assertEquals(ScreenPart.values().toList(), drawn.order)
        val built = ScreenArrangement.of(ok(ruled(flow, "symmetry")).layout) as ScreenArrangement.Result.Built
        assertTrue(built.plan.below.any { it.widgets == listOf(LayoutWidget.SYMMETRY, LayoutWidget.SPEED) })
        assertNull(built.plan.omitted.firstOrNull { it == LayoutWidget.SYMMETRY })
    }

    @Test
    fun `the arm setup and the demo still share a space when they have rules`() {
        val drawn = ScreenArrangement.of(ok(ruled(ruled(flow, "arm-setup", "\"arms-off\""), "demo")).layout)
        val plan = (drawn as ScreenArrangement.Result.Built).plan
        assertTrue(plan.upper.any { it.demoAfter })
        assertEquals(setOf(LayoutWidget.ARM_SETUP, LayoutWidget.DEMO), drawn.rules.keys)
    }
}
