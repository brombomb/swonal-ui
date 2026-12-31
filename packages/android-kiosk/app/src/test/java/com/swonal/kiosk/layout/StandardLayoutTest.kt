package com.swonal.kiosk.layout

import com.swonal.kiosk.model.CardMode
import com.swonal.kiosk.model.WorkoutCard
import com.swonal.kiosk.theme.ThemePackCodec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * `assets/layouts/standard.json` describes the workout screen as `activity_kiosk.xml` draws it, and the
 * widget list covers that whole screen. So a control added to the screen without a widget (or a widget
 * pointing at a view that's gone) fails here.
 */
class StandardLayoutTest {

    private val standard = when (val r = ScreenLayoutCodec.parse(File("src/main/assets/layouts/standard.json").readText())) {
        is LayoutParseResult.Ok -> r.also {
            // Today's screen folds rows too when everything shows at once (WorkoutColumnLayout).
            assertTrue(it.warnings.single().startsWith("Not everything fits at once"), it.warnings.toString())
        }.layout
        is LayoutParseResult.Rejected -> error("standard.json is refused: ${r.problems.joinToString("\n")}")
    }

    private val root: Element = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(File("src/main/res/layout/activity_kiosk.xml")).documentElement

    private fun Element.id(): String = getAttribute("android:id").substringAfter("/")
    private fun Element.children(): List<Element> = (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }
    private fun Element.withDescendants(): List<Element> = listOf(this) + children().flatMap { it.withDescendants() }
    private fun Element.parents(): Sequence<Element> = generateSequence(parentNode as? Element) { it.parentNode as? Element }

    private val column = root.withDescendants().single { it.id() == "mainColumn" }
    private val inColumn = column.withDescendants()
    private fun view(id: String): Element = inColumn.singleOrNull { it.id() == id } ?: error("no view $id in the workout screen")
    private fun mainView(widget: LayoutWidget) = view(widget.views.first())
    private fun position(e: Element) = inColumn.indexOfFirst { it === e }

    /** What the app keeps for itself in every layout: the dial, the warnings, and the boxes around the widgets. */
    private val appViews = setOf(
        "mainColumn", "topStatusBar", "queuedWorkoutBanner", "warningStack", "safetyCutoutBanner", "motorUnreachableBanner",
        "bootMotorNoticeBanner", "startPointBanner", "centerLoadStage", "loadDialView", "setControlDeck"
    )

    @Test
    fun `the areas hold the widgets in the order the screen draws them`() {
        for (moment in LayoutMoment.values()) {
            val set = standard.guided.at(moment)
            fun widgets(area: LayoutArea) = set.itemsIn(area).map { (it as LayoutItem.Widget).widget }
            val dial = position(view("loadDialView"))
            val above = (widgets(LayoutArea.TOP) + widgets(LayoutArea.UPPER)).map { position(mainView(it)) }
            val below = (widgets(LayoutArea.LOWER) + widgets(LayoutArea.BOTTOM)).map { position(mainView(it)) }
            val all = above + dial + below
            assertEquals(all.sorted(), all, "order at ${moment.id}")
            assertEquals(listOf(LayoutWidget.CABLE_BARS), widgets(LayoutArea.EDGES))
            // Today's screen has nothing beside the dial but the cables.
            assertEquals(emptyList<LayoutWidget>(), widgets(LayoutArea.LEFT) + widgets(LayoutArea.RIGHT))
            assertTrue(position(view("leftCableBar")) < dial && dial < position(view("rightCableBar")))
        }
    }

    @Test
    fun `widgets in one row sit side by side in one box of the screen, and rows are apart`() {
        /** The box the screen draws a row as: a card, or the row's own strip of the main column. */
        fun box(view: Element): Element {
            val cards = setOf("exerciseHeaderCard", "setupCard", "musicPlayerRow", "deviceVolumeRow", "restTimerOverlay", "telemetryStrip")
            return (sequenceOf(view) + view.parents()).firstOrNull { it.id() in cards }
                ?: (sequenceOf(view) + view.parents()).first { it.parentNode === column || (it.parentNode as? Element)?.id() == "centerLoadStage" }
        }
        for (moment in LayoutMoment.values()) {
            val rows = listOf(LayoutArea.TOP, LayoutArea.UPPER, LayoutArea.LOWER, LayoutArea.BOTTOM)
                .flatMap { standard.guided.at(moment).rowsIn(it) }
            val boxes = rows.map { row ->
                row.items.map { box(mainView((it as LayoutItem.Widget).widget)) }.distinct().also {
                    assertEquals(1, it.size, "$row is drawn in ${it.map { e -> e.id() }}")
                }.single()
            }
            assertEquals(boxes.size, boxes.distinct().size, "two rows are one box on the screen at ${moment.id}")
            // A widget's other views are in the same strip of the column as its main one.
            fun strip(id: String) = (sequenceOf(view(id)) + view(id).parents()).first { it.parentNode === column }
            rows.flatMap { it.items }.map { (it as LayoutItem.Widget).widget }.forEach { widget ->
                // The speaker button is audio's other version, up in the top bar.
                val drawn = widget.views - "btnAudioControls"
                assertEquals(1, drawn.map(::strip).distinct().size, "${widget.id} is split over the column")
            }
        }
    }

    @Test
    fun `columns are side by side on the screen, and what is in one column is under each other`() {
        fun together(a: LayoutWidget, b: LayoutWidget): String {
            val above = (sequenceOf(mainView(b)) + mainView(b).parents()).toList()
            val shared = mainView(a).parents().first { p -> above.any { it === p } }
            assertEquals("LinearLayout", shared.tagName, "${a.id} and ${b.id} share ${shared.id()}")
            return shared.getAttribute("android:orientation").ifEmpty { "horizontal" }
        }
        fun widget(item: LayoutItem) = (item as LayoutItem.Widget).widget
        val rows = LayoutMoment.values().flatMap { m -> LayoutArea.values().flatMap { standard.guided.at(m).rowsIn(it) } }.distinct()
        rows.forEach { row ->
            row.columns.zipWithNext { a, b ->
                for (x in a) for (y in b) assertEquals("horizontal", together(widget(x), widget(y)), "$x and $y")
            }
            row.columns.forEach { c -> c.zipWithNext { a, b -> assertEquals("vertical", together(widget(a), widget(b)), "$c") } }
        }
        assertTrue(rows.any { it.columns.size > 1 } && rows.any { row -> row.columns.any { it.size > 1 } })
    }

    @Test
    fun `resting only swaps balance and speed for the rest timer`() {
        val slot = { widget: LayoutWidget -> mainView(widget).parents().first { it.parentNode === column }.id() }
        assertEquals("telemetrySlot", slot(LayoutWidget.SYMMETRY))
        assertEquals("telemetrySlot", slot(LayoutWidget.SPEED))
        assertEquals("telemetrySlot", slot(LayoutWidget.REST))
        val lifting = standard.guided.at(LayoutMoment.LIFTING).onScreen.toSet()
        val rest = standard.guided.at(LayoutMoment.REST).onScreen.toSet()
        assertEquals(setOf(LayoutWidget.SYMMETRY, LayoutWidget.SPEED), lifting - rest)
        assertEquals(setOf(LayoutWidget.REST), rest - lifting)
        assertEquals(setOf(LayoutMoment.REST), standard.guided.moments.keys)
        assertEquals(null, standard.freeLiftChanges)
        // One spot, as the telemetry slot is.
        val spots = LayoutPlan.slots(standard.guided, LayoutArea.UPPER)
        assertEquals(6, spots.size)
        assertEquals(listOf(1, 1, 1, 1, 1, 2), spots.map { it.rows.values.distinct().size })
    }

    @Test
    fun `the rows today's screen may fold hold only optional widgets, the rest timer apart`() {
        val source = File("src/main/java/com/swonal/kiosk/ui/views/WorkoutColumnLayout.kt").readText()
        val folding = Regex("""R\.id\.(\w+)""").findAll(source.substringAfter("val YIELDING_ROWS").substringBefore(")")).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("routineProgressStrip", "footerRow", "telemetrySlot", "musicDock", "programStrip"), folding)
        val required = LayoutWidget.values().filter { it.level != LayoutLevel.Optional }
            .filter { m -> m.views.map { view(it) }.any { v -> (sequenceOf(v) + v.parents()).any { it.id() in folding } } }
        // The telemetry slot keeps the rest timer's height while that runs.
        assertEquals(listOf(LayoutWidget.REST), required)
    }

    @Test
    fun `every widget is on the standard screen`() {
        val placed = LayoutMoment.values().flatMap { standard.guided.at(it).onScreen }.toSet()
        assertEquals(LayoutWidget.values().toSet(), placed)
    }

    @Test
    fun `each view belongs to one widget, and every control belongs to a widget or the app`() {
        val owned = LayoutWidget.values().flatMap { it.views }
        assertEquals(owned.distinct(), owned, "a view in two widgets")
        owned.forEach { view(it) }
        assertTrue((owned intersect appViews).isEmpty())

        // A widget's views hold no other widget's views, the dial or a warning: hiding one can't hide those.
        for (id in owned) {
            val inside = view(id).withDescendants().drop(1).map { it.id() }.filter { it.isNotEmpty() }
            val widget = LayoutWidget.values().single { id in it.views }
            assertEquals(emptyList<String>(), inside.filter { it in appViews || (it in owned && it !in widget.views) }, "inside $id")
        }

        // Everything drawn is a widget's or the app's, whatever kind of view it is or whether it has an id.
        val claimed = owned.toSet() + appViews.filter { it.endsWith("Banner") } + "warningStack" + "loadDialView"
        val orphans = inColumn.filter { it.children().isEmpty() }
            .filter { e -> (sequenceOf(e) + e.parents()).none { it.id() in claimed } }
            .map { it.id().ifEmpty { it.tagName } }
        // The rep bars are no widget yet: they take the place of balance and speed when the lifter shows them.
        assertEquals(listOf("deckDivider", "telemetryDivider", "repBarsView"), orphans, "views no widget owns")
    }

    @Test
    fun `whatever the screen protects today is the app's, or a widget a layout can't leave out when it's needed`() {
        val byView = LayoutWidget.values().flatMap { m -> m.views.map { it to m } }.toMap()
        val protected = (WorkoutCard.SAFETY_SPINE_VIEWS - appViews - "authLockScrim").groupBy { byView.getValue(it) }
        val needed = protected.keys.associateWith {
            when (val level = it.level) {
                is LayoutLevel.OnScreen -> level.moments
                is LayoutLevel.Reachable -> level.moments
                LayoutLevel.Optional -> emptySet()
            }
        }
        assertEquals(
            mapOf(
                // Going lighter, also with the weight on
                LayoutWidget.WEIGHT_STEPS to LayoutMoment.values().toSet(),
                LayoutWidget.MODES to LayoutMoment.WEIGHT_OFF,
                LayoutWidget.FINISH to LayoutMoment.WEIGHT_OFF,
                LayoutWidget.STATUS to LayoutMoment.WEIGHT_OFF,
                LayoutWidget.LOG_SET to setOf(LayoutMoment.SET),
                LayoutWidget.REST to setOf(LayoutMoment.REST),
                // They show travel and control nothing, so a layout file may leave them out.
                LayoutWidget.CABLE_BARS to emptySet()
            ),
            needed
        )
    }

    @Test
    fun `each show or hide setting belongs to one optional widget that owns its views`() {
        val byCard = LayoutWidget.values().filter { it.card != null }.groupBy { it.card!! }
        assertEquals(WorkoutCard.values().toSet() - WorkoutCard.REP_BARS, byCard.keys)
        byCard.forEach { (card, widgets) ->
            val widget = widgets.single()
            assertEquals(LayoutLevel.Optional, widget.level, widget.id)
            assertTrue(widget.views.containsAll(card.views), "${widget.id} doesn't own ${card.views - widget.views.toSet()}")
            // A smaller version in the settings is a version of the widget too.
            if (CardMode.COMPACT in card.modes) assertTrue(widget.version("compact") != null, widget.id)
            if (CardMode.BUTTON in card.modes) assertTrue(widget.version("button") != null, widget.id)
        }
    }

    @Test
    fun `sizes follow the screen's own`() {
        val dimens = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/res/values/dimens.xml"))
            .documentElement.children().associate { it.getAttribute("name") to it.textContent }
        fun dp(name: String) = dimens.getValue(name).removeSuffix("dp").toInt()
        assertEquals(dp("kiosk_dial_min_size"), ScreenLayoutChecker.DIAL_MIN_DP)
        assertEquals(811 - 2 * dp("kiosk_root_padding"), ScreenLayoutChecker.WIDTH_DP)
        assertEquals(1442 - 2 * dp("kiosk_root_padding"), ScreenLayoutChecker.HEIGHT_DP)
        fun size(m: LayoutWidget) = m.defaultVersion.let { it.minWidthDp to it.minHeightDp }
        assertEquals(dp("kiosk_form_demo_width") to dp("kiosk_form_demo_height"), size(LayoutWidget.DEMO))
        assertEquals(dp("kiosk_cable_width"), LayoutWidget.CABLE_BARS.defaultVersion.minWidthDp)
        assertEquals(dp("kiosk_rest_timer_height"), LayoutWidget.REST.defaultVersion.minHeightDp)
        assertEquals(dp("kiosk_weight_btn_height"), LayoutWidget.WEIGHT_STEPS.defaultVersion.minHeightDp)
    }

    @Test
    fun `ids are ones a file can name`() {
        val ids = LayoutWidget.values().map { it.id } + WeightStyle.values().map { it.id }
        assertEquals(ids.distinct(), ids)
        ids.forEach { assertTrue(Regex("^[a-z][a-z-]*$").matches(it), it) }
        LayoutWidget.values().forEach { m ->
            assertEquals(m.versions.map { it.id }.distinct(), m.versions.map { it.id }, m.id)
            m.versions.forEach { assertTrue(it.areas.isNotEmpty(), "${m.id} ${it.id}") }
        }
        assertTrue(ThemePackCodec.hasVisibleCharacter(standard.name))
    }
}
