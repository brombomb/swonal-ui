package com.swonal.kiosk.layout

import com.swonal.kiosk.model.CardMode
import com.swonal.kiosk.model.WorkoutCard
import com.swonal.kiosk.model.WorkoutLayout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** What gets built for a layout with rows of its own. */
class ScreenPlanTest {

    private val top = """["lifter", "menu", "status"]"""

    /** A file with these rows (each a JSON row) above and below the dial, and [rest] in place of rows while resting. */
    private fun file(upper: List<String>, lower: List<String>, rest: Map<String, List<String>> = emptyMap(), extra: String = ""): String {
        fun list(rows: List<String>) = rows.joinToString(", ", "[", "]")
        val moments = if (rest.isEmpty()) "" else ", \"moments\": { \"rest\": { " +
            rest.entries.joinToString(", ") { "\"${it.key}\": ${list(it.value)}" } + " } }"
        return """{ "format": "swonal-layout", "schemaVersion": 1, "id": "t", "name": "T", "author": "t", "version": 1,
            "dial": { "style": "classic", "place": "middle" },
            "areas": { "top": $top, "upper": ${list(upper)}, "edges": "cable-bars", "lower": ${list(lower)}$extra }$moments }"""
    }

    private val head = """[["exercise", "last-time", "navigate"], ["arm-setup", "attachment"]]"""
    private val telemetry = """["symmetry", "speed"]"""
    private val deck = """["reps", "log-set", "finish"]"""

    private val classicLower = listOf(
        "\"weight-steps\"", "\"records\"", telemetry, deck, "\"modes\"", "\"up-next\"", "\"heart-rate\"", "\"audio\""
    )
    private val classic = file(listOf(head), classicLower, mapOf("lower" to classicLower.map { if (it == telemetry) "\"rest\"" else it }))

    private fun arrange(text: String): ScreenArrangement.Result = when (val r = ScreenLayoutCodec.parse(text)) {
        is LayoutParseResult.Ok -> ScreenArrangement.of(r.layout)
        is LayoutParseResult.Rejected -> throw AssertionError(r.problems.joinToString("\n"))
    }

    private fun plan(text: String): ScreenPlan = when (val r = arrange(text)) {
        is ScreenArrangement.Result.Built -> r.plan
        else -> throw AssertionError("not built: $r")
    }

    private fun assertNotYet(reason: String, text: String) = assertEquals(ScreenArrangement.Result.NotYet(reason), arrange(text))

    private fun ids(rows: List<PlanRow>) = rows.map { row -> row.modules.joinToString(" ") { it.id } }

    @Test
    fun `rows of single modules are built, today's rows keep today's boxes`() {
        val plan = plan(classic)
        assertEquals(listOf("exercise last-time navigate arm-setup attachment"), ids(plan.upper))
        assertNull(plan.upper.single().today)
        assertEquals(listOf(LayoutModule.WEIGHT_STEPS, LayoutModule.RECORDS), plan.underDial)
        assertEquals(listOf("symmetry speed", "reps log-set finish", "modes", "up-next", "heart-rate", "audio"), ids(plan.below))
        assertEquals(listOf(TodayBox.TELEMETRY_SLOT, TodayBox.SET_DECK, null, null, null, null), plan.below.map { it.today })
        assertEquals(listOf(true, false, false, false, false, false), plan.below.map { it.timer })
        assertEquals(RestRule.AS_TODAY, plan.restRule)
        assertEquals(setOf(LayoutModule.DEMO, LayoutModule.PROGRAM, LayoutModule.MUSIC, LayoutModule.COACH), plan.omitted)
    }

    @Test
    fun `only rows of optional modules fold, in today's order first`() {
        assertEquals(listOf("heart-rate", "symmetry speed", "audio", "up-next"), ids(plan(classic).foldOrder))
        val stacked = plan(file(listOf("\"exercise\"", "\"demo\"", "\"program\""), listOf("\"weight-steps\"", """["heart-rate", "coach"]""", "\"music\"", "\"audio\"", telemetry, deck, "\"modes\"", "\"attachment\"", "\"navigate\""),
            mapOf("lower" to listOf("\"weight-steps\"", """["heart-rate", "coach"]""", "\"music\"", "\"audio\"", "\"rest\"", deck, "\"modes\"", "\"attachment\"", "\"navigate\""))))
        assertEquals(listOf("heart-rate coach", "symmetry speed", "music audio", "program", "demo"), ids(stacked.foldOrder))
        // The same four as today's screen, whose folding rows these boxes are.
        assertEquals(
            listOf(TodayBox.FOOTER, TodayBox.TELEMETRY_SLOT, TodayBox.DOCK, TodayBox.PROGRAM),
            stacked.foldOrder.take(4).map { it.today ?: if (it.modules == listOf(LayoutModule.PROGRAM)) TodayBox.PROGRAM else null }
        )
    }

    @Test
    fun `of two rows that fold alike the lower one goes first`() {
        val plan = plan(file(listOf("\"exercise\""), listOf("\"weight-steps\"", deck, "\"modes\"", "\"attachment\"", "\"navigate\"", "\"music\"", "\"heart-rate\"", "\"audio\"", "\"rest\"")))
        // Last the rest timer's own spot, which only gives its room while no timer runs.
        assertEquals(listOf("heart-rate", "audio", "music", ""), ids(plan.foldOrder))
    }

    @Test
    fun `a module left out hides its card on top of the lifter's settings`() {
        val noAudio = plan(classic.replace(", \"audio\"", ""))
        assertEquals(setOf(WorkoutCard.COACH, WorkoutCard.AUDIO), noAudio.hiddenCards)
        val own = WorkoutLayout.of(mapOf(WorkoutCard.AUDIO to CardMode.BUTTON, WorkoutCard.UP_NEXT to CardMode.COMPACT))
        val shown = noAudio.over(own)
        assertFalse(shown.offersVoiceToggle, "Voice would start with no audio bar")
        assertEquals(CardMode.COMPACT, shown.modeOf(WorkoutCard.UP_NEXT))
        assertEquals(CardMode.BUTTON, own.modeOf(WorkoutCard.AUDIO), "the lifter's own setting changed")
        // Every card can be hidden, so no layout can fail here.
        WorkoutCard.values().forEach { assertTrue(ScreenPlan.hide(setOf(it), WorkoutLayout.DEFAULT).isHidden(it)) }
    }

    /** Rows with the standing row [spot] that the rest timer takes over. */
    private fun restOver(spot: String?): String {
        val lower = listOf("\"weight-steps\"", """[["attachment", "navigate", "finish"], "modes"]""")
        val others = listOf("\"exercise\"", "\"reps\"", "\"log-set\"").filterNot { it == spot }
        val standing = others + listOfNotNull(spot)
        val resting = others + "\"rest\""
        return file(listOf("\"demo\"") + standing, lower, mapOf("upper" to listOf("\"demo\"") + resting))
    }

    @Test
    fun `the rest timer can take any row's spot, or have its own`() {
        val overReps = plan(restOver("\"reps\""))
        val spot = overReps.upper.single { it.timer }
        assertEquals(listOf(LayoutModule.REPS), spot.modules)
        assertNull(spot.today)
        assertNull(spot.foldRank, "reps must not fold")
        assertEquals(RestRule.WHILE_WEIGHT_OFF, overReps.restRule)

        val alone = plan(restOver(null))
        val own = alone.upper.single { it.timer }
        assertNull(own.row)
        assertEquals(RestRule.WHILE_WEIGHT_OFF, alone.restRule)
        assertEquals(own, alone.foldOrder.last { it.timer })

        val always = plan(file(listOf("\"exercise\"", "\"rest\""), listOf("\"weight-steps\"", deck, "\"modes\"", "\"attachment\"", "\"navigate\"")))
        assertEquals(RestRule.ALWAYS, always.restRule)
    }

    @Test
    fun `balance alone still makes way for the timer as today`() {
        val plan = plan(classic.replace(telemetry, "\"symmetry\""))
        assertTrue(LayoutModule.SPEED in plan.omitted)
        assertEquals(RestRule.AS_TODAY, plan.restRule)
        assertNull(plan.below.first().today)
    }

    @Test
    fun `what a built screen can't do yet is said`() {
        val lower = listOf("\"weight-steps\"", deck, "\"modes\"", "\"attachment\"", "\"navigate\"", "\"rest\"")
        fun built(upper: List<String> = listOf("\"exercise\""), below: List<String> = lower, rest: Map<String, List<String>> = emptyMap(), extra: String = "") =
            file(upper, below, rest, extra)
        assertTrue(arrange(built()) is ScreenArrangement.Result.Built)
        assertNotYet("it has a panel", built(below = lower.map { if (it == "\"modes\"") """{ "panel": "Modes", "opens": ["modes"] }""" else it }))
        assertNotYet("something is beside the dial", built(below = lower - "\"navigate\"" + deck.replace(", \"finish\"", "") - deck, extra = """, "left": ["finish"]""")
            .let { built(below = listOf("\"weight-steps\"", """["reps", "log-set"]""", "\"modes\"", "\"attachment\"", "\"navigate\"", "\"rest\""), extra = """, "left": ["finish"]""") })
        assertNotYet(
            "its rows change between moments in another way than the rest timer taking a row's place",
            built(rest = mapOf("upper" to listOf("\"exercise\"", "\"up-next\"")))
        )
        assertNotYet("the rest timer shares its row with other modules", built(below = lower.map { if (it == "\"rest\"") """["rest", "up-next"]""" else it }))
        assertNotYet("the exercise is not above the dial, where the warnings float", built(upper = listOf("\"demo\""), below = lower + "\"exercise\""))
        assertNotYet("the weight buttons are above the dial, where a warning would cover them", built(upper = listOf("\"exercise\"", "\"weight-steps\""), below = lower - "\"weight-steps\""))
        assertNotYet("balance and speed can only be drawn side by side in a row of their own", built(below = lower + "\"symmetry\"" + "\"speed\""))
        assertNotYet("balance and speed can only be drawn side by side in a row of their own", built(below = lower + """["speed", "symmetry"]"""))
    }

    @Test
    fun `a screen too full to leave the dial its room is not built`() {
        // Each pair is accepted by the file's smallest sizes; drawn with a long title they are taller.
        val plan = plan(classic)
        val needed = ScreenArrangement.neededHeightDp(plan)
        assertTrue(needed in 700..ScreenLayoutChecker.HEIGHT_DP, "$needed")
        val tall = plan.upper.single().copy(foldRank = null)
        assertTrue(ScreenArrangement.neededHeightDp(plan.copy(upper = List(6) { tall })) > ScreenLayoutChecker.HEIGHT_DP)
        // Rows that fold take no room in that sum.
        val folding = PlanRow(LayoutRow(listOf(listOf(LayoutItem.Module(LayoutModule.DEMO)))), foldRank = 8)
        assertEquals(needed, ScreenArrangement.neededHeightDp(plan.copy(upper = plan.upper + List(6) { folding })))
    }

    @Test
    fun `columns share a row equally unless that would squeeze one`() {
        fun row(vararg modules: LayoutModule) = LayoutRow(modules.map { listOf(LayoutItem.Module(it)) })
        assertEquals(listOf(1f, 1f), ScreenPlan.columnShares(row(LayoutModule.LAST_TIME, LayoutModule.ARM_SETUP)))
        assertEquals(listOf(480f, 240f), ScreenPlan.columnShares(row(LayoutModule.MUSIC, LayoutModule.LAST_TIME)))
    }

    private val root: Element = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(File("src/main/res/layout/activity_kiosk.xml")).documentElement
    private val elements: List<Element> = root.getElementsByTagName("*").let { n -> (0 until n.length).map { n.item(it) as Element } }
    private fun Element.id() = getAttribute("android:id").substringAfter("/")
    private fun view(id: String) = elements.single { it.id() == id }
    private fun Element.ids(): Set<String> = getElementsByTagName("*").let { n -> (0 until n.length).map { (n.item(it) as Element).id() } }
        .filter { it.isNotEmpty() }.toSet() + listOf(id()).filter { it.isNotEmpty() }

    @Test
    fun `each module's box takes all of its views and none of another's`() {
        val builder = File("src/main/java/com/swonal/kiosk/ui/WorkoutScreenBuilder.kt").readText()
        // val exerciseHead = parentOf(binding.tvRoutinePill)
        val parents = Regex("""val (\w+) = parentOf\(binding\.(\w+)\)""").findAll(builder)
            .associate { it.groupValues[1] to (view(it.groupValues[2]).parentNode as Element) }
        val unit = builder.substringAfter("private fun unit(").substringAfter("when (module) {").substringBefore("// These stay where")
        val branches = Regex("""\n            (LayoutModule\.[^\n]*?) ->""").findAll(unit).toList()
        val taken = branches.flatMapIndexed { i, match ->
            val body = unit.substring(match.range.last, branches.getOrNull(i + 1)?.range?.first ?: unit.length)
            val moved = Regex("""take\((?:binding\.)?(\w+)|detach\((?:binding\.)?(\w+)\)""").findAll(body)
                .map { it.groupValues[1] + it.groupValues[2] }.toSet()
            val names = if ("take(today" in body) moved - "today" + "btnTodayRoutine" else moved
            val ids = names.flatMap { (parents[it] ?: view(it)).ids() }.toSet()
            Regex("""LayoutModule\.(\w+)""").findAll(match.groupValues[1]).map { LayoutModule.valueOf(it.groupValues[1]) to ids }.toList()
        }.toMap()

        val telemetry = setOf(LayoutModule.SYMMETRY, LayoutModule.SPEED)
        val elsewhere = setOf(LayoutModule.REST, LayoutModule.CABLE_BARS, LayoutModule.LIFTER, LayoutModule.STATUS, LayoutModule.MENU)
        assertEquals(LayoutModule.values().toSet() - elsewhere, taken.keys)
        val owned = LayoutModule.values().flatMap { it.views }.toSet()
        taken.forEach { (module, ids) ->
            // The speaker button is the audio module's other version, in the top bar.
            assertEquals(emptyList<String>(), module.views.filter { it !in ids && it != "btnAudioControls" }, "${module.id} leaves views behind")
            val others = ids intersect owned - module.views.toSet() -
                if (module in telemetry) telemetry.flatMap { it.views }.toSet() else emptySet()
            assertEquals(emptySet<String>(), others, "${module.id} takes another module's views")
            val never = listOf("loadDialView", "warningStack", "safetyCutoutBanner", "motorUnreachableBanner", "bootMotorNoticeBanner", "startPointBanner")
            assertEquals(emptyList<String>(), never.filter { it in ids }, "${module.id} moves the dial or a warning")
        }
    }

    @Test
    fun `the modes fit in one row, with the assists after the plus`() {
        val row = """{ "module": "modes", "version": "row" }"""
        val inARow = classic.replace("\"modes\"", row)
        val plan = plan(inARow)
        val built = plan.below.single { it.modules == listOf(LayoutModule.MODES) }
        assertNull(built.today)
        assertEquals("row", (built.row!!.items.single() as LayoutItem.Module).version.id)
        assertTrue(ScreenArrangement.neededHeightDp(plan) < ScreenArrangement.neededHeightDp(plan(classic)))
        // Also as the first row above the dial, and in today's screen with the other rows as they are.
        assertEquals("modes", ids(plan(file(listOf(row, head), classicLower - "\"modes\"",
            mapOf("lower" to (classicLower - "\"modes\"").map { if (it == telemetry) "\"rest\"" else it }))).upper).first())

        val source = File("src/main/java/com/swonal/kiosk/ui/WorkoutScreenBuilder.kt").readText()
        val order = source.substringAfter("private fun modeButtonsInARow()").substringAfter("val views = listOf(").substringBefore(")\n")
        assertEquals(
            listOf("btnModeStandard", "btnModeEccentric", "btnModeChains", "btnModeSmartFlex", "plus", "btnModeSpotter", "btnModeBurnout"),
            order.split(",").map { it.trim().removePrefix("binding.") }
        )
    }

    @Test
    fun `today's boxes are the views they are named after`() {
        val source = File("src/main/java/com/swonal/kiosk/ui/WorkoutScreenBuilder.kt").readText()
        val moved = Regex("""TodayBox\.(\w+) -> binding\.(\w+)""").findAll(source).associate { it.groupValues[1] to it.groupValues[2] }
        assertEquals(TodayBox.values().associate { it.name to it.viewId }, moved)
    }
}
