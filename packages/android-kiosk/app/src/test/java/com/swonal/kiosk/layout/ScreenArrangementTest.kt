package com.swonal.kiosk.layout

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** `standard.json` arranges the screen as `activity_kiosk.xml` has it, and another file can change the order. */
class ScreenArrangementTest {

    private val standard = File("src/main/assets/layouts/standard.json").readText()

    private fun arrange(text: String): ScreenArrangement.Result = when (val r = ScreenLayoutCodec.parse(text)) {
        is LayoutParseResult.Ok -> ScreenArrangement.of(r.layout)
        is LayoutParseResult.Rejected -> throw AssertionError(r.problems.joinToString("\n"))
    }

    private fun changed(vararg changes: Pair<String, String>): String = changes.fold(standard) { text, (from, to) ->
        assertTrue(from in text, "standard.json has no $from")
        text.replace(from, to)
    }

    private fun assertNotYet(reason: String, text: String) = assertEquals(ScreenArrangement.Result.NotYet(reason), arrange(text))

    @Test
    fun `the standard file gives the order the screen already has`() {
        val column = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/res/layout/activity_kiosk.xml"))
            .documentElement.let { root -> root.getElementsByTagName("*").let { all -> (0 until all.length).map { all.item(it) as Element } } }
            .single { it.getAttribute("android:id") == "@+id/mainColumn" }
        val rows = (0 until column.childNodes.length).mapNotNull { column.childNodes.item(it) as? Element }
            .map { it.getAttribute("android:id").removePrefix("@+id/") }
        // arrange() moves the named rows after the others, so the others have to be first already.
        assertEquals(listOf("topStatusBar", "queuedWorkoutBanner", "pausedWorkoutBanner") + ScreenPart.values().map { it.viewId }, rows)
        assertEquals(ScreenArrangement.Result.Parts(ScreenPart.values().toList()), arrange(standard))
    }

    @Test
    fun `a file with its rows in another order moves them`() {
        val deck = """["reps", "log-set", "finish"],"""
        val text = changed(deck to "", """["weight-steps", "records"]""" to """["weight-steps", "records", ["reps", "log-set", "finish"]]""")
        assertEquals(
            ScreenArrangement.Result.Parts(
                listOf(
                    ScreenPart.PROGRAM, ScreenPart.EXERCISE_AND_SETUP, ScreenPart.PROGRESS, ScreenPart.TELEMETRY, ScreenPart.LOAD_STAGE,
                    ScreenPart.SET_DECK, ScreenPart.FOOTER, ScreenPart.DOCK
                )
            ),
            arrange(text)
        )
    }

    @Test
    fun `what can't be drawn yet is said, not drawn wrong`() {
        assertNotYet(
            "`up-next` in its version `compact` can't be drawn yet",
            changed(""""up-next"""" to """{ "widget": "up-next", "version": "compact" }""")
        )
        assertNotYet("a weight control placed `low` isn't drawn yet", changed("\"middle\"" to "\"low\""))
        assertNotYet("the weight control style `tap` isn't drawn yet", changed("\"classic\"" to "\"tap\""))
        assertNotYet("a `translucent` weight control isn't drawn yet", changed("\"middle\"" to "\"middle\", \"surface\": \"translucent\""))
        assertNotYet("`symmetry` inside the weight control isn't drawn yet", changed("\"middle\"" to "\"middle\", \"inside\": \"symmetry\""))
        assertNotYet("its edges are not today's cable bars", changed(""""cable-bars"""" to "[]"))
        assertNotYet("its top bar is not today's, or today's with the menu in a panel", changed("""["lifter", "menu", "status"]""" to """["menu", "lifter", "status"]"""))
        assertNotYet("something is behind the widgets", changed(""""edges": """ to """"back": { "show": "background", "dim": 30 }, "edges": """))
        assertNotYet("it is different in Free Lift", changed(""""moments": {""" to """"freeLift": { "areas": { "edges": [] } }, "moments": {"""))
    }

    @Test
    fun `a layout that keeps balance and speed while resting is refused before it gets here`() {
        val noTimer = standard.replace("\"rest\"\n          ]", "[\"symmetry\", \"speed\"]\n          ]")
        assertTrue(noTimer != standard)
        val r = ScreenLayoutCodec.parse(noTimer) as LayoutParseResult.Rejected
        assertEquals(listOf("`rest` must be on the screen at `rest`. Add it to an area."), r.problems)
    }

    @Test
    fun `each part moves the view it is named after`() {
        val source = File("src/main/java/com/swonal/kiosk/ui/WorkoutScreenArranger.kt").readText()
        val moved = Regex("""ScreenPart\.(\w+) -> (\w+)""").findAll(source).associate { it.groupValues[1] to it.groupValues[2] }
        assertEquals(ScreenPart.values().associate { it.name to it.viewId }, moved)
    }
}
