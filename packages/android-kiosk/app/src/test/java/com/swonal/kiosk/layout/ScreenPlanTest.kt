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
            "screens": { "workout": { "weightControl": { "style": "classic", "place": "middle" },
            "areas": { "top": $top, "upper": ${list(upper)}, "edges": "cable-bars", "lower": ${list(lower)}$extra }$moments } } }"""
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

    private fun ids(rows: List<PlanRow>) = rows.map { row -> row.widgets.joinToString(" ") { it.id } }

    @Test
    fun `rows of single widgets are built, today's rows keep today's boxes`() {
        val plan = plan(classic)
        assertEquals(listOf("exercise last-time navigate arm-setup attachment"), ids(plan.upper))
        assertNull(plan.upper.single().today)
        assertEquals(listOf(LayoutWidget.WEIGHT_STEPS, LayoutWidget.RECORDS), plan.underDial)
        assertEquals(listOf("symmetry speed", "reps log-set finish", "modes", "up-next", "heart-rate", "audio"), ids(plan.below))
        assertEquals(listOf(TodayBox.TELEMETRY_SLOT, TodayBox.SET_DECK, null, null, null, null), plan.below.map { it.today })
        assertEquals(listOf(true, false, false, false, false, false), plan.below.map { it.timer })
        assertEquals(RestRule.AS_TODAY, plan.restRule)
        assertEquals(setOf(LayoutWidget.DEMO, LayoutWidget.ARM_GRAPHS, LayoutWidget.PROGRESS, LayoutWidget.PROGRAM, LayoutWidget.MUSIC, LayoutWidget.COACH), plan.omitted)
    }

    @Test
    fun `the arm graphs get a row where a layout puts them, and fold like balance and speed`() {
        val plan = plan(file(listOf(head), classicLower + "\"arm-graphs\"", mapOf("lower" to classicLower.map { if (it == telemetry) "\"rest\"" else it } + "\"arm-graphs\"")))
        assertFalse(LayoutWidget.ARM_GRAPHS in plan.omitted)
        assertEquals("arm-graphs", ids(plan.below).last())
        assertEquals(listOf("heart-rate", "symmetry speed", "arm-graphs", "audio", "up-next"), ids(plan.foldOrder))
    }

    @Test
    fun `only rows of optional widgets fold, in today's order first`() {
        assertEquals(listOf("heart-rate", "symmetry speed", "audio", "up-next"), ids(plan(classic).foldOrder))
        val stacked = plan(file(listOf("\"exercise\"", "\"demo\"", "\"program\""), listOf("\"weight-steps\"", """["heart-rate", "coach"]""", "\"music\"", "\"audio\"", telemetry, deck, "\"modes\"", """["attachment", "navigate"]"""),
            mapOf("lower" to listOf("\"weight-steps\"", """["heart-rate", "coach"]""", "\"music\"", "\"audio\"", "\"rest\"", deck, "\"modes\"", """["attachment", "navigate"]"""))))
        assertEquals(listOf("heart-rate coach", "symmetry speed", "music audio", "program", "demo"), ids(stacked.foldOrder))
        // The same four as today's screen, whose folding rows these boxes are.
        assertEquals(
            listOf(TodayBox.FOOTER, TodayBox.TELEMETRY_SLOT, TodayBox.DOCK, TodayBox.PROGRAM),
            stacked.foldOrder.take(4).map { it.today }
        )
    }

    @Test
    fun `today's telemetry slot keeps the rest timer's height, which a built row relies on`() {
        // LayoutRowBox sets no height of its own there: a timer ending mid-set must not move the dial.
        val xml = File("src/main/res/layout/activity_kiosk.xml").readText()
        val slot = xml.substringAfter("@+id/telemetrySlot\"", "").substringBefore(">")
        assertTrue("android:minHeight=\"@dimen/kiosk_rest_timer_height\"" in slot, slot)
    }

    @Test
    fun `a record line with no pill showing doesn't count as something to see`() {
        val builder = File("src/main/java/com/swonal/kiosk/ui/WorkoutScreenBuilder.kt").readText()
        val branch = builder.substringAfter("LayoutWidget.RECORDS -> {", "").substringBefore("LayoutWidget.SYMMETRY")
        assertTrue("box.seen = {" in branch)
        assertTrue("listOf(binding.prBadgePill, binding.prCelebrationPill, binding.overloadReadyPill).any { it.visibility != View.GONE }" in branch)
    }

    @Test
    fun `a demo slot with nothing in it draws no card, and keeps its room`() {
        val builder = File("src/main/java/com/swonal/kiosk/ui/WorkoutScreenBuilder.kt").readText()
        val branch = builder.substringAfter("LayoutWidget.DEMO -> {", "").substringBefore("LayoutWidget.ARM_SETUP ->")
        assertTrue("box.seen = {" in branch)
        assertTrue("listOf(binding.formDemoCard, binding.tvCenteredStepStatus, binding.btnRestoreFormDemo).any { it.visibility != View.GONE }" in branch)
        // A demo can arrive from the phone mid-set: its room is there all along, as on today's screen.
        assertTrue("(!folds || item.widget == LayoutWidget.RECORDS || item.widget == LayoutWidget.DEMO)" in builder)
    }

    @Test
    fun `on a built screen the routine progress card folds late, on today's screen first`() {
        val upper = listOf("\"progress\"", head)
        val lower = listOf(
            "\"weight-steps\"", "\"last-time\"", telemetry, deck, "\"modes\"", "\"up-next\"", "\"records\"", "\"heart-rate\"", "\"audio\""
        )
        val rest = mapOf("lower" to lower.map { if (it == telemetry) "\"rest\"" else it })
        val built = plan(file(upper, lower, rest).replace("[\"exercise\", \"last-time\", \"navigate\"]", "[\"exercise\", \"navigate\"]"))
        assertEquals(TodayBox.PROGRESS, built.upper.first().today)
        assertEquals(listOf("heart-rate", "symmetry speed", "audio", "up-next", "records", "last-time", "progress"), ids(built.foldOrder))
        assertEquals("R.id.routineProgressStrip", source("ui/views/WorkoutColumnLayout.kt")
            .substringAfter("val YIELDING_ROWS = intArrayOf(").substringBefore(","))
    }

    @Test
    fun `the arm setup in setup, in the demo's place, is one space for both`() {
        val lower = listOf("\"weight-steps\"", deck, """["attachment", "navigate"]""", "\"modes\"", "\"rest\"")
        val demo = listOf("\"exercise\"", "\"demo\"")
        val arms = listOf("\"exercise\"", "\"arm-setup\"")
        fun setup(rows: List<String>) = file(demo, lower).removeSuffix(" } } }") +
            """, "moments": { "setup": { "upper": ${rows.joinToString(", ", "[", "]")} } } } } }"""
        val plan = plan(setup(arms))
        val row = plan.upper.single { it.demoAfter }
        assertEquals(listOf(LayoutWidget.ARM_SETUP), row.widgets)
        assertNull(row.today)
        assertFalse(LayoutWidget.DEMO in plan.omitted)
        assertFalse(LayoutWidget.ARM_SETUP in plan.omitted)
        // Without the moment the demo is a row of its own, as before.
        assertTrue(plan(file(demo, lower)).upper.none { it.demoAfter })
        val changes = "its rows change between moments in another way than the rest timer taking a row's place"
        assertNotYet(changes, setup(listOf("\"exercise\"", "\"up-next\"")))
        assertNotYet(changes, setup(listOf("\"arm-setup\"", "\"exercise\"")))
    }

    @Test
    fun `the checker counts the shared space at the arm setup's size`() {
        val lower = listOf("\"weight-steps\"", deck, """["attachment", "navigate"]""", "\"modes\"", "\"rest\"")
        val bottom = """, "bottom": ["music", "audio", "program", ["symmetry", "speed"], "coach", "heart-rate", "up-next", "records"]"""
        fun warnings(text: String) = ScreenLayoutCodec.parse(text).let { (it as? LayoutParseResult.Ok)?.warnings ?: listOf(it.toString()) }
        val demo = listOf("\"exercise\"", "\"demo\"")
        val arms = listOf("\"exercise\"", "\"arm-setup\"")
        val swap = file(demo, lower, extra = bottom).removeSuffix(" } } }") + """, "moments": { "setup": { "upper": ${arms.joinToString(", ", "[", "]")} } } } } }"""
        assertTrue(warnings(swap).single().startsWith("Not everything"), warnings(swap).single())
        assertEquals(warnings(file(arms, lower, extra = bottom)), warnings(swap))
        assertTrue(warnings(file(demo, lower, extra = bottom)) != warnings(swap))
    }

    @Test
    fun `of two rows that fold alike the lower one goes first`() {
        val plan = plan(file(listOf("\"exercise\""), listOf("\"weight-steps\"", deck, "\"modes\"", """["attachment", "navigate"]""", "\"music\"", "\"heart-rate\"", "\"audio\"", "\"rest\"")))
        // Last the rest timer's own spot, which only gives its room while no timer runs.
        assertEquals(listOf("heart-rate", "audio", "music", ""), ids(plan.foldOrder))
    }

    @Test
    fun `a widget left out hides its card on top of the lifter's settings`() {
        val noAudio = plan(classic.replace(", \"audio\"", ""))
        assertEquals(setOf(WorkoutCard.PROGRESS, WorkoutCard.COACH, WorkoutCard.AUDIO), noAudio.hiddenCards)
        val own = WorkoutLayout.of(mapOf(WorkoutCard.AUDIO to CardMode.BUTTON, WorkoutCard.UP_NEXT to CardMode.COMPACT))
        val shown = noAudio.over(own)
        assertFalse(shown.offersVoiceToggle, "Voice would start with no audio bar")
        assertEquals(CardMode.COMPACT, shown.modeOf(WorkoutCard.UP_NEXT))
        assertEquals(CardMode.BUTTON, own.modeOf(WorkoutCard.AUDIO), "the lifter's own setting changed")
        // Every card can be hidden, so no layout can fail here.
        WorkoutCard.values().forEach { assertTrue(ScreenPlan.hide(setOf(it), WorkoutLayout.DEFAULT).isHidden(it)) }
    }

    /** Rows with the standing row [spot] that the rest timer takes over, under rows as tall as the warnings. */
    private fun restOver(spot: String?): String {
        val lower = listOf("\"weight-steps\"", """["attachment", "navigate", "finish"]""")
        val others = listOf("\"reps\"", "\"log-set\"").filterNot { it == spot }
        val above = listOf("\"demo\"", "\"exercise\"", "\"modes\"") + others
        return file(above + listOfNotNull(spot), lower, mapOf("upper" to above + "\"rest\""))
    }

    @Test
    fun `the rest timer can take any row's spot, or have its own`() {
        val overReps = plan(restOver("\"reps\""))
        val spot = overReps.upper.single { it.timer }
        assertEquals(listOf(LayoutWidget.REPS), spot.widgets)
        assertNull(spot.today)
        assertNull(spot.foldRank, "reps must not fold")
        assertEquals(RestRule.WHILE_WEIGHT_OFF, overReps.restRule)

        val alone = plan(restOver(null))
        val own = alone.upper.single { it.timer }
        assertNull(own.row)
        assertEquals(RestRule.WHILE_WEIGHT_OFF, alone.restRule)
        assertEquals(own, alone.foldOrder.last { it.timer })

        val always = plan(file(listOf("\"exercise\"", "\"modes\"", "\"rest\""), listOf("\"weight-steps\"", deck, "\"attachment\"", "\"navigate\"")))
        assertEquals(RestRule.ALWAYS, always.restRule)
    }

    @Test
    fun `balance alone still makes way for the timer as today`() {
        val plan = plan(classic.replace(telemetry, "\"symmetry\""))
        assertTrue(LayoutWidget.SPEED in plan.omitted)
        assertEquals(RestRule.AS_TODAY, plan.restRule)
        assertNull(plan.below.first().today)
    }

    @Test
    fun `what a built screen can't do yet is said`() {
        val lower = listOf("\"weight-steps\"", deck, "\"modes\"", """["attachment", "navigate"]""", "\"rest\"")
        fun built(upper: List<String> = listOf("\"exercise\""), below: List<String> = lower, rest: Map<String, List<String>> = emptyMap(), extra: String = "") =
            file(upper, below, rest, extra)
        assertTrue(arrange(built()) is ScreenArrangement.Result.Built)
        assertNotYet("something is beside the dial", built(below = lower - "\"navigate\"" + deck.replace(", \"finish\"", "") - deck, extra = """, "left": ["finish"]""")
            .let { built(below = listOf("\"weight-steps\"", """["reps", "log-set"]""", "\"modes\"", """["attachment", "navigate"]""", "\"rest\""), extra = """, "left": ["finish"]""") })
        assertNotYet(
            "its rows change between moments in another way than the rest timer taking a row's place",
            built(rest = mapOf("upper" to listOf("\"exercise\"", "\"up-next\"")))
        )
        assertNotYet("the rest timer shares its row with other widgets", built(below = lower.map { if (it == "\"rest\"") """["rest", "up-next"]""" else it }))
        assertNotYet("the exercise is not above the dial, where the warnings float", built(upper = listOf("\"demo\""), below = lower + "\"exercise\""))
        assertNotYet("the weight buttons are above the dial, where a warning would cover them", built(upper = listOf("\"exercise\"", "\"weight-steps\""), below = lower - "\"weight-steps\""))
        assertNotYet("balance and speed can only be drawn side by side in a row of their own", built(below = lower + "\"symmetry\"" + "\"speed\""))
        assertNotYet("balance and speed can only be drawn side by side in a row of their own", built(below = lower + """["speed", "symmetry"]"""))
    }

    /**
     * Rows that never fold, with [last] stacked under three widgets, and the rest timer over the reps: 1398 of the
     * screen's 1402 dp with heart-rate (54), 1406 with audio (62).
     */
    private fun nearlyFull(last: String, stack: String = """[["attachment", "navigate", "up-next", "$last"]]"""): String {
        val modes = """{ "widget": "modes", "version": "row" }"""
        val lower = listOf("\"weight-steps\"", "\"reps\"", """["log-set", "finish"]""", modes, stack)
        return file(listOf("\"exercise\""), lower, mapOf("lower" to lower.map { if (it == "\"reps\"") "\"rest\"" else it }))
    }

    @Test
    fun `a screen too full to leave the dial its room is not built`() {
        assertEquals(1398, ScreenArrangement.neededHeightDp(plan(nearlyFull("heart-rate"))))
        assertNotYet("its rows that can't fold leave too little room for the dial", nearlyFull("audio"))
        // The same widgets in rows of their own fold, and take no room in that sum.
        val own = nearlyFull("audio", """["attachment", "navigate"], "up-next", "audio"""")
        assertTrue(ScreenArrangement.neededHeightDp(plan(own)) < 1398)
    }

    @Test
    fun `what is needed with the weight on is never under the warnings`() {
        val reason = "the rest timer, reps, log set or finish would be under the warnings"
        val rest = listOf("\"weight-steps\"", """["attachment", "navigate"]""")
        for (widget in listOf("reps", "log-set", "finish")) {
            val others = listOf("reps", "log-set", "finish").filter { it != widget }.map { "\"$it\"" }
            val below = rest + """[${others.joinToString()}]""" + "\"rest\""
            assertNotYet(reason, file(listOf("\"exercise\"", "\"$widget\""), below + "\"modes\""))
            // Under the modes' 342 dp it starts below the warnings.
            plan(file(listOf("\"exercise\"", "\"modes\"", "\"$widget\""), below))
        }
        // The timer too, as a row of its own or in another row's place while resting.
        val below = rest + """["reps", "log-set", "finish"]""" + "\"modes\""
        assertNotYet(reason, file(listOf("\"exercise\"", "\"rest\""), below))
        assertNotYet(reason, file(listOf("\"exercise\"", "\"up-next\""), below, mapOf("upper" to listOf("\"exercise\"", "\"rest\""))))
        plan(file(listOf("\"exercise\"", "\"modes\"", "\"up-next\""), rest + """["reps", "log-set", "finish"]""",
            mapOf("upper" to listOf("\"exercise\"", "\"modes\"", "\"rest\""))))
        // A row that folds counts for nothing above them, however tall it is.
        assertNotYet(
            reason,
            file(listOf("\"demo\"", "\"exercise\"", "\"reps\""), rest + """["log-set", "finish"]""" + "\"modes\"" + "\"rest\"")
        )
        // Rows count as low as they can be drawn: with a short name and the experimental modes off, reps would start
        // under the warnings here, though not with everything at its tallest.
        val low = """[["exercise", "up-next"]]"""
        val modesRow = """{ "widget": "modes", "version": "row" }"""
        assertNotYet(reason, file(listOf(low, modesRow, "\"reps\""), rest + """["log-set", "finish"]""" + "\"rest\""))
        // A lifter can hide Up Next, so it holds nothing down either: with its 32 dp and gap this would just reach 340.
        val hidden = """[["exercise", "up-next", "attachment"]]"""
        assertNotYet(reason, file(listOf(hidden, modesRow, "\"reps\""), listOf("\"weight-steps\"", "\"navigate\"", """["log-set", "finish"]""", "\"rest\"")))
        // The rows of the two layouts this step is for.
        plan(classic)
        val modesOnTop = classicLower - "\"modes\""
        plan(file(listOf("\"modes\"", head), modesOnTop, mapOf("lower" to modesOnTop.map { if (it == telemetry) "\"rest\"" else it })))
        assertTrue(ScreenArrangement.WARNINGS_DP >= 339, "the four warnings measured 339 dp")
    }

    private fun dimen(name: String): Int = Regex("""name="$name">(\d+)dp""")
        .find(File("src/main/res/values/dimens.xml").readText())!!.groupValues[1].toInt()

    private fun Element.dpOf(attribute: String): Int = getAttribute("android:$attribute").let {
        if (it.startsWith("@dimen/")) dimen(it.substringAfter("/")) else it.removeSuffix("dp").toInt()
    }

    private fun parentView(id: String) = view(id).parentNode as Element

    private fun source(path: String) = File("src/main/java/com/swonal/kiosk/$path").readText()

    private fun number(source: String, pattern: String) = Regex(pattern).find(source)!!.groupValues[1].toInt()

    private fun tallest(widget: LayoutWidget, version: String = widget.defaultVersion.id, fullWidth: Boolean = true) =
        ScreenArrangement.tallestDp(LayoutItem.Widget(widget, widget.version(version)!!), fullWidth)

    @Test
    fun `the heights widgets keep are the ones they are drawn at`() {
        val builder = source("ui/WorkoutScreenBuilder.kt")
        val head = number(builder, """MODE_HEAD_HEIGHT = (\d+)""")
        val experimental = view("experimentalModesRow").let { it.dpOf("layout_height") + it.dpOf("layout_marginTop") }
        assertEquals(head + dimen("kiosk_setup_height") + experimental, tallest(LayoutWidget.MODES))
        val buttons = number(builder, """box\.addView\(modeButtonsInARow\(\), LayoutParams\(match, dp\((\d+)\)""")
        val above = number(builder, """apply \{ topMargin = dp\((\d+)\) \}\)\n\s+else take\(modeGrid""")
        assertEquals(head + above + buttons + experimental, tallest(LayoutWidget.MODES, "row"))

        assertEquals(number(builder, """ARM_DIAGRAM_HEIGHT = (\d+)"""), tallest(LayoutWidget.ARM_SETUP))
        assertEquals(parentView("btnAccBar").dpOf("layout_height"), tallest(LayoutWidget.ATTACHMENT))
        val arrows = parentView("btnPrevExercise").dpOf("layout_height")
        assertEquals(arrows, tallest(LayoutWidget.NAVIGATE))
        val todaySlot = number(builder, """box\.addView\(slot, LayoutParams\(match, dp\((\d+)\)""")
        assertEquals(arrows + todaySlot, tallest(LayoutWidget.NAVIGATE, fullWidth = false))
        assertEquals(view("btnCompleteSet").dpOf("layout_height"), tallest(LayoutWidget.LOG_SET))
        assertEquals(view("btnCancelAutoComplete").dpOf("layout_height"), tallest(LayoutWidget.LOG_SET))
        assertEquals(view("btnFinishWorkout").dpOf("layout_height"), tallest(LayoutWidget.FINISH))
        assertEquals(dimen("kiosk_rest_timer_height"), tallest(LayoutWidget.REST))
        assertEquals(dimen("kiosk_weight_btn_height"), tallest(LayoutWidget.WEIGHT_STEPS))
        assertEquals(dimen("kiosk_form_demo_height"), tallest(LayoutWidget.DEMO))
        for (pill in listOf("prBadgePill", "prCelebrationPill", "overloadReadyPill")) {
            assertEquals(view(pill).dpOf("layout_height"), tallest(LayoutWidget.RECORDS))
        }
        val error = view("musicErrorRow").let {
            it.dpOf("layout_marginBottom") + 2 * it.dpOf("paddingVertical") + view("btnDismissMusicError").dpOf("layout_height")
        }
        assertEquals(error + view("albumArtFrame").dpOf("layout_height"), tallest(LayoutWidget.MUSIC))
        val audio = builder.substringAfter("LayoutWidget.AUDIO -> {").substringBefore("box.present")
        val (top, bottom) = Regex("""box\.setPadding\(0, dp\((\d+)\), 0, dp\((\d+)\)\)""").find(audio)!!.destructured
        assertEquals(view("btnNativeMedia").dpOf("layout_height") + top.toInt() + bottom.toInt(), tallest(LayoutWidget.AUDIO))
        assertTrue(tallest(LayoutWidget.HEART_RATE) >= view("btnHeartRatePill").dpOf("minHeight"))
        val coach = view("inlineCoachRow").let { 2 * it.dpOf("paddingVertical") + view("btnOpenCoachModal").dpOf("layout_height") }
        assertEquals(coach, tallest(LayoutWidget.COACH))

        // The routine progress card: the view's own sums.
        val strip = source("ui/views/RoutineProgressStripView.kt")
        fun dpOf(name: String) = number(strip, """const val $name = (\d+)f""")
        assertEquals(
            2 * dpOf("PAD_V") + dpOf("HEADER_H") + 2 * dpOf("GAP") + dpOf("BAR_ROW_H") + dpOf("CHIP_H"),
            tallest(LayoutWidget.PROGRESS)
        )
        assertEquals(2 * dpOf("COMPACT_PAD_V") + dpOf("BAR_ROW_H"), tallest(LayoutWidget.PROGRESS, "compact"))
        for (version in LayoutWidget.PROGRESS.versions) assertEquals(version.minHeightDp, tallest(LayoutWidget.PROGRESS, version.id))

        // The program: every row ProgramWeekView adds, its days at the strip's (larger) height.
        val week = source("ui/ProgramWeekView.kt")
        val rows = Regex("""= row\((?:if \(large\) )?(\d+)(?: else \d+)?(?:, (\d+))?\)""").findAll(week).toList()
        assertEquals(4, rows.size, "ProgramWeekView has another row")
        assertEquals(rows.sumOf { it.groupValues[1].toInt() + (it.groupValues[2].toIntOrNull() ?: 0) }, tallest(LayoutWidget.PROGRAM))

        // Text heights can't be worked out here; these are the sizes they were measured with.
        fun sp(id: String) = view(id).getAttribute("android:textSize")
        assertEquals(listOf("27sp", "13sp", "13sp"), listOf(sp("tvExerciseTitle"), sp("tvExerciseSubtitle"), sp("tvLastTime")))
        assertEquals("52sp", sp("tvCompletedReps"))
    }

    @Test
    fun `the spotter alert in the speed heading takes no more room than the heading has`() {
        // It takes the peak's place during a set: a heading that grew would move the dial, on today's screen too.
        val heading = parentView("tvVelocityPeak")
        assertEquals(heading, parentView("btnEnableSpotterAlert"))
        assertEquals(view("btnEnableSpotterAlert").dpOf("layout_height"), heading.dpOf("minHeight"))
        // The alert is wider than the peak: the title must not wrap to a second line for it.
        assertEquals("1", view("tvVelocityHeader").getAttribute("android:maxLines"))
    }

    @Test
    fun `widgets keep room for what can appear with the weight on, and no more`() {
        fun item(widget: LayoutWidget) = LayoutItem.Widget(widget)
        for (widget in LayoutWidget.values()) {
            val heights = listOf(ScreenArrangement.lowestDp(item(widget), true), ScreenArrangement.keptDp(item(widget), true), tallest(widget))
            assertTrue(heights[0] <= heights[2] && heights[1] <= heights[2], "${widget.id}: $heights")
        }
        // Every version, alone in a row and beside others. In a narrow row Today is under the arrows.
        val never = setOf(LayoutWidget.EXERCISE, LayoutWidget.UP_NEXT, LayoutWidget.PROGRESS)
        val experimentalRow = view("experimentalModesRow").let { it.dpOf("layout_height") + it.dpOf("layout_marginTop") }
        for (widget in LayoutWidget.values()) for (version in widget.versions) for (full in listOf(true, false)) {
            val entry = LayoutItem.Widget(widget, version)
            val most = ScreenArrangement.tallestDp(entry, full)
            val expected = when (widget) {
                in never -> 0
                LayoutWidget.MODES -> most - experimentalRow
                else -> most
            }
            assertEquals(expected, ScreenArrangement.keptDp(entry, full), "${widget.id} ${version.id}, full width $full")
        }
        assertTrue(ScreenArrangement.keptDp(item(LayoutWidget.NAVIGATE), false) > ScreenArrangement.keptDp(item(LayoutWidget.NAVIGATE), true))
        val experimental = view("experimentalModesRow").let { it.dpOf("layout_height") + it.dpOf("layout_marginTop") }
        assertEquals(tallest(LayoutWidget.MODES) - experimental, ScreenArrangement.keptDp(item(LayoutWidget.MODES), true))
        // Logging by itself can bring up Finish or its countdown, and a record or the Today button can come at any time.
        for (widget in listOf(LayoutWidget.FINISH, LayoutWidget.LOG_SET, LayoutWidget.REPS, LayoutWidget.RECORDS, LayoutWidget.NAVIGATE)) {
            assertEquals(tallest(widget), ScreenArrangement.keptDp(item(widget), true), widget.id)
        }
        // These only change with another exercise, step or routine, and swonal turns the weight off for that.
        assertEquals(setOf(LayoutWidget.EXERCISE, LayoutWidget.UP_NEXT, LayoutWidget.PROGRESS, LayoutWidget.MODES),
            LayoutWidget.values().filter { ScreenArrangement.keptDp(item(it), true) < tallest(it) }.toSet())
    }

    @Test
    fun `columns share a row equally unless that would squeeze one`() {
        fun row(vararg widgets: LayoutWidget) = LayoutRow(widgets.map { listOf(LayoutItem.Widget(it)) })
        assertEquals(listOf(1f, 1f), ScreenPlan.columnShares(row(LayoutWidget.LAST_TIME, LayoutWidget.ARM_SETUP)))
        assertEquals(listOf(480f, 240f), ScreenPlan.columnShares(row(LayoutWidget.MUSIC, LayoutWidget.LAST_TIME)))
    }

    private val root: Element = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(File("src/main/res/layout/activity_kiosk.xml")).documentElement
    private val elements: List<Element> = root.getElementsByTagName("*").let { n -> (0 until n.length).map { n.item(it) as Element } }
    private fun Element.id() = getAttribute("android:id").substringAfter("/")
    private fun view(id: String) = elements.single { it.id() == id }
    private fun Element.ids(): Set<String> = getElementsByTagName("*").let { n -> (0 until n.length).map { (n.item(it) as Element).id() } }
        .filter { it.isNotEmpty() }.toSet() + listOf(id()).filter { it.isNotEmpty() }

    @Test
    fun `each widget's box takes all of its views and none of another's`() {
        val builder = File("src/main/java/com/swonal/kiosk/ui/WorkoutScreenBuilder.kt").readText()
        // val exerciseHead = parentOf(binding.tvRoutinePill)
        val parents = Regex("""val (\w+) = parentOf\(binding\.(\w+)\)""").findAll(builder)
            .associate { it.groupValues[1] to (view(it.groupValues[2]).parentNode as Element) }
        val unit = builder.substringAfter("private fun unit(").substringAfter("when (widget) {").substringBefore("// These stay where")
        val branches = Regex("""\n            (LayoutWidget\.[^\n]*?) ->""").findAll(unit).toList()
        val taken = branches.flatMapIndexed { i, match ->
            val body = unit.substring(match.range.last, branches.getOrNull(i + 1)?.range?.first ?: unit.length)
            val moved = Regex("""take\((?:binding\.)?(\w+)|detach\((?:binding\.)?(\w+)\)""").findAll(body)
                .map { it.groupValues[1] + it.groupValues[2] }.toSet()
            val names = if ("today" in moved) moved - setOf("today", "side") + setOf("btnTodayRoutine", "btnFreeLiftSide") else moved
            val ids = names.flatMap { (parents[it] ?: view(it)).ids() }.toSet()
            Regex("""LayoutWidget\.(\w+)""").findAll(match.groupValues[1]).map { LayoutWidget.valueOf(it.groupValues[1]) to ids }.toList()
        }.toMap()

        val telemetry = setOf(LayoutWidget.SYMMETRY, LayoutWidget.SPEED)
        val elsewhere = setOf(LayoutWidget.REST, LayoutWidget.CABLE_BARS, LayoutWidget.LIFTER, LayoutWidget.STATUS)
        assertEquals(LayoutWidget.values().toSet() - elsewhere, taken.keys)
        val owned = LayoutWidget.values().flatMap { it.views }.toSet()
        taken.forEach { (widget, ids) ->
            // The speaker button is the audio widget's other version, in the top bar.
            assertEquals(emptyList<String>(), widget.views.filter { it !in ids && it != "btnAudioControls" }, "${widget.id} leaves views behind")
            val others = ids intersect owned - widget.views.toSet() -
                if (widget in telemetry) telemetry.flatMap { it.views }.toSet() else emptySet()
            assertEquals(emptySet<String>(), others, "${widget.id} takes another widget's views")
            val never = listOf("loadDialView", "warningStack", "safetyCutoutBanner", "motorUnreachableBanner", "bootMotorNoticeBanner", "startPointBanner")
            assertEquals(emptyList<String>(), never.filter { it in ids }, "${widget.id} moves the dial or a warning")
        }
    }

    @Test
    fun `the modes fit in one row, with the assists after the plus`() {
        val row = """{ "widget": "modes", "version": "row" }"""
        val inARow = classic.replace("\"modes\"", row)
        val plan = plan(inARow)
        val built = plan.below.single { it.widgets == listOf(LayoutWidget.MODES) }
        assertNull(built.today)
        assertEquals("row", (built.row!!.items.single() as LayoutItem.Widget).version.id)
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
