package com.swonal.kiosk.ui

import android.util.Log
import android.view.View
import com.swonal.kiosk.layout.LayoutWidget
import com.swonal.kiosk.layout.RestRule
import com.swonal.kiosk.layout.ScreenPlan
import com.swonal.kiosk.model.WorkoutCard
import com.swonal.kiosk.model.WorkoutLayout
import com.swonal.kiosk.databinding.ActivityKioskBinding
import com.swonal.kiosk.layout.LayoutParseResult
import com.swonal.kiosk.layout.ScreenArrangement
import com.swonal.kiosk.layout.ScreenLayoutCodec
import com.swonal.kiosk.layout.ScreenPart

/**
 * What the activity has to know about the screen it was given. [plan] is null when the screen is today's, moved or
 * not; [cards] are the rows' cards, which it paints with the theme; [panels] are opened by a [PanelHost].
 */
class BuiltScreen(
    val plan: ScreenPlan? = null,
    val cards: List<View> = emptyList(),
    /** The box holding the exercise, for what is laid over it; null for today's card. */
    val exerciseAnchor: View? = null,
    /** The space the arm diagram and the demo share, when the layout has one. */
    val armDemo: ArmDemoCell? = null,
    val panels: List<WidgetPanel> = emptyList(),
    /** Building it failed part way, so the views may be half moved: inflate the screen again. */
    val broken: Boolean = false
) {
    /** The widgets with a `when`; null for a layout without one. */
    var gates: WhenGates? = null

    val restRule: RestRule get() = plan?.restRule ?: RestRule.AS_TODAY
    /** Whether the demo card shows, as on today's screen; not when the demo only takes over [armDemo]. */
    val showsDemo: Boolean get() = armDemo == null && (plan == null || LayoutWidget.DEMO !in plan.omitted)
    val hiddenCards: Set<WorkoutCard> get() = plan?.hiddenCards.orEmpty()

    /** The lifter's [settings] with the cards this screen has no place for hidden. */
    fun over(settings: WorkoutLayout): WorkoutLayout = plan?.over(settings) ?: settings
}

/**
 * Arranges the workout screen as a layout file gives it. It moves the views the activity already has,
 * so everything bound to them keeps working. A file it can't use changes nothing: `activity_kiosk.xml` is
 * a whole workout screen by itself. A failure while moving them is reported as [BuiltScreen.broken].
 */
object WorkoutScreenArranger {
    const val STANDARD_ASSET = "layouts/standard.json"
    private const val TAG = "WorkoutScreenArranger"

    /** Only while the screen is being built: rows move, so never with a lifter in front of a shown screen. */
    fun arrange(binding: ActivityKioskBinding, readFile: () -> String): BuiltScreen {
        var screen = BuiltScreen()
        val problem = try {
            when (val parsed = ScreenLayoutCodec.parse(readFile())) {
                is LayoutParseResult.Rejected -> (parsed.problems + parsed.warnings).joinToString(" ")
                is LayoutParseResult.Ok -> when (val drawn = ScreenArrangement.of(parsed.layout).also { parsed.warnings.forEach { Log.i(TAG, it) } }) {
                    is ScreenArrangement.Result.NotYet -> drawn.reason
                    is ScreenArrangement.Result.Parts -> {
                        binding.mainColumn.arrange(drawn.order.map { binding.view(it) })
                        if (drawn.rules.isNotEmpty()) screen.gates = WhenGates(binding, drawn.rules, null)
                        null
                    }
                    is ScreenArrangement.Result.Built -> {
                        screen = WorkoutScreenBuilder(binding, drawn.plan).build()
                        if (drawn.rules.isNotEmpty()) screen.gates = WhenGates(binding, drawn.rules, screen.armDemo)
                        null
                    }
                }
            }
        } catch (e: java.io.IOException) {
            e.toString()
        } catch (e: RuntimeException) {
            screen = BuiltScreen(broken = true)
            e.toString()
        }
        if (problem != null) Log.w(TAG, "Layout not used: $problem")
        return screen
    }

    private fun ActivityKioskBinding.view(part: ScreenPart): View = when (part) {
        ScreenPart.PROGRAM -> programStrip
        ScreenPart.EXERCISE_AND_SETUP -> exerciseSetupStage
        ScreenPart.PROGRESS -> routineProgressStrip
        ScreenPart.SET_DECK -> setControlDeck
        ScreenPart.TELEMETRY -> telemetrySlot
        ScreenPart.LOAD_STAGE -> centerLoadStage
        ScreenPart.FOOTER -> footerRow
        ScreenPart.DOCK -> musicDock
    }
}
