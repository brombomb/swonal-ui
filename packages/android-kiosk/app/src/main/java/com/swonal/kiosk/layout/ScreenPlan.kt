package com.swonal.kiosk.layout

import com.swonal.kiosk.model.CardMode
import com.swonal.kiosk.model.WorkoutCard
import com.swonal.kiosk.model.WorkoutLayout

/** The widgets an item stands for: itself, or what a panel opens. */
val LayoutItem.reached: List<LayoutItem.Widget>
    get() = when (this) {
        is LayoutItem.Widget -> listOf(this)
        is LayoutItem.Panel -> opens
    }

/** A box of `activity_kiosk.xml` that a row identical to one of today's keeps using, unchanged. */
enum class TodayBox(val viewId: String) {
    PROGRAM("programStrip"),
    EXERCISE("exerciseHeaderCard"),
    SETUP("setupCard"),
    PROGRESS("routineProgressStrip"),
    SET_DECK("setControlDeck"),

    /** Balance and speed with the rest timer in their place. */
    TELEMETRY_SLOT("telemetrySlot"),
    FOOTER("footerRow"),

    /** The music row and the audio row, one right under the other. */
    DOCK("musicDock")
}

/** When a running rest timer shows. */
enum class RestRule {
    /** Today's: it takes balance and speed's place, and makes way for them once the weight is on again. */
    AS_TODAY,

    /** It makes way for whatever else is in its spot once the weight is on. */
    WHILE_WEIGHT_OFF,

    /** The file has it there while lifting too. */
    ALWAYS;

    /** Whether the rest timer shows. [stripShows]: balance and speed would be drawn if it didn't. */
    fun showsTimer(restRunning: Boolean, weightEnabled: Boolean, stripShows: Boolean): Boolean = restRunning && when (this) {
        AS_TODAY -> !(weightEnabled && stripShows)
        WHILE_WEIGHT_OFF -> !weightEnabled
        ALWAYS -> true
    }

    /** Whether balance and speed go out of sight (keeping their height) for the timer that shows. */
    fun stripMakesWay(timerShows: Boolean): Boolean = timerShows && this == AS_TODAY
}

/**
 * One row to draw. [row] is what it shows at every moment (but for the rest timer's), or null for a spot that only
 * the rest timer uses. [timer]: the rest timer shows in this spot. [foldRank]: null for a row that never folds,
 * else the lower ranks fold first. [demoAfter]: the demo takes the arm diagram's space in this row once the arms are
 * right.
 */
data class PlanRow(
    val row: LayoutRow?,
    val today: TodayBox? = null,
    val timer: Boolean = false,
    val foldRank: Int? = null,
    val demoAfter: Boolean = false
) {
    val widgets: List<LayoutWidget> get() = row?.items.orEmpty().filterIsInstance<LayoutItem.Widget>().map { it.widget }

    /** [widgets], and those the row's panels open. */
    val reached: List<LayoutWidget> get() = row?.items.orEmpty().flatMap { it.reached }.map { it.widget }

    /** Whether the row gets a card of its own: not for today's boxes, nor when everything in it draws its own frame. */
    val framed: Boolean get() = today == null && widgets.any { it !in SELF_FRAMED }

    private companion object {
        val SELF_FRAMED = setOf(
            LayoutWidget.HEART_RATE, LayoutWidget.COACH, LayoutWidget.PROGRAM, LayoutWidget.SYMMETRY,
            LayoutWidget.SPEED, LayoutWidget.RECORDS, LayoutWidget.WEIGHT_STEPS, LayoutWidget.PROGRESS,
            LayoutWidget.UP_NEXT
        )
    }
}

/**
 * What to build for a layout that isn't just today's rows in another order. [upper] are the rows above the dial,
 * [underDial] the widgets that stay in the dial's own box, [below] the rows under that. [omitted] widgets are
 * kept, hidden, so the app can go on setting them. [topPanel] takes the menu's place in the top bar.
 */
data class ScreenPlan(
    val upper: List<PlanRow>,
    val underDial: List<LayoutWidget>,
    val below: List<PlanRow>,
    val omitted: Set<LayoutWidget>,
    val restRule: RestRule,
    val topPanel: LayoutItem.Panel? = null
) {
    /** The rows that may fold, first to fold first: by rank, and the lower of two equals first. */
    val foldOrder: List<PlanRow> get() = (upper + below).reversed().filter { it.foldRank != null }.sortedBy { it.foldRank }

    /** The lifter's cards this layout has no place for. */
    val hiddenCards: Set<WorkoutCard> get() = omitted.mapNotNull { it.card }.toSet()

    /** The lifter's [settings] with [hiddenCards] on top. Only for showing: the saved settings stay as they are. */
    fun over(settings: WorkoutLayout): WorkoutLayout = hide(hiddenCards, settings)

    companion object {
        fun hide(cards: Set<WorkoutCard>, settings: WorkoutLayout): WorkoutLayout =
            cards.fold(settings) { layout, card -> layout.with(card, CardMode.HIDDEN) }

        /** Each column's share of a row's width: equal, unless that would leave one narrower than it can be. */
        fun columnShares(row: LayoutRow): List<Float> {
            val widths = row.columns.map { column -> column.maxOf { it.minWidthDp } }
            val even = (ScreenLayoutChecker.ROW_WIDTH_DP - (widths.size - 1) * ScreenLayoutChecker.COLUMN_GAP_DP) / widths.size
            return if (widths.all { it <= even }) widths.map { 1f } else widths.map { it.toFloat() }
        }
    }
}
