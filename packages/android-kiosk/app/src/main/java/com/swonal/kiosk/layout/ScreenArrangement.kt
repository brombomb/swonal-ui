package com.swonal.kiosk.layout

/**
 * The movable parts of `activity_kiosk.xml`'s main column, by view id. The top bar and the notice of a
 * queued workout always come first and aren't listed.
 */
enum class ScreenPart(val viewId: String) {
    PROGRAM("programStrip"),

    /** The exercise card, the setup card under it, and the warnings that float over both. */
    EXERCISE_AND_SETUP("exerciseSetupStage"),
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
 * ([Result.Parts]). One with rows of its own, or without an optional module, is built from the modules
 * ([Result.Built]). A layout that needs more than that (panels, something beside or behind the dial, another
 * version, other changes between moments) can't be drawn yet, and [Result.NotYet] says why.
 */
object ScreenArrangement {
    sealed class Result {
        /** All of [ScreenPart], top to bottom. */
        data class Parts(val order: List<ScreenPart>) : Result()
        data class Built(val plan: ScreenPlan) : Result()
        data class NotYet(val reason: String) : Result()
    }

    private fun row(vararg columns: List<LayoutModule>) = LayoutRow(columns.map { c -> c.map { LayoutItem.Module(it) } })
    private fun row(vararg modules: LayoutModule) = LayoutRow(modules.map { listOf(LayoutItem.Module(it)) })

    private val TOP = row(LayoutModule.LIFTER, LayoutModule.MENU, LayoutModule.STATUS)
    private val EDGES = row(LayoutModule.CABLE_BARS)
    private val REST = row(LayoutModule.REST)
    private val TELEMETRY = row(LayoutModule.SYMMETRY, LayoutModule.SPEED)

    /** The rows each part draws, in its own fixed order. */
    private val ROWS: Map<ScreenPart, List<LayoutRow>> = mapOf(
        ScreenPart.PROGRAM to listOf(row(LayoutModule.PROGRAM)),
        ScreenPart.EXERCISE_AND_SETUP to listOf(
            row(
                listOf(LayoutModule.EXERCISE, LayoutModule.LAST_TIME, LayoutModule.UP_NEXT, LayoutModule.NAVIGATE),
                listOf(LayoutModule.DEMO)
            ),
            row(listOf(LayoutModule.ARM_SETUP, LayoutModule.ATTACHMENT), listOf(LayoutModule.MODES))
        ),
        ScreenPart.SET_DECK to listOf(row(LayoutModule.REPS, LayoutModule.LOG_SET, LayoutModule.FINISH)),
        ScreenPart.TELEMETRY to listOf(TELEMETRY),
        ScreenPart.LOAD_STAGE to listOf(row(LayoutModule.WEIGHT_STEPS), row(LayoutModule.RECORDS)),
        ScreenPart.FOOTER to listOf(row(LayoutModule.HEART_RATE, LayoutModule.COACH)),
        ScreenPart.DOCK to listOf(row(LayoutModule.MUSIC), row(LayoutModule.AUDIO))
    )

    fun of(layout: ScreenLayout): Result {
        if (layout.freeLift != layout.guided) return Result.NotYet("it is different in Free Lift")
        if (layout.dialPlace != DialPlace.MIDDLE) return Result.NotYet("its dial is not in the middle")
        val screens = layout.guided
        for (moment in LayoutMoment.values()) {
            val set = screens.at(moment)
            if ((set.back ?: BackLayer.DEFAULT) != BackLayer.DEFAULT) return Result.NotYet("something is behind the modules")
            if (set.rowsIn(LayoutArea.TOP) != listOf(TOP)) return Result.NotYet("its top bar is not today's")
            if (set.rowsIn(LayoutArea.EDGES) != listOf(EDGES)) return Result.NotYet("its edges are not today's cable bars")
            if (set.itemsIn(LayoutArea.LEFT).isNotEmpty() || set.itemsIn(LayoutArea.RIGHT).isNotEmpty()) {
                return Result.NotYet("something is beside the dial")
            }
        }
        val all = LayoutMoment.values().flatMap { screens.at(it).items }
        if (all.any { it is LayoutItem.Panel }) return Result.NotYet("it has a panel")
        all.filterIsInstance<LayoutItem.Module>().firstOrNull { it.version != it.module.defaultVersion && it != MODES_IN_A_ROW }?.let {
            return Result.NotYet("`${it.module.id}` in its version `${it.version.id}` can't be drawn yet")
        }
        return inParts(screens) ?: built(screens)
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

    /** What a spot shows: [row] at every moment but while resting, and there the rest timer when [timer]. */
    private data class Spot(val row: LayoutRow?, val timer: Boolean, val timerWhileLifting: Boolean)

    private fun spot(slot: LayoutSlot): Spot? {
        val shown = LayoutMoment.values().map { slot.rows[it] }
        val standing = LayoutMoment.values().filter { it != LayoutMoment.REST }.map { slot.rows[it] }.distinct()
        val timer = slot.rows[LayoutMoment.REST] == REST && standing.size == 1
        return when {
            timer -> Spot(standing.single().takeIf { it != REST }, true, slot.rows[LayoutMoment.LIFTING] == REST)
            shown.distinct().size == 1 -> Spot(shown.first(), false, false)
            else -> null
        }
    }

    private fun built(screens: LayoutScreens): Result {
        val moments = LayoutMoment.values().map { screens.at(it) }
        val rows = moments.flatMap { set -> set.rows.filterKeys { it != LayoutArea.TOP && it != LayoutArea.EDGES }.values.flatten() }
        if (rows.any { row -> row != REST && row.items.any { (it as LayoutItem.Module).module == LayoutModule.REST } }) {
            return Result.NotYet("the rest timer shares its row with other modules")
        }
        val upperSpots = LayoutPlan.slots(screens, LayoutArea.UPPER).map { spot(it) ?: return CHANGES }
        val belowSpots = listOf(LayoutArea.LOWER, LayoutArea.BOTTOM).flatMap { LayoutPlan.slots(screens, it) }
            .map { spot(it) ?: return CHANGES }
        fun Spot.has(module: LayoutModule) = row?.items?.any { (it as LayoutItem.Module).module == module } == true
        // The warnings float over the rows above the dial, so there has to be something tall enough there, and
        // nothing a lifter needs with the weight on.
        if (upperSpots.none { it.has(LayoutModule.EXERCISE) }) return Result.NotYet("the exercise is not above the dial, where the warnings float")
        if (upperSpots.any { it.has(LayoutModule.WEIGHT_STEPS) }) {
            return Result.NotYet("the weight buttons are above the dial, where a warning would cover them")
        }
        val placed = (upperSpots + belowSpots).flatMap { it.row?.items.orEmpty() }.map { (it as LayoutItem.Module).module }.toSet()
        if (LayoutModule.SYMMETRY in placed && LayoutModule.SPEED in placed && (upperSpots + belowSpots).none { it.row == TELEMETRY }) {
            return Result.NotYet("balance and speed can only be drawn side by side in a row of their own")
        }
        var restRule = RestRule.AS_TODAY
        (upperSpots + belowSpots).firstOrNull { it.timer }?.let { s ->
            val telemetry = s.row != null && s.row.items.all { (it as LayoutItem.Module).module in TELEMETRY_MODULES }
            if (!telemetry) restRule = if (s.timerWhileLifting) RestRule.ALWAYS else RestRule.WHILE_WEIGHT_OFF
        }

        val upper = planRows(upperSpots)
        var below = planRows(belowSpots)
        // The weight buttons, and then the record line, stay in the dial's box when the file has them right under it.
        val underDial = mutableListOf<LayoutModule>()
        for (module in listOf(LayoutModule.WEIGHT_STEPS, LayoutModule.RECORDS)) {
            if (below.firstOrNull()?.let { !it.timer && it.row == row(module) } != true) break
            underDial += module
            below = below.drop(1)
        }
        val plan = ScreenPlan(upper, underDial, below, LayoutModule.values().filter { it.level == LayoutLevel.Optional }
            .filter { it != LayoutModule.CABLE_BARS && it !in placed }.toSet(), restRule)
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
                else -> TODAY_BOXES[row]
            }
            val modules = row?.items.orEmpty().map { (it as LayoutItem.Module).module }
            val foldRank = if (modules.any { it.level != LayoutLevel.Optional }) null
            else modules.maxOfOrNull { FOLD_RANKS.indexOfFirst { rank -> it in rank } } ?: FOLD_RANKS.size
            out += PlanRow(row, today, spot.timer, foldRank)
            i += if (dock) 2 else 1
        }
        return out
    }

    /**
     * The most height the screen can need with everything foldable folded, the queued workout's banner showing and
     * the dial at its smallest. Higher than [ScreenLayoutChecker]'s smallest sizes on purpose: a long exercise name
     * takes two lines, and nothing may squeeze the dial.
     */
    fun neededHeightDp(plan: ScreenPlan): Int {
        fun drawn(item: LayoutItem.Module): Int = when (item.module) {
            LayoutModule.EXERCISE -> 150
            // Both with the experimental modes' row.
            LayoutModule.MODES -> if (item == MODES_IN_A_ROW) 168 else 312
            LayoutModule.NAVIGATE -> 80
            LayoutModule.REPS -> 70
            else -> item.minHeightDp
        }
        fun height(row: PlanRow): Int {
            val standing = if (row.foldRank != null) 0 else row.row!!.columns.maxOf { column ->
                column.sumOf { drawn(it as LayoutItem.Module) } + (column.size - 1) * STACK_GAP_DP
            } + ScreenLayoutChecker.ROW_PADDING_DP
            val timer = if (row.timer) LayoutModule.REST.defaultVersion.minHeightDp else 0
            val tallest = maxOf(standing, timer)
            return if (tallest == 0) 0 else tallest + ScreenLayoutChecker.ROW_GAP_DP
        }
        return TOP_BAR_DP + QUEUED_BANNER_DP + (plan.upper + plan.below).sumOf { height(it) } +
            plan.underDial.sumOf { drawn(LayoutItem.Module(it)) + ScreenLayoutChecker.ROW_GAP_DP } + ScreenLayoutChecker.DIAL_MIN_DP
    }

    private const val TOP_BAR_DP = 68
    private const val QUEUED_BANNER_DP = 80
    private const val STACK_GAP_DP = 8

    /** The one version besides the usual ones that can be built. */
    private val MODES_IN_A_ROW = LayoutItem.Module(LayoutModule.MODES, LayoutModule.MODES.version("row")!!)

    private val TELEMETRY_MODULES = setOf(LayoutModule.SYMMETRY, LayoutModule.SPEED)
    private val MUSIC = row(LayoutModule.MUSIC)
    private val AUDIO = row(LayoutModule.AUDIO)

    private val TODAY_BOXES: Map<LayoutRow?, TodayBox> = mapOf(
        ROWS.getValue(ScreenPart.PROGRAM)[0] to TodayBox.PROGRAM,
        ROWS.getValue(ScreenPart.EXERCISE_AND_SETUP)[0] to TodayBox.EXERCISE,
        ROWS.getValue(ScreenPart.EXERCISE_AND_SETUP)[1] to TodayBox.SETUP,
        ROWS.getValue(ScreenPart.SET_DECK)[0] to TodayBox.SET_DECK,
        ROWS.getValue(ScreenPart.FOOTER)[0] to TodayBox.FOOTER
    )

    /** What folds first when it gets tight; the first four are today's order ([ScreenPart]'s folding rows). */
    private val FOLD_RANKS: List<Set<LayoutModule>> = listOf(
        setOf(LayoutModule.HEART_RATE, LayoutModule.COACH),
        TELEMETRY_MODULES,
        setOf(LayoutModule.MUSIC, LayoutModule.AUDIO),
        setOf(LayoutModule.PROGRAM),
        setOf(LayoutModule.UP_NEXT),
        setOf(LayoutModule.RECORDS),
        setOf(LayoutModule.LAST_TIME),
        setOf(LayoutModule.ARM_SETUP),
        setOf(LayoutModule.DEMO)
    )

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
