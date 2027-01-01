package com.swonal.kiosk.layout

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** Which files with panels are drawn, what is built for them, and the height they need. */
class PanelArrangementTest {

    private val today = """["lifter", "menu", "status"]"""
    private val menu = """["lifter", { "panel": "Menu", "opens": ["menu"] }, "status"]"""
    private val modes = """{ "panel": "Mode", "opens": ["modes"] }"""
    private val attachment = """{ "panel": "Attachment", "opens": ["attachment"] }"""
    private val deck = """["reps", "log-set", "finish"]"""

    private fun list(rows: List<String>) = rows.joinToString(", ", "[", "]")

    private fun file(upper: List<String>, lower: List<String>, top: String = today, moments: String = ""): String =
        """{ "format": "swonal-layout", "schemaVersion": 1, "id": "t", "name": "T", "author": "t", "version": 1,
            "screens": { "workout": { "weightControl": { "style": "classic", "place": "middle" },
            "areas": { "top": $top, "upper": ${list(upper)}, "edges": "cable-bars", "lower": ${list(lower)} },
            "moments": { "rest": { "lower": ${list(lower.map { if (it == "\"up-next\"") "\"rest\"" else it })} } $moments } } } }"""

    private val upper = listOf("\"exercise\"")
    private val lower = listOf("\"weight-steps\"", deck, "[$modes, $attachment]", "\"navigate\"", "\"up-next\"")

    private fun arrange(text: String): ScreenArrangement.Result = when (val r = ScreenLayoutCodec.parse(text)) {
        is LayoutParseResult.Ok -> ScreenArrangement.of(r.layout)
        is LayoutParseResult.Rejected -> throw AssertionError(r.problems.joinToString("\n"))
    }

    private fun plan(text: String): ScreenPlan = when (val r = arrange(text)) {
        is ScreenArrangement.Result.Built -> r.plan
        else -> throw AssertionError("not built: $r")
    }

    private fun assertNotYet(reason: String, text: String) = assertEquals(ScreenArrangement.Result.NotYet(reason), arrange(text))

    private fun PlanRow.names() = row!!.items.map { if (it is LayoutItem.Panel) it.label else (it as LayoutItem.Widget).widget.id }

    @Test
    fun `two panels side by side are a row of two buttons`() {
        val plan = plan(file(upper, lower))
        val row = plan.below.single { it.names() == listOf("Mode", "Attachment") }
        assertEquals(emptyList<LayoutWidget>(), row.widgets)
        assertEquals(listOf(LayoutWidget.MODES, LayoutWidget.ATTACHMENT), row.reached)
        assertFalse(row.framed, "buttons need no card")
        assertNull(row.today)
        assertNull(plan.topPanel)
        // What is in a panel has its place: not left out, and no card of the lifter's is hidden for it.
        assertFalse(LayoutWidget.MODES in plan.omitted)
        assertFalse(LayoutWidget.ATTACHMENT in plan.omitted)
        assertEquals(listOf(1f, 1f), ScreenPlan.columnShares(row.row!!))
    }

    @Test
    fun `a panel can be a column beside widgets`() {
        val plan = plan(file(listOf("""["exercise", $modes]"""), lower - "[$modes, $attachment]" + attachment))
        assertEquals(listOf("exercise", "Mode"), plan.upper.single().names())
        assertTrue(plan.upper.single().framed, "the exercise still gets its card")
    }

    @Test
    fun `a row with a panel that opens a required widget never folds`() {
        val extras = """{ "panel": "More", "opens": ["records", "coach"] }"""
        val plan = plan(file(upper, lower + extras + """["heart-rate", { "panel": "Stats", "opens": ["last-time"] }]"""))
        val rows = plan.below.associateBy { it.names() }
        assertNull(rows.getValue(listOf("Mode", "Attachment")).foldRank)
        // Only optional ones fold, as late as the last of what they hold would.
        assertTrue(rows.getValue(listOf("More")) in plan.foldOrder)
        assertEquals(listOf("heart-rate", "Stats"), plan.foldOrder.first { it.names().size == 2 }.names())
        assertEquals(rows.getValue(listOf("More")).foldRank, rows.getValue(listOf("heart-rate", "Stats")).foldRank!! - 1)
    }

    @Test
    fun `the top bar can hold the menu in a panel, also with finish and navigate`() {
        val plain = plan(file(upper, lower, top = menu))
        assertEquals("Menu", plain.topPanel!!.label)
        assertFalse(LayoutWidget.MENU in plain.omitted)

        val more = """["lifter", { "panel": "Menu", "opens": ["menu", "finish", "navigate"] }, "status"]"""
        val rows = lower - "\"navigate\"" - deck + """["reps", "log-set"]"""
        val plan = plan(file(upper, rows, top = more))
        assertEquals(listOf(LayoutWidget.MENU, LayoutWidget.FINISH, LayoutWidget.NAVIGATE), plan.topPanel!!.reached.map { it.widget })
        assertTrue(listOf(LayoutWidget.FINISH, LayoutWidget.NAVIGATE).none { it in plan.omitted })
    }

    @Test
    fun `today's rows with the menu in a panel are built, not only moved`() {
        val standard = File("src/main/assets/layouts/standard.json").readText()
        val withPanel = standard.replace(""""top": $today""", """"top": $menu""")
        assertTrue(withPanel != standard)
        val plan = plan(withPanel)
        assertEquals("Menu", plan.topPanel!!.label)
        assertEquals(
            listOf(TodayBox.PROGRAM, TodayBox.EXERCISE, TodayBox.SETUP, TodayBox.PROGRESS, TodayBox.SET_DECK, TodayBox.TELEMETRY_SLOT),
            plan.upper.map { it.today }
        )
        assertEquals(setOf(LayoutWidget.ARM_GRAPHS), plan.omitted)
    }

    @Test
    fun `standard and flow are drawn as before`() {
        fun asset(name: String) = arrange(File("src/main/assets/layouts/$name.json").readText())
        assertEquals(ScreenArrangement.Result.Parts(ScreenPart.values().toList()), asset("standard"))
        val flow = (asset("flow") as ScreenArrangement.Result.Built).plan
        assertNull(flow.topPanel)
        assertTrue((flow.upper + flow.below).flatMap { it.row?.items.orEmpty() }.all { it is LayoutItem.Widget })
    }

    @Test
    fun `any other top bar says why not`() {
        val other = "its top bar is not today's, or today's with the menu in a panel"
        assertNotYet(other, file(upper, lower, top = """[{ "panel": "Menu", "opens": ["menu"] }, "lifter", "status"]"""))
        assertNotYet(other, file(upper, lower, top = """["lifter", { "panel": "Menu", "opens": ["menu", "records"] }, "status"]"""))
        assertNotYet(
            "its top bar changes between moments",
            file(upper, lower, moments = """, "set": { "top": $menu }""")
        )
        val side = file(upper, lower - "[$modes, $attachment]").replace(""""edges": """, """"left": [$modes], "right": [$attachment], "edges": """)
        assertNotYet("something is beside the dial", side)
    }

    @Test
    fun `a panel in the warnings' place can't hold what is needed with the weight on`() {
        val steps = """{ "panel": "Weight", "opens": ["weight-steps"] }"""
        assertNotYet(
            "the weight buttons are above the dial, where a warning would cover them",
            file(upper + steps, lower - "\"weight-steps\"")
        )
        val finish = """{ "panel": "Done", "opens": ["finish"] }"""
        assertNotYet(
            "the rest timer, reps, log set or finish would be under the warnings",
            file(listOf(finish, "\"exercise\""), lower - deck + """["reps", "log-set"]""")
        )
    }

    @Test
    fun `rows of panel buttons count as low as they are drawn, without a card's padding`() {
        // The Finish button would be drawn about 316 dp down, within the warnings' 340.
        val finish = """{ "panel": "Done", "opens": ["finish"] }"""
        val navigate = """{ "panel": "Go to", "opens": ["navigate"] }"""
        val rows = listOf("""[["exercise", "last-time"]]""", modes, attachment, navigate, finish)
        assertNotYet(
            "the rest timer, reps, log set or finish would be under the warnings",
            file(rows, listOf("\"weight-steps\"", """["reps", "log-set"]""", "\"up-next\""))
        )
    }

    @Test
    fun `a panel takes its button's height, whatever it opens`() {
        val row = """{ "widget": "modes", "version": "row" }"""
        val inRows = file(upper, lower - "[$modes, $attachment]" + row + "\"attachment\"")
        val inPanels = file(upper, lower)
        val button = LayoutItem.BUTTON_HEIGHT_DP + ScreenLayoutChecker.ROW_PADDING_DP + ScreenLayoutChecker.ROW_GAP_DP
        fun height(dp: Int) = dp + ScreenLayoutChecker.ROW_PADDING_DP + ScreenLayoutChecker.ROW_GAP_DP
        val inALine = LayoutItem.Widget(LayoutWidget.MODES, LayoutWidget.MODES.version("row")!!)
        val modesDp = ScreenArrangement.tallestDp(inALine, true)
        val attachmentDp = ScreenArrangement.tallestDp(LayoutItem.Widget(LayoutWidget.ATTACHMENT), true)
        assertEquals(
            ScreenArrangement.neededHeightDp(plan(inRows)) - height(modesDp) - height(attachmentDp) + button,
            ScreenArrangement.neededHeightDp(plan(inPanels))
        )
    }

    @Test
    fun `balance and speed can share a panel`() {
        val stats = """{ "panel": "Stats", "opens": ["symmetry", "speed"] }"""
        assertFalse(LayoutWidget.SPEED in plan(file(upper, lower + stats)).omitted)
        assertNotYet(
            "balance and speed can only be drawn side by side in a row of their own",
            file(upper, lower + """{ "panel": "Stats", "opens": ["symmetry"] }""" + "\"speed\"")
        )
    }
}
