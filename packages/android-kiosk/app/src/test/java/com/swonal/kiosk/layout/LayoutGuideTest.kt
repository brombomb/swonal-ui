package com.swonal.kiosk.layout

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * `docs/LAYOUTS.md` says what the code does: its tables are generated from [LayoutWidget] and [WeightStyle],
 * and its example and its sample message come out of the checker. After changing the list, run this with
 * `UPDATE_LAYOUT_DOCS=1` and commit the guide with the change.
 */
class LayoutGuideTest {

    private val file = File("../../../docs/LAYOUTS.md")
    private val update = System.getenv("UPDATE_LAYOUT_DOCS") == "1"

    private fun code(ids: Iterable<String>) = ids.joinToString(", ") { "`$it`" }

    private fun areas(widget: LayoutWidget): String {
        fun list(areas: Set<LayoutArea>) = code(LayoutArea.values().filter { it in areas }.map { it.id })
        val same = widget.versions.map { it.areas }.distinct().size == 1
        return if (same) list(widget.defaultVersion.areas)
        else widget.versions.groupBy { it.areas }.entries.joinToString("; ") { (a, v) -> "${code(v.map { it.id })}: ${list(a)}" }
    }

    private fun size(widget: LayoutWidget) =
        widget.versions.map { "${it.minWidthDp} x ${it.minHeightDp}" }.distinct().joinToString(", ")

    private fun level(widget: LayoutWidget): String = when (val l = widget.level) {
        is LayoutLevel.OnScreen -> "On screen: ${code(l.moments.map { it.id })}"
        is LayoutLevel.Reachable -> "Reachable: ${if (l.moments.size == LayoutMoment.values().size) "always" else code(l.moments.map { it.id })}"
        LayoutLevel.Optional -> "Optional"
    }

    private fun table(head: List<String>, rows: List<List<String>>): String =
        (listOf(head, head.map { "---" }) + rows).joinToString("\n") { it.joinToString(" | ", "| ", " |") }

    private fun generated(): Map<String, String> {
        val (optional, required) = LayoutWidget.values().partition { it.level == LayoutLevel.Optional }
        return mapOf(
            "required" to table(
                listOf("Widget", "Shows", "Level", "Areas", "Smallest size (dp)"),
                required.map { listOf("`${it.id}`", it.shows, level(it), areas(it), size(it)) }
            ),
            "optional" to table(
                listOf("Widget", "Shows", "Versions", "Areas", "Smallest size (dp)"),
                optional.map { listOf("`${it.id}`", it.shows, code(it.versions.map { v -> v.id }), areas(it), size(it)) }
            ),
            "conditions" to table(listOf("Condition", "Holds when"), WhenCondition.values().map { listOf("`${it.id}`", it.shows) }),
            "styles" to table(listOf("Style", "What it's like", "Status"), WeightStyle.values().map { listOf("`${it.id}`", it.shows, it.status) })
        )
    }

    private fun withTables(text: String): String = generated().entries.fold(text) { t, (name, table) ->
        val open = "<!-- GENERATED:$name -->"
        val close = "<!-- /GENERATED:$name -->"
        assertEquals(1, Regex.fromLiteral(open).findAll(t).count(), open)
        t.substringBefore(open) + "$open\n$table\n$close" + t.substringAfter(open).substringAfter(close)
    }

    @Test
    fun `the tables match the widget list`() {
        val text = file.readText()
        val fresh = withTables(text)
        if (update) file.writeText(fresh)
        else assertEquals(fresh, text, "docs/LAYOUTS.md is out of date: run this test with UPDATE_LAYOUT_DOCS=1")
    }

    @Test
    fun `the example is a layout the app accepts`() {
        val examples = Regex("```json\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(file.readText()).map { it.groupValues[1] }.toList()
        assertEquals(1, examples.size)
        val r = ScreenLayoutCodec.parse(examples.single())
        assertTrue(r is LayoutParseResult.Ok, r.toString())
        assertEquals(emptyList<String>(), (r as LayoutParseResult.Ok).warnings)
    }

    @Test
    fun `the sample message is what the checker says`() {
        val quoted = file.readLines().single { it.startsWith("> At `rest`") }.removePrefix("> ")
        val r = ScreenLayoutCodec.parse(
            """{"format": "swonal-layout", "schemaVersion": 1, "id": "x", "name": "X", "version": 1, "screens": {"workout": {
               "weightControl": {"style": "classic", "place": "middle"},
               "areas": {"top": ["lifter", "menu", "status"], "upper": ["exercise", ["reps", "log-set"], "rest"],
                         "right": [{"panel": "Modes", "opens": ["modes", "attachment"]}], "lower": ["weight-steps", ["navigate", "finish"]]},
               "moments": {"rest": {"right": []}}}}}"""
        )
        assertEquals(LayoutParseResult.Rejected(listOf(quoted)), r)
    }

    @Test
    fun `nothing listed as missing is in the app`() {
        val missing = file.readText().substringAfter("### Not in the app yet").substringBefore("### ")
        val ids = Regex("""(?m)^\| `([a-z-]+)` \|""").findAll(missing).map { it.groupValues[1] }.toList()
        assertTrue(ids.size >= 5, ids.toString())
        assertEquals(emptyList<String>(), ids.filter { LayoutWidget.fromId(it) != null })
    }
}
