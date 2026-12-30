package com.swonal.kiosk.layout

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What a layout file can say, what refuses it, and the words it's refused with. */
class ScreenLayoutCodecTest {

    private val areas = mapOf(
        "top" to """["lifter", "menu", "status"]""",
        "upper" to """["exercise", ["reps", "log-set"], "rest"]""",
        "right" to """[{ "panel": "Modes", "opens": ["modes", "attachment"] }]""",
        "lower" to """["weight-steps", ["navigate", "finish"]]"""
    )

    private fun obj(fields: Map<String, String>) = fields.entries.joinToString(", ", "{ ", " }") { (k, v) -> "\"$k\": $v" }

    private fun file(changes: Map<String, String?> = emptyMap(), areaChanges: Map<String, String?> = emptyMap()): String {
        fun Map<String, String>.changed(by: Map<String, String?>) =
            (this + by).filterValues { it != null }.mapValues { it.value!! }
        return obj(
            mapOf(
                "format" to "\"swonal-layout\"", "schemaVersion" to "1", "id" to "\"mine\"", "name" to "\"Mine\"",
                "author" to "\"alex\"", "version" to "3", "dial" to """{ "style": "classic", "place": "low" }""",
                "areas" to obj(areas.changed(areaChanges))
            ).changed(changes)
        )
    }

    private fun ok(text: String): ScreenLayout = when (val r = ScreenLayoutCodec.parse(text)) {
        is LayoutParseResult.Ok -> r.also { assertEquals(emptyList<String>(), it.warnings) }.layout
        is LayoutParseResult.Rejected -> throw AssertionError("refused: ${r.problems.joinToString("\n")}\n$text")
    }

    private fun problems(text: String): List<String> = when (val r = ScreenLayoutCodec.parse(text)) {
        is LayoutParseResult.Ok -> throw AssertionError("accepted: $text")
        is LayoutParseResult.Rejected -> r.problems
    }

    private fun assertProblem(expected: String, text: String) = assertEquals(listOf(expected), problems(text))

    @Test
    fun `a small layout is read whole`() {
        val layout = ok(file())
        assertEquals(listOf("mine", "Mine", "alex"), listOf(layout.id, layout.name, layout.author))
        assertEquals(3, layout.version)
        assertEquals(DialStyle.CLASSIC to DialPlace.LOW, layout.dialStyle to layout.dialPlace)
        val upper = layout.guided.areas.rowsIn(LayoutArea.UPPER)
        assertEquals(3, upper.size)
        assertEquals(listOf(listOf(LayoutItem.Module(LayoutModule.REPS)), listOf(LayoutItem.Module(LayoutModule.LOG_SET))), upper[1].columns)
        val panel = layout.guided.areas.itemsIn(LayoutArea.RIGHT).single() as LayoutItem.Panel
        assertEquals("Modes" to listOf(LayoutModule.MODES, LayoutModule.ATTACHMENT), panel.label to panel.opens.map { it.module })
        assertEquals(layout.guided, layout.freeLift)
    }

    @Test
    fun `a moment replaces only the areas it names`() {
        val layout = ok(
            file(
                mapOf("moments" to """{ "rest": { "upper": ["rest", { "module": "up-next", "version": "compact" }], "back": { "show": "demo", "dim": 60 } } }"""),
                mapOf("upper" to """["exercise", ["reps", "log-set"]]""")
            )
        )
        val rest = layout.guided.at(LayoutMoment.REST)
        assertEquals(listOf(LayoutModule.REST, LayoutModule.UP_NEXT), rest.itemsIn(LayoutArea.UPPER).map { (it as LayoutItem.Module).module })
        assertEquals("compact", (rest.itemsIn(LayoutArea.UPPER)[1] as LayoutItem.Module).version.id)
        assertEquals(BackLayer(BackLayer.Show.DEMO, 60), rest.back)
        assertEquals(layout.guided.areas.rowsIn(LayoutArea.LOWER), rest.rowsIn(LayoutArea.LOWER))
        assertEquals(layout.guided.areas, layout.guided.at(LayoutMoment.LIFTING))
    }

    @Test
    fun `free lift changes go in first, so a moment still wins over an area`() {
        val layout = ok(
            file(
                mapOf(
                    "moments" to """{ "rest": { "lower": ["weight-steps", ["navigate", "finish"], "heart-rate"] } }""",
                    "freeLift" to """{ "areas": { "lower": ["weight-steps", ["navigate", "finish"], "records"] }, "moments": { "set": { "edges": "cable-bars" } } }"""
                )
            )
        )
        fun last(screens: LayoutScreens, m: LayoutMoment) = (screens.at(m).itemsIn(LayoutArea.LOWER).last() as LayoutItem.Module).module
        assertEquals(LayoutModule.FINISH, last(layout.guided, LayoutMoment.READY))
        assertEquals(LayoutModule.RECORDS, last(layout.freeLift, LayoutMoment.READY))
        assertEquals(LayoutModule.HEART_RATE, last(layout.freeLift, LayoutMoment.REST))
        assertEquals(1, layout.freeLift.at(LayoutMoment.SET).itemsIn(LayoutArea.EDGES).size)
        assertEquals(0, layout.guided.at(LayoutMoment.SET).itemsIn(LayoutArea.EDGES).size)
    }

    @Test
    fun `an empty list clears an area`() {
        val layout = ok(file(mapOf("moments" to """{ "rest": { "edges": [] } }"""), mapOf("edges" to "\"cable-bars\"")))
        assertEquals(1, layout.guided.at(LayoutMoment.LIFTING).itemsIn(LayoutArea.EDGES).size)
        assertEquals(emptyList<LayoutItem>(), layout.guided.at(LayoutMoment.REST).itemsIn(LayoutArea.EDGES))
    }

    @Test
    fun `text that isn't a layout file`() {
        val json = "This isn't a JSON object. Check for a missing comma or quote, a comma after the last item, or a comment."
        listOf("", "[]", "42", "{", """{"format": "swonal-layout",}""", """{} // hi""", """{"a": b}""").forEach { assertProblem(json, it) }
        assertProblem("This isn't a layout file: `format` must be \"swonal-layout\".", """{"format": "swonal-theme"}""")
        assertProblem("`schemaVersion` must be 1.", file(mapOf("schemaVersion" to "1.0")))
        assertProblem("`schemaVersion` must be 1.", file(mapOf("schemaVersion" to null)))
        assertProblem(
            "This layout was made for a newer swonal (`schemaVersion` 2, this one reads 1). Update swonal to use it.",
            file(mapOf("schemaVersion" to "2"))
        )
        assertProblem("The file is larger than 32 KiB.", file(mapOf("pad" to "\"${"x".repeat(ScreenLayoutCodec.MAX_BYTES)}\"")))
        // The cap is on bytes: 12,000 of these are 36,000.
        assertProblem("The file is larger than 32 KiB.", file(mapOf("pad" to "\"${"\u20ac".repeat(12_000)}\"")))
        assertProblem("The file starts with a hidden mark some editors add. Save it again as UTF-8 \"without BOM\".", "\uFEFF" + file())
        assertProblem("The text holds half of a character pair (a broken `\\u` escape).", file(mapOf("name" to "\"\\ud83d\"")))
    }

    @Test
    fun `every mistake in the shape is listed at once`() {
        val found = problems(
            file(
                mapOf("id" to "\"My Layout\"", "version" to "0", "name" to "\"\"", "dial" to """{ "style": "ring", "place": "low" }"""),
                mapOf("upper" to """["exercize"]""", "uper" to "[]")
            )
        )
        assertEquals(
            listOf(
                "`id` must be 1-40 lowercase letters, digits or dashes, starting with a letter or digit.",
                "`name` must be 1-40 characters of text.",
                "`version` must be a whole number of at least 1.",
                "`dial.style` is \"ring\", which this swonal doesn't have. Use \"classic\".",
                "`areas`, `upper`: there is no module `exercize`. Did you mean `exercise`?",
                "`areas` names the area `uper`, which doesn't exist. Use \"top\", \"upper\", \"left\", \"right\", \"edges\", \"lower\", \"bottom\" or \"back\". Did you mean `upper`?"
            ),
            found
        )
    }

    @Test
    fun `names that don't exist`() {
        assertProblem(
            "`areas`, `bottom`: there is no module `lap-counter`. Check the name in docs/LAYOUTS.md. If it's a new module, update swonal.",
            file(areaChanges = mapOf("bottom" to """["lap-counter"]"""))
        )
        assertProblem(
            "`areas`, `bottom`: the version of `up-next` is \"huge\", which this swonal doesn't have. Use \"card\" or \"compact\".",
            file(areaChanges = mapOf("bottom" to """[{ "module": "up-next", "version": "huge" }]"""))
        )
        assertProblem(
            "There is no moment `resting`. Use \"setup\", \"ready\", \"lifting\", \"set\" or \"rest\".",
            file(mapOf("moments" to """{ "resting": {} }"""))
        )
        assertProblem(
            "`areas`, `back.show` is \"video\", which this swonal doesn't have. Use \"background\" or \"demo\".",
            file(areaChanges = mapOf("back" to """{ "show": "video" }"""))
        )
        assertProblem(
            "`areas`, `back.dim` must be a whole number from 0 (clear) to 100 (black).",
            file(areaChanges = mapOf("back" to """{ "show": "demo", "dim": 101 }"""))
        )
    }

    @Test
    fun `the dial can't be put in an area`() {
        assertProblem(
            "`areas`, `bottom`: the dial doesn't go in an area. It has its own `dial` part at the top of the file.",
            file(areaChanges = mapOf("bottom" to """["dial"]"""))
        )
        assertProblem(
            "`areas` names `dial`, which isn't an area. The dial has its own `dial` part at the top of the file.",
            file(areaChanges = mapOf("dial" to """["exercise"]"""))
        )
        assertProblem("`dial` is missing. Add `\"dial\": { \"style\": \"classic\", \"place\": \"middle\" }`.", file(mapOf("dial" to null)))
    }

    @Test
    fun `lists nest as rows, columns and stacks, and no further`() {
        val stacked = ok(file(areaChanges = mapOf("bottom" to """[[["last-time", "records"], "demo"]]""")))
        assertEquals(listOf(2, 1), stacked.guided.areas.rowsIn(LayoutArea.BOTTOM).single().columns.map { it.size })
        assertProblem(
            "`areas`, `bottom` has a list inside the list. A row can hold columns, and a column can hold modules, but no further.",
            file(areaChanges = mapOf("bottom" to """[[["last-time", ["records"]], "demo"]]"""))
        )
        assertProblem(
            "`areas`, `top` has a list inside the list. The top bar is one row, side by side.",
            file(areaChanges = mapOf("top" to """["lifter", "menu", "status", ["audio"]]"""))
        )
        assertProblem(
            "`areas`, `left` has a list inside the list. Beside the dial there is only room for modules under each other.",
            file(areaChanges = mapOf("left" to """[["finish"]]"""))
        )
        assertProblem("`areas`, `bottom` has an empty row. Remove it.", file(areaChanges = mapOf("bottom" to "[[]]")))
        assertProblem(
            "`areas`, `bottom` has a row of 4; 3 side by side is the most.",
            file(areaChanges = mapOf("bottom" to """[["last-time", "records", "heart-rate", "coach"]]"""))
        )
        assertProblem(
            "`areas`, `edges` holds one module, not a list. Write it without the [ ].",
            file(areaChanges = mapOf("edges" to """["cable-bars"]"""))
        )
    }

    @Test
    fun `a module only goes where it fits, and the message says where`() {
        assertProblem("`areas`, `left`: `speed` can't go there. It fits in `upper`, `lower` or `bottom`.", file(areaChanges = mapOf("left" to """["speed"]""")))
        assertProblem("`areas`, `edges`: `speed` can't go there. It fits in `upper`, `lower` or `bottom`.", file(areaChanges = mapOf("edges" to "\"speed\"")))
        assertProblem(
            "`areas`, `top`: `audio` can't go there. Its version `button` can.",
            file(areaChanges = mapOf("top" to """["lifter", "menu", "status", "audio"]"""))
        )
        ok(file(areaChanges = mapOf("top" to """["lifter", "menu", "status", { "module": "audio", "version": "button" }]""")))
    }

    @Test
    fun `panels`() {
        assertProblem(
            "`areas`, `left`: the panel \"More\" holds another panel. Everything has to be one tap away.",
            file(areaChanges = mapOf("left" to """[{ "panel": "More", "opens": ["records", { "panel": "Deeper", "opens": ["coach"] }] }]"""))
        )
        assertProblem(
            "`areas`, `left`: the panel \"More\" needs `opens`, a list of the modules in it.",
            file(areaChanges = mapOf("left" to """[{ "panel": "More" }]"""))
        )
        assertProblem(
            "`areas`, `left`: a panel's name must be 1-16 characters of text.",
            file(areaChanges = mapOf("left" to """[{ "panel": "Seventeen letters", "opens": ["coach"] }]"""))
        )
        assertProblem(
            "`areas`, `left`: `cable-bars` can't go in a panel (\"More\").",
            file(areaChanges = mapOf("left" to """[{ "panel": "More", "opens": ["cable-bars"] }]"""))
        )
        assertProblem(
            "`areas`, `left`: `audio` can't go in a panel (\"More\"). Its version `bar` can.",
            file(areaChanges = mapOf("left" to """[{ "panel": "More", "opens": [{ "module": "audio", "version": "button" }] }]"""))
        )
        assertProblem(
            "`rest` can't be in a panel: it has to be on the screen itself.",
            file(areaChanges = mapOf("upper" to """["exercise", ["reps", "log-set"]]""", "left" to """[{ "panel": "Rest", "opens": ["rest"] }]"""))
        )
    }

    @Test
    fun `an unknown key is skipped with a warning`() {
        val r = ScreenLayoutCodec.parse(file(mapOf("moment" to "{}", "\$schema" to "\"x\"", "notes" to "\"hi\"")))
        assertTrue(r is LayoutParseResult.Ok, r.toString())
        assertEquals(
            listOf(
                "`moment` means nothing in a layout file, so it was skipped. Did you mean `moments`?",
                "`notes` means nothing in a layout file, so it was skipped."
            ),
            (r as LayoutParseResult.Ok).warnings
        )
    }

    @Test
    fun `messages don't repeat hidden or endless text from the file`() {
        val found = problems(file(areaChanges = mapOf("bottom" to "[\"a\\u202eb${"c".repeat(80)}\"]"))).single()
        assertTrue(!found.contains('\u202e') && found.length < 180, found)
    }

    @Test
    fun `leaving out any required module is refused at every moment it's needed`() {
        for (module in LayoutModule.values().filter { it.level != LayoutLevel.Optional }) {
            val without = areas.mapValues { (_, v) ->
                v.replace(Regex("\"${module.id}\",? ?"), "").replace(", ]", "]").replace(",  ]", "]").replace("[], ", "")
            }.mapValues { it.value.replace(Regex(""", \]"""), "]") }
            val found = problems(file(areaChanges = without))
            val at = when (val l = module.level) {
                is LayoutLevel.OnScreen -> l.moments
                is LayoutLevel.Reachable -> l.moments
                LayoutLevel.Optional -> emptySet()
            }
            assertEquals(1, found.size, found.toString())
            assertTrue(found.single().startsWith("`${module.id}` "), found.single())
            val said = found.single().removePrefix("`${module.id}` ")
            // The file has no `setup` moment, so that one is `ready` and isn't named.
            LayoutMoment.values().filter { it != LayoutMoment.SETUP }.forEach { assertEquals(it in at, said.contains("`${it.id}`"), "${module.id} at ${it.id}: $said") }
        }
    }

    @Test
    fun `the weight buttons stay in reach while lifting, the modes needn't`() {
        ok(file(mapOf("moments" to """{ "lifting": { "right": [] } }""")))
        assertProblem(
            "At `lifting`, `weight-steps` can't be reached. Your `lifting` moment replaces the area `lower`, which held it. " +
                "Put it in another area, or add it to `lower` for that moment.",
            file(mapOf("moments" to """{ "lifting": { "lower": ["records"] } }"""))
        )
    }

    @Test
    fun `a panel lost at a moment is explained`() {
        assertProblem(
            "At `rest`, `modes` and `attachment` can't be reached. Your `rest` moment replaces the area `right`, which held the Modes panel. " +
                "Put the panel in another area, or add it to `right` for that moment.",
            file(mapOf("moments" to """{ "rest": { "right": ["finish"], "lower": ["weight-steps", "navigate"] } }"""))
        )
    }

    @Test
    fun `free lift is held to the same rules`() {
        assertProblem(
            "In Free Lift: `finish` can't be reached at `ready`, `set` and `rest`. Add it to an area or a panel.",
            file(mapOf("freeLift" to """{ "areas": { "lower": ["weight-steps", "navigate"] } }"""))
        )
    }

    @Test
    fun `a module is on the screen once`() {
        assertProblem(
            "`demo` is in the layout more than once at `ready`, `lifting`, `set` and `rest`. Keep one of them.",
            file(areaChanges = mapOf("bottom" to """["demo"]""", "back" to """{ "show": "demo" }"""))
        )
        assertProblem(
            "`modes` is in the layout more than once at `rest`. Keep one of them.",
            file(mapOf("moments" to """{ "rest": { "bottom": ["modes"] } }"""))
        )
    }

    @Test
    fun `what doesn't fit is refused with its size`() {
        assertProblem(
            "`bottom`: `music` + `audio` side by side need 968 dp, and a row has 739 dp. Give one of them its own row.",
            file(areaChanges = mapOf("bottom" to """[["music", "audio"]]"""))
        )
        val tall = problems(
            file(areaChanges = mapOf("lower" to """["weight-steps", [["navigate", "demo", "arm-setup", "symmetry", "speed", "coach"], "finish"], [["last-time", "up-next", "records", "heart-rate", "program"], "exercise"]]""", "upper" to """[["reps", "log-set"], "rest"]"""))
        ).single()
        assertTrue(
            Regex("The rows with required modules need 1\\d{3} dp of height with the dial at its smallest, and the screen has 1402 dp\\. The most is in `lower`: \\d+ dp, .*").matches(tall),
            tall
        )
    }

    @Test
    fun `optional rows may be more than fits at once, with a warning`() {
        val r = ScreenLayoutCodec.parse(
            file(areaChanges = mapOf("bottom" to """["demo", "arm-setup", "symmetry", "speed", "music", "audio", "coach", "heart-rate", "program"]"""))
        )
        assertTrue(r is LayoutParseResult.Ok, r.toString())
        val warning = (r as LayoutParseResult.Ok).warnings.single()
        assertTrue(warning.startsWith("Not everything fits at once: it needs about 1") && warning.contains("the screen has 1402 dp"), warning)
    }

    @Test
    fun `rows that swap share a spot, others add up`() {
        // Each moment fits by itself. Kept apart by a row that stays, their rows need a spot each.
        val top = """[["exercise", "coach", "program", "heart-rate", "last-time"], "finish"]"""
        val low = """[["demo", "arm-setup", "symmetry", "speed"], "attachment"]"""
        fun with(ready: String, rest: String) = file(
            mapOf("moments" to """{ "ready": { "upper": $ready }, "lifting": { "upper": ["exercise", "reps"] }, "rest": { "upper": $rest } }"""),
            mapOf("right" to """[{ "panel": "Modes", "opens": ["modes"] }]""", "lower" to """["weight-steps", "navigate"]""",
                "upper" to """["exercise", ["reps", "log-set"], ["attachment", "finish"]]""")
        )
        ok(with("[$top, [\"attachment\", \"records\"]]", "[\"rest\", $low, \"finish\"]"))
        val found = problems(with("[$top, [\"attachment\", \"records\"], \"up-next\"]", "[\"up-next\", \"rest\", $low, \"finish\"]")).single()
        assertTrue(found.startsWith("The rows with required modules need"), found)
    }

    @Test
    fun `what is beside the dial counts, and gets the blame`() {
        val ten = listOf("demo", "arm-setup", "last-time", "records", "symmetry", "speed", "up-next", "program", "heart-rate", "music")
        val panels = ten.joinToString(", ", "[", "]") { """{ "panel": "$it", "opens": ["$it"] }""" }
        val split = """["exercise", ["reps", "log-set"], "rest"]"""
        ok(file(areaChanges = mapOf("left" to panels, "upper" to split)))
        // 570 dp of buttons beside the dial, and rows of 78 (top), 324 (upper), 166 (lower) and 326 (bottom).
        assertProblem(
            "The rows with required modules need 1464 dp of height with the dial at its smallest, and the screen has 1402 dp. " +
                "The most is in `left`: 570 dp, with room kept for every moment. Nothing beside the dial folds, so move something out of `left`.",
            file(areaChanges = mapOf("left" to panels, "right" to null, "upper" to split, "bottom" to """["modes", "attachment"]"""))
        )
        // 220 dp of dial in 771: 275 on each side, less the bars and the gaps.
        fun side(edges: String?) = ScreenLayoutChecker.sideWidth(ok(file(areaChanges = mapOf("edges" to edges))).guided)
        assertEquals(267, side(null))
        assertEquals(159, side("\"cable-bars\""))
    }

    @Test
    fun `a moment that doesn't name back keeps it`() {
        val layout = ok(file(mapOf("moments" to """{ "rest": { "bottom": ["up-next"] } }"""), mapOf("back" to """{ "show": "demo", "dim": 20 }""")))
        assertEquals(BackLayer(BackLayer.Show.DEMO, 20), layout.guided.at(LayoutMoment.REST).back)
        assertProblem(
            "`demo` is in the layout more than once at `rest`. Keep one of them.",
            file(mapOf("moments" to """{ "rest": { "bottom": ["demo"] } }"""), mapOf("back" to """{ "show": "demo" }"""))
        )
    }

    @Test
    fun `at a moment, free lift's own change wins`() {
        val layout = ok(
            file(mapOf("moments" to """{ "rest": { "bottom": ["up-next"] } }""", "freeLift" to """{ "moments": { "rest": { "bottom": ["records"] } } }"""))
        )
        fun bottom(s: LayoutScreens) = (s.at(LayoutMoment.REST).itemsIn(LayoutArea.BOTTOM).single() as LayoutItem.Module).module
        assertEquals(LayoutModule.UP_NEXT to LayoutModule.RECORDS, bottom(layout.guided) to bottom(layout.freeLift))
    }

    @Test
    fun `an area keeps room for its tallest moment`() {
        // Neither moment is too tall by itself: the bottom is full while resting, the top part while lifting.
        val rest = """"rest": { "right": [{ "panel": "Modes", "opens": ["modes"] }], "bottom": [[["demo", "arm-setup", "symmetry", "speed"], "attachment"]] }"""
        val lifting = """"lifting": { "upper": [[["exercise", "coach", "program", "heart-rate", "audio", "music"]], "reps"] }"""
        ok(file(mapOf("moments" to "{ $rest }")))
        ok(file(mapOf("moments" to "{ $lifting }")))
        val found = problems(file(mapOf("moments" to "{ $rest, $lifting }"))).single()
        assertTrue(found.startsWith("The rows with required modules need") && found.contains("with room kept for every moment"), found)
    }

    private val armsUpper = """["exercise", ["reps", "log-set"], "rest", "arm-setup"]"""
    private val demoUpper = """["exercise", ["reps", "log-set"], "rest", "demo"]"""

    private fun upper(screens: LayoutScreens, moment: LayoutMoment) =
        (screens.at(moment).itemsIn(LayoutArea.UPPER).last() as LayoutItem.Module).module

    @Test
    fun `without a setup moment, setup is ready`() {
        val layout = ok(file(mapOf("moments" to """{ "ready": { "upper": $armsUpper } }"""), mapOf("upper" to demoUpper)))
        assertEquals(layout.guided.at(LayoutMoment.READY), layout.guided.at(LayoutMoment.SETUP))
        assertEquals(LayoutModule.ARM_SETUP, upper(layout.guided, LayoutMoment.SETUP))
        assertEquals(LayoutModule.DEMO, upper(layout.guided, LayoutMoment.LIFTING))
    }

    @Test
    fun `a setup moment changes the areas, not ready's`() {
        val moments = """{ "setup": { "upper": $armsUpper }, "ready": { "upper": ["exercise", ["reps", "log-set"], "rest"] } }"""
        val layout = ok(file(mapOf("moments" to moments), mapOf("upper" to demoUpper)))
        assertEquals(LayoutModule.ARM_SETUP, upper(layout.guided, LayoutMoment.SETUP))
        assertEquals(LayoutModule.REST, upper(layout.guided, LayoutMoment.READY))
        assertEquals(LayoutModule.DEMO, upper(layout.guided, LayoutMoment.SET))
    }

    @Test
    fun `free lift's setup goes on top of the ready it had until then, and a ready change still reaches it`() {
        val ready = """"moments": { "ready": { "upper": $armsUpper } }"""
        val own = ok(file(mapOf("moments" to """{ "ready": { "upper": $armsUpper } }""", "freeLift" to """{ "moments": { "setup": { "bottom": ["heart-rate"] } } }""")))
        assertEquals(LayoutModule.ARM_SETUP, upper(own.freeLift, LayoutMoment.SETUP))
        assertEquals(1, own.freeLift.at(LayoutMoment.SETUP).itemsIn(LayoutArea.BOTTOM).size)
        assertEquals(0, own.guided.at(LayoutMoment.SETUP).itemsIn(LayoutArea.BOTTOM).size)
        val theirs = ok(file(mapOf("freeLift" to "{ $ready }")))
        assertEquals(LayoutModule.ARM_SETUP, upper(theirs.freeLift, LayoutMoment.SETUP))
        assertEquals(LayoutModule.REST, upper(theirs.guided, LayoutMoment.SETUP))
    }

    @Test
    fun `setup requires what ready does`() {
        assertProblem(
            "At `setup`, `exercise` is missing. Your `setup` moment replaces the area `upper`, which held it. " +
                "Put it in another area, or add it to `upper` for that moment.",
            file(mapOf("moments" to """{ "setup": { "upper": [["reps", "log-set"], "rest"] } }"""))
        )
        LayoutModule.values().forEach {
            val moments = when (val level = it.level) {
                is LayoutLevel.OnScreen -> level.moments
                is LayoutLevel.Reachable -> level.moments
                LayoutLevel.Optional -> emptySet()
            }
            assertEquals(LayoutMoment.READY in moments, LayoutMoment.SETUP in moments, it.id)
        }
    }
}
