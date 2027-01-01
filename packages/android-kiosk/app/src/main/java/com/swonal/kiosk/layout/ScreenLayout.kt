package com.swonal.kiosk.layout

import com.swonal.kiosk.model.WorkoutCard

/** Something a layout puts in an area: a widget, or a panel's button. */
sealed class LayoutItem {
    abstract val minWidthDp: Int
    abstract val minHeightDp: Int

    /** [whenAll]: the file's `when`, the conditions that must all hold for the widget to be seen; empty: always. */
    data class Widget(
        val widget: LayoutWidget,
        val version: WidgetVersion = widget.defaultVersion,
        val whenAll: Set<WhenCondition> = emptySet()
    ) : LayoutItem() {
        override val minWidthDp: Int get() = version.minWidthDp
        override val minHeightDp: Int get() = version.minHeightDp
    }

    /** A button named [label] that opens [opens]; those are one tap away, not on the screen. */
    data class Panel(val label: String, val opens: List<Widget>) : LayoutItem() {
        override val minWidthDp: Int get() = BUTTON_WIDTH_DP
        override val minHeightDp: Int get() = BUTTON_HEIGHT_DP

        /** Whether anything in it is left when the lifter hides [cards]. Required widgets have no card. */
        fun shownWithout(cards: Set<WorkoutCard>): Boolean = opens.any { it.widget.card !in cards }
    }

    companion object {
        const val BUTTON_WIDTH_DP = 96
        const val BUTTON_HEIGHT_DP = 48
    }
}

/** Up to [ScreenLayoutCodec.MAX_COLUMNS] columns side by side (more in the top bar), each one or more items under each other. */
data class LayoutRow(val columns: List<List<LayoutItem>>) {
    val items: List<LayoutItem> get() = columns.flatten()
}

/** What is behind everything: the theme's own background or the exercise demo, dimmed by [dim] percent. */
data class BackLayer(val show: Show, val dim: Int = 0) {
    enum class Show(val id: String) {
        BACKGROUND("background"),
        DEMO("demo");

        companion object {
            fun fromId(id: String): Show? = values().firstOrNull { it.id == id }
        }
    }

    companion object {
        val DEFAULT = BackLayer(Show.BACKGROUND)
    }
}

/** The areas one part of a layout file sets. An area it doesn't name isn't in [rows]; one it empties has no rows. */
data class AreaSet(val rows: Map<LayoutArea, List<LayoutRow>> = emptyMap(), val back: BackLayer? = null) {
    /** These areas with [other]'s in place of the ones it names. */
    fun with(other: AreaSet?): AreaSet =
        if (other == null) this else AreaSet(rows + other.rows, other.back ?: back)

    fun rowsIn(area: LayoutArea): List<LayoutRow> = rows[area].orEmpty()

    fun itemsIn(area: LayoutArea): List<LayoutItem> = rowsIn(area).flatMap { it.items }

    val items: List<LayoutItem> get() = rows.values.flatMap { list -> list.flatMap { it.items } }

    /** Widgets on the screen itself, the demo behind it included. */
    val onScreen: List<LayoutWidget>
        get() = items.filterIsInstance<LayoutItem.Widget>().map { it.widget } +
            (if (back?.show == BackLayer.Show.DEMO) listOf(LayoutWidget.DEMO) else emptyList())

    val inPanels: List<LayoutWidget>
        get() = items.filterIsInstance<LayoutItem.Panel>().flatMap { panel -> panel.opens.map { it.widget } }
}

/** A layout's areas, and what is different at a moment. */
data class LayoutScreens(val areas: AreaSet, val moments: Map<LayoutMoment, AreaSet> = emptyMap()) {
    /** What is on the screen at [moment]: the moment's areas in place of the ones it names. */
    fun at(moment: LayoutMoment): AreaSet = areas.with(changes(moment))

    /** What the file changes at [moment]; without a `setup` moment, setup is `ready`. */
    private fun changes(moment: LayoutMoment): AreaSet? =
        moments[moment] ?: moments[LayoutMoment.READY].takeIf { moment == LayoutMoment.SETUP }

    /** The moments that can differ: all, but `setup` only when the file has it. */
    val ownMoments: List<LayoutMoment>
        get() = LayoutMoment.values().filter { it != LayoutMoment.SETUP || it in moments }

    /** These screens with [other]'s changes put in first, so a moment still wins over an area. */
    fun with(other: LayoutScreens?): LayoutScreens =
        if (other == null) this else LayoutScreens(
            areas.with(other.areas),
            LayoutMoment.values().mapNotNull { m ->
                val own = moments[m]
                val theirs = other.moments[m]
                // A `setup` that only [other] has goes on top of the `ready` of both, which was setup until then.
                val base = own ?: moments[LayoutMoment.READY]?.takeIf { m == LayoutMoment.SETUP }?.with(other.moments[LayoutMoment.READY])
                    ?: other.moments[LayoutMoment.READY]?.takeIf { m == LayoutMoment.SETUP }
                if (own == null && theirs == null) null else m to (base ?: AreaSet()).with(theirs)
            }.toMap()
        )
}

/** The weight control: one for the whole workout screen, at every moment. */
data class WeightControl(
    val style: WeightStyle,
    val place: WeightPlace,
    val surface: WeightSurface = WeightSurface.SOLID,
    val inside: WeightInside = WeightInside.NONE
)

/**
 * A workout-screen layout: which widgets are on the screen, where, and at which moment. It is data only:
 * it can't hold code, talk to the motor, or change how a set is run or saved. Read one with
 * [ScreenLayoutCodec]. A lifter's own show/hide settings ([com.swonal.kiosk.model.WorkoutLayout]) go on top.
 */
data class ScreenLayout(
    val id: String,
    val name: String,
    val version: Int,
    val author: String,
    val weightControl: WeightControl,
    /** The screens in a routine or program, and in Free Lift too unless [freeLiftChanges] says otherwise. */
    val guided: LayoutScreens,
    val freeLiftChanges: LayoutScreens? = null
) {
    val freeLift: LayoutScreens = guided.with(freeLiftChanges)

    /** The different `when`s each widget has across all places and moments; none, as in a panel, counts as an empty one. */
    private fun ruleSets(): Map<LayoutWidget, List<Set<WhenCondition>>> =
        listOf(guided, freeLift)
            .flatMap { screens -> LayoutMoment.values().flatMap { screens.at(it).items } }
            .flatMap { it.reached }
            .groupBy({ it.widget }, { it.whenAll })
            .mapValues { it.value.distinct() }

    /** The `when` to draw for each widget that has one. A widget has one view, so only one that is the same everywhere. */
    val rules: Map<LayoutWidget, Set<WhenCondition>>
        get() = ruleSets().mapNotNull { (widget, sets) -> sets.singleOrNull()?.takeIf { it.isNotEmpty() }?.let { widget to it } }.toMap()

    /** Widgets whose `when` differs between places or moments: not drawn, so they are always shown. */
    val mixedRules: List<LayoutWidget> get() = ruleSets().filterValues { it.size > 1 }.keys.toList()

    /** This layout with no `when` anywhere: what is checked and placed, so a rule can't move or resize anything. */
    fun withoutRules(): ScreenLayout =
        copy(guided = guided.withoutRules(), freeLiftChanges = freeLiftChanges?.withoutRules())

    private fun LayoutScreens.withoutRules(): LayoutScreens =
        LayoutScreens(areas.withoutRules(), moments.mapValues { it.value.withoutRules() })

    private fun AreaSet.withoutRules(): AreaSet = copy(rows = rows.mapValues { (_, list) ->
        list.map { row ->
            LayoutRow(row.columns.map { column ->
                column.map { if (it is LayoutItem.Widget) it.copy(whenAll = emptySet()) else it }
            })
        }
    })
}
