package com.swonal.kiosk.ui

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import com.swonal.kiosk.R
import com.swonal.kiosk.databinding.ActivityKioskBinding
import com.swonal.kiosk.layout.LayoutModule
import com.swonal.kiosk.layout.LayoutRow
import com.swonal.kiosk.layout.LayoutItem
import com.swonal.kiosk.layout.PlanRow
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

    private fun parentOf(view: View) = view.parent as View

    fun build(): BuiltScreen {
        val stage = binding.exerciseSetupStage
        val upper = stage.getChildAt(0) as LinearLayout
        val column = binding.mainColumn
        // Out of the way first, so a box used again is free to move and one left unused stays in the tree, hidden.
        val hidden = FrameLayout(context).apply { visibility = View.GONE }
        val boxes = TodayBox.values().associateWith { view(it) }
        listOf(TodayBox.SET_DECK, TodayBox.TELEMETRY_SLOT, TodayBox.FOOTER, TodayBox.DOCK, TodayBox.PROGRAM, TodayBox.EXERCISE, TodayBox.SETUP)
            .forEach { detach(boxes.getValue(it)) }
        val used = (plan.upper + plan.below).mapNotNull { it.today }.toSet()

        val rows = LinkedHashMap<PlanRow, LayoutRowBox>()
        plan.upper.forEach { row -> rows[row] = rowBox(row, boxes).also { upper.addView(it, LayoutParams(match, wrap)) } }
        var index = column.indexOfChild(binding.centerLoadStage) + 1
        plan.below.forEach { row -> rows[row] = rowBox(row, boxes).also { column.addView(it, index++, LayoutParams(match, wrap)) } }

        // What no row used: the steppers and record line that aren't under the dial have their own rows by now.
        plan.omitted.forEach { module -> parts(module)?.let { hidden.addView(it, FrameLayout.LayoutParams(wrap, wrap)) } }
        boxes.filterKeys { it !in used }.values.filter { it.parent == null }.forEach { hidden.addView(it) }
        column.addView(hidden, LayoutParams(0, 0))
        column.setFoldingRows(plan.foldOrder.map { rows.getValue(it) })

        return BuiltScreen(
            plan = plan,
            cards = cards,
            exerciseAnchor = exerciseAnchor
        )
    }

    private fun view(box: TodayBox): View = when (box) {
        TodayBox.PROGRAM -> binding.programStrip
        TodayBox.EXERCISE -> binding.exerciseHeaderCard
        TodayBox.SETUP -> binding.setupCard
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
                if (i > 0) setPadding(dp(COLUMN_GAP), 0, 0, 0)
            }
            items.map { it as LayoutItem.Module }.forEachIndexed { j, item ->
                val module = item.module
                val unit = unit(module, fullWidth = columns.size == 1, version = item.version.id)
                if (j > 0) unit.setPadding(0, dp(STACK_GAP) + unit.paddingTop, 0, unit.paddingBottom)
                column.addView(unit, LayoutParams(match, wrap))
                if (module == LayoutModule.EXERCISE) exerciseAnchor = card
            }
            card.addView(column, LayoutParams(0, wrap, shares[i]))
        }
        // A narrow navigate keeps room under its buttons: centred on that, its neighbor would sit low.
        if (columns.size > 1 && LayoutModule.NAVIGATE in row.modules) card.gravity = Gravity.TOP
        card.shares = shares
        card.layoutParams = FrameLayout.LayoutParams(match, wrap).apply { topMargin = dp(ROW_GAP) }
        return card
    }

    private fun isTelemetry(row: LayoutRow) =
        row.items.map { (it as LayoutItem.Module).module } == listOf(LayoutModule.SYMMETRY, LayoutModule.SPEED)

    /** A module left out: its views in a box of their own, or null when they stay where they are. */
    private fun parts(module: LayoutModule): View? = when (module) {
        // The strip draws balance and speed: left out together it moves whole, alone its column does.
        LayoutModule.SYMMETRY, LayoutModule.SPEED ->
            if (LayoutModule.SYMMETRY in plan.omitted && LayoutModule.SPEED in plan.omitted) {
                binding.telemetryStrip.takeIf { module == LayoutModule.SYMMETRY }?.also { detach(it) }
            } else {
                telemetryColumn(module).also { detach(it) }
            }
        else -> unit(module, fullWidth = true)
    }

    private fun telemetryColumn(module: LayoutModule): View =
        if (module == LayoutModule.SYMMETRY) binding.symmetryColumn else binding.velocityColumn

    /** One module as one movable box of its own views. */
    private fun unit(module: LayoutModule, fullWidth: Boolean, version: String = module.defaultVersion.id): LayoutBox {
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
        when (module) {
            LayoutModule.EXERCISE -> {
                take(exerciseHead, width = wrap)
                take(binding.tvExerciseTitle)
                take(binding.tvExerciseSubtitle)
            }
            LayoutModule.LAST_TIME -> take(binding.tvLastTime)
            LayoutModule.UP_NEXT -> take(binding.upNextCard)
            LayoutModule.NAVIGATE -> {
                val today = binding.btnTodayRoutine
                if (fullWidth) {
                    horizontal()
                    take(navigateRow, width = 0, weight = 1f, margins = noMargins())
                    take(today, width = wrap)
                } else {
                    take(navigateRow, margins = noMargins())
                    // Its room is kept while there is no routine for today, so it can't move the dial when one appears.
                    val slot = FrameLayout(context)
                    detach(today)
                    slot.addView(today, FrameLayout.LayoutParams(wrap, dp(34), Gravity.BOTTOM or Gravity.START))
                    box.addView(slot, LayoutParams(match, dp(40)))
                }
            }
            LayoutModule.DEMO -> take(demoSlot, width = demoSlot.layoutParams.width) { gravity = Gravity.CENTER_HORIZONTAL }
            LayoutModule.ARM_SETUP -> take(binding.btnArmSync, height = dp(ARM_DIAGRAM_HEIGHT))
            LayoutModule.ATTACHMENT -> take(attachmentRow, margins = noMargins())
            LayoutModule.MODES -> {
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
            LayoutModule.REPS -> {
                horizontal()
                take(repsLabel, width = wrap)
                take(binding.btnRepMinus, width = binding.btnRepMinus.layoutParams.width)
                take(binding.tvCompletedReps, width = wrap)
                take(binding.btnRepPlus, width = binding.btnRepPlus.layoutParams.width)
                take(repsTarget, width = 0, weight = 1f)
            }
            LayoutModule.LOG_SET -> {
                horizontal()
                take(binding.btnCompleteSet, width = 0, weight = 1f) { marginStart = 0 }
                take(binding.btnCancelAutoComplete, width = binding.btnCancelAutoComplete.layoutParams.width)
            }
            LayoutModule.FINISH -> take(binding.btnFinishWorkout) { marginStart = 0 }
            LayoutModule.WEIGHT_STEPS -> take(stepStrip, width = wrap) { topMargin = 0; gravity = Gravity.CENTER_HORIZONTAL }
            LayoutModule.RECORDS -> {
                take(recordStrip, width = wrap) { topMargin = 0; gravity = Gravity.CENTER_HORIZONTAL }
                // The strip itself never hides; its pills do.
                box.present = {
                    listOf(binding.prBadgePill, binding.prCelebrationPill, binding.overloadReadyPill).any { it.visibility != View.GONE }
                }
            }
            LayoutModule.SYMMETRY, LayoutModule.SPEED -> {
                // Both: the strip as it is. One: the strip without the other, which [parts] takes out.
                val other = if (module == LayoutModule.SYMMETRY) LayoutModule.SPEED else LayoutModule.SYMMETRY
                if (other in plan.omitted) {
                    (telemetryColumn(module).layoutParams as LayoutParams).apply { marginStart = 0; marginEnd = 0 }
                }
                take(binding.telemetryStrip)
            }
            LayoutModule.HEART_RATE -> take(binding.btnHeartRatePill, height = wrap)
            LayoutModule.COACH -> take(binding.inlineCoachRow) { marginStart = 0 }
            LayoutModule.PROGRAM -> take(binding.programStrip, margins = noMargins())
            LayoutModule.MUSIC -> {
                take(binding.musicErrorRow)
                take(binding.musicPlayerRow)
            }
            LayoutModule.AUDIO -> {
                take(binding.deviceVolumeRow)
                // Room for the 48 dp touch area around the 34 dp mute button (updateDeviceMuteTouchTarget).
                box.setPadding(0, dp(7), 0, dp(7))
                val row = binding.deviceVolumeRow
                // The speaker-button popup borrows the row.
                box.present = { row.parent === box && row.visibility != View.GONE }
            }
            // These stay where today's screen has them: a layout that moves one isn't built (ScreenArrangement).
            LayoutModule.REST, LayoutModule.CABLE_BARS, LayoutModule.LIFTER, LayoutModule.STATUS, LayoutModule.MENU ->
                error("${module.id} is not a row module")
        }
        return box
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
        const val COLUMN_GAP = 8
        const val STACK_GAP = 8
        /** Today's arm diagram: the setup card's 198 dp less the attachment row and the gap above it. */
        const val ARM_DIAGRAM_HEIGHT = 142
        /** The mode's description, and the percentage row when the mode has one. */
        const val MODE_HEAD_HEIGHT = 60
    }
}
