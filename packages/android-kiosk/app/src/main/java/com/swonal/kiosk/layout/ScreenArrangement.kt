package com.swonal.kiosk.layout

/**
 * The movable parts of `activity_kiosk.xml`'s main column, by view id. The top bar and the notice of a
 * queued workout always come first and aren't listed.
 */
enum class ScreenPart(val viewId: String) {
    PROGRAM("programStrip"),

    /** The exercise card, the setup card under it, and the warnings that float over both. */
    EXERCISE_AND_SETUP("exerciseSetupStage"),

    /** The routine progress card. */
    PROGRESS("routineProgressStrip"),
    SET_DECK("setControlDeck"),

    /** Balance and speed, or the rest timer in their place. */
    TELEMETRY("telemetrySlot"),

    /** The dial with the cable bars, the weight buttons and the record line. */
    LOAD_STAGE("centerLoadStage"),
    FOOTER("footerRow"),

    /** Music, and the volume row under it. */
    DOCK("musicDock")
}

/**
 * How the app draws a layout. One that only has today's rows in another order moves whole parts of today's screen
 * ([Result.Parts]). One with rows of its own, a panel, or without an optional widget, is built from the widgets
 * ([Result.Built]). A layout that needs more than that (something beside or behind the dial, another
 * version, other changes between moments) can't be drawn yet, and [Result.NotYet] says why.
 */
object ScreenArrangement {
    sealed class Result {
        /** All of [ScreenPart], top to bottom. [rules]: the widgets with a `when` ([ScreenLayout.rules]). */
        data class Parts(val order: List<ScreenPart>, val rules: Map<LayoutWidget, Set<WhenCondition>> = emptyMap()) : Result()
        data class Built(val plan: ScreenPlan, val rules: Map<LayoutWidget, Set<WhenCondition>> = emptyMap()) : Result()
        data class NotYet(val reason: String) : Result()
    }

    private fun row(vararg columns: List<LayoutWidget>) = LayoutRow(columns.map { c -> c.map { LayoutItem.Widget(it) } })
    private fun row(vararg widgets: LayoutWidget) = LayoutRow(widgets.map { listOf(LayoutItem.Widget(it)) })

    private val TOP = row(LayoutWidget.LIFTER, LayoutWidget.MENU, LayoutWidget.STATUS)
    private val EDGES = row(LayoutWidget.CABLE_BARS)
    private val REST = row(LayoutWidget.REST)
    private val TELEMETRY = row(LayoutWidget.SYMMETRY, LayoutWidget.SPEED)

    /** The rows each part draws, in its own fixed order. */
    private val ROWS: Map<ScreenPart, List<LayoutRow>> = mapOf(
        ScreenPart.PROGRAM to listOf(row(LayoutWidget.PROGRAM)),
        ScreenPart.EXERCISE_AND_SETUP to listOf(
            row(
                listOf(LayoutWidget.EXERCISE, LayoutWidget.LAST_TIME, LayoutWidget.UP_NEXT, LayoutWidget.NAVIGATE),
                listOf(LayoutWidget.DEMO)
            ),
            row(listOf(LayoutWidget.ARM_SETUP, LayoutWidget.ATTACHMENT), listOf(LayoutWidget.MODES))
        ),
        ScreenPart.PROGRESS to listOf(row(LayoutWidget.PROGRESS)),
        ScreenPart.SET_DECK to listOf(row(LayoutWidget.REPS, LayoutWidget.LOG_SET, LayoutWidget.FINISH)),
        ScreenPart.TELEMETRY to listOf(TELEMETRY),
        ScreenPart.LOAD_STAGE to listOf(row(LayoutWidget.WEIGHT_STEPS), row(LayoutWidget.RECORDS)),
        ScreenPart.FOOTER to listOf(row(LayoutWidget.HEART_RATE, LayoutWidget.COACH)),
        ScreenPart.DOCK to listOf(row(LayoutWidget.MUSIC), row(LayoutWidget.AUDIO))
    )

    /** A `when` takes no part in what is drawn where: the screen is the one without it, and the rules come along. */
    fun of(layout: ScreenLayout): Result = when (val drawn = place(layout.withoutRules())) {
        is Result.Parts -> drawn.copy(rules = layout.rules)
        is Result.Built -> drawn.copy(rules = layout.rules)
        is Result.NotYet -> drawn
    }

    private fun place(layout: ScreenLayout): Result {
        if (layout.freeLift != layout.guided) return Result.NotYet("it is different in Free Lift")
        notDrawn(layout.weightControl)?.let { return Result.NotYet(it) }
        val screens = layout.guided
        for (moment in LayoutMoment.values()) {
            val set = screens.at(moment)
            if ((set.back ?: BackLayer.DEFAULT) != BackLayer.DEFAULT) return Result.NotYet("something is behind the widgets")
            val top = set.rowsIn(LayoutArea.TOP)
            if (top != listOf(TOP) && menuPanel(top) == null) {
                return Result.NotYet("its top bar is not today's, or today's with the menu in a panel")
            }
            if (set.rowsIn(LayoutArea.EDGES) != listOf(EDGES)) return Result.NotYet("its edges are not today's cable bars")
            if (set.itemsIn(LayoutArea.LEFT).isNotEmpty() || set.itemsIn(LayoutArea.RIGHT).isNotEmpty()) {
                return Result.NotYet("something is beside the dial")
            }
        }
        val tops = LayoutMoment.values().map { screens.at(it).rowsIn(LayoutArea.TOP) }.distinct()
        val topRows = tops.singleOrNull() ?: return Result.NotYet("its top bar changes between moments")
        val topPanel = menuPanel(topRows)
        val all = LayoutMoment.values().flatMap { screens.at(it).items }
        all.flatMap { it.reached }.firstOrNull { it.version != it.widget.defaultVersion && it != MODES_IN_A_ROW }?.let {
            return Result.NotYet("`${it.widget.id}` in its version `${it.version.id}` can't be drawn yet")
        }
        // Today's parts have today's top bar.
        return inParts(screens).takeIf { topPanel == null } ?: built(screens, topPanel)
    }

    /** The panel of a top bar that is today's with the menu (and maybe finish or navigate) in it, else null. */
    private fun menuPanel(top: List<LayoutRow>): LayoutItem.Panel? {
        val columns = top.singleOrNull()?.columns ?: return null
        val panel = columns.getOrNull(1)?.singleOrNull() as? LayoutItem.Panel ?: return null
        if (columns != listOf(TOP.columns.first(), listOf(panel), TOP.columns.last())) return null
        val widgets = panel.opens.map { it.widget }
        return panel.takeIf { LayoutWidget.MENU in widgets && widgets.all { it in IN_MENU_PANEL } }
    }

    /** Today's parts in the layout's order, or null when some row isn't today's or a part is left out. */
    private fun inParts(screens: LayoutScreens): Result.Parts? {
        val above = parts(screens, listOf(LayoutArea.UPPER)) ?: return null
        val below = parts(screens, listOf(LayoutArea.LOWER, LayoutArea.BOTTOM)) ?: return null
        // The weight buttons are drawn right under the dial, so they start what is below it.
        if (below.firstOrNull() != ScreenPart.LOAD_STAGE) return null
        val order = above + below
        if (order.size != ScreenPart.values().size || order.toSet().size != order.size) return null
        return Result.Parts(order)
    }

    /**
     * What a spot shows: [row] at every moment but while resting, and there the rest timer when [timer]. [demoAfter]:
     * [row] is the `setup` one, with the arm diagram where the other moments have the demo.
     */
    private data class Spot(val row: LayoutRow?, val timer: Boolean, val timerWhileLifting: Boolean, val demoAfter: Boolean = false)

    private fun spot(slot: LayoutSlot): Spot? {
        // The one difference at `setup` that can be drawn: the arm diagram in the demo's place.
        LayoutPlan.armThenDemo(slot)?.let { return Spot(it, false, false, demoAfter = true) }
        val shown = LayoutMoment.values().map { slot.rows[it] }
        val standing = LayoutMoment.values().filter { it != LayoutMoment.REST }.map { slot.rows[it] }.distinct()
        val timer = slot.rows[LayoutMoment.REST] == REST && standing.size == 1
        return when {
            timer -> Spot(standing.single().takeIf { it != REST }, true, slot.rows[LayoutMoment.LIFTING] == REST)
            shown.distinct().size == 1 -> Spot(shown.first(), false, false)
            else -> null
        }
    }

    private fun built(screens: LayoutScreens, topPanel: LayoutItem.Panel?): Result {
        val moments = LayoutMoment.values().map { screens.at(it) }
        val rows = moments.flatMap { set -> set.rows.filterKeys { it != LayoutArea.TOP && it != LayoutArea.EDGES }.values.flatten() }
        if (rows.any { row -> row != REST && row.items.any { it.reached.any { w -> w.widget == LayoutWidget.REST } } }) {
            return Result.NotYet("the rest timer shares its row with other widgets")
        }
        val upperSpots = LayoutPlan.slots(screens, LayoutArea.UPPER).map { spot(it) ?: return CHANGES }
        val belowSpots = listOf(LayoutArea.LOWER, LayoutArea.BOTTOM).flatMap { LayoutPlan.slots(screens, it) }
            .map { spot(it) ?: return CHANGES }
        // On the screen or in a panel there: a warning over a panel's button would hide what is in it as well.
        fun Spot.has(widget: LayoutWidget) = row?.items?.any { item -> item.reached.any { it.widget == widget } } == true
        // The warnings float over the rows above the dial, so there has to be something tall enough there, and
        // nothing a lifter needs with the weight on.
        if (upperSpots.none { it.has(LayoutWidget.EXERCISE) }) return Result.NotYet("the exercise is not above the dial, where the warnings float")
        if (upperSpots.any { it.has(LayoutWidget.WEIGHT_STEPS) }) {
            return Result.NotYet("the weight buttons are above the dial, where a warning would cover them")
        }
        val items = (upperSpots + belowSpots).flatMap { it.row?.items.orEmpty() } + listOfNotNull(topPanel)
        val placed = items.flatMap { it.reached }.map { it.widget }.toSet() +
            listOfNotNull(LayoutWidget.DEMO.takeIf { (upperSpots + belowSpots).any { it.demoAfter } })
        if (LayoutWidget.SYMMETRY in placed && LayoutWidget.SPEED in placed && (upperSpots + belowSpots).none { it.row == TELEMETRY } &&
            items.none { it is LayoutItem.Panel && it.reached.map { w -> w.widget }.containsAll(TELEMETRY_WIDGETS) }
        ) {
            return Result.NotYet("balance and speed can only be drawn side by side in a row of their own")
        }
        var restRule = RestRule.AS_TODAY
        (upperSpots + belowSpots).firstOrNull { it.timer }?.let { s ->
            val telemetry = s.row != null && s.row.items.all { it is LayoutItem.Widget && it.widget in TELEMETRY_WIDGETS }
            if (!telemetry) restRule = if (s.timerWhileLifting) RestRule.ALWAYS else RestRule.WHILE_WEIGHT_OFF
        }

        val upper = planRows(upperSpots)
        var below = planRows(belowSpots)
        // The weight buttons, and then the record line, stay in the dial's box when the file has them right under it.
        val underDial = mutableListOf<LayoutWidget>()
        for (widget in listOf(LayoutWidget.WEIGHT_STEPS, LayoutWidget.RECORDS)) {
            if (below.firstOrNull()?.let { !it.timer && it.row == row(widget) } != true) break
            underDial += widget
            below = below.drop(1)
        }
        val plan = ScreenPlan(upper, underDial, below, LayoutWidget.values().filter { it.level == LayoutLevel.Optional }
            .filter { it != LayoutWidget.CABLE_BARS && it !in placed }.toSet(), restRule, topPanel)
        if (underWarnings(plan.upper)) {
            return Result.NotYet("the rest timer, reps, log set or finish would be under the warnings")
        }
        if (neededHeightDp(plan) > ScreenLayoutChecker.HEIGHT_DP) {
            return Result.NotYet("its rows that can't fold leave too little room for the dial")
        }
        return Result.Built(plan)
    }

    private fun planRows(spots: List<Spot>): List<PlanRow> {
        val out = mutableListOf<PlanRow>()
        var i = 0
        while (i < spots.size) {
            val spot = spots[i]
            val next = spots.getOrNull(i + 1)
            val dock = !spot.timer && next?.timer == false && spot.row == MUSIC && next.row == AUDIO
            val row = if (dock) LayoutRow(listOf(MUSIC.items + AUDIO.items)) else spot.row
            val today = when {
                dock -> TodayBox.DOCK
                spot.timer -> TodayBox.TELEMETRY_SLOT.takeIf { row == TELEMETRY }
                // Today's setup card has no room for the demo.
                spot.demoAfter -> null
                else -> TODAY_BOXES[row]
            }
            // With what its panels open: a panel's button folds no earlier than what is in it would.
            val widgets = row?.items.orEmpty().flatMap { it.reached }.map { it.widget }
            val foldRank = if (widgets.any { it.level != LayoutLevel.Optional }) null
            else widgets.maxOfOrNull { FOLD_RANKS.indexOfFirst { rank -> it in rank } } ?: FOLD_RANKS.size
            out += PlanRow(row, today, spot.timer, foldRank, spot.demoAfter)
            i += if (dock) 2 else 1
        }
        return out
    }

    /**
     * The height of the warnings with all four showing at their longest texts (safety cutout with its longest reason,
     * motor software not responding, the longest boot notice, start point moved), each with its 10 dp above: 339 dp,
     * measured on a 1080x1920 display at 213 dpi with a throwaway build that forced them to show. A built screen's
     * stage is never lower, so warnings can't push the dial; nothing needed with the weight on goes in that band.
     */
    const val WARNINGS_DP = 340

    /**
     * The tallest a widget is drawn, its margins included. In a row that never folds it always takes this much.
     * [fullWidth]: it is in a row of one column. ScreenPlanTest ties these to the dimens, XML and code they come from;
     * those that depend on text were measured on the display above.
     */
    fun tallestDp(item: LayoutItem.Widget, fullWidth: Boolean): Int = when (item.widget) {
        // The routine pill's line, then a name and a target of two lines each.
        LayoutWidget.EXERCISE -> 150
        LayoutWidget.REPS -> 70
        LayoutWidget.LOG_SET -> 52
        LayoutWidget.REST -> 56
        LayoutWidget.WEIGHT_STEPS -> 54
        // The head, the buttons and the experimental modes' row.
        LayoutWidget.MODES -> if (item == MODES_IN_A_ROW) 60 + 54 + EXPERIMENTAL_ROW_DP else 60 + 198 + EXPERIMENTAL_ROW_DP
        LayoutWidget.ATTACHMENT -> 48
        // Today's button goes beside the arrows in a full row, else under them.
        LayoutWidget.NAVIGATE -> if (fullWidth) 40 else 80
        LayoutWidget.FINISH -> 52
        LayoutWidget.DEMO -> 200
        LayoutWidget.ARM_SETUP -> 142
        LayoutWidget.LAST_TIME -> 24
        LayoutWidget.RECORDS -> 34
        // The strip, with the spotter alert button in its heading.
        LayoutWidget.SYMMETRY, LayoutWidget.SPEED -> 90
        LayoutWidget.UP_NEXT -> 50
        // RoutineProgressStripView's own height: its header, bar and chips, or the compact line.
        LayoutWidget.PROGRESS -> if (item.version.id == "compact") 36 else 150
        // ProgramWeekView: its heading, week tabs, days and the day's summary.
        LayoutWidget.PROGRAM -> 40 + 4 + 48 + 8 + 104 + 8 + 72
        LayoutWidget.HEART_RATE -> 54
        // The error row with its 8 dp under it, and the player.
        LayoutWidget.MUSIC -> 40 + 48
        LayoutWidget.AUDIO -> 7 + 48 + 7
        LayoutWidget.COACH -> 50
        LayoutWidget.CABLE_BARS, LayoutWidget.LIFTER, LayoutWidget.STATUS, LayoutWidget.MENU -> item.minHeightDp
    }

    /**
     * The height a widget always keeps, so that nothing that can come or go with the weight on moves the dial (a mode's
     * percentage row, Finish after an automatic log, the Today button). What only changes with the weight off takes no
     * room until it shows, as on today's screen: a longer exercise name, the next exercise's details, the experimental
     * modes' row, the routine progress card (it comes with a routine). [neededHeightDp] counts those too, so there is always room for them.
     */
    fun keptDp(item: LayoutItem.Widget, fullWidth: Boolean): Int = when (item.widget) {
        LayoutWidget.EXERCISE, LayoutWidget.UP_NEXT, LayoutWidget.PROGRESS -> 0
        LayoutWidget.MODES -> tallestDp(item, fullWidth) - EXPERIMENTAL_ROW_DP
        else -> tallestDp(item, fullWidth)
    }

    /** As low as a widget is drawn in a row that never folds: a name of one line without a target, Up Next hidden by the lifter. */
    fun lowestDp(item: LayoutItem.Widget, fullWidth: Boolean): Int = when (item.widget) {
        LayoutWidget.EXERCISE -> 70
        else -> keptDp(item, fullWidth)
    }

    private const val EXPERIMENTAL_ROW_DP = 54

    /** Today's boxes that never fold, as low as they are drawn. */
    private val TODAY_LOWEST = mapOf(TodayBox.EXERCISE to 220, TodayBox.SETUP to 244, TodayBox.SET_DECK to 84)

    /**
     * The height a row that never folds takes with its gap above, without the rest timer, by its widgets' [height]. [padded]:
     * with a card's padding. Only a framed row draws it; [neededHeightDp] counts it for every row, to be on the safe side.
     */
    private fun standingDp(row: PlanRow, padded: Boolean = true, height: (LayoutItem.Widget, Boolean) -> Int = ::tallestDp): Int {
        if (row.foldRank != null) return 0
        val columns = row.row!!.columns
        return columns.maxOf { column ->
            val drawn = column.map { item ->
                when (item) {
                    is LayoutItem.Widget -> height(item, columns.size == 1)
                    // A panel's button, whatever it opens.
                    is LayoutItem.Panel -> item.minHeightDp
                }
            }.filter { it > 0 }
            drawn.sum() + (drawn.size - 1).coerceAtLeast(0) * STACK_GAP_DP
        } + (if (padded) ScreenLayoutChecker.ROW_PADDING_DP else 0) + ScreenLayoutChecker.ROW_GAP_DP
    }

    /** Whether something needed with the weight on starts within [WARNINGS_DP] of the top of the rows above the dial. */
    private fun underWarnings(upper: List<PlanRow>): Boolean {
        var top = 0
        for (row in upper) {
            if (top < WARNINGS_DP && (row.timer || row.reached.any { it in NOT_UNDER_WARNINGS })) return true
            top += row.today?.let { TODAY_LOWEST[it] }?.let { it + ScreenLayoutChecker.ROW_GAP_DP } ?: standingDp(row, row.framed, ::lowestDp)
        }
        return false
    }

    /**
     * The most height the screen can need with everything foldable folded, the queued workout's banner showing and
     * the dial at its smallest.
     */
    fun neededHeightDp(plan: ScreenPlan): Int {
        fun height(row: PlanRow): Int {
            val timer = if (row.timer) tallestDp(LayoutItem.Widget(LayoutWidget.REST), true) + ScreenLayoutChecker.ROW_GAP_DP else 0
            return maxOf(standingDp(row), timer)
        }
        val above = maxOf(WARNINGS_DP, plan.upper.sumOf { height(it) })
        return TOP_BAR_DP + QUEUED_BANNER_DP + above + plan.below.sumOf { height(it) } +
            plan.underDial.sumOf { tallestDp(LayoutItem.Widget(it), true) + ScreenLayoutChecker.ROW_GAP_DP } +
            ScreenLayoutChecker.DIAL_MIN_DP
    }

    private const val TOP_BAR_DP = 68
    private const val QUEUED_BANNER_DP = 80
    const val STACK_GAP_DP = 8
    const val COLUMN_GAP_DP = ScreenLayoutChecker.COLUMN_GAP_DP

    private val NOT_UNDER_WARNINGS = setOf(LayoutWidget.REPS, LayoutWidget.LOG_SET, LayoutWidget.FINISH)

    /** The one version besides the usual ones that can be built. */
    private val MODES_IN_A_ROW = LayoutItem.Widget(LayoutWidget.MODES, LayoutWidget.MODES.version("row")!!)

    private val TELEMETRY_WIDGETS = setOf(LayoutWidget.SYMMETRY, LayoutWidget.SPEED)
    private val IN_MENU_PANEL = setOf(LayoutWidget.MENU, LayoutWidget.FINISH, LayoutWidget.NAVIGATE)
    private val MUSIC = row(LayoutWidget.MUSIC)
    private val AUDIO = row(LayoutWidget.AUDIO)

    private val TODAY_BOXES: Map<LayoutRow?, TodayBox> = mapOf(
        ROWS.getValue(ScreenPart.PROGRAM)[0] to TodayBox.PROGRAM,
        ROWS.getValue(ScreenPart.EXERCISE_AND_SETUP)[0] to TodayBox.EXERCISE,
        ROWS.getValue(ScreenPart.EXERCISE_AND_SETUP)[1] to TodayBox.SETUP,
        ROWS.getValue(ScreenPart.PROGRESS)[0] to TodayBox.PROGRESS,
        ROWS.getValue(ScreenPart.SET_DECK)[0] to TodayBox.SET_DECK,
        ROWS.getValue(ScreenPart.FOOTER)[0] to TodayBox.FOOTER
    )

    /**
     * What folds first when it gets tight; the first four are today's order ([ScreenPart]'s folding rows). Today's
     * screen gives up the routine progress card before all of them. A built screen keeps it until late: a layout that
     * puts it at the top means it to be seen.
     */
    private val FOLD_RANKS: List<Set<LayoutWidget>> = listOf(
        setOf(LayoutWidget.HEART_RATE, LayoutWidget.COACH),
        TELEMETRY_WIDGETS,
        setOf(LayoutWidget.MUSIC, LayoutWidget.AUDIO),
        setOf(LayoutWidget.PROGRAM),
        setOf(LayoutWidget.UP_NEXT),
        setOf(LayoutWidget.RECORDS),
        setOf(LayoutWidget.LAST_TIME),
        setOf(LayoutWidget.PROGRESS),
        setOf(LayoutWidget.ARM_SETUP),
        setOf(LayoutWidget.DEMO)
    )

    /** What of [control] this app can't draw yet, or null when it is today's dial as it is. */
    private fun notDrawn(control: WeightControl): String? = when {
        control.style != WeightStyle.CLASSIC -> "the weight control style `${control.style.id}` isn't drawn yet"
        control.place != WeightPlace.MIDDLE -> "a weight control placed `${control.place.id}` isn't drawn yet"
        control.surface != WeightSurface.SOLID -> "a `${control.surface.id}` weight control isn't drawn yet"
        control.inside != WeightInside.NONE -> "`${control.inside.id}` inside the weight control isn't drawn yet"
        else -> null
    }

    private val CHANGES = Result.NotYet("its rows change between moments in another way than the rest timer taking a row's place")

    /** The parts whose rows fill [areas] exactly, top to bottom, or null when some row isn't one of theirs. */
    private fun parts(screens: LayoutScreens, areas: List<LayoutArea>): List<ScreenPart>? {
        val rows = areas.flatMap { LayoutPlan.slots(screens, it) }.map { standing(it) ?: return null }
        val out = mutableListOf<ScreenPart>()
        var next = 0
        while (next < rows.size) {
            val (part, own) = ROWS.entries.firstOrNull { it.value.first() == rows[next] } ?: return null
            if (rows.drop(next).take(own.size) != own) return null
            out += part
            next += own.size
        }
        return out
    }

    /** The row a spot shows at every moment; for the telemetry spot, the one the rest timer replaces while resting. */
    private fun standing(slot: LayoutSlot): LayoutRow? {
        val shown = LayoutMoment.values().map { slot.rows[it] }
        if (shown.distinct().size == 1) return shown.first()
        val swapped = slot.rows[LayoutMoment.REST] == REST && (shown - REST).all { it == TELEMETRY }
        return if (swapped) TELEMETRY else null
    }
}
