package com.swonal.kiosk.ui

import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.ScrollView
import android.widget.TextView
import com.swonal.kiosk.R
import com.swonal.kiosk.databinding.ActivityKioskBinding
import com.swonal.kiosk.layout.LayoutWidget
import com.swonal.kiosk.layout.LayoutRow
import com.swonal.kiosk.layout.LayoutItem
import com.swonal.kiosk.layout.PlanRow
import com.swonal.kiosk.layout.ScreenArrangement
import com.swonal.kiosk.layout.ScreenPlan
import com.swonal.kiosk.layout.TodayBox
import com.swonal.kiosk.ui.views.LayoutBox
import com.swonal.kiosk.ui.views.LayoutRowBox

/**
 * Builds the rows of a [ScreenPlan] out of the views the activity already has: they move, so everything bound to them
 * keeps working, and nothing is made twice. The dial and the warnings stay where they are. Only while the screen is
 * being built, and only once.
 */
internal class WorkoutScreenBuilder(private val binding: ActivityKioskBinding, private val plan: ScreenPlan) {
    private val context = binding.root.context
    private val density = context.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt()
    private fun dimen(id: Int) = context.resources.getDimensionPixelSize(id)

    private val match = ViewGroup.LayoutParams.MATCH_PARENT
    private val wrap = ViewGroup.LayoutParams.WRAP_CONTENT

    // Looked up before anything moves.
    private val exerciseHead = parentOf(binding.tvRoutinePill)
    private val repsLabel = parentOf(binding.tvRepsLabel)
    private val repsTarget = parentOf(binding.tvTargetReps)
    private val navigateRow = parentOf(binding.btnPrevExercise)
    private val demoSlot = parentOf(binding.formDemoCard)
    private val attachmentRow = parentOf(binding.btnAccBar)
    private val modeGrid = parentOf(binding.tvModeHeader)
    private val stepStrip = parentOf(binding.btnStepMinusLarge)
    private val recordStrip = parentOf(binding.prBadgePill)

    private val cards = mutableListOf<View>()
    private var exerciseAnchor: View? = null
    private var armDemo: ArmDemoCell? = null
    private val panels = mutableListOf<WidgetPanel>()

    private fun parentOf(view: View) = view.parent as View

    fun build(): BuiltScreen {
        val stage = binding.exerciseSetupStage
        val upper = stage.getChildAt(0) as LinearLayout
        val column = binding.mainColumn
        // Out of the way first, so a box used again is free to move and one left unused stays in the tree, hidden.
        val hidden = FrameLayout(context).apply { visibility = View.GONE }
        val boxes = TodayBox.values().associateWith { view(it) }
        listOf(TodayBox.SET_DECK, TodayBox.TELEMETRY_SLOT, TodayBox.FOOTER, TodayBox.DOCK, TodayBox.PROGRAM, TodayBox.PROGRESS, TodayBox.EXERCISE, TodayBox.SETUP)
            .forEach { detach(boxes.getValue(it)) }
        val used = (plan.upper + plan.below).mapNotNull { it.today }.toSet()

        val rows = LinkedHashMap<PlanRow, LayoutRowBox>()
        plan.upper.forEach { row -> rows[row] = rowBox(row, boxes).also { upper.addView(it, LayoutParams(match, wrap)) } }
        var index = column.indexOfChild(binding.centerLoadStage) + 1
        plan.below.forEach { row -> rows[row] = rowBox(row, boxes).also { column.addView(it, index++, LayoutParams(match, wrap)) } }

        // In the menu's place, before the lifter's partner button.
        plan.topPanel?.let {
            val bar = binding.topStatusBar
            val at = bar.indexOfChild(binding.btnCalendar)
            bar.addView(panel(it, buttonWidth = wrap), at, LayoutParams(wrap, wrap))
        }

        // What no row used: the steppers and record line that aren't under the dial have their own rows by now.
        plan.omitted.forEach { widget -> parts(widget)?.let { hidden.addView(it, FrameLayout.LayoutParams(wrap, wrap)) } }
        boxes.filterKeys { it !in used }.values.filter { it.parent == null }.forEach { hidden.addView(it) }
        column.addView(hidden, LayoutParams(0, 0))
        column.setFoldingRows(plan.foldOrder.map { rows.getValue(it) })
        // The warnings float over the stage and may not make it taller, or they would move the dial.
        stage.minimumHeight = dp(ScreenArrangement.WARNINGS_DP)

        return BuiltScreen(
            plan = plan,
            cards = cards,
            exerciseAnchor = exerciseAnchor,
            armDemo = armDemo,
            panels = panels
        )
    }

    private fun view(box: TodayBox): View = when (box) {
        TodayBox.PROGRAM -> binding.programStrip
        TodayBox.EXERCISE -> binding.exerciseHeaderCard
        TodayBox.SETUP -> binding.setupCard
        TodayBox.PROGRESS -> binding.routineProgressStrip
        TodayBox.SET_DECK -> binding.setControlDeck
        TodayBox.TELEMETRY_SLOT -> binding.telemetrySlot
        TodayBox.FOOTER -> binding.footerRow
        TodayBox.DOCK -> binding.musicDock
    }

    private fun detach(view: View) {
        (view.parent as? ViewGroup)?.removeView(view)
    }

    private fun rowBox(row: PlanRow, boxes: Map<TodayBox, View>): LayoutRowBox {
        val present: () -> Boolean
        val content: View?
        val today = row.today?.let { boxes.getValue(it) }
        when {
            today != null -> {
                content = today
                present = { today.visibility != View.GONE }
                if (row.today == TodayBox.EXERCISE) exerciseAnchor = today
            }
            row.row != null -> {
                val card = card(row)
                content = card
                present = card.present
            }
            else -> {
                content = null
                present = { false }
            }
        }
        // Today's slot holds the timer already; any other spot gets it moved in.
        val timer = if (row.timer) binding.restTimerOverlay else null
        return LayoutRowBox(
            context, content, present, timer, moveTimer = row.today != TodayBox.TELEMETRY_SLOT,
            gapPx = dp(ROW_GAP), timerPx = dimen(R.dimen.kiosk_rest_timer_height)
        )
    }

    /** A row's columns side by side, on a card like today's unless everything in it draws its own frame. */
    private fun card(row: PlanRow): LayoutBox {
        val layout = row.row!!
        val card = LayoutBox(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            if (row.framed) setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        if (row.framed) cards += card
        // Balance and speed side by side are one strip.
        val columns = if (isTelemetry(layout)) listOf(layout.columns.first()) else layout.columns
        val shares = if (columns.size == 1) listOf(1f) else ScreenPlan.columnShares(layout)
        columns.forEachIndexed { i, items ->
            val column = LayoutBox(context).apply {
                orientation = LinearLayout.VERTICAL
                gapPx = dp(ScreenArrangement.STACK_GAP_DP)
            }
            items.forEach { item ->
                if (item !is LayoutItem.Widget) {
                    column.addView(panel(item as LayoutItem.Panel, buttonWidth = match), LayoutParams(match, wrap))
                    return@forEach
                }
                val widget = item.widget
                val unit = unit(widget, fullWidth = columns.size == 1, version = item.version.id, demoAfter = row.demoAfter)
                keepHeight(unit, item, columns.size == 1, folds = row.foldRank != null)
                column.addView(unit, LayoutParams(match, wrap))
                if (widget == LayoutWidget.EXERCISE) exerciseAnchor = card
            }
            card.addView(column, LayoutParams(0, wrap, shares[i]))
        }
        // In multi-column exercise rows (e.g. Flow's [exercise, last-time, navigate] | [arm-setup, attachment]),
        // tuck the compact muscle focus map under the right-hand column so the exercise title keeps full width.
        if (columns.size > 1 && columns.first().any { (it as? LayoutItem.Widget)?.widget == LayoutWidget.EXERCISE }) {
            val rightColumn = card.getChildAt(columns.lastIndex) as LayoutBox
            detach(binding.muscleFocusMap)
            val slot = LayoutBox(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.END
                addView(
                    binding.muscleFocusMap,
                    LayoutParams(dimen(R.dimen.kiosk_muscle_map_width), dimen(R.dimen.kiosk_muscle_map_height))
                )
            }
            rightColumn.addView(slot, LayoutParams(match, wrap))
        }
        // A narrow navigate keeps room under its buttons: centred on that, its neighbor would sit low.
        if (columns.size > 1 && LayoutWidget.NAVIGATE in row.widgets) card.gravity = Gravity.TOP
        card.shares = shares
        card.gapPx = dp(ScreenArrangement.COLUMN_GAP_DP)
        card.layoutParams = FrameLayout.LayoutParams(match, wrap).apply { topMargin = dp(ROW_GAP) }
        return card
    }

    /**
     * A panel's button, in a box like a widget's. Its widgets move into a card of their own, under each other, as
     * rows build them; [PanelHost] puts the card on the screen.
     */
    private fun panel(spec: LayoutItem.Panel, buttonWidth: Int): LayoutBox {
        val content = LayoutBox(context).apply {
            orientation = LinearLayout.VERTICAL
            gapPx = dp(ScreenArrangement.STACK_GAP_DP)
        }
        val widgets = spec.opens.map { it.widget }
        // Balance and speed are one strip.
        val strip = LayoutWidget.SYMMETRY in widgets && LayoutWidget.SPEED in widgets
        spec.opens.filterNot { strip && it.widget == LayoutWidget.SPEED }.forEach { item ->
            content.addView(unit(item.widget, fullWidth = true, version = item.version.id, inPanel = true), LayoutParams(match, wrap))
        }
        val button = TextView(context).apply {
            text = spec.label
            textSize = 13f
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            minWidth = dp(LayoutItem.BUTTON_WIDTH_DP)
            setPadding(dp(12), 0, dp(12), 0)
            isClickable = true
            isFocusable = true
        }
        val card = ScrollView(context).apply { addView(content, FrameLayout.LayoutParams(match, wrap)) }
        panels += WidgetPanel(spec, button, card)
        return LayoutBox(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(button, LayoutParams(buttonWidth, dp(LayoutItem.BUTTON_HEIGHT_DP)))
        }
    }

    /**
     * What comes or goes inside a widget with the weight on must not move the dial, so the widget keeps room for it
     * ([ScreenArrangement.keptDp]). In a row that never folds it also keeps it with nothing to show. In a folding row music, the program and balance/speed come and go
     * with their height, as on today's screen.
     */
    private fun keepHeight(unit: LayoutBox, item: LayoutItem.Widget, fullWidth: Boolean, folds: Boolean) {
        if (folds && item.widget in LIKE_TODAY) return
        val kept = ScreenArrangement.keptDp(item, fullWidth)
        unit.minimumHeight = dp(kept)
        // A record can pop up mid-set, also for a lifter who hides the record line, and a demo can arrive from the phone.
        if (kept > 0 && (!folds || item.widget == LayoutWidget.RECORDS || item.widget == LayoutWidget.DEMO)) unit.present = { true }
    }

    private fun isTelemetry(row: LayoutRow) =
        row.items.map { (it as? LayoutItem.Widget)?.widget } == listOf(LayoutWidget.SYMMETRY, LayoutWidget.SPEED)

    /** A widget left out: its views in a box of their own, or null when they stay where they are. */
    private fun parts(widget: LayoutWidget): View? = when (widget) {
        // The strip draws balance and speed: left out together it moves whole, alone its column does.
        LayoutWidget.SYMMETRY, LayoutWidget.SPEED ->
            if (LayoutWidget.SYMMETRY in plan.omitted && LayoutWidget.SPEED in plan.omitted) {
                binding.telemetryStrip.takeIf { widget == LayoutWidget.SYMMETRY }?.also { detach(it) }
            } else {
                telemetryColumn(widget).also { detach(it) }
            }
        else -> unit(widget, fullWidth = true)
    }

    private fun telemetryColumn(widget: LayoutWidget): View =
        if (widget == LayoutWidget.SYMMETRY) binding.symmetryColumn else binding.velocityColumn

    /** One widget as one movable box of its own views. */
    private fun unit(
        widget: LayoutWidget,
        fullWidth: Boolean,
        version: String = widget.defaultVersion.id,
        demoAfter: Boolean = false,
        inPanel: Boolean = false
    ): LayoutBox {
        val box = LayoutBox(context).apply { orientation = LinearLayout.VERTICAL }
        fun horizontal() {
            box.orientation = LinearLayout.HORIZONTAL
            box.gravity = Gravity.CENTER_VERTICAL
        }
        fun take(view: View, width: Int = match, height: Int? = null, weight: Float = 0f, margins: LayoutParams.() -> Unit = {}) {
            val old = view.layoutParams
            val params = if (old is LayoutParams) old else LayoutParams(old.width, old.height)
            params.width = width
            height?.let { params.height = it }
            params.weight = weight
            params.margins()
            detach(view)
            box.addView(view, params)
        }
        fun noMargins(): LayoutParams.() -> Unit = { setMargins(0, 0, 0, 0); marginStart = 0; marginEnd = 0 }
        when (widget) {
            LayoutWidget.EXERCISE -> {
                detach(exerciseHead)
                box.addView(exerciseHead, LayoutParams(wrap, wrap))
                detach(binding.tvExerciseTitle)
                box.addView(binding.tvExerciseTitle, LayoutParams(match, wrap))
                detach(binding.tvExerciseSubtitle)
                box.addView(binding.tvExerciseSubtitle, LayoutParams(match, wrap))
                take(binding.muscleFocusMap, width = binding.muscleFocusMap.layoutParams.width, height = dimen(R.dimen.kiosk_muscle_map_height)) {
                    topMargin = dp(8)
                    marginStart = 0
                    marginEnd = 0
                    gravity = Gravity.END
                }
            }
            LayoutWidget.LAST_TIME -> take(binding.tvLastTime)
            LayoutWidget.UP_NEXT -> take(binding.upNextCard)
            LayoutWidget.NAVIGATE -> {
                val today = binding.btnTodayRoutine
                val side = binding.btnFreeLiftSide
                // Today's room is kept while there is no routine for today, so nothing moves when one appears.
                // Free Lift's side button shares it, beside Today as on the standard screen.
                val slot = FrameLayout(context)
                detach(today)
                detach(side)
                val buttons = LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(today, LayoutParams(wrap, dp(34)))
                    addView(side, LayoutParams(wrap, dp(34)).apply { marginStart = dp(8) })
                }
                val place = FrameLayout.LayoutParams(wrap, dp(34), Gravity.START or if (fullWidth) Gravity.CENTER_VERTICAL else Gravity.BOTTOM)
                if (inPanel) {
                    // Under the row, or the row's own words are cut short; and only its room when it shows.
                    take(navigateRow, margins = noMargins())
                    place.topMargin = dp(6)
                    slot.addView(buttons, place)
                    box.addView(slot, LayoutParams(match, wrap))
                } else if (fullWidth) {
                    horizontal()
                    take(navigateRow, width = 0, weight = 1f, margins = noMargins())
                    place.leftMargin = dp(COLUMN_GAP_TODAY)
                    slot.addView(buttons, place)
                    box.addView(slot, LayoutParams(dp(TODAY_SLOT_WIDTH + SIDE_BUTTON_WIDTH), match))
                } else {
                    take(navigateRow, margins = noMargins())
                    slot.addView(buttons, place)
                    box.addView(slot, LayoutParams(match, dp(40)))
                }
            }
            LayoutWidget.DEMO -> {
                take(demoSlot, width = demoSlot.layoutParams.width) { gravity = Gravity.CENTER_HORIZONTAL }
                // The slot itself never hides; what is in it does.
                box.seen = {
                    listOf(binding.formDemoCard, binding.tvCenteredStepStatus, binding.btnRestoreFormDemo).any { it.visibility != View.GONE }
                }
            }
            LayoutWidget.ARM_SETUP -> if (!demoAfter) take(binding.btnArmSync, height = dp(ARM_DIAGRAM_HEIGHT))
                else box.addView(armThenDemo(), LayoutParams(match, dp(ARM_DIAGRAM_HEIGHT)))
            LayoutWidget.ATTACHMENT -> take(attachmentRow, margins = noMargins())
            LayoutWidget.MODES -> {
                // A fixed head, so a mode with a percentage row never moves the dial.
                val head = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                detach(binding.tvModeDescription)
                head.addView(binding.tvModeDescription, (binding.tvModeDescription.layoutParams as LayoutParams).apply { bottomMargin = 0 })
                detach(binding.modifierControlRow)
                head.addView(binding.modifierControlRow)
                box.addView(head, LayoutParams(match, dp(MODE_HEAD_HEIGHT)))
                if (version == "row") box.addView(modeButtonsInARow(), LayoutParams(match, dp(48)).apply { topMargin = dp(6) })
                else take(modeGrid, height = dimen(R.dimen.kiosk_setup_height))
                take(binding.experimentalModesRow)
            }
            LayoutWidget.REPS -> {
                horizontal()
                take(repsLabel, width = wrap)
                take(binding.btnRepMinus, width = binding.btnRepMinus.layoutParams.width)
                take(binding.tvCompletedReps, width = wrap)
                take(binding.btnRepPlus, width = binding.btnRepPlus.layoutParams.width)
                take(repsTarget, width = 0, weight = 1f)
            }
            LayoutWidget.LOG_SET -> {
                horizontal()
                take(binding.btnCompleteSet, width = 0, weight = 1f) { marginStart = 0 }
                take(binding.btnCancelAutoComplete, width = binding.btnCancelAutoComplete.layoutParams.width)
            }
            LayoutWidget.FINISH -> take(binding.btnFinishWorkout) { marginStart = 0 }
            LayoutWidget.WEIGHT_STEPS -> take(stepStrip, width = wrap) { topMargin = 0; gravity = Gravity.CENTER_HORIZONTAL }
            LayoutWidget.RECORDS -> {
                take(recordStrip, width = wrap) { topMargin = 0; gravity = Gravity.CENTER_HORIZONTAL }
                // The strip itself never hides; its pills do.
                box.seen = {
                    listOf(binding.prBadgePill, binding.prCelebrationPill, binding.overloadReadyPill).any { it.visibility != View.GONE }
                }
            }
            LayoutWidget.SYMMETRY, LayoutWidget.SPEED -> {
                // Both: the strip as it is. One: the strip without the other, which [parts] takes out.
                val other = if (widget == LayoutWidget.SYMMETRY) LayoutWidget.SPEED else LayoutWidget.SYMMETRY
                if (other in plan.omitted) {
                    (telemetryColumn(widget).layoutParams as LayoutParams).apply { marginStart = 0; marginEnd = 0 }
                }
                take(binding.telemetryStrip)
            }
            LayoutWidget.HEART_RATE -> take(binding.btnHeartRatePill, height = wrap)
            LayoutWidget.COACH -> take(binding.inlineCoachRow) { marginStart = 0 }
            LayoutWidget.PROGRAM -> take(binding.programStrip, margins = noMargins())
            LayoutWidget.PROGRESS -> take(binding.routineProgressStrip, margins = noMargins())
            LayoutWidget.MUSIC -> {
                take(binding.musicErrorRow)
                take(binding.musicPlayerRow)
            }
            LayoutWidget.AUDIO -> {
                take(binding.deviceVolumeRow)
                // Room for the 48 dp touch area around the 34 dp mute button (updateDeviceMuteTouchTarget).
                box.setPadding(0, dp(7), 0, dp(7))
                val row = binding.deviceVolumeRow
                // The speaker-button popup borrows the row.
                box.present = { row.parent === box && row.visibility != View.GONE }
            }
            // Only in the top bar's panel; in the bar itself the buttons stay where they are.
            LayoutWidget.MENU -> {
                horizontal()
                box.gravity = Gravity.CENTER
                take(binding.btnCalendar, width = wrap)
                take(binding.btnCompanionQr, width = wrap)
                take(binding.btnSwocial, width = binding.btnSwocial.layoutParams.width)
                take(binding.btnHistory, width = binding.btnHistory.layoutParams.width)
                take(binding.btnQuickPrefs, width = binding.btnQuickPrefs.layoutParams.width)
            }
            // These stay where today's screen has them: a layout that moves one isn't built (ScreenArrangement).
            LayoutWidget.REST, LayoutWidget.CABLE_BARS, LayoutWidget.LIFTER, LayoutWidget.STATUS ->
                error("${widget.id} is not a row widget")
        }
        return box
    }

    /**
     * The arm diagram and the demo's picture in one space of the diagram's size; [ArmDemoCell] shows one of them.
     * The demo card's caption and close button stay behind: a tap on the video brings the diagram back.
     */
    private fun armThenDemo(): View {
        fun fill() = FrameLayout.LayoutParams(match, match)
        val diagram = binding.btnArmSync
        val media = binding.formDemoMediaFrame
        val tap = View(context).apply {
            isClickable = true
            isFocusable = true
            contentDescription = "Form demo. Show the arm positions"
        }
        detach(diagram)
        detach(media)
        val demo = FrameLayout(context).apply {
            visibility = View.INVISIBLE
            addView(media, fill())
            addView(tap, fill())
        }
        val space = FrameLayout(context).apply {
            addView(diagram, fill())
            addView(demo, fill())
        }
        armDemo = ArmDemoCell(space, diagram, demo, tap)
        return space
    }

    /** The six mode buttons side by side, with a "+" before the assists, which add to the mode. */
    private fun modeButtonsInARow(): View {
        val plus = binding.tvAssistHeader
        val views = listOf(
            binding.btnModeStandard, binding.btnModeEccentric, binding.btnModeChains, binding.btnModeSmartFlex, plus,
            binding.btnModeSpotter, binding.btnModeBurnout
        )
        plus.text = "+"
        plus.textSize = 16f
        plus.gravity = Gravity.CENTER
        plus.contentDescription = "Assist, optional, adds to the mode"
        // Apart, except at either side of the "+" and after the last one.
        val spaced = setOf<View>(binding.btnModeStandard, binding.btnModeEccentric, binding.btnModeChains, binding.btnModeSpotter)
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        views.forEach { view ->
            detach(view)
            val params = if (view === plus) LayoutParams(dp(26), match) else LayoutParams(0, match, 1f)
            if (view in spaced) params.marginEnd = dp(8)
            row.addView(view, params)
        }
        return row
    }

    private companion object {
        const val ROW_GAP = 10
        /** Today's gap before the Today button, and the button at its widest: its 190 dp text and 12 dp each side. */
        const val COLUMN_GAP_TODAY = 8
        const val TODAY_SLOT_WIDTH = COLUMN_GAP_TODAY + 190 + 24
        /** The Free Lift side button with its gap. */
        const val SIDE_BUTTON_WIDTH = 88
        /** Widgets that keep today's way of taking no room while they have nothing to show, in a row that may fold. */
        val LIKE_TODAY = setOf(LayoutWidget.MUSIC, LayoutWidget.PROGRAM, LayoutWidget.SYMMETRY, LayoutWidget.SPEED)
        /** Today's arm diagram: the setup card's 198 dp less the attachment row and the gap above it. */
        const val ARM_DIAGRAM_HEIGHT = 142
        /** The mode's description, and the percentage row when the mode has one. */
        const val MODE_HEAD_HEIGHT = 60
    }
}
