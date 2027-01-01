package com.swonal.kiosk.ui.look

import android.content.res.ColorStateList
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.swonal.kiosk.SwonalApp
import com.swonal.kiosk.audio.DeviceVolumePolicy
import com.swonal.kiosk.databinding.ActivityKioskBinding
import com.swonal.kiosk.heartrate.HeartRateZones
import com.swonal.kiosk.model.AccessoryCatalog
import com.swonal.kiosk.model.ArmGuideState
import com.swonal.kiosk.model.ArmGuideVisibility
import com.swonal.kiosk.model.AutoCompleteSetTimer
import com.swonal.kiosk.model.BarWeight
import com.swonal.kiosk.model.CardMode
import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.model.ModeCombos
import com.swonal.kiosk.model.OffTonal
import com.swonal.kiosk.model.RepAdjustPolicy
import com.swonal.kiosk.model.RoutineProgress
import com.swonal.kiosk.model.RoutineStep
import com.swonal.kiosk.model.SetLog
import com.swonal.kiosk.model.SidesLabel
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.VbtMetrics
import com.swonal.kiosk.model.WorkoutCard
import com.swonal.kiosk.net.KioskUiState
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.ui.LastTimeLine
import com.swonal.kiosk.ui.views.ArmGuideView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.min

/**
 * The new look (Settings > Profiles > Workout Screen, off by default): one screen for each part of a workout, around a
 * load dial that never moves, changes size or gets covered.
 *
 * It is drawn over the classic screen, which stays laid out (hidden) underneath: every button here presses the classic
 * screen's own button or calls the same repository function, so the two can't act differently. Nothing here decides
 * anything about the motor. The weight on, from anywhere, always brings the dial's screen up ([LookPlace]).
 */
internal class WorkoutLook(
    internal val activity: AppCompatActivity,
    internal val binding: ActivityKioskBinding,
    internal val app: SwonalApp,
    internal val openLibrary: (tab: Int) -> Unit,
    private val voiceOn: () -> Boolean
) {
    internal val repo = app.repository
    private val root: FrameLayout = binding.rootContainer
    private val metrics = activity.resources.displayMetrics.let { dm ->
        android.util.DisplayMetrics().also { real ->
            @Suppress("DEPRECATION") activity.windowManager.defaultDisplay.getRealMetrics(real)
            if (real.widthPixels <= 0) real.setTo(dm)
        }
    }
    private val scale = minOf(metrics.widthPixels / LookKit.W, metrics.heightPixels / LookKit.H)
    private val shell = FrameLayout(activity)
    internal val frame = FrameLayout(activity)
    internal lateinit var kit: LookKit
    private var paletteShown: SwonalPalette? = null

    /** Kept through every redraw: a touch on the dial, and the clip, go on when the colors change. */
    val dial = LookDialView(activity, scale, LookColors(com.swonal.kiosk.theme.SwonalThemeTokens.resolve("dark", "#00F0FF")))
    val clip = LookClip(activity)
    private val notices = FrameLayout(activity)

    /** Where a one-time note is laid over the workout screen: above the dial, never on it. */
    val noteAnchor = View(activity)

    internal val place = LookPlace()
    private var started = false
    internal val home = LookHome(this)

    // What the last render showed, so a telemetry frame that changes nothing builds nothing.
    internal var ui: KioskUiState = repo.uiStateFlow.value
    private var on = false
    private var lastFrame: TelemetryFrame? = null
    private var seen = Seen()
    private var full = 0
    private var lighter = ""
    private var lastTime: String? = null

    /** The dial's screen came or went ([com.swonal.kiosk.ui.MainActivity] tells the repository). */
    var onScreenChanged: (() -> Unit)? = null
    private var lastSet: SetLog? = null
    private val trace = SetTrace()
    /** Whether [trace] is of the set counted now, not of the one before a set counted by hand. */
    private var traceOfSet = false
    /** Picked on "Who's lifting?" but not switched to yet: their Home waits for them. */
    private var loggingIn: String? = null
    private var showData = false
    private var dataUser: String? = null

    private lateinit var lift: FrameLayout
    private lateinit var header: FrameLayout
    private lateinit var progress: LookProgress
    private lateinit var moves: LookMoves
    private lateinit var movesLine: TextView
    /** Where the lifter is in the routine, and its [LookMoves] names; null without one, or hidden in the settings. */
    private var routine: RoutineProgress? = null
    private lateinit var title: TextView
    private lateinit var sub: TextView
    private lateinit var sub2: TextView
    private lateinit var prev: View
    private lateinit var next: View
    private lateinit var count: TextView
    private lateinit var countOf: TextView
    private lateinit var countExtra: TextView
    private lateinit var liveGraphs: Graphs
    private lateinit var big: TextView
    private lateinit var bigButtons: LinearLayout
    private val restOver = RestOver()
    private var over = -1
    private val overTick = Runnable { refresh() }
    private var offCheckPosted = false
    private val offCheck = Runnable { if (paletteShown != null) refresh() }
    private val weightStays = Runnable {
        place.onWeightStays()
        dialCameUp()
        refresh()
    }
    private var dialChosen = false
    private lateinit var act: TextView
    private lateinit var cancelAuto: LookIcon
    private lateinit var card: LinearLayout
    private lateinit var cardTitle: TextView
    private lateinit var best: TextView
    private lateinit var stepper: LinearLayout
    private lateinit var minus: TextView
    private lateinit var plus: TextView
    private lateinit var stepperText: TextView
    private lateinit var cardGraphs: Graphs
    private lateinit var spotter: TextView
    private lateinit var steps: List<TextView>
    private lateinit var modeBar: Segments
    private lateinit var addBar: Segments
    private lateinit var attachBar: Segments
    private lateinit var leftGuide: ArmGuideView
    private lateinit var rightGuide: ArmGuideView
    private lateinit var guideTaps: List<View>
    private lateinit var offPill: TextView
    private lateinit var strip: LookStrip
    private lateinit var scrim: View
    private var menu: View? = null

    private data class Seen(
        val moment: Moment = Moment.READY, val on: Boolean = false, val reps: Int = -1, val lighter: String = "",
        val minus: Boolean = false, val plus: Boolean = false, val auto: Int = -1, val offered: Boolean = false,
        val mode: String = "", val pct: Int = -1, val accessory: String = "", val spotter: Boolean = false, val screen: LookScreen? = null, val over: Int = -1
    )

    init {
        shell.isClickable = true // Nothing reaches the classic screen underneath.
        val at = root.indexOfChild(binding.mainColumn) + 1
        root.addView(shell, at, FrameLayout.LayoutParams(-1, -1))
        shell.addView(frame, FrameLayout.LayoutParams((LookKit.W * scale).toInt(), (LookKit.H * scale).toInt(), Gravity.CENTER))
        frame.clipChildren = false
        shell.clipChildren = false
        binding.mainColumn.visibility = View.INVISIBLE
        // The classic screen's own notices, in the space above the dial.
        val stack = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        listOf<View>(binding.queuedWorkoutBanner, binding.warningStack).forEach { v ->
            (v.parent as? ViewGroup)?.removeView(v)
            stack.addView(v, LinearLayout.LayoutParams(-1, -2))
        }
        // Drawn half as big again: they are read from across the room.
        stack.pivotX = 0f
        stack.pivotY = 0f
        stack.scaleX = NOTICE_SCALE
        stack.scaleY = NOTICE_SCALE
        notices.addView(stack, FrameLayout.LayoutParams((408f * scale / NOTICE_SCALE).toInt(), -2))
        dial.onToggle = { binding.loadDialView.onToggleWeight?.invoke() }
        dial.onWeightOff = { binding.loadDialView.onWeightOff?.invoke() }
        dial.onType = { binding.loadDialView.onEditWeightClick?.invoke() }
        dial.onPick = { lb, bar ->
            if (!on && !repo.isWeightCurrentlyEngaged()) repo.enterWeight(lb, forLifterId = ui.activeUser?.id, typedAsBarTotal = bar, offOnly = true)
        }
    }

    // ---------------------------------------------------------------- building

    fun setPalette(p: SwonalPalette) {
        if (p == paletteShown) return
        paletteShown = p
        val colors = LookColors(p)
        kit = LookKit(activity, scale, colors)
        closeMenu()
        frame.removeAllViews()
        shell.background = colors.background()
        dial.setColors(colors)
        clip.setDark(p.isDark)
        val k = kit
        // Below the exercise's own lines, so the text never sits on the clip.
        k.place(frame, clip, 56f, 160f, 416f, 186f)
        clip.pivotX = k.u(208f).toFloat()
        clip.pivotY = k.u(186f).toFloat()
        lift = k.place(frame, FrameLayout(activity), 0f, 0f, LookKit.MATCH, LookKit.MATCH).also { it.clipChildren = false }
        header = k.place(frame, FrameLayout(activity), 0f, 0f, LookKit.MATCH, 66f)
        buildLift(k)
        home.build(k)
        strip = LookStrip(this, k, voiceOn)
        k.place(frame, strip.view, BAR_X, 751f, BAR_W, 32f)
        offPill = k.pill("Weight off", 14.5f, 20f, 40f) { repo.disableWeight(reportIfUnanswered = true) }
        offPill.background = k.box(p.warningBg, 20f, p.warningBorder, 1.2f)
        offPill.setTextColor(p.warningText)
        k.place(frame, offPill, 57f, 700f, 326f, 40f)
        scrim = k.place(frame, View(activity), 0f, 0f, LookKit.MATCH, LookKit.MATCH)
        scrim.visibility = View.GONE
        scrim.setOnClickListener { closeMenu() }
        k.place(frame, noteAnchor, 26f, 236f, 388f, 60f)
        k.place(frame, notices, 16f, 66f, 408f, 230f)
        // Above everything it could meet: nothing is ever drawn or tapped over the dial.
        k.place(frame, dial, (LookKit.W - LookDialView.SIZE) / 2f, DIAL_Y - LookDialView.SIZE / 2f, LookDialView.SIZE, LookDialView.SIZE)
        seen = Seen()
        if (started) onState(ui)
    }

    private fun buildLift(k: LookKit) {
        val c = k.c
        progress = k.place(lift, LookProgress(activity, k), 26f, 70f, 388f, 4f)
        title = k.place(lift, k.text(29f, 800), 26f, 86f, 284f, 36f)
        title.gravity = Gravity.CENTER_VERTICAL
        title.setOnClickListener { if (!on && !ui.justLift && ui.routineSteps.isEmpty()) home.openFree(fromLift = true) }
        sub = k.place(lift, k.text(14.5f, 400, c.soft), 26f, 122f, 290f, 19f)
        sub2 = k.place(lift, k.text(13f, 400, c.muted), 26f, 141f, 290f, 17f)
        prev = k.place(lift, k.roundIcon(LookIcon.BACK, 42f, "Back one") { binding.btnPrevExercise.performClick() }, 321f, 84f, 42f, 42f)
        next = k.place(lift, k.roundIcon(LookIcon.NEXT, 42f, "Next one") { binding.btnNextExercise.performClick() }, 372f, 84f, 42f, 42f)

        count = k.place(lift, k.text(112f, 800), 22f, 142f, 150f, 116f)
        count.gravity = Gravity.CENTER
        count.setOnClickListener { if (ui.currentStep?.targetSeconds != null) repo.toggleInterval() }
        count.isClickable = false
        countOf = k.place(lift, k.text(15f, 400, c.soft), 22f, 258f, 150f, 20f)
        countOf.gravity = Gravity.CENTER
        countExtra = k.place(lift, k.text(13.5f, 700, c.amber), 22f, 277f, 150f, 17f)
        countExtra.gravity = Gravity.CENTER
        liveGraphs = Graphs(k, 46f, 40f, stacked = true)
        k.place(lift, liveGraphs.view, 176f, 152f, 238f, LookKit.WRAP)
        spotter = k.place(lift, k.pill("Slowing down: add spotter", 12.5f, 12f, 28f) { binding.btnEnableSpotterAlert.performClick() }, 26f, 294f, LookKit.WRAP, 28f)
        spotter.setTextColor(c.amber)

        big = k.place(lift, k.text(54f, 800), 26f, 146f, 210f, 58f)
        big.gravity = Gravity.CENTER_VERTICAL
        big.setOnClickListener {
            if (ui.restSecondsRemaining > 0 && seen.moment == Moment.REST) repo.toggleRestPause()
            else if (ui.currentStep?.targetSeconds != null) repo.toggleInterval()
        }
        bigButtons = k.row(8f).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        cancelAuto = k.roundIcon(LookIcon.CLOSE, 38f, "Don't log this set yet") { repo.cancelAutoComplete() }
        act = k.pill("Skip rest", 14.5f, 17f, 38f, lit = true) {
            if (seen.moment == Moment.REST) {
                restOver.end()
                if (ui.restSecondsRemaining > 0) repo.skipRestTimer()
                refresh()
            } else if (ui.justLift) repo.resetReps() else repo.logCompletedSet()
        }
        bigButtons.addView(cancelAuto, k.lp(38f, 38f))
        bigButtons.addView(act, k.lp(LookKit.WRAP, 38f))
        k.place(lift, bigButtons, 214f, 156f, 200f, 38f)

        card = k.column(6f)
        card.background = k.box(c.over(0.07f), 16f)
        card.setPadding(k.u(14f), k.u(9f), k.u(14f), k.u(9f))
        val top = k.row()
        cardTitle = k.text(13.5f, 700)
        best = k.text(12.5f, 700, c.amber, "★ New best")
        top.addView(cardTitle, k.lp(LookKit.WRAP, LookKit.WRAP))
        top.addView(best, k.lp(LookKit.WRAP, LookKit.WRAP).apply { leftMargin = k.u(9f) })
        top.addView(View(activity), k.lp(0f, 1f, 1f))
        stepper = k.row(4f)
        minus = k.pill("−", 18f, 0f, 32f) { repo.adjustSetReps(-1) }.also { it.contentDescription = "One rep fewer" }
        plus = k.pill("+", 18f, 0f, 32f) { repo.adjustSetReps(+1) }.also { it.contentDescription = "One rep more" }
        stepperText = k.text(13.5f, 600).apply { gravity = Gravity.CENTER }
        stepper.addView(minus, k.lp(44f, 32f))
        stepper.addView(stepperText, k.lp(40f, LookKit.WRAP))
        stepper.addView(plus, k.lp(44f, 32f))
        top.addView(stepper)
        card.addView(top, k.lp(LookKit.MATCH, 32f))
        cardGraphs = Graphs(k, 42f, 42f, stacked = false)
        card.addView(cardGraphs.view, k.lp(LookKit.MATCH, LookKit.WRAP))
        k.place(lift, card, 26f, 206f, 388f, LookKit.WRAP)

        // Which block and round this is, and its moves: while the weight is off, where nothing else needs the room.
        movesLine = k.place(lift, k.text(12.5f, 600, c.soft), 30f, 241f, 380f, 16f)
        moves = k.place(lift, LookMoves(k), 26f, 260f, 388f, 38f)

        // The arm guides' room beside the dial; a tap there shows or hides them, as on the classic cable bars.
        guideTaps = listOf(0f, 356f).map { x ->
            k.place(lift, View(activity), x, 332f, 84f, 236f).also {
                it.contentDescription = "Show or hide the arm guides"
                it.setOnClickListener { binding.leftCableBar.performClick() }
            }
        }
        leftGuide = ArmGuideView(activity)
        rightGuide = ArmGuideView(activity).apply { isLeft = false }
        listOf(leftGuide to 8f, rightGuide to 342f).forEach { (g, x) ->
            g.applyPalette(c.p)
            g.visibility = View.INVISIBLE
            g.availableWidth = k.u(90f)
            k.place(lift, g, x, 328f, 90f, 246f)
        }
        lastGuide?.let { showGuides(it, lastPhase, leftMoving, rightMoving) }

        val row = k.row(10f).apply { gravity = Gravity.CENTER }
        val taps = listOf(binding.btnStepMinusLarge, binding.btnStepMinusSmall, binding.btnStepPlusSmall, binding.btnStepPlusLarge)
        steps = taps.mapIndexed { i, classic ->
            k.pill("", 14.5f, 0f, 37f) {
                if (i == 3 && !on && repo.overloadPillOffered()) repo.applyOverloadSuggestion() else classic.performClick()
            }.also { row.addView(it, k.lp(62f, 37f)) }
        }
        k.place(lift, row, 0f, 574f, LookKit.MATCH, 37f)

        modeBar = Segments(k, "Mode", listOf("standard" to "Standard", "eccentric" to "Eccentric", "chains" to "Chains", "smart_flex" to "Smart Flex"), c.accent, c.onAccent, percent = true) { id ->
            when (id) {
                "standard" -> binding.btnModeStandard
                "eccentric" -> binding.btnModeEccentric
                "chains" -> binding.btnModeChains
                else -> binding.btnModeSmartFlex
            }.performClick()
        }
        k.place(lift, modeBar.view, BAR_X, 622f, BAR_W, 36f)
        addBar = Segments(k, "Add", listOf("spotter" to "Spotter", "burnout" to "Burnout"), c.accent, c.onAccent, outlined = true) { id ->
            (if (id == "spotter") binding.btnModeSpotter else binding.btnModeBurnout).performClick()
        }
        k.place(lift, addBar.view, BAR_X, 664f, BAR_W, 34f)
        attachBar = Segments(k, "Attach", listOf("BAR" to "Bar", "HANDLES" to "Handles", "ROPE" to "Rope", AccessoryCatalog.ANKLE_STRAPS to "Straps"), c.amber, c.onAmber) { id ->
            when (id) {
                "BAR" -> binding.btnAccBar
                "HANDLES" -> binding.btnAccHandles
                "ROPE" -> binding.btnAccRope
                else -> binding.btnAccStraps
            }.performClick()
        }
        k.place(lift, attachBar.view, BAR_X, 706f, BAR_W, 36f)
    }

    // ---------------------------------------------------------------- state

    /** Every flow only this look reads. Runs while the activity is started. */
    fun observe(scope: CoroutineScope) {
        scope.launch { home.observe() }
        // With no frames coming, nothing else would bring the "Weight off" button up
        scope.launch { repo.motorUnreachableFlow.collect { refresh() } }
        scope.launch {
            repo.lighterRepsFlow.collect {
                full = it.fullReps
                lighter = it.text()
                refresh()
            }
        }
        scope.launch { repo.setRepHeldFlow.collect { refresh() } }
        scope.launch { repo.setRepReleaseLogPendingFlow.collect { refresh() } }
        scope.launch {
            LastTimeLine.texts(repo.localDb, repo.uiStateFlow, repo.setsLoggedFlow).collect {
                lastTime = it
                drawTitle()
            }
        }
        scope.launch {
            repo.setsLoggedFlow.collectLatest {
                val session = repo.uiStateFlow.value.sessionState.activeSessionId
                lastSet = try {
                    session?.let { id -> withContext(Dispatchers.IO) { repo.localDb.getSessionWithLogs(id) } }
                        ?.setLogs?.maxByOrNull { log -> log.timestamp }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                drawCard()
                drawMoves()
            }
        }
        scope.launch { repo.liveHeartRateFlow.collect { if (::strip.isInitialized) strip.render() } }
        scope.launch { app.mediaStageController.stateFlow.collect { if (::strip.isInitialized) strip.render() } }
        scope.launch { app.deviceVolume.state.collect { if (::strip.isInitialized) strip.render() } }
        scope.launch { repo.engageRequestFlow.collect { closeMenu() } }
    }

    internal fun launch(block: suspend CoroutineScope.() -> Unit) = activity.lifecycleScope.launch(block = block)

    fun onVoiceChanged() {
        if (::strip.isInitialized) strip.render()
    }

    fun onState(next: KioskUiState) {
        if (next.activeUser?.id != ui.activeUser?.id || next.activeExercise?.id != ui.activeExercise?.id) dial.dropDrag()
        ui = next
        if (paletteShown == null) return
        val open = next.sessionState.activeSessionId != null || next.routineSteps.isNotEmpty()
        place.onWorkout(open)
        if (!started) {
            started = true
            // Coming back to this screen, or into a workout already open: no need to ask who it is.
            if (open || loggedIn) place.logIn()
        }
        if (loggingIn != null && loggingIn == next.activeUser?.id) finishLogIn()
        loggedIn = place.chosen != LookScreen.WHO
        val user = next.activeUser?.id
        if (user != dataUser) {
            dataUser = user
            showData = user != null && app.prefs.lookShowsData(user)
        }
        dial.setOffTonal(
            OffTonal.dialTarget(next.activeExercise, next.currentStep, next.activeExercise?.let { repo.shownAttachmentFor(it, next) }, next.activeUnit, next.activeAutoAdjustSetting)
        )
        readRoutine()
        drawHeader()
        drawTitle()
        drawBig()
        drawSteps()
        drawClip()
        home.render()
        strip.render()
        refresh()
        drawMoves()
    }

    /** Every telemetry frame (30 Hz): allocates nothing unless something on screen changed. */
    fun onTelemetry(f: TelemetryFrame) {
        if (paletteShown == null) return
        setOn(f.weightEnabled || repo.isWeightCurrentlyEngaged())
        val bar = ui.activeBarMove
        dial.update(on, f.targetWeightLb, if (f.weightEnabled) f.appliedResistanceLb else f.targetWeightLb, ui.activeUnit, bar, ui.weightLimits)
        if (f !== lastFrame) {
            lastFrame = f
            if (on) {
                trace.add(f.leftCable.position, f.rightCable.position, f.leftCable.velocity, f.rightCable.velocity, f.repCount)
                if (showData) liveGraphs.show(trace)
            }
        }
        refresh()
    }

    fun onVbt(vbt: VbtMetrics) {
        dial.setBalance(if (showsBalance(ui.activeExercise)) (vbt.symmetry.puckPercent - 50f) / 44f else Float.NaN)
    }

    fun setMotorUnknown(unknown: Boolean) {
        dial.setUnknown(unknown)
        refresh()
    }

    /** The weight by any telemetry, also between frames ([com.swonal.kiosk.ui.MainActivity]'s own check). */
    fun setOn(next: Boolean) {
        if (next == on) return
        on = next
        place.onWeight(next)
        frame.removeCallbacks(weightStays)
        if (place.waiting) frame.postDelayed(weightStays, LookPlace.BLIP_MS)
        if (next) {
            closeMenu()
            if (!place.waiting) dialCameUp()
            if (repo.setRepCountFlow.value == 0) trace.reset()
            traceOfSet = true
        } else {
            cardGraphs.show(trace)
        }
        if (paletteShown != null) refresh()
    }

    private fun dialCameUp() {
        if (place.shown != LookScreen.LIFT) return
        closeMenu()
        loggingIn = null
    }

    fun onSleep() {
        closeMenu()
        loggingIn = null
        place.logOut()
        leave()
    }

    /** "Who's lifting?" is up: a routine is put aside for its lifter, and the next one starts at the lowest weight. */
    private fun leave() {
        loggedIn = place.chosen != LookScreen.WHO
        if (!loggedIn) {
            if (ui.routineSteps.isNotEmpty()) repo.holdWorkout() else repo.startLowForNextLifter()
        }
        refresh()
    }

    private fun refresh() {
        if (paletteShown == null || !started) return
        val f = repo.telemetryFlow.value
        val timed = ui.currentStep?.targetSeconds != null
        val held = repo.setRepHeldFlow.value || repo.setRepCountFlow.value > 0
        if (!on && !held) traceOfSet = false
        val off = repo.offTonalShown(ui)
        if (on || held || ui.sessionState.activeSessionId == null) restOver.end()
        over = restOver.see(ui.restSecondsRemaining, android.os.SystemClock.elapsedRealtime())
        frame.removeCallbacks(overTick)
        if (over >= 0) frame.postDelayed(overTick, 1_000L)
        val moment = when {
            on -> Moment.ON
            held -> Moment.SET
            ui.restSecondsRemaining > 0 -> Moment.REST
            // A timed step or one off the Tonal needs its own buttons as soon as the rest is up.
            off || timed -> Moment.SET
            over >= 0 -> Moment.REST
            else -> Moment.READY
        }
        val b = RepAdjustPolicy.buttons(
            ui.authRequired || ui.authChecking, on, repo.setRepCountFlow.value, repo.setRepHeldFlow.value, repo.setRepReleaseLogPendingFlow.value, off
        )
        val auto = ui.autoCompleteCountdown?.takeIf { ui.hardwareConnected }?.secondsRemaining(AutoCompleteSetTimer.nowMs()) ?: -1
        val offered = !on && repo.overloadPillOffered(ui, f)
        val slow = on && binding.btnEnableSpotterAlert.visibility == View.VISIBLE
        val s = seen
        // A last frame that read off says nothing once the motor stopped answering
        val confirmedOff = repo.isWeightConfirmedOff() && !repo.motorUnreachableFlow.value
        if (confirmedOff) place.onConfirmedOff()
        val screen = place.shown
        if ((place.chosen == LookScreen.LIFT) != dialChosen) {
            dialChosen = !dialChosen
            onScreenChanged?.invoke()
        }
        val offPillShown = place.offButton(confirmedOff, android.os.SystemClock.uptimeMillis())
        // With no frames coming, nothing else would show it once its time is up
        if (confirmedOff == offCheckPosted) {
            offCheckPosted = !confirmedOff
            frame.removeCallbacks(offCheck)
            if (offCheckPosted) frame.postDelayed(offCheck, LookPlace.OFF_BUTTON_MS)
        }
        if ((offPill.visibility == View.VISIBLE) != offPillShown) offPill.visibility = if (offPillShown) View.VISIBLE else View.GONE
        if (s.screen == screen && s.moment == moment && s.on == on && s.reps == full && s.lighter == lighter && s.minus == b.minus && s.plus == b.plus &&
            s.auto == auto && s.offered == offered && s.mode == f.profileMode && s.pct == f.modifierPct && s.accessory == f.accessory && s.spotter == slow && s.over == over
        ) return
        val now = Seen(moment, on, full, lighter, b.minus, b.plus, auto, offered, f.profileMode, f.modifierPct, f.accessory, slow, screen, over)
        seen = now
        if (now.screen != s.screen) {
            drawScreen(screen)
            onScreenChanged?.invoke()
        }
        if (now.mode != s.mode || now.pct != s.pct || now.on != s.on) drawModes(f)
        if (now.accessory != s.accessory || now.on != s.on) {
            attachBar.select(setOf(f.accessory.uppercase(Locale.US)))
            attachBar.enable(!on)
        }
        if (now.offered != s.offered) drawSteps()
        drawMoment()
    }

    internal fun go(screen: LookScreen) {
        closeMenu()
        loggingIn = null
        place.go(screen)
        loggedIn = place.chosen != LookScreen.WHO
        refresh()
    }

    internal fun logIn(userId: String?) {
        // Logging in alone ends turns left over from before; an open workout keeps them.
        if (ui.sessionState.partnerModeEnabled && ui.sessionState.activeSessionId == null && ui.routineSteps.isEmpty()) {
            repo.setPartnerMode(false)
        }
        if (userId != null && userId != ui.activeUser?.id) {
            loggingIn = userId
            repo.logInAs(userId)
            return
        }
        repo.startLowForNextLifter()
        finishLogIn()
        refresh()
    }

    private fun finishLogIn() {
        loggingIn = null
        place.logIn()
        loggedIn = true
    }

    internal fun logOut() {
        closeMenu()
        loggingIn = null
        place.logOut()
        leave()
    }

    // ---------------------------------------------------------------- drawing

    private fun drawScreen(screen: LookScreen) {
        val lifting = screen == LookScreen.LIFT
        lift.visibility = if (lifting) View.VISIBLE else View.GONE
        noteAnchor.visibility = lift.visibility
        dial.visibility = if (lifting) View.VISIBLE else View.GONE
        drawClip()
        clip.translationX = if (lifting) 0f else -kit.u(44f).toFloat()
        // Home has no text up there, so the clip fills the space.
        val size = if (lifting) 1f else 234f / 186f
        clip.scaleX = size
        clip.scaleY = size
        closeMenu()
        home.showScreen(screen)
        drawHeader()
    }

    private fun drawClip() {
        val behind = place.shown == LookScreen.LIFT || place.shown == LookScreen.HOME
        val shown = behind && ui.showDemoPip && !ui.activeExercise?.mediaUrl.isNullOrBlank()
        clip.visibility = if (shown) View.VISIBLE else View.GONE
    }

    private fun drawHeader() {
        val k = kit
        val c = k.c
        header.removeAllViews()
        val screen = place.shown
        val user = ui.activeUser
        if (screen != LookScreen.WHO && screen != LookScreen.SHARE && user != null) {
            val who = k.row(10f)
            who.addView(k.avatar(user.name, ColorMath.parseHexColor(user.accentColor, c.accent), 36f), k.lp(36f, 36f))
            val turns = ui.sessionState.partnerModeEnabled && screen == LookScreen.LIFT
            who.addView(k.text(16f, 700, c.text, if (turns) "${user.name}'s turn" else user.name), k.lp(LookKit.WRAP, LookKit.WRAP))
            k.tap(who) { if (!on) openLifters() }
            k.place(header, who, 26f, 22f, 150f, 40f)
        }
        val row = k.row(8f).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        when (screen) {
            LookScreen.LIFT -> {
                val name = k.pill((ui.activeTemplateName ?: if (ui.justLift) "Just Lift" else "Free Lift"), 13.5f, 14f, 36f) { openWorkoutMenu() }
                name.maxWidth = k.u(130f)
                row.addView(name, k.lp(LookKit.WRAP, 36f))
                off(name)
                row.addView(k.roundIcon(LookIcon.DATA, 36f, if (showData) "Hide data" else "Show data") { toggleData() }.also {
                    if (showData) {
                        it.set(LookIcon.DATA, c.accentInk)
                        it.background = k.box(ColorMath.withAlpha(c.accent, 0.18f), 18f, c.accent, 1.2f)
                    }
                }, k.lp(36f, 36f))
            }
            LookScreen.HOME -> row.addView(k.pill("Log out", 13.5f, 16f, 36f) { logOut() }, k.lp(LookKit.WRAP, 36f))
            LookScreen.FREE, LookScreen.SHARE -> row.addView(k.pill("Back", 13.5f, 16f, 36f) { go(backFrom(screen)) }, k.lp(LookKit.WRAP, 36f))
            LookScreen.WHO -> Unit
        }
        row.addView(k.roundIcon(LookIcon.SLIDERS, 36f, "Settings") { openSettingsMenu() }.also { off(it) }, k.lp(36f, 36f))
        k.place(header, row, 176f, 22f, 238f, 40f)
    }

    private fun backFrom(screen: LookScreen) = if (screen == LookScreen.SHARE && home.shareFromWho) LookScreen.WHO else if (screen == LookScreen.FREE && home.freeFromLift || ui.routineSteps.isNotEmpty()) LookScreen.LIFT else LookScreen.HOME

    /** Dims and disables what can't be used while the weight is on; a refused handle press is too short to dim for. */
    private fun off(v: View) {
        v.isEnabled = !on
        v.alpha = if (on && !place.waiting) 0.3f else 1f
    }

    private fun toggleData() {
        showData = !showData
        dataUser?.let { app.prefs.setLookShowsData(it, showData) }
        drawHeader()
        drawMoment()
    }

    private fun drawTitle() {
        if (paletteShown == null || !::title.isInitialized) return
        val ex = ui.activeExercise
        val step = ui.currentStep
        val rest = seen.moment == Moment.REST
        val sides = SidesLabel.sidesOf(ex)
        title.text = if (rest) "Rest" else ex?.name ?: if (ui.justLift) "Just Lift" else "Pick an exercise"
        title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, kit.s * if (title.text.length > 20) 20f else if (title.text.length > 15) 24f else 29f)
        val line = when {
            step != null -> SidesLabel.setLine(step, sides).replace(" • Target ", " · ").replace(" • ", " · ")
            ex != null -> "Free Lift · tap the name for another"
            ui.justLift -> "Nothing is saved"
            else -> "Tap here to choose"
        }
        sub.text = if (rest && ex != null) "Next: ${ex.name}" + (step?.let { ", set ${it.setNumber} of ${it.totalSetsInItem}" } ?: "") else line
        sub2.text = if (on || rest || seen.moment == Moment.SET) "" else lastTime.orEmpty()
        val below = !on && (rest || seen.moment == Moment.SET)
        if (below) routine?.let { sub2.text = it.lookLine }
        // Clear of the big timer or count under them
        sub.translationY = if (below) -kit.u(4f).toFloat() else 0f
        sub2.translationY = if (below) -kit.u(6f).toFloat() else 0f
        progress.set(ui.currentStepIdx, ui.routineSteps)
    }

    /** The routine's progress, as the classic screen's card has it: read again only when the routine or its sets change. */
    private fun readRoutine() {
        val mode = ui.workoutLayout.modeOf(WorkoutCard.PROGRESS)
        val steps = ui.routineSteps
        routine = if (steps.isEmpty() || mode == CardMode.HIDDEN) null
        else RoutineProgress.from(steps, ui.currentStepIdx, ui.activeSessionSets?.let { RoutineProgress.loggedStepIndices(steps, it) })
        val r = routine ?: return
        movesLine.text = r.lookLine
        moves.show(r, r.moves.map { m -> ui.exercises.firstOrNull { it.id == m.exerciseId }?.name ?: "Unknown move" })
    }

    /** After [drawCard]: its graphs take the moves' room. */
    private fun drawMoves() {
        if (!::moves.isInitialized) return
        val r = routine
        val ready = seen.moment == Moment.READY
        // The last set's graphs reach down to the dial: the line under the title says it alone then.
        val graphs = card.visibility == View.VISIBLE && cardGraphs.view.visibility == View.VISIBLE
        val room = r != null && !on && !graphs
        val full = room && ui.workoutLayout.modeOf(WorkoutCard.PROGRESS) == CardMode.SHOWN
        moves.visibility = if (full) View.VISIBLE else View.GONE
        movesLine.visibility = if (room && ready) View.VISIBLE else View.GONE
        movesLine.translationY = if (full) 0f else kit.u(38f).toFloat()
    }

    private fun drawBig() {
        if (!::big.isInitialized) return
        val step = ui.currentStep
        val timer = step?.targetSeconds?.let { target -> Units.formatCountdown(ui.intervalSeconds ?: target) }
        when (seen.moment) {
            Moment.REST -> big.text = if (over >= 0) "+" + Units.formatCountdown(over) else Units.formatCountdown(ui.restSecondsRemaining)
            Moment.SET -> big.text = timer ?: if (full == 1) "1 rep" else "$full reps"
            else -> Unit
        }
        big.setTextColor(if (seen.moment == Moment.REST && over >= 0) kit.c.amber else kit.c.text)
        big.alpha = if (seen.moment == Moment.REST && ui.restPaused || seen.moment == Moment.SET && ui.intervalPaused) 0.5f else 1f
        big.contentDescription = when {
            seen.moment == Moment.REST && over >= 0 -> "${Units.formatCountdown(over)} over the planned rest"
            seen.moment == Moment.REST -> "${big.text} of rest left. Tap to ${if (ui.restPaused) "go on" else "pause"}"
            timer != null -> "$timer. Tap to start or pause"
            else -> "$full reps"
        }
        if (on) {
            count.text = timer ?: "$full"
            count.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, kit.s * if (timer != null) 50f else 112f)
            count.isClickable = timer != null
            countOf.text = when {
                timer != null -> if (ui.intervalPaused) "paused" else "left"
                step != null -> "of ${step.targetReps} reps"
                else -> if (full == 1) "rep" else "reps"
            }
        }
    }

    private fun drawMoment() {
        val s = seen
        val lifting = s.on
        val below = s.moment == Moment.REST || s.moment == Moment.SET
        fun show(v: View, yes: Boolean) {
            v.visibility = if (yes) View.VISIBLE else View.GONE
        }
        listOf(count, countOf).forEach { show(it, lifting) }
        countExtra.text = lighter
        show(countExtra, lifting && lighter.isNotEmpty())
        show(liveGraphs.view, lifting && showData)
        show(spotter, s.spotter)
        listOf(big, bigButtons).forEach { show(it, below) }
        listOf(prev, next).forEach {
            show(it, !ui.justLift)
            off(it)
        }
        guideTaps.forEach { it.isClickable = !lifting }
        show(cancelAuto, s.moment == Moment.SET && s.auto >= 0)
        act.text = if (s.moment == Moment.REST) (if (s.over >= 0) "Done" else "Skip rest") else if (ui.justLift) "Start over" else if (s.auto >= 0) "Logging in ${s.auto}" else "Log set"
        minus.isEnabled = s.minus
        plus.isEnabled = s.plus
        minus.setTextColor(if (s.minus) kit.c.text else ColorMath.withAlpha(kit.c.muted, 0.4f))
        plus.setTextColor(if (s.plus) kit.c.text else ColorMath.withAlpha(kit.c.muted, 0.4f))
        clip.alpha = when {
            !lifting && !below -> 1f
            lifting -> if (showData) 0.26f else 0.72f
            else -> if (showData) 0.2f else 0.4f
        }
        if (lifting && showData) liveGraphs.show(trace)
        drawTitle()
        drawBig()
        drawCard()
        drawMoves()
        if (s.on != lastHeaderOn) {
            lastHeaderOn = s.on
            drawHeader()
        }
    }

    private var lastHeaderOn = false

    private fun drawCard() {
        if (!::card.isInitialized) return
        val s = seen
        // Never one of a workout before this one
        val last = lastSet?.takeIf { it.sessionId == ui.sessionState.activeSessionId }
        val rest = s.moment == Moment.REST
        val shown = rest && last != null || s.moment == Moment.SET
        card.visibility = if (shown) View.VISIBLE else View.GONE
        if (!shown) return
        stepper.visibility = if (rest) View.GONE else View.VISIBLE
        stepperText.text = "$full"
        cardTitle.text = if (rest && last != null) {
            val ex = ui.exercises.firstOrNull { it.id == last.exerciseId }
            val bar = BarWeight.isBarMove(ex)
            "Last set: ${last.repsCompleted} × ${BarWeight.compact(last.weightLb, ui.activeUnit, bar)} ${ui.activeUnit.lowercase(Locale.US)}"
        } else "This set"
        best.visibility = if (rest && !ui.lastPrBanner.isNullOrBlank()) View.VISIBLE else View.GONE
        cardGraphs.view.visibility = if (showData && trace.size > 1 && (rest || traceOfSet)) View.VISIBLE else View.GONE
        cardGraphs.show(trace)
    }

    private fun drawSteps() {
        if (!::steps.isInitialized) return
        val kg = Units.isKg(ui.activeUnit)
        val labels = if (kg) KG_STEPS else LB_STEPS
        val c = kit.c
        steps.forEachIndexed { i, v ->
            val ready = i == 3 && seen.offered
            val bump = if (ready) ui.overloadSuggestion?.let { BarWeight.compact(it.recommendedBumpLb, ui.activeUnit, ui.activeBarMove) } else null
            v.text = if (bump != null) "+$bump ready" else labels[i]
            v.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, kit.s * if (bump != null) 11.5f else 14.5f)
            v.setTextColor(if (bump != null) c.accentInk else c.text)
            v.background = if (bump != null) kit.box(ColorMath.withAlpha(c.accent, 0.18f), 18.5f, c.accent, 1.2f) else kit.box(c.over(0.08f), 18.5f)
        }
    }

    private fun drawModes(f: TelemetryFrame) {
        val mode = f.profileMode.lowercase(Locale.US)
        val part = ModeCombos.weightPart(mode)
        val pct = if (Units.modeSupportsModifier(part)) Units.effectiveModifierPct(mode, f.modifierPct) else null
        modeBar.select(setOf(part), pct)
        addBar.select(setOfNotNull(ModeCombos.assistPart(mode)))
    }

    private var lastGuide: ArmGuideState? = null
    private var lastPhase = ArmGuideVisibility.Phase.HIDDEN
    private var leftMoving = false
    private var rightMoving = false

    fun showGuides(guide: ArmGuideState?, phase: ArmGuideVisibility.Phase, leftMoving: Boolean, rightMoving: Boolean) {
        lastGuide = guide
        lastPhase = phase
        this.leftMoving = leftMoving
        this.rightMoving = rightMoving
        if (paletteShown == null) return
        if (guide != null) {
            leftGuide.update(guide, leftMoving)
            rightGuide.update(guide, rightMoving)
        }
        leftGuide.show(phase)
        rightGuide.show(phase)
    }

    // ---------------------------------------------------------------- menus

    internal fun closeMenu() {
        val m = menu ?: return
        menu = null
        frame.removeView(m)
        scrim.visibility = View.GONE
    }

    /** Opens under the top bar and ends above the dial. */
    internal fun openMenu(width: Float, left: Float = LookKit.W - 26f - width, fill: (LinearLayout) -> Unit) {
        val was = menu
        closeMenu()
        if (was != null && was.tag == width) return
        if (repo.isWeightCurrentlyEngaged() || ui.authRequired) return
        val k = kit
        val box = k.column()
        box.tag = width
        box.background = k.box(k.c.menu, 17f, k.c.over(0.12f), 0.8f)
        box.elevation = k.u(8f).toFloat()
        box.isClickable = true
        box.setPadding(k.u(6f), k.u(5f), k.u(6f), k.u(5f))
        fill(box)
        scrim.visibility = View.VISIBLE
        k.place(frame, box, left, 64f, width, LookKit.WRAP)
        menu = box
    }

    internal fun item(box: LinearLayout, label: String, icon: String? = null, note: String? = null, lit: Boolean = false, onTap: () -> Unit) {
        val k = kit
        val c = k.c
        val row = k.row(11f)
        row.setPadding(k.u(10f), 0, k.u(10f), 0)
        if (lit) row.background = k.box(c.accent, 12f)
        if (icon != null) row.addView(LookIcon(activity, icon, c.soft), k.lp(17f, 17f))
        val words = k.column(1f)
        words.addView(k.text(14.5f, 600, if (lit) c.onAccent else c.text, label))
        if (note != null) words.addView(k.text(11.5f, 400, if (lit) c.onAccent else c.muted, note))
        row.addView(words, k.lp(0f, LookKit.WRAP, 1f))
        k.tap(row) {
            closeMenu()
            onTap()
        }
        box.addView(row, k.lp(LookKit.MATCH, if (note != null) 43f else if (icon != null) 31f else 38f))
    }

    private fun openSettingsMenu() = openMenu(218f) { box ->
        if (place.shown != LookScreen.WHO) {
            item(box, "Calendar", LookIcon.CALENDAR) { binding.btnCalendar.performClick() }
            item(box, "History and awards", LookIcon.CUP) { binding.btnHistory.performClick() }
            val sharing = ui.sessionState.partnerModeEnabled
            item(box, if (sharing) "Stop taking turns" else "Take turns", LookIcon.ADD_PERSON) {
                if (sharing) repo.setPartnerMode(false) else home.startSharing()
            }
            item(box, "Friends", LookIcon.PEOPLE) { binding.btnSwocial.performClick() }
        }
        item(box, "Phone", LookIcon.PHONE) { binding.btnCompanionQr.performClick() }
        item(box, "Screen and power", LookIcon.MOON) { binding.btnQuickPrefs.performClick() }
        item(box, "All settings", LookIcon.SLIDERS) { home.openAppSettings() }
        val k = kit
        val live = ui.hardwareConnected && !repo.motorUnreachableFlow.value
        val row = k.row(9f)
        row.setPadding(k.u(14f), 0, k.u(10f), 0)
        row.addView(View(activity).apply { background = k.box(if (live) k.c.good else k.c.p.warningText, 4.5f) }, k.lp(9f, 9f))
        row.addView(k.text(12.5f, 400, k.c.soft, if (live) "Machine connected" else "Machine not answering"))
        k.tap(row) {
            closeMenu()
            binding.btnHardwareStatus.performClick()
        }
        box.addView(row, k.lp(LookKit.MATCH, 30f))
    }

    private fun openWorkoutMenu() = openMenu(262f) { box ->
        val step = ui.currentStep
        item(box, "Keep lifting", note = ui.activeExercise?.let { "Back to ${it.name}" }, lit = true) {}
        if (step == null) item(box, if (ui.justLift) "Pick an exercise" else "Another exercise") { home.openFree(fromLift = true) }
        if (!ui.justLift) item(box, "Log a set by hand") { repo.logCompletedSet() }
        val open = ui.sessionState.activeSessionId != null || ui.routineSteps.isNotEmpty()
        if (open) {
            item(box, "Step away", note = if (ui.routineSteps.isEmpty()) "Logs you out" else "Pauses it. Resume when you're back") { logOut() }
            if (ui.sessionState.activeSessionId != null) {
                item(box, "End workout", note = "Keeps the sets you did") { if (step != null) confirmEnd() else repo.finishWorkout() }
                item(box, "End without saving", note = "Removes the sets you did") { confirmDiscard() }
            }
        } else {
            item(box, "Home") { go(LookScreen.HOME) }
        }
    }

    /** Ending a routine early is asked about each time. */
    private fun confirmEnd() = openMenu(263f) { box ->
        val k = kit
        val total = ui.routineSteps.size
        val left = total - ui.currentStepIdx
        val words = k.column(4f)
        words.setPadding(k.u(10f), k.u(7f), k.u(10f), k.u(9f))
        words.addView(k.text(15.5f, 700, k.c.text, "End early?"))
        val program = home.programTemplateName != null && home.programTemplateName == ui.activeTemplateName
        words.addView(k.text(12.5f, 400, k.c.soft, "$left of $total sets are left. " + if (program) "Your program counts this day as done and moves on." else "The sets you did are saved.").apply { maxLines = 3 })
        box.addView(words, k.lp(LookKit.MATCH, LookKit.WRAP))
        item(box, "Keep lifting", lit = true) {}
        item(box, "End and save") { repo.finishWorkout() }
        item(box, "End without saving", note = if (program) "Your program stays on this day" else "Removes the sets you did") { confirmDiscard() }
    }

    /** Asked once more: the sets can't be brought back. */
    private fun confirmDiscard() = openMenu(263f) { box ->
        val k = kit
        val words = k.column(4f)
        words.setPadding(k.u(10f), k.u(7f), k.u(10f), k.u(9f))
        words.addView(k.text(15.5f, 700, k.c.text, "End without saving?"))
        val everyone = if (ui.sessionState.partnerModeEnabled) "Everyone's sets in this workout are" else "Every set in this workout is"
        words.addView(k.text(12.5f, 400, k.c.soft, "$everyone removed. You can't get them back.").apply { maxLines = 3 })
        box.addView(words, k.lp(LookKit.MATCH, LookKit.WRAP))
        item(box, "Keep lifting", lit = true) {}
        item(box, "Don't save it") { repo.discardWorkout() }
    }

    /** Done with a paused workout without going back to it. */
    internal fun askEndPaused(held: com.swonal.kiosk.model.HeldWorkout) = openMenu(263f) { box ->
        val k = kit
        val words = k.column(4f)
        words.setPadding(k.u(10f), k.u(7f), k.u(10f), k.u(9f))
        words.addView(k.text(15.5f, 700, k.c.text, "End ${held.name}?"))
        box.addView(words, k.lp(LookKit.MATCH, LookKit.WRAP))
        item(box, "Keep it paused", lit = true) {}
        item(box, "End and save", note = "Keeps the sets you did") { repo.endHeldWorkout(held, save = true) }
        item(box, "End without saving", note = "Removes them. You can't get them back") { repo.endHeldWorkout(held, save = false) }
    }

    /** Someone else from the lifting screen: a routine is its lifter's, so it is put aside first, unless they take turns. */
    private fun takeOver(id: String) {
        if (ui.routineSteps.isNotEmpty() && !ui.sessionState.partnerModeEnabled) {
            logOut()
            logIn(id)
        } else {
            repo.logInAs(id)
        }
    }

    private fun openLifters() = openMenu(200f, left = 26f) { box ->
        ui.users.take(MENU_LIFTERS).forEach { u ->
            item(box, u.name, note = if (u.id == ui.activeUser?.id) "Lifting now" else null) { if (u.id != ui.activeUser?.id) takeOver(u.id) }
        }
        item(box, "Log out") { logOut() }
    }

    internal enum class Moment { READY, ON, SET, REST }

    /** Range and speed, side by side or one above the other. */
    private class Graphs(k: LookKit, rangeH: Float, speedH: Float, stacked: Boolean) {
        private val range = LookGraphView(k.ctx, k.s, speed = false, c = k.c)
        private val speed = LookGraphView(k.ctx, k.s, speed = true, c = k.c)
        val view: LinearLayout = (if (stacked) k.column(11f) else k.row(14f)).apply {
            addView(part(k, "Range", range, rangeH, key = true), if (stacked) k.lp(LookKit.MATCH, LookKit.WRAP) else k.lp(0f, LookKit.WRAP, 1f))
            addView(part(k, "Lifting speed", speed, speedH, key = false), if (stacked) k.lp(LookKit.MATCH, LookKit.WRAP) else k.lp(0f, LookKit.WRAP, 1f))
        }

        private fun part(k: LookKit, name: String, graph: View, h: Float, key: Boolean): View = k.column(4f).apply {
            val head = k.row(5f)
            head.addView(k.text(11.5f, 700, k.c.text, name), k.lp(0f, LookKit.WRAP, 1f))
            if (key) listOf("L" to k.c.left, "R" to k.c.right).forEach { (side, color) ->
                head.addView(View(k.ctx).apply { background = k.box(color, 3.5f) }, k.lp(7f, 7f))
                head.addView(k.text(11.5f, 600, k.c.soft, side))
            }
            addView(head, k.lp(LookKit.MATCH, LookKit.WRAP))
            addView(graph, k.lp(LookKit.MATCH, h))
        }

        fun show(t: SetTrace) {
            range.show(t)
            speed.show(t)
        }
    }

    /** One of the bars under the dial: a word, then its choices. The bar never moves; the chosen one can widen for its %. */
    private inner class Segments(
        private val k: LookKit, word: String, private val choices: List<Pair<String, String>>, private val fill: Int, private val ink: Int,
        private val percent: Boolean = false, private val outlined: Boolean = false, private val onPick: (String) -> Unit
    ) {
        private val holder = k.row(if (outlined) 8f else 0f)
        private val value = k.text(12.5f, 700, ink).apply { gravity = Gravity.CENTER }
        private val wide = k.row().apply {
            background = k.box(fill, 11f)
            addView(sign("−", "Less") { binding.btnModifierMinus.performClick() }, k.lp(28f, LookKit.MATCH))
            addView(value, k.lp(0f, LookKit.WRAP, 1f))
            addView(sign("+", "More") { binding.btnModifierPlus.performClick() }, k.lp(28f, LookKit.MATCH))
        }
        private val buttons = choices.map { (id, label) ->
            k.tap(k.text(12.5f, 600, k.c.soft, label).apply { gravity = Gravity.CENTER }) { onPick(id) }
        }
        val view: LinearLayout = k.row().apply {
            addView(k.text(12.5f, 400, k.c.muted, word), k.lp(46f, LookKit.WRAP))
            if (!outlined) {
                holder.background = k.box(k.c.over(0.06f), 13f)
                holder.setPadding(k.u(2f), k.u(2f), k.u(2f), k.u(2f))
            }
            addView(holder, k.lp(0f, LookKit.MATCH, 1f))
        }
        private var picked: Set<String> = emptySet()
        private var pct: Int? = null

        init {
            draw()
        }

        private fun sign(s: String, label: String, onTap: () -> Unit) =
            k.tap(k.text(18f, 700, ink, s).apply { gravity = Gravity.CENTER; contentDescription = label }, onTap)

        fun select(next: Set<String>, nextPct: Int? = null) {
            if (next == picked && nextPct == pct) return
            // Only the number moved: the buttons being pressed stay where they are.
            val sameShape = next == picked && (nextPct == null) == (pct == null)
            picked = next
            pct = nextPct
            if (sameShape) drawValue() else draw()
        }

        fun enable(yes: Boolean) {
            view.alpha = if (yes) 1f else 0.38f
            buttons.forEach { it.isEnabled = yes }
        }

        private fun drawValue() {
            val label = choices.firstOrNull { it.first in picked }?.second.orEmpty()
            value.text = "$label $pct%"
        }

        private fun draw() {
            holder.removeAllViews()
            choices.forEachIndexed { i, (id, label) ->
                val chosen = id in picked
                if (chosen && percent && pct != null) {
                    drawValue()
                    holder.addView(wide, k.lp(if (label.length > 8) 146f else 132f, LookKit.MATCH))
                    return@forEachIndexed
                }
                val b = buttons[i]
                b.isSelected = chosen
                if (outlined) {
                    b.text = if (chosen) "✓ $label" else "+ $label"
                    b.setTextColor(if (chosen) k.c.accentInk else k.c.soft)
                    b.background = if (chosen) k.box(ColorMath.withAlpha(fill, 0.18f), 17f, fill, 1.2f) else k.box(Color.TRANSPARENT, 17f, k.c.over(0.18f), 0.8f)
                } else {
                    b.setTextColor(if (chosen) ink else k.c.soft)
                    b.background = k.box(if (chosen) fill else Color.TRANSPARENT, 11f)
                }
                holder.addView(b, k.lp(0f, LookKit.MATCH, if (outlined) 1f else label.length.coerceAtLeast(5).toFloat()))
            }
        }
    }

    companion object {
        /** The dial's centre: a line only its size and nothing else may ever depend on. */
        private const val DIAL_Y = 444f
        private const val NOTICE_SCALE = 1.5f
        private const val BAR_X = 28f
        private const val BAR_W = 384f
        private const val MENU_LIFTERS = 5
        private val LB_STEPS = listOf("−5", "−1", "+1", "+5")
        private val KG_STEPS = listOf("−2.5", "−0.5", "+0.5", "+2.5")

        /** Kept for the process, so a redrawn activity (a theme change) doesn't ask who's lifting again. */
        private var loggedIn = false
    }
}

/** A thin line per set of the routine: done, now, to come. */
internal class LookProgress(ctx: android.content.Context, private val k: LookKit) : View(ctx) {
    private var at = 0
    private var steps: List<RoutineStep> = emptyList()
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val rect = android.graphics.RectF()

    fun set(index: Int, next: List<RoutineStep>) {
        if (index == at && next == steps) return
        at = index
        steps = next
        contentDescription = if (next.isNotEmpty()) "Set ${index + 1} of ${next.size} in this workout" else null
        invalidate()
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        val of = steps.size
        if (of == 0) return
        // Wider between blocks, so the bar shows how the workout is divided
        var gap = k.s * if (of > 24) 1.5f else 3f
        var blockGap = k.s * if (of > 24) 6f else 9f
        val blocks = (1 until of).count { steps[it].blockIndex != steps[it - 1].blockIndex }
        // A very long workout: the gaps never take more than half the bar
        val squeeze = min(1f, width / 2f / (gap * (of - 1 - blocks) + blockGap * blocks).coerceAtLeast(1f))
        gap *= squeeze
        blockGap *= squeeze
        val w = (width - gap * (of - 1 - blocks) - blockGap * blocks) / of
        var x = 0f
        for (i in 0 until of) {
            if (i > 0) x += w + if (steps[i].blockIndex != steps[i - 1].blockIndex) blockGap else gap
            paint.color = if (i < at) k.c.accent else if (i == at) ColorMath.withAlpha(k.c.accent, 0.5f) else k.c.over(0.14f)
            rect.set(x, 0f, x + w, height.toFloat())
            canvas.drawRoundRect(rect, height / 2f, height / 2f, paint)
        }
    }
}

/** The bottom strip: heart rate (with a wearable), music, volume, voice and the agent. */
internal class LookStrip(private val look: WorkoutLook, private val k: LookKit, private val voiceOn: () -> Boolean) {
    private val c = k.c
    private val app = look.app
    private val heart = k.row(5f)
    private val bpm = k.text(14f, 700)
    private val heartIcon = LookIcon(k.ctx, LookIcon.HEART, c.good)
    private val track = k.text(13f, 600)
    private val play = k.tap(LookIcon(k.ctx, LookIcon.PLAY, c.text), { look.binding.btnMusicPlayPause.performClick() })
    private val skip = k.tap(LookIcon(k.ctx, LookIcon.SKIP, c.text), { look.binding.btnMusicNext.performClick() })
    private val speaker = LookIcon(k.ctx, LookIcon.VOLUME, c.soft)
    private val level = LookLevel(k.ctx, k)
    private val mic = k.tap(LookIcon(k.ctx, LookIcon.MIC, c.muted), { look.binding.btnVoiceControl.performClick() })
    private val call = k.tap(LookIcon(k.ctx, LookIcon.CALL, c.soft), { look.binding.btnCallAgent.performClick() })
    private val normal = k.row()
    private val volume = k.row(8f)
    private val seek = SeekBar(k.ctx)
    private val pct = k.text(13f, 700).apply { gravity = Gravity.CENTER }
    private var dragging = false
    private val closeVolume = Runnable { showVolume(false) }
    val view = FrameLayout(k.ctx)

    init {
        view.background = k.box(c.over(0.07f), 16f)
        heart.gravity = Gravity.CENTER
        heart.addView(heartIcon, k.lp(15f, 15f))
        heart.addView(bpm)
        k.tap(heart) { look.binding.btnHeartRatePill.performClick() }
        play.contentDescription = "Play or pause"
        skip.contentDescription = "Next song"
        mic.contentDescription = "Voice control"
        call.contentDescription = "Talk to the agent"
        listOf(play, skip, mic, call).forEach { it.setPadding(k.u(8f), k.u(8f), k.u(8f), k.u(8f)) }
        track.gravity = Gravity.CENTER_VERTICAL or Gravity.END
        k.tap(track) { openMusic() }
        val vol = k.row(5f).apply { gravity = Gravity.CENTER }
        vol.addView(speaker, k.lp(16f, 16f))
        vol.addView(level, k.lp(26f, 4f))
        vol.contentDescription = "Volume"
        k.tap(vol) { if (!app.deviceVolume.state.value.silentHold) showVolume(true) else look.binding.btnDeviceMute.performClick() }
        normal.addView(heart, k.lp(64f, LookKit.MATCH))
        normal.addView(track, k.lp(0f, LookKit.MATCH, 1f))
        normal.addView(play, k.lp(32f, LookKit.MATCH))
        normal.addView(skip, k.lp(32f, LookKit.MATCH))
        normal.addView(vol, k.lp(62f, LookKit.MATCH))
        normal.addView(mic, k.lp(32f, LookKit.MATCH))
        normal.addView(call, k.lp(34f, LookKit.MATCH))
        view.addView(normal, FrameLayout.LayoutParams(-1, -1))

        val mute = LookIcon(k.ctx, LookIcon.VOLUME, c.text)
        mute.setPadding(k.u(8f), k.u(8f), k.u(8f), k.u(8f))
        mute.contentDescription = "Mute"
        k.tap(mute) { look.binding.btnDeviceMute.performClick(); closeIn(3000L) }
        seek.max = 100
        seek.progressTintList = ColorStateList.valueOf(c.accent)
        seek.thumbTintList = ColorStateList.valueOf(c.accent)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                pct.text = "$progress"
                app.deviceVolume.setLevel(DeviceVolumePolicy.indexForPercent(progress, app.deviceVolume.state.value.maxIndex), persist = !dragging)
            }
            override fun onStartTrackingTouch(bar: SeekBar) {
                dragging = true
                view.removeCallbacks(closeVolume)
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                dragging = false
                app.deviceVolume.setLevel(DeviceVolumePolicy.indexForPercent(bar.progress, app.deviceVolume.state.value.maxIndex), persist = true)
                app.soundEngine.play(com.swonal.kiosk.audio.SwonalSoundEngine.Cue.COUNTDOWN_TICK)
                closeIn(2500L)
            }
        })
        volume.addView(mute, k.lp(34f, LookKit.MATCH))
        volume.addView(seek, k.lp(0f, LookKit.MATCH, 1f))
        volume.addView(pct, k.lp(40f, LookKit.WRAP))
        volume.visibility = View.GONE
        view.addView(volume, FrameLayout.LayoutParams(-1, -1))
        render()
    }

    private fun openMusic() {
        val ui = look.ui
        if (!ui.musicError.isNullOrBlank()) look.binding.btnDismissMusicError.performClick()
        if (ui.musicConfigured && !app.mediaStageController.stateFlow.value.isActive) look.binding.btnMusicPicker.performClick()
        else look.binding.btnNativeMedia.performClick()
    }

    private fun closeIn(ms: Long) {
        view.removeCallbacks(closeVolume)
        view.postDelayed(closeVolume, ms)
    }

    private fun showVolume(yes: Boolean) {
        normal.visibility = if (yes) View.INVISIBLE else View.VISIBLE
        volume.visibility = if (yes) View.VISIBLE else View.GONE
        if (yes) closeIn(4000L)
    }

    fun render() {
        val ui = look.ui
        val live = look.repo.liveHeartRateFlow.value?.takeIf { it.userId == null || it.userId == ui.activeUser?.id }
        heart.visibility = if (live == null) View.INVISIBLE else View.VISIBLE
        if (live != null) {
            val color = ColorMath.parseHexColor(HeartRateZones.zoneColorHex(live.zone), c.good)
            heartIcon.set(LookIcon.HEART, color)
            bpm.setTextColor(if (c.dark) color else c.text)
            bpm.text = live.bpm.toString()
        }
        val media = app.mediaStageController.stateFlow.value
        val ms = ui.musicState
        val name = when {
            !ui.musicError.isNullOrBlank() || !media.error.isNullOrBlank() -> "Music stopped"
            media.isActive -> media.currentItem?.title?.ifBlank { media.sourceName } ?: media.sourceName
            ui.musicConfigured && ms.trackName.isNotBlank() -> ms.trackName
            else -> "Music"
        }
        if (track.text.toString() != name) track.text = name
        track.setTextColor(if (name == "Music") c.muted else c.text)
        val loaded = media.isActive || ui.musicConfigured && ms.isConnected && ms.trackName.isNotBlank()
        play.visibility = if (loaded) View.VISIBLE else View.GONE
        skip.visibility = play.visibility
        play.set(if (media.isActive && media.isPlaying || !media.isActive && ms.isPlaying) LookIcon.PAUSE else LookIcon.PLAY)
        val v = app.deviceVolume.state.value
        val shown = if (v.muted || v.silentHold) 0 else DeviceVolumePolicy.percentForIndex(v.savedIndex, v.maxIndex)
        speaker.set(if (shown == 0) LookIcon.MUTE else LookIcon.VOLUME)
        level.set(shown)
        if (!dragging) {
            seek.progress = shown
            pct.text = "$shown"
        }
        mic.set(LookIcon.MIC, if (voiceOn()) c.good else c.muted)
    }
}

internal class LookLevel(ctx: android.content.Context, private val k: LookKit) : View(ctx) {
    private var pct = 0
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val rect = android.graphics.RectF()

    fun set(next: Int) {
        if (next == pct) return
        pct = next
        invalidate()
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        val r = height / 2f
        paint.color = k.c.over(0.16f)
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(rect, r, r, paint)
        paint.color = k.c.soft
        rect.right = width * pct / 100f
        if (pct > 0) canvas.drawRoundRect(rect, r, r, paint)
    }
}
