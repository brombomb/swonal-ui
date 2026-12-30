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
 * How the app draws a layout for now: it puts the parts of today's screen in the layout's order. A layout
 * that needs anything else (a widget moved out of its row, left out, or in another version) can't be
 * drawn yet, and [Result.NotYet] says why.
 */
object ScreenArrangement {
    sealed class Result {
        /** All of [ScreenPart], top to bottom. */
        data class Parts(val order: List<ScreenPart>) : Result()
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

    fun of(layout: ScreenLayout): Result {
        if (layout.freeLift != layout.guided) return Result.NotYet("it is different in Free Lift")
        notDrawn(layout.weightControl)?.let { return Result.NotYet(it) }
        val screens = layout.guided
        for (moment in LayoutMoment.values()) {
            val set = screens.at(moment)
            if ((set.back ?: BackLayer.DEFAULT) != BackLayer.DEFAULT) return Result.NotYet("something is behind the widgets")
            if (set.rowsIn(LayoutArea.TOP) != listOf(TOP)) return Result.NotYet("its top bar is not today's")
            if (set.rowsIn(LayoutArea.EDGES) != listOf(EDGES)) return Result.NotYet("its edges are not today's cable bars")
            if (set.itemsIn(LayoutArea.LEFT).isNotEmpty() || set.itemsIn(LayoutArea.RIGHT).isNotEmpty()) {
                return Result.NotYet("something is beside the dial")
            }
        }
        val above = parts(screens, listOf(LayoutArea.UPPER)) ?: return UNKNOWN_ROW
        val below = parts(screens, listOf(LayoutArea.LOWER, LayoutArea.BOTTOM)) ?: return UNKNOWN_ROW
        // The weight buttons are drawn right under the dial, so they start what is below it.
        if (below.firstOrNull() != ScreenPart.LOAD_STAGE) return Result.NotYet("the weight buttons and records are not right under the dial")
        val order = above + below
        if (order.size != ScreenPart.values().size || order.toSet().size != order.size) return Result.NotYet("a part of today's screen is left out")
        return Result.Parts(order)
    }

    /** What of [control] this app can't draw yet, or null when it is today's dial as it is. */
    private fun notDrawn(control: WeightControl): String? = when {
        control.style != WeightStyle.CLASSIC -> "the weight control style `${control.style.id}` isn't drawn yet"
        control.place != WeightPlace.MIDDLE -> "a weight control placed `${control.place.id}` isn't drawn yet"
        control.surface != WeightSurface.SOLID -> "a `${control.surface.id}` weight control isn't drawn yet"
        control.inside != WeightInside.NONE -> "`${control.inside.id}` inside the weight control isn't drawn yet"
        else -> null
    }

    private val UNKNOWN_ROW = Result.NotYet("it has a row today's screen doesn't have")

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
