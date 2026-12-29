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
 * module list covers that whole screen. So a control added to the screen without a module (or a module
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
    private fun mainView(module: LayoutModule) = view(module.views.first())
    private fun position(e: Element) = inColumn.indexOfFirst { it === e }

    /** What the app keeps for itself in every layout: the dial, the warnings, and the boxes around the modules. */
    private val appViews = setOf(
        "mainColumn", "topStatusBar", "queuedWorkoutBanner", "warningStack", "safetyCutoutBanner", "motorUnreachableBanner",
        "bootMotorNoticeBanner", "startPointBanner", "centerLoadStage", "loadDialView", "setControlDeck"
    )

    @Test
    fun `the areas hold the modules in the order the screen draws them`() {
        for (moment in LayoutMoment.values()) {
            val set = standard.guided.at(moment)
            fun modules(area: LayoutArea) = set.itemsIn(area).map { (it as LayoutItem.Module).module }
            val dial = position(view("loadDialView"))
            val above = (modules(LayoutArea.TOP) + modules(LayoutArea.UPPER)).map { position(mainView(it)) }
            val below = (modules(LayoutArea.LOWER) + modules(LayoutArea.BOTTOM)).map { position(mainView(it)) }
            val all = above + dial + below
            assertEquals(all.sorted(), all, "order at ${moment.id}")
            assertEquals(listOf(LayoutModule.CABLE_BARS), modules(LayoutArea.EDGES))
            assertTrue(position(view("leftCableBar")) < dial && dial < position(view("rightCableBar")))
        }
    }

    @Test
    fun `modules in one row sit side by side in one box of the screen, and rows are apart`() {
        /** The box the screen draws a row as: a card, or the row's own strip of the main column. */
        fun box(module: LayoutModule): Element {
            val view = mainView(module)
            val cards = setOf("exerciseHeaderCard", "setupCard", "musicPlayerRow", "deviceVolumeRow", "restTimerOverlay", "telemetryStrip")
            return (sequenceOf(view) + view.parents()).firstOrNull { it.id() in cards }
                ?: (sequenceOf(view) + view.parents()).first { it.parentNode === column || (it.parentNode as? Element)?.id() == "centerLoadStage" }
        }
        for (moment in LayoutMoment.values()) {
            val rows = listOf(LayoutArea.TOP, LayoutArea.UPPER, LayoutArea.LOWER, LayoutArea.BOTTOM)
                .flatMap { standard.guided.at(moment).rowsIn(it) }
            val boxes = rows.map { row ->
                row.items.map { box((it as LayoutItem.Module).module) }.distinct().also {
                    assertEquals(1, it.size, "$row is drawn in ${it.map { e -> e.id() }}")
                }.single()
            }
            assertEquals(boxes.size, boxes.distinct().size, "two rows are one box on the screen at ${moment.id}")
        }
    }

    @Test
    fun `columns are side by side on the screen, and what is in one column is under each other`() {
        fun together(a: LayoutModule, b: LayoutModule): String {
            val above = (sequenceOf(mainView(b)) + mainView(b).parents()).toList()
            val shared = mainView(a).parents().first { p -> above.any { it === p } }
            assertEquals("LinearLayout", shared.tagName, "${a.id} and ${b.id} share ${shared.id()}")
            return shared.getAttribute("android:orientation").ifEmpty { "horizontal" }
        }
        fun module(item: LayoutItem) = (item as LayoutItem.Module).module
        val rows = LayoutMoment.values().flatMap { m -> LayoutArea.values().flatMap { standard.guided.at(m).rowsIn(it) } }.distinct()
        rows.forEach { row ->
            row.columns.zipWithNext { a, b ->
                for (x in a) for (y in b) assertEquals("horizontal", together(module(x), module(y)), "$x and $y")
            }
            row.columns.forEach { c -> c.zipWithNext { a, b -> assertEquals("vertical", together(module(a), module(b)), "$c") } }
        }
        assertTrue(rows.any { it.columns.size > 1 } && rows.any { row -> row.columns.any { it.size > 1 } })
    }

    @Test
    fun `resting only swaps balance and speed for the rest timer`() {
        val slot = { module: LayoutModule -> mainView(module).parents().first { it.parentNode === column }.id() }
        assertEquals("telemetrySlot", slot(LayoutModule.SYMMETRY))
        assertEquals("telemetrySlot", slot(LayoutModule.SPEED))
        assertEquals("telemetrySlot", slot(LayoutModule.REST))
        val lifting = standard.guided.at(LayoutMoment.LIFTING).onScreen.toSet()
        val rest = standard.guided.at(LayoutMoment.REST).onScreen.toSet()
        assertEquals(setOf(LayoutModule.SYMMETRY, LayoutModule.SPEED), lifting - rest)
        assertEquals(setOf(LayoutModule.REST), rest - lifting)
        assertEquals(setOf(LayoutMoment.REST), standard.guided.moments.keys)
        assertEquals(null, standard.freeLiftChanges)
        // One spot, as the telemetry slot is.
        val spots = LayoutPlan.slots(standard.guided, LayoutArea.UPPER)
        assertEquals(6, spots.size)
        assertEquals(listOf(1, 1, 1, 1, 1, 2), spots.map { it.rows.values.distinct().size })
    }

    @Test
    fun `the rows today's screen may fold hold only optional modules, the rest timer apart`() {
        val source = File("src/main/java/com/swonal/kiosk/ui/views/WorkoutColumnLayout.kt").readText()
        val folding = Regex("""R\.id\.(\w+)""").findAll(source.substringAfter("val YIELDING_ROWS")).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("routineProgressStrip", "footerRow", "telemetrySlot", "musicDock", "programStrip"), folding)
        val required = LayoutModule.values().filter { it.level != LayoutLevel.Optional }
            .filter { m -> (sequenceOf(mainView(m)) + mainView(m).parents()).any { it.id() in folding } }
        // The telemetry slot keeps the rest timer's height while that runs.
        assertEquals(listOf(LayoutModule.REST), required)
    }

    @Test
    fun `every module is on the standard screen`() {
        val placed = LayoutMoment.values().flatMap { standard.guided.at(it).onScreen }.toSet()
        assertEquals(LayoutModule.values().toSet(), placed)
    }

    @Test
    fun `each view belongs to one module, and every control belongs to a module or the app`() {
        val owned = LayoutModule.values().flatMap { it.views }
        assertEquals(owned.distinct(), owned, "a view in two modules")
        owned.forEach { view(it) }
        assertTrue((owned intersect appViews).isEmpty())

        // A module's views hold no other module's views, the dial or a warning: hiding one can't hide those.
        for (id in owned) {
            val inside = view(id).withDescendants().drop(1).map { it.id() }.filter { it.isNotEmpty() }
            val module = LayoutModule.values().single { id in it.views }
            assertEquals(emptyList<String>(), inside.filter { it in appViews || (it in owned && it !in module.views) }, "inside $id")
        }

        // Everything drawn is a module's or the app's, whatever kind of view it is or whether it has an id.
        val claimed = owned.toSet() + appViews.filter { it.endsWith("Banner") } + "warningStack" + "loadDialView"
        val orphans = inColumn.filter { it.children().isEmpty() }
            .filter { e -> (sequenceOf(e) + e.parents()).none { it.id() in claimed } }
            .map { it.id().ifEmpty { it.tagName } }
        assertEquals(listOf("deckDivider", "telemetryDivider"), orphans, "views no module owns")
    }

    @Test
    fun `whatever the screen protects today is the app's, or a module a layout can't leave out when it's needed`() {
        val byView = LayoutModule.values().flatMap { m -> m.views.map { it to m } }.toMap()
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
                LayoutModule.WEIGHT_STEPS to LayoutMoment.values().toSet(),
                LayoutModule.MODES to LayoutMoment.WEIGHT_OFF,
                LayoutModule.FINISH to LayoutMoment.WEIGHT_OFF,
                LayoutModule.STATUS to LayoutMoment.WEIGHT_OFF,
                LayoutModule.LOG_SET to setOf(LayoutMoment.SET),
                LayoutModule.REST to setOf(LayoutMoment.REST),
                // They show travel and control nothing, so a layout file may leave them out.
                LayoutModule.CABLE_BARS to emptySet()
            ),
            needed
        )
    }

    @Test
    fun `each show or hide setting belongs to one optional module that owns its views`() {
        val byCard = LayoutModule.values().filter { it.card != null }.groupBy { it.card!! }
        assertEquals(WorkoutCard.values().toSet(), byCard.keys)
        byCard.forEach { (card, modules) ->
            val module = modules.single()
            assertEquals(LayoutLevel.Optional, module.level, module.id)
            assertTrue(module.views.containsAll(card.views), "${module.id} doesn't own ${card.views - module.views.toSet()}")
            // A smaller version in the settings is a version of the module too.
            if (CardMode.COMPACT in card.modes) assertTrue(module.version("compact") != null, module.id)
            if (CardMode.BUTTON in card.modes) assertTrue(module.version("button") != null, module.id)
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
        fun size(m: LayoutModule) = m.defaultVersion.let { it.minWidthDp to it.minHeightDp }
        assertEquals(dp("kiosk_form_demo_width") to dp("kiosk_form_demo_height"), size(LayoutModule.DEMO))
        assertEquals(dp("kiosk_cable_width"), LayoutModule.CABLE_BARS.defaultVersion.minWidthDp)
        assertEquals(dp("kiosk_rest_timer_height"), LayoutModule.REST.defaultVersion.minHeightDp)
        assertEquals(dp("kiosk_weight_btn_height"), LayoutModule.WEIGHT_STEPS.defaultVersion.minHeightDp)
    }

    @Test
    fun `ids are ones a file can name`() {
        val ids = LayoutModule.values().map { it.id } + DialStyle.values().map { it.id }
        assertEquals(ids.distinct(), ids)
        ids.forEach { assertTrue(Regex("^[a-z][a-z-]*$").matches(it), it) }
        LayoutModule.values().forEach { m ->
            assertEquals(m.versions.map { it.id }.distinct(), m.versions.map { it.id }, m.id)
            m.versions.forEach { assertTrue(it.areas.isNotEmpty(), "${m.id} ${it.id}") }
        }
        assertTrue(ThemePackCodec.hasVisibleCharacter(standard.name))
    }
}
