package com.swonal.kiosk.layout

import com.swonal.kiosk.layout.ScreenLayoutCodec.oneOf

/**
 * The rules a layout has to keep, checked for every moment, in a routine and in Free Lift:
 *
 * - each widget is where its [LayoutLevel] says, and only once;
 * - a row fits side by side, and what is beside the dial fits there;
 * - the rows with a required widget leave the weight control at least [DIAL_MIN_DP].
 *
 * A row with only optional widgets may fold away when it gets tight, as those rows of today's screen do
 * ([com.swonal.kiosk.ui.views.WorkoutColumnLayout]). So a layout with more of them than fit at once is
 * accepted, with a warning ([warnings]).
 *
 * Rows that take each other's place share a spot as tall as the tallest of them ([LayoutPlan]), so nothing
 * moves around the dial when the weight comes on. That is also how the height is added up here.
 */
object ScreenLayoutChecker {
    // The Tonal's screen is 811 x 1442 dp, with kiosk_root_padding (20 dp) on each side. A row is a card
    // with 16 dp of padding left and right, and 10 dp above and below.
    const val WIDTH_DP = 771
    const val ROW_WIDTH_DP = 739
    const val HEIGHT_DP = 1402

    /** `kiosk_dial_min_size`: the smallest dial today's screen allows. */
    const val DIAL_MIN_DP = 220
    const val ROW_GAP_DP = 10
    const val ROW_PADDING_DP = 20
    const val COLUMN_GAP_DP = 8

    fun problems(layout: ScreenLayout): List<String> {
        val builtIn = if (layout.weightControl.style.hasSteps) setOf(LayoutWidget.WEIGHT_STEPS) else emptySet()
        val guided = problems(layout.guided, builtIn)
        if (layout.freeLiftChanges == null) return guided
        return guided + problems(layout.freeLift, builtIn).filterNot { it in guided }.map { "In Free Lift: $it" }
    }

    /** What the author of an accepted layout should know. */
    fun warnings(layout: ScreenLayout): List<String> {
        val needs = maxOf(heights(layout.guided) { true }.total, heights(layout.freeLift) { true }.total)
        if (needs <= HEIGHT_DP) return emptyList()
        return listOf(
            "Not everything fits at once: it needs about $needs dp of height, and the screen has $HEIGHT_DP dp. " +
                "When all of it has something to show, rows with only optional widgets fold away so the weight control stays large enough."
        )
    }

    private fun problems(screens: LayoutScreens, builtIn: Set<LayoutWidget>): List<String> =
        twice(screens) + heldInPanels(screens) + missing(screens, builtIn) + tooWide(screens) + tooTall(screens)

    private fun code(widget: LayoutWidget) = "`${widget.id}`"

    private fun widgets(list: Collection<LayoutWidget>) = oneOf(list.map { it.id }, "and", "`")

    private fun moments(list: Collection<LayoutMoment>) = oneOf(list.map { it.id }, "and", "`")

    private fun twice(screens: LayoutScreens): List<String> {
        val found = LinkedHashMap<LayoutWidget, MutableList<LayoutMoment>>()
        for (moment in screens.ownMoments) {
            val set = screens.at(moment)
            (set.onScreen + set.inPanels).groupingBy { it }.eachCount()
                .filterValues { it > 1 }.keys.forEach { found.getOrPut(it) { mutableListOf() } += moment }
        }
        return found.map { (widget, at) -> "${code(widget)} is in the layout more than once at ${moments(at)}. Keep one of them." }
    }

    private fun heldInPanels(screens: LayoutScreens): List<String> =
        screens.ownMoments.flatMap { screens.at(it).inPanels }.distinct()
            .filter { it.level is LayoutLevel.OnScreen }
            .map { "${code(it)} can't be in a panel: it has to be on the screen itself." }

    /** Why a widget is gone at a moment: the moment filled [area], where [panel] (or the widget itself) was. */
    private data class Cause(val moment: LayoutMoment, val area: String, val panel: String?)

    private fun missing(screens: LayoutScreens, builtIn: Set<LayoutWidget>): List<String> {
        val replaced = LinkedHashMap<Cause, MutableList<LayoutWidget>>()
        val never = LinkedHashMap<LayoutWidget, MutableList<LayoutMoment>>()
        for (moment in screens.ownMoments) {
            val set = screens.at(moment)
            for (widget in LayoutWidget.values()) {
                val there = when (val level = widget.level) {
                    // One in a panel already has its own problem.
                    is LayoutLevel.OnScreen -> moment !in level.moments || widget in set.onScreen || widget in set.inPanels
                    is LayoutLevel.Reachable -> moment !in level.moments || widget in set.onScreen || widget in set.inPanels
                    LayoutLevel.Optional -> true
                }
                if (there || widget in builtIn) continue
                val cause = cause(screens, moment, widget)
                if (cause != null) replaced.getOrPut(cause) { mutableListOf() } += widget
                else never.getOrPut(widget) { mutableListOf() } += moment
            }
        }
        return replaced.map { (cause, gone) -> replacedText(cause, gone) } +
            never.entries.groupBy({ it.value.toList() to (it.key.level is LayoutLevel.OnScreen) }, { it.key })
                .map { (key, gone) -> neverText(key.first, key.second, gone) }
    }

    private fun cause(screens: LayoutScreens, moment: LayoutMoment, widget: LayoutWidget): Cause? {
        for (area in screens.moments[moment]?.rows?.keys.orEmpty()) {
            for (item in screens.areas.itemsIn(area)) {
                if (item is LayoutItem.Widget && item.widget == widget) return Cause(moment, area.id, null)
                if (item is LayoutItem.Panel && item.opens.any { it.widget == widget }) return Cause(moment, area.id, item.label)
            }
        }
        return null
    }

    private fun replacedText(cause: Cause, gone: List<LayoutWidget>): String {
        val onScreen = gone.any { it.level is LayoutLevel.OnScreen }
        val what = if (onScreen) (if (gone.size == 1) "is missing" else "are missing") else "can't be reached"
        val held = cause.panel?.let { "the $it panel" } ?: if (gone.size == 1) "it" else "them"
        val fix = when {
            cause.panel != null -> "Put the panel in another area, or add it"
            gone.size == 1 -> "Put it in another area, or add it"
            else -> "Put them in another area, or add them"
        }
        return "At `${cause.moment.id}`, ${widgets(gone)} $what. Your `${cause.moment.id}` moment replaces the area `${cause.area}`, " +
            "which held $held. $fix to `${cause.area}` for that moment."
    }

    private fun neverText(at: List<LayoutMoment>, onScreen: Boolean, gone: List<LayoutWidget>): String {
        val it = if (gone.size == 1) "it" else "them"
        return if (onScreen) {
            "${widgets(gone)} must be on the screen at ${moments(at)}. Add $it to an area."
        } else {
            "${widgets(gone)} can't be reached at ${moments(at)}. Add $it to an area or a panel."
        }
    }

    private fun rowWidth(row: LayoutRow): Int =
        row.columns.sumOf { column -> column.maxOf { it.minWidthDp } } + COLUMN_GAP_DP * (row.columns.size - 1)

    private fun rowHeight(row: LayoutRow): Int =
        row.columns.maxOf { column -> column.sumOf { it.minHeightDp } + COLUMN_GAP_DP * (column.size - 1) }

    /**
     * What each spot of [area] needs for the rows [counted]; a spot with none of them needs nothing. A space the arm
     * setup and the demo share is drawn at the arm setup's size, so that row alone counts.
     */
    private fun spotHeights(screens: LayoutScreens, area: LayoutArea, counted: (LayoutRow) -> Boolean): List<Int> =
        LayoutPlan.slots(screens, area).mapNotNull { slot ->
            (LayoutPlan.armThenDemo(slot)?.let(::listOf) ?: slot.rows.values).filter(counted).maxOfOrNull(::rowHeight)
        }

    /** What is beside the dial has no card around it. */
    private fun besideHeight(screens: LayoutScreens, area: LayoutArea): Int =
        (spotHeights(screens, area) { true }.sumOf { it + ROW_GAP_DP } - ROW_GAP_DP).coerceAtLeast(0)

    /** Room on each side of the smallest dial. */
    internal fun sideWidth(screens: LayoutScreens): Int {
        val edges = LayoutMoment.values().maxOf { m -> screens.at(m).itemsIn(LayoutArea.EDGES).maxOfOrNull { it.minWidthDp } ?: 0 }
        return (WIDTH_DP - DIAL_MIN_DP) / 2 - edges - (if (edges > 0) 2 else 1) * COLUMN_GAP_DP
    }

    private fun name(item: LayoutItem): String = when (item) {
        is LayoutItem.Widget -> code(item.widget)
        is LayoutItem.Panel -> "the ${item.label} panel"
    }

    private fun tooWide(screens: LayoutScreens): List<String> {
        val out = LinkedHashSet<String>()
        val beside = sideWidth(screens)
        for (moment in LayoutMoment.values()) {
            val set = screens.at(moment)
            for ((area, rows) in set.rows) {
                val besideDial = area == LayoutArea.LEFT || area == LayoutArea.RIGHT
                val room = if (besideDial) beside else ROW_WIDTH_DP
                if (area == LayoutArea.EDGES) continue
                for (row in rows) {
                    val width = rowWidth(row)
                    if (width <= room) continue
                    val names = row.columns.joinToString(" + ") { column -> column.joinToString(", ") { name(it) } }
                    out += if (besideDial) {
                        "`${area.id}`: $names needs $width dp, and there is $room dp beside the weight control. Put it above or below the weight control."
                    } else {
                        "`${area.id}`: $names side by side need $width dp, and a row has $room dp. " +
                            if (area == LayoutArea.TOP) "Take one out, or put it in a panel." else "Give one of them its own row."
                    }
                }
            }
        }
        return out.toList()
    }

    /** [rows]: the areas above and below the dial. [beside]: those next to it, which only count past the dial's own height. */
    private class Heights(val rows: Map<LayoutArea, Int>, val beside: Map<LayoutArea, Int>) {
        val total: Int = rows.values.sum() + maxOf(DIAL_MIN_DP, beside.values.maxOf { it })
        val most: Map.Entry<LayoutArea, Int>
            get() = (rows.entries + beside.entries.filter { it.value > DIAL_MIN_DP }).maxByOrNull { it.value }!!
    }

    private fun heights(screens: LayoutScreens, counted: (LayoutRow) -> Boolean) = Heights(
        listOf(LayoutArea.TOP, LayoutArea.UPPER, LayoutArea.LOWER, LayoutArea.BOTTOM)
            .associateWith { area -> spotHeights(screens, area, counted).sumOf { it + ROW_PADDING_DP + ROW_GAP_DP } },
        // Nothing beside the weight control folds, so all of it counts.
        listOf(LayoutArea.LEFT, LayoutArea.RIGHT, LayoutArea.EDGES).associateWith { besideHeight(screens, it) }
    )

    private fun isRequired(item: LayoutItem): Boolean = when (item) {
        is LayoutItem.Widget -> item.widget.level != LayoutLevel.Optional
        is LayoutItem.Panel -> item.opens.any { isRequired(it) }
    }

    private fun tooTall(screens: LayoutScreens): List<String> {
        val heights = heights(screens) { row -> row.items.any(::isRequired) }
        if (heights.total <= HEIGHT_DP) return emptyList()
        val (area, most) = heights.most
        val fix = if (area in heights.beside) {
            "Nothing beside the weight control folds, so move something out of `${area.id}`."
        } else {
            "Give optional widgets a row of their own (those fold when it gets tight), or put some in a panel."
        }
        return listOf(
            "The rows with required widgets need ${heights.total} dp of height with the weight control at its smallest, and the screen has $HEIGHT_DP dp. " +
                "The most is in `${area.id}`: $most dp, with room kept for every moment. $fix"
        )
    }
}
