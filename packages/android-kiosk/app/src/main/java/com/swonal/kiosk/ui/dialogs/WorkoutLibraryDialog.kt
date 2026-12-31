package com.swonal.kiosk.ui.dialogs

import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.FrameLayout
import android.widget.GridView
import com.swonal.kiosk.db.LibraryWorkout
import com.swonal.kiosk.ui.views.ExerciseBrowser
import com.swonal.kiosk.ui.views.AtmosphericBackdropView
import com.swonal.kiosk.ui.views.WorkoutBrowser
import com.swonal.kiosk.ui.views.WorkoutCard
import com.swonal.kiosk.ui.views.MovementPreview
import com.swonal.kiosk.ui.views.PreviewMove
import com.swonal.kiosk.ui.MainActivity
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import android.widget.Toast
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.lifecycleScope
import com.swonal.kiosk.R
import com.swonal.kiosk.ui.ProgramWeekView
import com.swonal.kiosk.db.ProgramRun
import com.swonal.kiosk.db.ShelfEdit
import com.swonal.kiosk.db.ProgramShelf
import com.swonal.kiosk.db.shelfFilters
import com.swonal.kiosk.db.shelfFilterKey
import com.swonal.kiosk.db.DAY_MS
import com.swonal.kiosk.db.calendarDays
import com.swonal.kiosk.db.localDay
import com.swonal.kiosk.db.LibraryDay
import com.swonal.kiosk.db.LibraryProgram
import com.swonal.kiosk.db.standaloneWorkout
import com.swonal.kiosk.db.TrainingProgram
import com.swonal.kiosk.db.createProgram
import com.swonal.kiosk.db.currentProgramTemplate
import com.swonal.kiosk.db.enrollLibraryProgram
import com.swonal.kiosk.db.libraryPlanId
import com.swonal.kiosk.db.history.strengthReportFor
import com.swonal.kiosk.db.history.muscleReadiness
import com.swonal.kiosk.db.interruptedSession
import com.swonal.kiosk.db.ProgramChange
import com.swonal.kiosk.db.changeProgram
import com.swonal.kiosk.db.deleteProgram
import com.swonal.kiosk.db.state
import com.swonal.kiosk.db.compatibleWith
import com.swonal.kiosk.db.listPrograms
import com.swonal.kiosk.model.ArmPositionSets
import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.model.RoutineCopy
import com.swonal.kiosk.model.RoutineListOrder
import com.swonal.kiosk.model.RoutineSort
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.UnknownExerciseException
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.theme.SwonalFonts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Native Routines & Exercises Workout Library Dialog matching `KioskView.tsx`:
 * - Supports filtering routines by Active Lifter, All Lifters, or any individual household member
 * - Uses `elevatedPillDrawable` cards for crisp Light Mode contrast and matched row heights
 * - Sorts routines (Newest, Recently done, Name A-Z; remembered on this device) and archives them:
 *   archived routines leave the main list for the Archived view, where they can still be started
 *   or restored (their history is untouched)
 * - Copies a routine to another lifter, or duplicates it for its own lifter, from an inline panel:
 *   the steps and weights as they are, without the schedule or history
 */
class WorkoutLibraryDialog : BaseSwonalDialog() {

    override val isFullScreen = true
    override val dismissKeyboardOnOutsideTap = true

    private fun searchInput(hint: String, initial: String = "") = makeInput(hint, initial).apply {
        imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        setOnEditorActionListener { _, action, event ->
            val enter = event?.keyCode == android.view.KeyEvent.KEYCODE_ENTER
            if (enter || action == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH ||
                action == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
                dismissKeyboard(this)
                true
            } else false
        }
    }


    private var homeDay: Long? = null
    private var homePlan: String? = null
    private var showingDay = false
    private var renderedProgramUserId: String? = null
    private var renderedProgramLocked = false
    private var recoveryAction: Pair<String, View>? = null
    private var highLoad = emptyList<String>()
    private var scores = emptyList<com.swonal.kiosk.strength.StrengthPoint>()
    private var shelfMode="All"
    private var shelfUser=""
    private var libraryStars=emptySet<String>()
    private var recentPrograms=emptyList<String>()
    private var enrollmentHistory=emptyList<TrainingProgram>()

    private var shelfSave: kotlinx.coroutines.Job? = null
    private var shelfWatch: kotlinx.coroutines.Job? = null

    private fun saveShelf(edit: ShelfEdit) {
        shelfSave = repo.saveProgramShelf(shelfUser, edit, shelfSave)
    }

    private fun watchShelf(anchor: View, redraw: () -> Unit) {
        shelfWatch?.cancel()
        val user = shelfUser
        shelfWatch = viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    kotlinx.coroutines.delay(1500)
                    if (!anchor.isAttachedToWindow || repo.uiStateFlow.value.activeUser?.id != user) break
                    if (repo.uiStateFlow.value.authRequired) continue
                    val pending = shelfSave
                    pending?.join()
                    val shelf = try {
                        repo.programShelf(user)
                    } catch (e: CancellationException) { throw e } catch (_: Exception) { continue }
                    if (!anchor.isAttachedToWindow || user != shelfUser || pending !== shelfSave ||
                        repo.uiStateFlow.value.activeUser?.id != user || repo.uiStateFlow.value.authRequired) continue
                    val labels = shelf.labels()
                    if (libraryStars != shelf.stars.toSet() || recentPrograms != shelf.recent || !programFilters.contentEquals(labels)) {
                        applyShelf(shelf)
                        redraw()
                    }
                }
            }
        }
    }

    private fun applyShelf(shelf: ProgramShelf) {
        shelf.labels().copyInto(programFilters)
        libraryStars = shelf.stars.toSet()
        recentPrograms = shelf.recent
    }

    private var programQuery = ""
    private var programInitial: String? = null
    private var listMode = false
    private var sortMode = ""
    private var directLibrary = false
    private var nestedBack: (() -> Unit)? = null
    private var resultPosition = 0
    private var resultOffset = 0
    private var searchIndex: ProgramSearch? = null
    private lateinit var libraryFrame: FrameLayout
    private var catalogJob: kotlinx.coroutines.Job? = null

    private fun closeCatalog() {
        (dialog?.currentFocus as? android.widget.EditText)?.let { dismissKeyboard(it) }
        catalogJob?.cancel()
        if (libraryFrame.childCount < 2) return
        libraryFrame.removeViewAt(1)
        libraryFrame.getChildAt(0).visibility = View.VISIBLE
    }

    private val programFilters = Array(8) { "" }
    private var selectedTab = 0 // -3 = Switch profile, -2 = Wake, -1 = Home, 0 = Routines, 1 = Exercises, 2 = Programs
    private var selectedLifterFilter: String = "ACTIVE" // "ACTIVE", "ALL", or specific userId
    private var showArchived = false
    /** The routine whose copy panel shows in the Routines tab; null = the routine list. */
    private var copySourceId: String? = null
    /** A copy is being written: further copy taps are ignored until it finishes. */
    private var copyInFlight = false

    private lateinit var header: LinearLayout
    private lateinit var contentContainer: LinearLayout
    private var requestedProfile: String? = null
    private lateinit var status: TextView
    private lateinit var backdrop: AtmosphericBackdropView
    private var fromHome = false
    private var openWorkouts = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        fromHome = savedInstanceState?.getBoolean("fromHome") ?: (arguments?.getBoolean("home") == true)
        selectedTab = savedInstanceState?.getInt("page") ?: when {
            arguments?.getBoolean("wake") == true -> -2
            fromHome -> -1
            arguments?.getBoolean("calendar") == true -> 2
            else -> 0
        }
        homePlan = savedInstanceState?.getString("homePlan")
        homeDay = savedInstanceState?.takeIf { it.containsKey("homeDay") }?.getLong("homeDay")
        showingDay = savedInstanceState?.getBoolean("day") ?: (arguments?.containsKey("date") == true)
        directLibrary = savedInstanceState?.getBoolean("catalog") == true
        openWorkouts = savedInstanceState?.getBoolean("workouts") == true
        val root = createFullScreenRoot().apply { setPadding(dp(18), dp(18), dp(18), dp(18)) }
        header = LinearLayout(requireContext()).apply { gravity = Gravity.CENTER_VERTICAL }
        root.addView(header, -1, -2)
        contentContainer = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
        root.addView(android.widget.ScrollView(requireContext()).apply { addView(contentContainer) },
            LinearLayout.LayoutParams(-1, 0, 1f))
        root.background = null
        libraryFrame = FrameLayout(requireContext()).apply {
            addView(root, -1, -1)
        }
        renderContent()
        // The fullscreen window cannot rely on the keyboard resizing its bottom edge.
        val safetyBar = row()
        status = label("", 17, palette.textMuted)
        safetyBar.addView(status, LinearLayout.LayoutParams(0, -2, 1f))
        val p = palette
        safetyBar.addView(makePillButton("WEIGHT OFF") {
            repo.disableWeight(reportIfUnanswered = true)
            dismissAllowingStateLoss()
        }.apply {
            textSize = 17f
            typeface = SwonalFonts.interExtraBold(requireContext())
            setTextColor(p.criticalText)
            background = p.criticalBannerDrawable(scale, 12f, interactive = true)
        }, dp(180), dp(58))
        return FrameLayout(requireContext()).apply {
            backdrop = AtmosphericBackdropView(context).apply { applyPalette(palette) }
            addView(backdrop, -1, -1)
            addView(libraryFrame, FrameLayout.LayoutParams(-1,-1).apply { topMargin = dp(76) })
            addView(safetyBar, FrameLayout.LayoutParams(-1, dp(58), Gravity.TOP).apply {
                setMargins(dp(24), dp(14), dp(24), 0)
            })
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("fromHome", fromHome)
        outState.putInt("page", selectedTab)
        outState.putBoolean("day", showingDay)
        homeDay?.let { outState.putLong("homeDay", it) }
        outState.putString("homePlan",homePlan)
        outState.putBoolean("catalog", directLibrary)
        outState.putBoolean("workouts", openWorkouts)
    }

    private fun navigate(page: Int, workouts: Boolean = false, calendar: Boolean = false, day: Long? = null, planId: String? = null) {
        val state = repo.uiStateFlow.value
        if (!isResumed || state.authRequired || state.authChecking || state.safetyEvent != null ||
            repo.isWeightCurrentlyEngaged()) return
        fromHome = true
        selectedTab = page
        directLibrary = page == 2 && !workouts && !calendar
        openWorkouts = workouts
        showingDay = day != null
        homeDay = day
        homePlan = planId
        copySourceId = null
        renderContent()
    }

    private val scale get() = resources.displayMetrics.density
    private fun label(value: String, size: Int, color: Int = palette.textPrimary) = TextView(requireContext()).apply {
        text = value
        textSize = size.toFloat()
        typeface = SwonalFonts.sansBold(context)
        setTextColor(color)
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun primary(title: String, action: () -> Unit) = makeAccentButton(title, action).apply {
        minimumHeight = dp(66)
        textSize = 21f
    }

    private fun row() = LinearLayout(requireContext()).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun column() = row().apply { orientation = LinearLayout.VERTICAL }
    private fun LinearLayout.block(child: View, gap: Int = 16) {
        addView(child, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(gap) })
    }

    private fun avatar(user: com.swonal.kiosk.model.User, side: Int): View {
        val accent = ColorMath.parseHexColor(user.accentColor)
        val frame = FrameLayout(requireContext()).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(accent) }
            clipToOutline = true
        }
        frame.addView(label(user.name.trim().take(1).uppercase().ifEmpty { "+" }, side / 2,
            ColorMath.getContrastTextColor(accent)).apply { gravity = Gravity.CENTER }, -1, -1)
        return frame
    }

    private fun tile(title: String, subtitle: String, icon: Int, action: () -> Unit) = row().apply {
        background = palette.elevatedPillDrawable(scale, 18f)
        minimumHeight = dp(132)
        setPadding(dp(18), dp(18), dp(18), dp(18))
        addView(ImageView(context).apply {
            setImageResource(icon)
            setColorFilter(palette.accentInk)
            background = palette.accentMutedDrawable(scale, 14f)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }, dp(58), dp(58))
        addView(column().apply {
            setPadding(dp(16), 0, 0, 0)
            addView(label(title, 23))
            block(label(subtitle, 16, palette.textMuted), 5)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        isFocusable = true
        setOnClickListener { if (isResumed && isShown) action() }
    }

    private enum class ProgramDraft { EDITING, WAKE_PENDING }
    private var programDraft: ProgramDraft? = null

    internal val isWakePicker get() = selectedTab == -2

    internal fun showWakeProfiles() {
        // The draft lives in the editor views, including the adapted routine mapping.
        if (programDraft != null) {
            programDraft = ProgramDraft.WAKE_PENDING
            return
        }
        requestedProfile = null
        navigate(-2)
    }

    private fun renderProfiles() {
        val ui = repo.uiStateFlow.value
        val body = contentContainer
        val users = ui.users
        val wake = selectedTab == -2
        if (!wake) header.addView(makePillButton("‹ Home") { navigate(-1) })
        if (wake) {
            body.block(label("Swonal", 34).apply { gravity = Gravity.CENTER }, 32)
            fun clock(pattern: String, size: Int) = android.widget.TextClock(requireContext()).apply {
                format12Hour = pattern
                format24Hour = if (pattern == "h:mm") "HH:mm" else pattern
                textSize = size.toFloat()
                gravity = Gravity.CENTER
                typeface = SwonalFonts.sansBlack(context)
                setTextColor(palette.textPrimary)
            }
            body.block(clock("h:mm", 96), if (users.size <= 2) 62 else 25)
            body.block(clock("EEEE   MMMM  d", 23), 0)
        }
        val columns = if (users.size > 4) 3 else 2
        val side = if (columns == 3) 208 else if (users.size <= 2) 296 else 242
        body.block(label(if (wake) "Who’s training?" else "Switch profile", 49).apply {
            gravity = if (wake) Gravity.CENTER else Gravity.START
        }, if (users.size <= 2) 84 else 38)
        users.chunked(columns).forEach { group ->
            val line = row().apply { gravity = Gravity.CENTER }
            group.forEach { user ->
                line.addView(column().apply {
                    gravity = Gravity.CENTER
                    addView(avatar(user,side),dp(side),dp(side))
                    block(label(user.name,28).apply { gravity = Gravity.CENTER })
                    isFocusable = true
                    setOnClickListener {
                        val live = repo.uiStateFlow.value
                        if (!isResumed || !isShown || live.authRequired || live.authChecking || live.safetyEvent != null ||
                            live.sessionState.activeSessionId != null || live.sessionState.partnerModeEnabled ||
                            live.sessionState.queuedWorkout != null || live.routineSteps.isNotEmpty() ||
                            repo.isWeightCurrentlyEngaged() || user !in live.users) return@setOnClickListener
                        if (live.activeUser?.id == user.id && requestedProfile == null) navigate(-1)
                        else {
                            requestedProfile = user.id
                            repo.switchUser(user.id)
                        }
                    }
                },dp(side + 48),-2)
            }
            body.block(line,36)
        }
    }

    private var homePartnerMode = false
    private var homeQueued = false

    private fun renderHome() {
        val ui = repo.uiStateFlow.value
        val user = ui.activeUser ?: return
        val host = requireActivity() as MainActivity
        homePartnerMode = ui.sessionState.partnerModeEnabled
        homeQueued = ui.sessionState.queuedWorkout != null
        val canStartWorkIn = ui.users.size > 1 && !homePartnerMode
        val ongoing = ui.sessionState.activeSessionId != null || ui.routineSteps.isNotEmpty() ||
            homePartnerMode || homeQueued
        fun tool(id: Int) {
            // The host button toggles. A stale Home tap must never end a partner session.
            if (id == R.id.btnPartnerMode && repo.uiStateFlow.value.sessionState.partnerModeEnabled) return
            if (!isResumed || !repo.workoutScreenMayChange()) {
                Toast.makeText(context,"Wait for the trainer to confirm weight off",Toast.LENGTH_SHORT).show()
                return
            }
            val target = host.findViewById<View>(id) ?: return
            dismiss()
            target.performClick()
        }
        header.setPadding(dp(10),dp(8),dp(10),dp(8))
        header.background = palette.surfaceCardDrawable(scale)
        header.addView(host.profilePill(user,true,true) { if (!ongoing) navigate(-3) }.apply { isEnabled = !ongoing })
        header.addView(makePillButton("Calendar") { navigate(2, calendar = true) })
        if (canStartWorkIn) header.addView(makePillButton("Work In") { tool(R.id.btnPartnerMode) })
        header.addView(label("Home",24).apply { gravity = Gravity.CENTER },LinearLayout.LayoutParams(0,-2,1f))
        fun icon(title:String, image:Int, id:Int) {
            header.addView(ImageView(host).apply {
                contentDescription = title
                setImageResource(image)
                setColorFilter(palette.accentInk)
                background = palette.elevatedPillDrawable(scale,12f)
                setPadding(dp(11),dp(11),dp(11),dp(11))
                isFocusable = true
                setOnClickListener { tool(id) }
            },LinearLayout.LayoutParams(dp(46),dp(46)).apply { marginStart=dp(6) })
        }
        if (host.findViewById<View>(R.id.btnAudioControls).visibility == View.VISIBLE)
            icon("Audio",R.drawable.ic_music,R.id.btnAudioControls)
        icon("Phone",R.drawable.ic_qr_code,R.id.btnCompanionQr)
        icon("Swocial",R.drawable.ic_users,R.id.btnSwocial)
        icon("History",R.drawable.ic_trophy,R.id.btnHistory)
        icon("Settings",R.drawable.ic_settings,R.id.btnQuickPrefs)
        icon("Hardware diagnostics",R.drawable.ic_activity,R.id.btnHardwareStatus)
        val body = contentContainer
        body.block(label("Welcome back, ${user.name}",40),30)
        if (!ongoing) {
            val hero = column().apply {
                background = palette.surfaceCardDrawable(scale,22f)
                setPadding(dp(20),dp(20),dp(20),dp(20))
            }
            body.block(hero,24)
            loadHomeProgram(hero,user.id)
        }
        body.block(label("Train your way",28),26)
        fun rowOf(vararg cards: View) {
            val line = row()
            cards.forEachIndexed { i, card ->
                line.addView(card, LinearLayout.LayoutParams(0, -2, 1f).apply { if (i > 0) marginStart = dp(14) })
            }
            body.block(line, 14)
        }
        rowOf(tile(if (ongoing) "Return to training" else "Free Lift", "Open session · Full control", R.drawable.ic_dumbbell) { dismiss() },
            tile("Saved routines","Your custom sessions",R.drawable.ic_star) { navigate(0) })
        rowOf(tile("Programs","Browse training plans",R.drawable.ic_apps) { navigate(2) },
            tile("Workouts","Choose a session",R.drawable.ic_play) { navigate(2,workouts=true) })
        rowOf(tile("Exercises","Choose an individual movement",R.drawable.ic_program_dumbbell) { navigate(1) })
        val progress = tile("Progress","Strength and activity",R.drawable.ic_activity) {
            com.swonal.kiosk.ui.history.HistoryEntry.show(parentFragmentManager, app)
        }
        if (canStartWorkIn) rowOf(progress,tile("Work In","Train with a partner",R.drawable.ic_users) {
            tool(R.id.btnPartnerMode)
        }) else rowOf(progress)
    }

    private fun loadHomeProgram(hero: LinearLayout, owner: String) {
        val r = repo
        hero.removeAllViews()
        hero.addView(label("Loading program…",20))
        viewLifecycleOwner.lifecycleScope.launch {
            fun current() = isAdded && selectedTab == -1 && hero.parent == contentContainer &&
                r.uiStateFlow.value.activeUser?.id == owner && !r.uiStateFlow.value.authRequired
            val plan = try {
                r.localEngine.db.listPrograms(owner).firstOrNull { it.userId == owner && it.nextActiveTemplateId() != null }
            } catch (e: CancellationException) { throw e } catch (_: Exception) {
                if (current()) {
                    hero.removeAllViews()
                    hero.addView(primary("Could not load program · Retry") { loadHomeProgram(hero,owner) })
                }
                return@launch
            }
            if (!current()) return@launch
            hero.removeAllViews()
            if (plan == null) {
                hero.addView(label("Find your next program",30))
                hero.block(label("Choose a training plan or start a session below.",19,palette.textMuted))
                hero.block(primary("Browse programs") { navigate(2) })
            } else {
                val today = localDay(System.currentTimeMillis())
                val live = r.uiStateFlow.value
                hero.addView(label("YOUR CURRENT PROGRAM",15,palette.accentInk))
                hero.block(ProgramWeekView(requireContext(),palette,plan,plan.calendarDays(today),today,
                    live.templates.filter { it.userId == owner }.associateBy { it.id },
                    live.exercises.associate { it.id to it.muscleGroup },
                    openProgram = { navigate(2,calendar=true) }
                ) { day -> navigate(2,calendar=true,day=day,planId=plan.id) })
                hero.block(primary("Continue program") {
                    navigate(2,calendar=true,day=plan.calendarDays(today).getOrNull(plan.completed),planId=plan.id)
                })
            }
        }
    }

    private fun back() {
        val nested = nestedBack
        when {
            selectedTab == 1 -> navigate(-1)
            nested != null -> nested()
            libraryFrame.childCount > 1 && !directLibrary -> renderContent()
            else -> navigate(-1)
        }
    }

    private fun renderContent() {
        programDraft = null
        nestedBack = null
        recoveryAction = null
        shelfWatch?.cancel()
        closeCatalog()
        searchIndex = null
        header.removeAllViews()
        header.background = null
        header.setPadding(0,0,0,0)
        if (selectedTab >= 0) {
            header.addView(label("← Home",24).apply {
                isFocusable = true
                setOnClickListener { back() }
            },
                LinearLayout.LayoutParams(-2, dp(48)).apply { marginEnd = dp(12) })
        }
        val title = when (selectedTab) {
            -1 -> "Home"
            0 -> routinesTabLabel()
            1 -> "Exercise library"
            else -> if (openWorkouts) "Workouts" else "Programs"
        }
        if (selectedTab >= 0 && selectedTab != 1) header.addView(createDialogHeader(title), LinearLayout.LayoutParams(0, -2, 1f))
        (contentContainer.parent as? android.widget.ScrollView)?.scrollTo(0, 0)
        contentContainer.removeAllViews()
        when (selectedTab) {
            -2, -3 -> renderProfiles()
            -1 -> renderHome()
            0 -> renderRoutinesTab()
            1 -> renderExercisesTab()
            else -> renderPrograms()
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (isWakePicker) (activity as? MainActivity)?.deferWakePickerForMotorWarning()
        var owner = repo.uiStateFlow.value.activeUser?.id
        dialog?.setOnKeyListener { _, key, event ->
            if (key != android.view.KeyEvent.KEYCODE_BACK || selectedTab == -1 || selectedTab == -2 ||
                (!fromHome && libraryFrame.childCount == 1)) return@setOnKeyListener false
            if (event.action == android.view.KeyEvent.ACTION_UP && !event.isCanceled) {
                if (selectedTab == 1) nestedBack?.invoke() else back()
            }
            true
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { repo.telemetryFlow.collect {
                    if (it.weightEnabled) dismissAllowingStateLoss() else refreshRecoveryAction()
                } }
                launch { repo.localDaemon.localTelemetry.collect {
                    if (it.weightEnabled) dismissAllowingStateLoss() else refreshRecoveryAction()
                } }
                launch { repo.uiStateFlow.collect {
                    val connection = if (it.hardwareConnected) "Trainer connected" else "Trainer disconnected"
                    if (status.text != connection) status.text = connection
                    if (selectedTab <= -2 && !it.authChecking && !it.authRequired && !repo.isWeightCurrentlyEngaged() &&
                        it.safetyEvent == null && it.sessionState.queuedWorkout == null) {
                        if (it.sessionState.activeSessionId != null || it.sessionState.partnerModeEnabled || it.routineSteps.isNotEmpty()) {
                            dismissAllowingStateLoss()
                            return@collect
                        }
                        if (requestedProfile != null && requestedProfile == it.activeUser?.id) {
                            owner = requestedProfile
                            requestedProfile = null
                            backdrop.applyPalette(palette)
                            selectedTab = -1
                            renderContent()
                        }
                    }
                    if (it.authRequired || it.safetyEvent != null ||
                        (selectedTab <= -2 && it.sessionState.queuedWorkout != null) ||
                        (fromHome && it.activeUser?.id != owner)) {
                        dismissAllowingStateLoss()
                        return@collect
                    }
                    if (selectedTab == -1 && (homePartnerMode != it.sessionState.partnerModeEnabled ||
                            homeQueued != (it.sessionState.queuedWorkout != null))) renderContent()
                    refreshRecoveryAction()
                    refreshProgramOwner()
                    refreshExerciseRecords()
                } }
                launch { repo.localDaemon.connected.collect { refreshRecoveryAction() } }
                // Freshness can expire or recover without a distinct UI/telemetry value.
                launch {
                    while (isActive) {
                        refreshRecoveryAction()
                        refreshExerciseRecords()
                        delay(250L)
                    }
                }
                if (repo.isWeightCurrentlyEngaged()) dismissAllowingStateLoss()
            }
        }
    }

    override fun onDestroyView() {
        recoveryAction = null
        super.onDestroyView()
    }

    private fun refreshExerciseRecords() {
        val browser = contentContainer.getChildAt(contentContainer.childCount - 1) as? ExerciseBrowser ?: return
        val state = repo.uiStateFlow.value
        if (isResumed && !state.authChecking && !state.authRequired && repo.workoutScreenMayChange()) {
            browser.refreshRecords(state)
        }
    }

    private fun refreshProgramOwner() {
        if (selectedTab != 2 || !isAdded || repo.isWeightCurrentlyEngaged()) return
        val state = repo.uiStateFlow.value
        if (renderedProgramUserId != state.activeUser?.id || renderedProgramLocked != state.authRequired) {
            // Replacing the host also invalidates in-flight callbacks for the old lifter.
            shelfWatch?.cancel()
            if (renderedProgramUserId != state.activeUser?.id) showingDay = false
            renderContent()
        }
    }

    private fun canRecover(userId: String): Boolean {
        val state = repo.uiStateFlow.value
        return state.activeUser?.id == userId && !state.authRequired && !state.authChecking &&
            !state.sessionState.partnerModeEnabled && state.sessionState.activeSessionId == null &&
            state.routineSteps.isEmpty() && repo.workoutScreenMayChange()
    }

    private fun refreshRecoveryAction() {
        val (userId, button) = recoveryAction ?: return
        // A weight-on frame dismisses the dialog; don't relayout it on that transition.
        if (!button.isAttachedToWindow || repo.isWeightCurrentlyEngaged()) return
        val eligible = canRecover(userId)
        if (button.isEnabled != eligible) {
            button.isEnabled = eligible
            button.alpha = if (eligible) 1f else 0.5f
        }
    }

    private fun LinearLayout.programRow(child: View) {
        child.minimumHeight = dp(48)
        addView(child, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
    }

    private fun programCalendar(
        plan: TrainingProgram,
        templates: Map<String, WorkoutTemplate>,
        initialDay: Long? = null,
        bindPicker: (ProgramWeekView) -> Unit = {}
    ): LinearLayout {
        val panel = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
        val preview = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
        val today = localDay(System.currentTimeMillis())
        val dates = plan.calendarDays(today)
        val ids = plan.weeks.flatten()
        val exercises = repo.uiStateFlow.value.exercises.associateBy { it.id }
        val picker = ProgramWeekView(requireContext(), palette, plan, dates, today, templates,
            exercises.mapValues { it.value.muscleGroup }, initialDay,
            onSelection = { preview.removeAllViews() }
        ) { day ->
            if (preview.childCount > 0) {
                preview.removeAllViews()
            } else {
                fun show(id: String?, history: List<String>?) {
                    val tpl = templates[id]
                    val steps = history ?: tpl?.blocks.orEmpty().flatMap { it.items }.map {
                        exercises[it.exerciseId]?.name ?: "Unavailable"
                    }.distinct()
                    preview.addView(makeCardHeading(tpl?.name ?: "Unavailable", steps.joinToString(" · ")))
                }
                for ((key, date) in plan.state.extras) if (date == day) show(plan.state.extraTemplates[key], null)
                for (i in dates.indices) if (dates[i] == day) show(ids[i], plan.history.getOrNull(i)?.exercises)
            }
        }
        bindPicker(picker)
        panel.addView(picker)
        panel.addView(preview)
        return panel
    }

    private fun LinearLayout.actions(vararg buttons: Pair<String, () -> Unit>) {
        buttons.toList().chunked(3).forEach { group ->
            val row = LinearLayout(requireContext())
            for ((label,action) in group) row.addView(makePillButton(label,onClick=action),
                LinearLayout.LayoutParams(0,dp(52),1f).apply { marginEnd=dp(4) })
            programRow(row)
        }
    }

    private fun LinearLayout.weekdays(selected: MutableSet<Int>, large: Boolean = false, changed: () -> Unit = {}) {
        val row = LinearLayout(requireContext())
        fun draw() {
            row.removeAllViews()
            listOf("Sun","Mon","Tue","Wed","Thu","Fri","Sat").forEachIndexed { i,name ->
                row.addView(makePillButton(name,i in selected) {
                    if (!selected.add(i)) selected.remove(i)
                    draw()
                    changed()
                }.apply { if (large) textSize = 20f }, LinearLayout.LayoutParams(0,dp(52),1f).apply {
                    if (large && i > 0) marginStart = dp(6)
                })
            }
        }
        if (large) addView(pageTitle("Training days  ·  Leave blank for the suggested schedule", 21))
        else addView(makeSectionLabel("Training days · Leave empty for recommended cadence"))
        draw()
        programRow(row)
    }

    private fun LinearLayout.runControls(plan: TrainingProgram, plans: List<TrainingProgram>, templates: Map<String,WorkoutTemplate>) {
        val run = plan.state
        val days = plan.weeks.flatten()
        val done = plan.completed == days.size
        val active = !done && run.status=="active"
        val ui = repo.uiStateFlow.value
        val history = plan.history.filterNot { it.skipped }
        if (plan.completed > 0) {
            fun volume(p: TrainingProgram) = p.history.sumOf { it.volumeLb }.toLong()
            val previous = plans.firstOrNull { it.state.root==run.root && it.createdAtMs<plan.createdAtMs &&
                it.completed==it.weeks.flatten().size }
            val first = mutableMapOf<String,Double>()
            val best = mutableMapOf<String,Double>()
            var records = 0
            for (h in history) for ((name,load) in h.loads) if (load>0) {
                first.getOrPut(name) { load }
                if (load > (best[name] ?: load)) records++
                best[name] = maxOf(load,best[name] ?: 0.0)
            }
            val report = buildString {
                append("${volume(plan)} lb · ${history.sumOf { it.seconds }/60} min · $records new run bests")
                append("\n${history.sumOf { it.records }} personal records")
                val baseline=scores.lastOrNull { it.startedMs<plan.createdAtMs }?.score?.overall
                val end=scores.lastOrNull { it.startedMs <= (history.lastOrNull()?.completedAtMs ?: 0L) }?.score?.overall
                if(end!=null && baseline!=null) append("\nStrength Score · $baseline → $end (${end-baseline})")
                else if(end!=null) append("\nStrength Score · $end")
                append("\n${history.size*100/plan.completed}% of processed days trained")
                if (previous!=null) append("\nPrevious run · ${volume(previous)} lb · Change ${volume(plan)-volume(previous)} lb")
                if (best.isNotEmpty()) append("\nFirst → best load")
                for ((name,load) in best) append("\n$name · ${first[name]} → $load lb")
            }
            val card = makeCardHeading(if (history.size==days.size) "★ All workouts complete" else "Run summary",report)
            if (!done) card.visibility=View.GONE
            programRow(makePillButton("Progress & records") { card.visibility=if(card.visibility==View.GONE) View.VISIBLE else View.GONE })
            addView(card)
        }
        var pending=false
        val request=ProgramChange(plan.userId,plan.id,"",run.revision)
        fun change(action: String, fields:ProgramChange=request) {
            val live=repo.uiStateFlow.value
            if (pending || live.authRequired || live.authChecking || live.activeUser?.id!=plan.userId || repo.isWeightCurrentlyEngaged()) return
            pending=true
            val r=repo
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    withContext(NonCancellable) {
                        val allowed = { r.canEditProgramForActiveLifter(plan.userId) }
                        if (action == "delete") r.localEngine.db.deleteProgram(fields, allowed)
                        else r.localEngine.db.changeProgram(fields.copy(action=action), allowed)
                        r.notifyDirtySync()
                        r.refreshAppState()
                        r.emitLocalBroadcast("templates_updated")
                    }
                    if (isAdded && isAttachedToWindow) renderContent()
                } catch(e:CancellationException){throw e}
                catch(_:Exception){
                    if(isAdded && isAttachedToWindow) addView(makeSectionLabel("Could not update. Refresh this program."))
                } finally { pending=false }
            }
        }
        val options = mutableListOf<Pair<String,()->Unit>>()
        if (!done && run.status!="left") {
            if(active) options.add("Pause" to {change("pause")}) else options.add("Resume" to {change("resume")})
            options.add("Leave" to {change("leave")})
        }
        options.add((if(done) "Repeat" else "Restart") to {change("repeat")})
        options.add((if(run.favorite) "★ Favorite" else "☆ Favorite") to {change("favorite")})
        if(active) options.add((if(run.remind) "Reminder on" else "Remind me") to {change("remind")})
        // Asked in place, not in a second dialog: this one closes itself when the weight comes on.
        val confirmDelete=LinearLayout(requireContext()).apply { orientation=LinearLayout.VERTICAL;visibility=View.GONE }
        confirmDelete.addView(makeCardHeading(getString(R.string.program_delete_title,plan.name),getString(R.string.program_delete_detail)))
        confirmDelete.actions(getString(R.string.program_delete_keep) to {confirmDelete.visibility=View.GONE},
            getString(R.string.program_delete_confirm) to {change("delete")})
        options.add(getString(R.string.program_delete) to {
            confirmDelete.visibility=if(confirmDelete.visibility==View.GONE) View.VISIBLE else View.GONE
        })
        actions(*options.toTypedArray())
        addView(confirmDelete)
        if(!active) return
        val today=localDay(System.currentTimeMillis())
        val fmt=java.text.SimpleDateFormat("EEE, MMM d",java.util.Locale.getDefault()).apply { timeZone=java.util.TimeZone.getTimeZone("UTC") }
        fun date(day:Long)=fmt.format(java.util.Date(day*DAY_MS))
        for ((i,day) in run.extras) {
            val tpl=templates[run.extraTemplates[i]] ?: continue
            programRow(makePillButton("${date(day)} · Start ${tpl.name}") {
                val r = repo
                if (r.canEditProgramForActiveLifter(plan.userId)) {
                    val current = r.uiStateFlow.value.templates.firstOrNull { it.id == tpl.id && it.userId == plan.userId }
                    if (current == null) renderContent()
                    else {
                        r.startWorkoutTemplate(current)
                        dismiss()
                    }
                }
            })
        }
        val editor=LinearLayout(requireContext()).apply { orientation=LinearLayout.VERTICAL;visibility=View.GONE }
        programRow(makePillButton("Schedule & exercise changes") {
            editor.visibility=if(editor.visibility==View.GONE) View.VISIBLE else View.GONE
        })
        addView(editor)
        val preferred=run.weekdays.toMutableSet()
        editor.weekdays(preferred)
        editor.programRow(makePillButton("Apply training days and reset date changes") {
            change("schedule",request.copy(weekdays=preferred.sorted()))
        })
        var slot=plan.completed
        val dates=plan.calendarDays(today)
        var selected=dates[slot]
        val settings=LinearLayout(requireContext()).apply { orientation=LinearLayout.VERTICAL }
        editor.addView(settings)
        fun draw() {
            settings.removeAllViews()
            val tpl=templates[days[slot]]
            settings.addView(makeSectionLabel("Workout ${slot+1} · ${tpl?.name} · ${date(selected)}"))
            settings.actions("Previous workout" to { if(slot>plan.completed) {selected=dates[slot-1];slot--;draw()} },
                "Next workout" to { if(slot<days.lastIndex) {selected=dates[slot+1];slot++;draw()} })
            settings.actions("− Day" to {selected=maxOf(today,selected-1);draw()},
                "Move here" to {change("move",request.copy(index=slot,day=selected))},
                "+ Day" to {selected++;draw()})
            if(slot==plan.completed) settings.programRow(makePillButton("Skip this workout") {change("skip",request.copy(index=slot))})
            val choices=LinearLayout(requireContext()).apply {orientation=LinearLayout.VERTICAL}
            settings.actions("Add standalone workout" to {
                choices.removeAllViews()
                choices.addView(makeSectionLabel("Saved routines · ${date(selected)}"))
                for(t in templates.values.filter { it.archivedAt==null }) choices.programRow(makePillButton(t.name) {
                    change("extra",request.copy(day=selected,templateId=t.id))
                })
            }, "Replace exercise" to {
                choices.removeAllViews()
                val ids=tpl?.blocks.orEmpty().flatMap { it.items }.map { it.exerciseId }.toSet()
                for(from in ui.exercises.filter { it.id in ids }) choices.programRow(makePillButton(from.name) {
                    choices.removeAllViews()
                    choices.addView(makeSectionLabel("Matches for ${from.name} · ${from.accessory} · ${from.muscleGroup}"))
                    val matches=ui.exercises.filter { from.compatibleWith(it) }
                    if(matches.isEmpty()) choices.addView(makeSectionLabel("No compatible exercises"))
                    for(to in matches) {
                        val fields=request.copy(index=slot,exerciseId=from.id,replacementId=to.id)
                        choices.addView(makeSectionLabel(to.name))
                        choices.actions("This workout" to {change("replace",fields)},
                            "From here onward" to {change("replace",fields.copy(remaining=true))})
                    }
                })
            })
            settings.addView(choices)
        }
        draw()
    }

    private fun renderPrograms() {
        val r = repo
        val state = r.uiStateFlow.value
        renderedProgramUserId = state.activeUser?.id
        renderedProgramLocked = state.authRequired
        if (state.authRequired) {
            contentContainer.addView(makeSectionLabel("Unlock to view programs"))
            return
        }
        val user = state.activeUser ?: return
        val host = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
        contentContainer.addView(host)
        fun current() = isAdded && host.parent == contentContainer &&
            r.uiStateFlow.value.activeUser?.id == user.id && !r.uiStateFlow.value.authRequired &&
            !r.isWeightCurrentlyEngaged()
        host.addView(makeSectionLabel("Loading programs…"))
        viewLifecycleOwner.lifecycleScope.launch {
            val plans = try {
                r.localEngine.db.listPrograms(user.id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (current()) {
                    host.removeAllViews()
                    host.addView(makeSectionLabel("Could not load programs"))
                }
                return@launch
            }
            if (!current()) return@launch
            host.removeAllViews()
            val loadedHighLoad = try {
                r.localEngine.db.muscleReadiness(user.id,System.currentTimeMillis()).muscles
                    .filter { it.recentExposure>=3 }.sortedByDescending { it.recentExposure }.map { it.group }
            } catch(e:CancellationException) { throw e } catch(_:Exception) { emptyList() }
            val loadedScores = try {
                if (plans.any { it.completed > 0 }) r.localEngine.db.strengthReportFor(user.id)?.history.orEmpty() else emptyList()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            if (!current()) return@launch
            val activePlan=plans.firstOrNull { it.state.status=="active" }
            val resumeId = try {
                activePlan?.let { r.localEngine.db.interruptedSession(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (!current()) return@launch
            shelfSave?.join()
            if (!current()) return@launch
            val shelf = try {
                r.programShelf(user.id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (current()) host.addView(makeSectionLabel("Could not load program preferences"))
                return@launch
            }
            if (!current()) return@launch
            if (shelfUser != user.id) {
                programQuery = ""
                programInitial = null
                shelfMode = "All"
                sortMode = ""
                resultPosition = 0
                resultOffset = 0
            }
            shelfUser=user.id
            highLoad = loadedHighLoad
            scores = loadedScores
            applyShelf(shelf)
            enrollmentHistory=plans
            if (directLibrary) {
                shelfMode = "Recommended"
                loadLibrary(host)
                return@launch
            }
            if (openWorkouts) {
                showWorkouts(host)
                return@launch
            }
            val focus = plans.find { it.id == (homePlan ?: arguments?.getString("planId")) }
            if (showingDay && focus != null) {
                val templates = r.uiStateFlow.value.templates.filter { it.userId == user.id }.associateBy { it.id }
                renderProgramDay(host, focus, homeDay ?: requireArguments().getLong("date"), templates)
                return@launch
            }
            if (plans.isNotEmpty()) host.addView(makeSectionLabel("${user.name} · Training calendar"))
            programChoices(host, makeAccentButton(getString(R.string.choose_program)) {
                loadLibrary(host)
            })
            if (plans.isEmpty()) host.addView(makeCardHeading("Build your first week",
                "Choose saved routines in training order. Repeat a week or change the workouts as you go."))
            val cards = mutableListOf<Pair<TrainingProgram, LinearLayout>>()
            if (plans.isNotEmpty()) {
                host.programRow(searchInput("Search name, level or length (e.g. 4 wk)").apply {
                    doAfterTextChanged { text ->
                        val query = text.toString().trim()
                        for ((plan, card) in cards) {
                            val label = "${plan.name} ${plan.level} ${plan.weeks.size} wk ${plan.description}"
                            card.visibility = if (label.contains(query, ignoreCase = true)) View.VISIBLE else View.GONE
                        }
                    }
                })
            }
            val templates = r.uiStateFlow.value.templates.filter { it.userId == user.id }.associateBy { it.id }
            val selected = focus ?: plans.firstOrNull { it.nextActiveTemplateId() != null } ?: plans.firstOrNull()
            for (plan in plans.sortedByDescending { if (it.id == focus?.id) 3 else if (it.state.status == "active") 2 else if (it.state.favorite) 1 else 0 }) {
                val card = programCard(plan, plans, templates, plan == selected, resumeId.takeIf { plan.id == activePlan?.id })
                cards.add(plan to card)
                host.addView(card)
            }
        }
    }

    private fun renderProgramDay(host: LinearLayout, focus: TrainingProgram, date: Long, templates: Map<String, WorkoutTemplate>) {
        val r = repo
        val label = java.text.SimpleDateFormat("EEEE, MMM d", java.util.Locale.getDefault()).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }.format(java.util.Date(date * DAY_MS))
        host.programRow(makePillButton("View program") { showingDay = false; renderContent() })
        host.addView(makeCardHeading(label, focus.name))
        val exercises = r.uiStateFlow.value.exercises.associateBy { it.id }
        for ((i,extraDate) in focus.state.extras) if (extraDate==date) {
            val tpl=templates[focus.state.extraTemplates[i]] ?: continue
            host.programRow(makePillButton("Standalone · ${tpl.name}") {
                if (r.canEditProgramForActiveLifter(focus.userId)) {
                    val current = r.uiStateFlow.value.templates.firstOrNull { it.id == tpl.id && it.userId == focus.userId }
                    if (current == null) renderContent()
                    else {
                        r.startWorkoutTemplate(current)
                        dismiss()
                    }
                }
            })
        }
        val ids = focus.weeks.flatten()
        focus.calendarDays(localDay(System.currentTimeMillis())).forEachIndexed { index, slot ->
            if (slot == date) {
                val done = focus.history.getOrNull(index)
                val template = templates[ids[index]]
                val steps = done?.exercises ?: Units.flattenTemplateBlocks(template?.blocks.orEmpty(), Units.oneSideLookup(r.uiStateFlow.value.exercises)).map { item ->
                    val exercise = exercises[item.exerciseId]
                    listOfNotNull(item.sourceSet, item.note, exercise?.name ?: "Unavailable", item.side?.let { "Side $it" }, item.targetLabel(),
                        item.accessory ?: exercise?.accessory, item.mode).joinToString(" · ")
                }
                host.addView(makeCardHeading(if (done == null) "Workout ${index + 1}" else if(done.skipped) "Skipped" else "✓ Completed", template?.name))
                if (done == null && index == focus.completed && template != null && focus.state.status == "active") {
                    host.programRow(startNextButton(focus, template))
                }
                steps.forEachIndexed { i, step -> host.addView(makeSectionLabel("${i + 1}. $step")) }
            }
        }
    }

    private fun programCard(plan: TrainingProgram, plans: List<TrainingProgram>, templates: Map<String, WorkoutTemplate>,
                            expanded: Boolean, resumeId: String?): LinearLayout {
        val card = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
        val days = plan.weeks.flatten()
        val details = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        card.programRow(makePillButton("${plan.name}\n${plan.level} · ${plan.weeks.size} wk · ${plan.history.count { !it.skipped }}/${days.size} complete · ${if(plan.completed==days.size) "Finished" else plan.state.status}") {
            details.visibility = if (details.visibility == View.GONE) View.VISIBLE else View.GONE
        })
        card.addView(details)
        if (expanded) {
            details.visibility = View.VISIBLE
        }
        details.programRow(programCalendar(plan, templates))
        details.runControls(plan,plans,templates)
        val next = templates[days.getOrNull(plan.completed)]
        if (next != null && plan.state.status=="active") {
            if (resumeId != null) {
                val button = makeAccentButton("Resume interrupted workout") {
                    if (canRecover(plan.userId)) startCurrentProgramWorkout(plan, next.id, resumeId)
                }.apply {
                    isEnabled = canRecover(plan.userId)
                    alpha = if (isEnabled) 1f else 0.5f
                }
                recoveryAction = plan.userId to button
                details.programRow(button)
            }
            details.programRow(startNextButton(plan, next))
        } else details.addView(makeSectionLabel(if (plan.completed == days.size) "Program complete" else plan.state.status))
        if (plan.description.isNotEmpty()) details.addView(makeCardHeading("About", plan.description))
        var day = 0
        plan.weeks.forEachIndexed { i, week ->
            val lines = week.mapIndexed { j, id ->
                val status = when {
                    plan.history.getOrNull(day)?.skipped==true -> " · Skipped"
                    day < plan.completed -> " ✓"
                    day == plan.completed -> " · Next"
                    else -> ""
                }
                day++
                "D${j + 1}   ${templates[id]?.name ?: "Unavailable"}$status"
            }
            details.addView(makeCardHeading("Week ${i + 1}", lines.joinToString("\n")))
        }
        return card
    }

    private fun startNextButton(plan: TrainingProgram, next: WorkoutTemplate) =
        makeAccentButton("Start next · ${next.name}") { startCurrentProgramWorkout(plan, next.id) }

    private fun startCurrentProgramWorkout(plan: TrainingProgram, expectedId: String, resumeId: String? = null) {
        val r = repo
        val origin = contentContainer.getChildAt(0) ?: return
        fun ready(): Boolean {
            return isAdded && origin.parent == contentContainer && r.canEditProgramForActiveLifter(plan.userId) &&
                (resumeId == null || canRecover(plan.userId))
        }
        if (!ready()) return
        val generation = r.exerciseSelectionGeneration()
        viewLifecycleOwner.lifecycleScope.launch {
            val template = try {
                r.localEngine.db.currentProgramTemplate(plan.userId, plan.id, expectedId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (!ready() || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
            if (template == null) renderContent()
            else if (generation == r.exerciseSelectionGeneration()) {
                if (resumeId == null) preview(template, plan)
                else if (r.startWorkoutTemplateIfCurrent(template, generation, resumeId)) dismiss()
            }
        }
    }

    private inner class ProgramRows : BaseAdapter() {
        var items = emptyList<LibraryProgram>()
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()
        var open: (LibraryProgram) -> Unit = {}
        var favorite: (LibraryProgram) -> Unit = {}
        override fun getViewTypeCount() = 2
        override fun getItemViewType(position: Int) = if (listMode) 1 else 0
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val tile = convertView as? CatalogTile ?: CatalogTile(parent.context, palette, listMode)
            val plan = items[position]
            tile.bind(plan, plan.id in libraryStars, { open(plan) }, { favorite(plan) })
            return tile
        }
    }

    private fun createProgramButton() = makePillButton(getString(R.string.create_program)) {
            val ui = repo.uiStateFlow.value
            if (!ui.authRequired && ui.activeUser?.id == shelfUser && !repo.isWeightCurrentlyEngaged()) {
                val routines = ui.templates.filter { it.userId == shelfUser }.associateBy { it.id }
                closeCatalog()
                buildProgram(shelfUser, routines)
            }
        }

    private fun programChoices(host: LinearLayout, primary: View) {
        val row = LinearLayout(requireContext())
        row.addView(primary, LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginEnd = dp(8) })
        row.addView(createProgramButton(), LinearLayout.LayoutParams(0, dp(52), 1f))
        host.programRow(row)
    }

    private fun showWorkouts(host: LinearLayout) {
        host.removeAllViews()
        val userId = shelfUser
        nestedBack = if (openWorkouts) null else ({ loadLibrary(host) })
        val search = searchInput("Search workout, program, area or level")
        val backLabel = header.getChildAt(0) as TextView
        val results = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
        host.addView(results)
        fun ready() = isAdded && results.isAttachedToWindow && repo.uiStateFlow.value.activeUser?.id == userId &&
            !repo.uiStateFlow.value.authRequired && !repo.uiStateFlow.value.authChecking && !repo.isWeightCurrentlyEngaged()
        viewLifecycleOwner.lifecycleScope.launch {
            val workouts = try {
                repo.localEngine.db.programLibrary.workouts()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (isAdded && results.isAttachedToWindow && repo.uiStateFlow.value.activeUser?.id == userId) {
                repo.uiStateFlow.first { state ->
                    !state.authChecking || state.authRequired || state.activeUser?.id != userId
                }
            }
            if (!ready()) return@launch
            if (workouts == null) {
                results.addView(makeSectionLabel("Could not load workouts"))
                results.programRow(makePillButton("Retry catalog") { if (ready()) showWorkouts(host) })
                return@launch
            }
            var starting = false
            fun select(workout: LibraryWorkout) {
                if (starting || !ready() || !isResumed || parentFragmentManager.isStateSaved) return
                dismissKeyboard(search)
                starting = true
                val generation = repo.exerciseSelectionGeneration()
                viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        val r = repo
                        val tpl = withContext(NonCancellable) {
                            check(ready())
                            val saved = r.localEngine.db.standaloneWorkout(userId, workout.id) {
                                r.canEditProgramForActiveLifter(userId)
                            }
                            r.notifyDirtySync()
                            r.refreshAppState()
                            r.emitLocalBroadcast("templates_updated")
                            saved
                        }
                        if (ready() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                            generation == r.exerciseSelectionGeneration()) {
                            preview(tpl)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        if (isAdded) Toast.makeText(requireContext(), "Workout unavailable. Check its movements.", Toast.LENGTH_LONG).show()
                    } finally {
                        starting = false
                    }
                }
            }

            val cards = withContext(kotlinx.coroutines.Dispatchers.Default) { workouts.map(::WorkoutCard) }
            repo.uiStateFlow.first { !it.authChecking || it.authRequired || it.activeUser?.id != userId }
            if (!ready()) return@launch
            val saved = repo.uiStateFlow.value.templates.filter { it.userId == userId && it.archivedAt == null }
            val page = WorkoutBrowser(requireContext(),palette,search,cards,saved,
                navigate = { detail -> backLabel.text = if (detail) "← Workouts" else if (openWorkouts) "← Home" else "← Program library" },
                choose = ::select,
                preview = { if (ready() && !starting) { dismissKeyboard(search); preview(it) } })
            nestedBack = {
                dismissKeyboard(search)
                when {
                    page.inResults -> page.reset()
                    openWorkouts -> navigate(-1)
                    else -> loadLibrary(host)
                }
            }
            results.addView(page,-1,-2)
        }
    }

    private fun pageTitle(text: String, size: Int = 30) = TextView(requireContext()).apply {
        this.text = text
        textSize = size.toFloat()
        typeface = SwonalFonts.sansBold(context)
        setTextColor(palette.textPrimary)
        setPadding(dp(8),dp(12),dp(8),dp(12))
    }


    private fun preview(template: WorkoutTemplate, plan: TrainingProgram? = null) {
        val state = repo.uiStateFlow.value
        val owner = template.userId
        if (!isResumed || !repo.canEditProgramForActiveLifter(owner) || libraryFrame.childCount != 1) return
        val exercises = state.exercises.associateBy { it.id }
        val steps = Units.flattenTemplateBlocks(template.blocks, Units.oneSideLookup(state.exercises))
        val attachments = state.previewAccessories(steps, owner)
        val moves = steps.indices.groupBy({ steps[it].exerciseId to attachments[it] }, { steps[it] }).map { (key, group) ->
            val ex = exercises[key.first]
            val label = group.map { it.targetLabel() }.distinct().joinToString(" / ")
            PreviewMove(ex, key.second.orEmpty(),group.first().note ?: ex?.notes,
                "${group.size} sets · $label", ex?.let { ArmPositionSets.targetCoords(it) })
        }
        val previous = nestedBack
        val page = createFullScreenRoot().apply { background = null; setPadding(dp(30),dp(18),dp(30),dp(18)) }
        val scroll = android.widget.ScrollView(requireContext()).apply { addView(page) }
        nestedBack = { closeCatalog(); nestedBack = previous }
        page.programRow(makePillButton(if (plan == null) "← Workouts" else "← Programs") { back() })
        page.addView(pageTitle("Workout preview",24))
        page.addView(pageTitle(template.name,38))
        page.addView(pageTitle("${moves.size} movements · ${steps.size} sets",22))
        val view = MovementPreview(requireActivity() as MainActivity,viewLifecycleOwner,palette,state.serverUrl)
        page.addView(view)
        val action = makeAccentButton("Start workout") {}
        action.textSize = 26f
        action.setOnClickListener {
            val r = repo
            fun ready() = isAdded && isResumed && page.isShown && r.canEditProgramForActiveLifter(owner)
            if (!ready() || !action.isEnabled) return@setOnClickListener
            val generation = r.exerciseSelectionGeneration()
            action.isEnabled = false
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val latest = if (plan == null) r.localEngine.db.getTemplateById(template.id)
                        else r.localEngine.db.currentProgramTemplate(owner,plan.id,template.id)
                    if (!ready() || generation != r.exerciseSelectionGeneration()) return@launch
                    if (latest == null || latest.userId != owner || latest.blocks != template.blocks ||
                        latest.archivedAt != template.archivedAt || attachments != r.uiStateFlow.value.previewAccessories(steps, owner) ||
                        moves.any { it.exercise !in r.uiStateFlow.value.exercises }) {
                        Toast.makeText(context,"Workout changed. Reopen the preview.",Toast.LENGTH_LONG).show()
                    } else if (r.startWorkoutTemplateIfCurrent(latest, generation, previewAccessories = attachments)) dismiss()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (ready()) Toast.makeText(context,"Could not verify workout. Try again.",Toast.LENGTH_LONG).show()
                } finally {
                    action.isEnabled = true
                }
            }
        }
        fun choose(index:Int, row:Int?) {
            view.resetContent()
            (action.parent as? ViewGroup)?.removeView(action)
            view.showMovement(moves,index,row,action,pick = ::choose)
        }
        if (moves.isNotEmpty()) choose(0,null) else page.addView(makeSectionLabel("Workout unavailable"))
        libraryFrame.getChildAt(0).visibility = View.GONE
        libraryFrame.addView(scroll,-1,-1)
    }

    private fun loadLibrary(host: LinearLayout) {
        nestedBack = null
        (header.getChildAt(0) as? TextView)?.text = "← Home"
        val userId = shelfUser
        fun ready() = isAdded && host.isAttachedToWindow && repo.canEditProgramForActiveLifter(userId)
        if (!ready()) return
        host.removeAllViews()
        host.programRow(makePillButton("My Programs") {
            if (isAdded && host.isAttachedToWindow && !repo.isWeightCurrentlyEngaged()) {
                directLibrary = false
                renderContent()
            }
        })
        val loading = makeSectionLabel("Loading program catalog…")
        host.addView(loading)
        viewLifecycleOwner.lifecycleScope.launch {
            val plans = try {
                repo.localEngine.db.programLibrary.list()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            if (isAdded && loading.parent == host) {
                repo.uiStateFlow.first { state ->
                    !state.authChecking || state.authRequired || state.activeUser?.id != userId
                }
            }
            if (ready() && loading.parent == host) {
                searchIndex = null
                showLibrary(host, plans)
            }
        }
    }

    private fun showLibrary(host: LinearLayout, plans: List<LibraryProgram>) {
        (contentContainer.parent as? android.widget.ScrollView)?.scrollTo(0, 0)
        host.removeAllViews()
        if (plans.isEmpty()) {
            programChoices(host, makePillButton(if (directLibrary) "← Home" else "← My programs") { if (directLibrary) navigate(-1) else renderContent() })
            host.addView(makeCardHeading("Program catalog unavailable",
                "Retry after importing a catalog, or create a program from saved routines."))
            if (directLibrary) host.programRow(makePillButton("My programs") {
                directLibrary = false
                renderContent()
            })
            host.programRow(makePillButton("Retry catalog") { loadLibrary(host) })
            return
        }
        val user = shelfUser
        val catalog = createFullScreenRoot().apply {
            setPadding(dp(25), dp(35), dp(25), dp(68))
            background = null
            isFocusableInTouchMode = true
        }
        libraryFrame.getChildAt(0).visibility = View.GONE
        libraryFrame.addView(catalog, -1, -1)
        dialog?.window?.setLayout(-1, -1)
        catalog.requestFocus()
        fun ready() = isAdded && catalog.isAttachedToWindow && repo.uiStateFlow.value.activeUser?.id == user &&
            !repo.uiStateFlow.value.authRequired && !repo.uiStateFlow.value.authChecking && !repo.isWeightCurrentlyEngaged()
        fun LinearLayout.slot(view: View, weight: Float, gap: Int = 10) {
            addView(view, LinearLayout.LayoutParams(0,-1,weight).apply { if (childCount>0) marginStart = dp(gap) })
            if (view is TextView) {
                view.setPadding(dp(3),0,dp(3),0)
                view.maxLines = 1
                androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                    view,11,view.textSize.div(resources.displayMetrics.scaledDensity).toInt().coerceAtLeast(14),1,
                    android.util.TypedValue.COMPLEX_UNIT_SP)
            }
        }
        fun LinearLayout.band(child: View, height: Int, gap: Int) {
            addView(child, LinearLayout.LayoutParams(-1,dp(height)).apply { bottomMargin = dp(gap) })
        }
        fun button(title: String, active: Boolean = false, click: () -> Unit) =
            makePillButton(title,active,onClick=click).apply { textSize = 20f }
        val header = LinearLayout(requireContext())
        header.slot(makePillButton(if (directLibrary) "← Home" else "← My programs") {
            if (ready()) if (directLibrary) navigate(-1) else renderContent()
        },196f)
        header.slot(TextView(requireContext()).apply {
            text = "Program library"
            gravity = Gravity.CENTER
            textSize = 33f
            setTextColor(palette.textPrimary)
            typeface = SwonalFonts.interBlack(context)
        },352f)
        if (directLibrary) header.slot(button("My programs") {
            directLibrary = false
            renderContent()
        },146f)
        header.slot(button("Workouts") {
            if (ready()) {
                closeCatalog()
                showWorkouts(host)
            }
        },116f)
        header.slot(createProgramButton().apply {
            text = "+ Create"
            textSize = 20f
            background = palette.accentPillDrawable(resources.displayMetrics.density,10f)
            setTextColor(palette.accentTextColor)
        },118f)
        header.slot(button("×") { dismiss() }.apply { textSize=34f; contentDescription="Close" },54f)
        catalog.band(header,52,24)
        val search = searchInput("Search programs, exercises or goals", programQuery).apply {
            textSize = 23f
            setPadding(dp(24),0,dp(12),0)
            compoundDrawablePadding = dp(18)
            setCompoundDrawablesWithIntrinsicBounds(CatalogIcon("search",palette.textPrimary,dp(32)),null,null,null)
        }
        val searchRow = LinearLayout(requireContext())
        searchRow.addView(search, LinearLayout.LayoutParams(0,-1,1f))
        val done = button("Done") { dismissKeyboard(search) }.apply { visibility = View.GONE }
        searchRow.addView(done, LinearLayout.LayoutParams(dp(92),-1).apply { marginStart = dp(8) })
        search.setOnFocusChangeListener { _, focused -> done.visibility = if (focused) View.VISIBLE else View.GONE }
        val index = button("A–Z") {}
        val clear = button("Reset") {}
        catalog.band(searchRow,66,22)
        val controls = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
        catalog.addView(controls)
        val chooser = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
        catalog.addView(wrapScrollable(chooser, 260))
        val summary = LinearLayout(requireContext()).apply { gravity = Gravity.CENTER_VERTICAL }
        val count = TextView(requireContext()).apply {
            textSize = 34f
            typeface = SwonalFonts.interBlack(context)
            setTextColor(palette.textPrimary)
            gravity = Gravity.CENTER_VERTICAL
        }
        val sort = button("Name A–Z ▾") {}
        val jump = button("Jump to ▾") {}
        summary.slot(count,284f)
        summary.slot(sort,170f)
        fun separator() {
            summary.addView(View(requireContext()).apply { setBackgroundColor(palette.textMuted) },
                LinearLayout.LayoutParams(1,dp(39)).apply { marginStart=dp(24);marginEnd=dp(14) })
        }
        separator()
        summary.slot(jump,150f)
        separator()
        val list = button("☰") {}.apply { contentDescription="List view"; textSize=26f }
        val tiles = button("⊞") {}.apply { contentDescription="Grid view"; textSize=33f }
        summary.slot(list,63f,2)
        summary.slot(tiles,63f,2)
        catalog.band(summary,49,31)
        val rows = ProgramRows()
        val results = GridView(requireContext()).apply {
            horizontalSpacing = dp(18)
            verticalSpacing = dp(18)
            adapter = rows
            isVerticalScrollBarEnabled = true
        }
        fun remember() {
            resultPosition = results.firstVisiblePosition
            resultOffset = results.getChildAt(0)?.top ?: 0
        }
        rows.open = { plan ->
            if (ready() && plan in rows.items) {
                remember()
                closeCatalog()
                showLibraryDetail(host,plan)
            }
        }
        fun layoutResults(single: Boolean) {
            listMode = single
            results.numColumns = if (single) 1 else 2
            for (control in listOf(list,tiles)) {
                val selected = (control === list) == single
                control.isSelected = selected
                control.background = if (selected) palette.accentPillDrawable(resources.displayMetrics.density,10f)
                    else palette.elevatedPillDrawable(resources.displayMetrics.density,10f)
                control.setTextColor(if (selected) palette.accentTextColor else palette.textPrimary)
            }
            results.adapter = rows
            results.setSelection(resultPosition)
        }
        layoutResults(listMode)
        list.setOnClickListener { remember(); layoutResults(true) }
        tiles.setOnClickListener { remember(); layoutResults(false) }
        catalog.addView(results, LinearLayout.LayoutParams(-1,0,1f))
        val options = listOf(
            listOf("Beginner", "Intermediate", "Advanced", "All levels"),
            plans.map { it.weeks }.distinct().sorted().map { "$it wk" },
            plans.map { it.workoutsPerWeek }.distinct().sorted().map { "$it/wk" },
            plans.mapNotNull { it.trainingType }.distinct().sorted(),
            plans.flatMap { it.goals.orEmpty().split(",") }.filter { it.isNotBlank() }.distinct().sorted(),
            listOf("20 min", "30 min", "45 min", "60 min"),
            listOf("Full Body", "Upper Body", "Lower Body", "Core"),
            listOf("No bar", "No rope", "No bench", "No roller", "No straps")
        )
        val labels = listOf("Level", "Length", "Days/week", "Type", "Goal", "Max time", "Includes", "Exclude")

        fun grid(parent: LinearLayout, values: List<String>, selected: String?, select: (String) -> Unit) {
            val columns = ((resources.displayMetrics.widthPixels / resources.displayMetrics.density - 96) / 56)
                .toInt().coerceIn(4, 9)
            for (group in values.chunked(columns)) {
                val row = LinearLayout(requireContext())
                for (value in group) {
                    row.addView(makePillButton(value, selected == value) { select(value) },
                        LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(4) })
                }
                if (group.size < columns) row.addView(Space(requireContext()),
                    LinearLayout.LayoutParams(0, 1, (columns - group.size).toFloat()))
                parent.programRow(row)
            }
        }
        var panel = ""
        var queryJob: kotlinx.coroutines.Job? = null
        fun toggle(name: String, build: () -> Unit) {
            chooser.removeAllViews()
            panel = if (panel == name) "" else name
            if (panel.isNotEmpty()) {
                build()
                (chooser.parent as android.widget.ScrollView).scrollTo(0, 0)
            }
        }

        fun filter(query: String, restore: Boolean = false) {
            chooser.removeAllViews()
            panel = ""
            if (!restore) { resultPosition=0; resultOffset=0 }
            programQuery = query
            index.text = programInitial?.let { "Starts: $it" } ?: "A–Z"
            queryJob?.cancel()
            val engine = searchIndex ?: return
            val criteria = ProgramCriteria(programFilters.copyOf())
            val mode = shelfMode
            val stars = libraryStars
            val recent = recentPrograms
            queryJob = viewLifecycleOwner.lifecycleScope.launch {
                if (query.isNotBlank() && !restore) kotlinx.coroutines.delay(120)
                val filtered = withContext(kotlinx.coroutines.Dispatchers.Default) {
                    engine.find(query).filter { plan ->
                        (mode != "Favorites" || plan.id in stars) &&
                            (mode != "Recent" || plan.id in recent) &&
                            criteria.matches(plan)
                    }
                }
                if (isAdded && catalog.isAttachedToWindow) {
                    repo.uiStateFlow.first { !it.authChecking || it.authRequired || it.activeUser?.id != user }
                }
                if (!ready()) return@launch
                index.setOnClickListener {
                    toggle("letters") {
                        val initials = filtered.map { programInitialOf(it.name) }.distinct().sorted()
                        grid(chooser, listOf("All") + initials, programInitial ?: "All") { value ->
                            programInitial = value.takeUnless { it == "All" }
                            filter(query)
                        }
                    }
                }
                val ranked = when(shelfMode) {
                    "Recent" -> filtered.sortedBy { recentPrograms.indexOf(it.id) }
                    "Recommended" -> {
                        val previous=enrollmentHistory.map { it.name }.toSet()
                        val level=enrollmentHistory.firstOrNull()?.level ?: "Beginner"
                        val improving=scores.size>1 && scores.last().score.overall>scores.first().score.overall
                        val yesterday=System.currentTimeMillis()-DAY_MS
                        val recentlyTrained=enrollmentHistory.any { p -> p.history.any { !it.skipped && it.completedAtMs>yesterday } }
                        filtered.sortedByDescending { p ->
                            (if(p.name !in previous) 4 else 0) + (if(p.level==level) 3 else 0) +
                            (if(p.id in libraryStars) 2 else 0) +
                            (if(recentlyTrained && p.workoutsPerWeek<=3) 1 else 0) +
                            (if(highLoad.isNotEmpty() && p.trainingType?.contains("recovery",true)==true) 3 else 0) +
                            (if(highLoad.isNotEmpty() && p.workoutsPerWeek<=3) 2 else 0) +
                            (if(improving && p.goals?.contains("Build Muscle")==true) 1 else 0)
                        }
                    }
                    else -> filtered
                }
                val matches = ranked.filter { programInitial == null || programInitialOf(it.name) == programInitial }
                val visible = when (sortMode) {
                    "Name A–Z" -> matches.sortedBy { it.name.lowercase() }
                    "Name Z–A" -> matches.sortedByDescending { it.name.lowercase() }
                    "Length" -> matches.sortedBy { it.weeks }
                    else -> matches
                }
                count.text = when (visible.size) {
                    0 -> "No matches"
                    1 -> "1 program"
                    else -> "${visible.size} programs"
                }
                val defaultOrder = when {
                    query.isNotBlank() -> "Best match"
                    mode == "Recommended" -> "Best match"
                    mode == "Recent" -> "Recent"
                    else -> "Default"
                }
                sort.text = sortMode.ifEmpty { defaultOrder } + " ▾"
                sort.setOnClickListener {
                    toggle("sort") {
                        val choices = LinearLayout(requireContext())
                        for (label in listOf(defaultOrder,"Name A–Z","Name Z–A","Length")) {
                            choices.slot(button(label,label == sortMode.ifEmpty { defaultOrder }) {
                                sortMode = if (label==defaultOrder) "" else label
                                filter(search.text.toString())
                            },1f)
                        }
                        chooser.band(choices,54,12)
                    }
                }
                jump.visibility = View.VISIBLE
                jump.isEnabled = visible.isNotEmpty()
                rows.items = visible
                rows.notifyDataSetChanged()
                if (restore) results.setSelectionFromTop(resultPosition, resultOffset) else results.setSelection(0)
                jump.setOnClickListener {
                    toggle("jump") {
                        val pages = (visible.size + 9) / 10
                        grid(chooser, (0 until pages).map { (it * 10 + 1).toString() }, (results.firstVisiblePosition / 10 * 10 + 1).toString()) {
                            chooser.removeAllViews()
                            panel = ""
                            results.setSelection(it.toInt() - 1)
                        }
                    }
                }
            }
        }
        rows.favorite = { plan ->
            if (ready() && plan in rows.items) {
                remember()
                val enabled = plan.id !in libraryStars
                libraryStars = if (enabled) libraryStars+plan.id else libraryStars-plan.id
                saveShelf(ShelfEdit("favorite",plan.id,enabled))
                filter(search.text.toString(),restore=true)
            }
        }
        val strengthType = "Strength" !in options[4] && "Strength" in options[3]
        val goals = (programsByGoal(plans).keys.filter { it in options[4] } + listOfNotNull("Strength".takeIf { strengthType }))
            .sortedBy { when (it) { "Build Muscle" -> 0; "Get Lean" -> 1; "Strength" -> 2; else -> 3 } }
        var showAll = false
        fun drawControls() {
            controls.removeAllViews()
            fun LinearLayout.cell(view: TextView) {
                view.textSize = 20f
                slot(view,1f)
            }
            val shelves = LinearLayout(requireContext())
            for (mode in listOf("All", "Recommended", "Favorites", "Recent")) {
                shelves.cell(makePillButton(mode, shelfMode == mode) {
                    programInitial = null
                    sortMode = ""
                    shelfMode = mode
                    drawControls()
                    filter(search.text.toString())
                })
            }
            controls.band(shelves,59,19)
            controls.band(TextView(requireContext()).apply {
                text = "GOAL"
                typeface = SwonalFonts.sansExtraBold(context)
                textSize = 16f
                letterSpacing = .1f
                setTextColor(palette.textMuted)
            },24,5)
            val goalRow = LinearLayout(requireContext())
            val scroll = HorizontalScrollView(requireContext()).apply {
                isHorizontalScrollBarEnabled=false
                addView(goalRow,-2,-1)
            }
            for (goal in listOf("") + goals) {
                val isStrength = strengthType && goal == "Strength"
                val selected = if (isStrength) programFilters[3] == goal else goal.isNotEmpty() && goal == programFilters[4]
                val choice = button(goal.ifBlank { "All goals" },selected) {
                    if (!ready()) return@button
                    programFilters[4] = if (isStrength) "" else goal
                    val changes = mutableMapOf(shelfFilterKey(4) to programFilters[4])
                    if (isStrength || (strengthType && programFilters[3] == "Strength")) {
                        programFilters[3] = if (isStrength) "Strength" else ""
                        changes[shelfFilterKey(3)] = programFilters[3]
                    }
                    saveShelf(ShelfEdit("filter",filters=changes))
                    drawControls()
                    filter(search.text.toString())
                }
                if (goal.isNotEmpty()) {
                    choice.compoundDrawablePadding = dp(12)
                    choice.setCompoundDrawablesRelativeWithIntrinsicBounds(
                        catalogGoalIcon(choice.context,goal,if (selected) palette.accentTextColor else palette.textPrimary,dp(29)),null,null,null)
                }
                goalRow.addView(choice,LinearLayout.LayoutParams(-2,-1).apply {
                    choice.minimumWidth = dp(when(goal) { "" -> 172; "Build Muscle" -> 217; "Get Lean" -> 184; else -> 192 })
                    marginEnd=dp(15)
                })
                if (selected) scroll.post { scroll.scrollTo((choice.right-scroll.width).coerceAtLeast(0),0) }
            }
            controls.band(scroll,56,28)
            fun LinearLayout.filterButton(i: Int) {
                cell(makePillButton(programFilters[i].ifEmpty { labels[i] } + " ▾", programFilters[i].isNotEmpty()) {
                        toggle(labels[i]) {
                            for (choices in (listOf("") + options[i]).chunked(4)) {
                                val line = LinearLayout(requireContext())
                                for (choice in choices) {
                                    line.cell(makePillButton(choice.ifEmpty { "Any" }, programFilters[i] == choice) {
                                        programFilters[i] = choice
                                        val key = shelfFilterKey(i)
                                        saveShelf(ShelfEdit("filter", filters = mapOf(key to shelfFilters(programFilters)[key].orEmpty())))
                                        drawControls()
                                        filter(search.text.toString())
                                    })
                                }
                                chooser.band(line,55,6)
                            }
                        }
                    })
            }
            val quick = LinearLayout(requireContext())
            for (i in 0..2) quick.filterButton(i)
            val extra = listOf(3,5,6,7).count { programFilters[it].isNotEmpty() }
            val active = showAll || extra > 0
            val caption = if (extra == 0) "All filters" else "All filters ($extra)"
            quick.cell(makePillButton(caption, active) {
                showAll = !showAll
                panel = ""
                chooser.removeAllViews()
                drawControls()
            }.apply {
                compoundDrawablePadding = dp(6)
                setCompoundDrawablesRelativeWithIntrinsicBounds(
                    context.getDrawable(R.drawable.ic_program_filters)?.mutate()?.apply {
                        setTint(if (active) palette.accentTextColor else palette.textPrimary)
                    }, null, null, null)
            })
            controls.band(quick,58,32)
            if (showAll) {
                for (group in listOf(3,5,6,7).chunked(4)) {
                    val row = LinearLayout(requireContext())
                    for (i in group) row.filterButton(i)
                    controls.band(row,54,8)
                }
                (clear.parent as? ViewGroup)?.removeView(clear)
                (index.parent as? ViewGroup)?.removeView(index)
                val actions = LinearLayout(requireContext())
                actions.cell(index)
                actions.cell(clear)
                controls.band(actions,54,14)
            }
        }
        clear.setOnClickListener {
            programInitial = null
            showAll = false
            programFilters.fill("")
            shelfMode = "All"
            sortMode = ""
            search.setText("")
            saveShelf(ShelfEdit("reset"))
            drawControls()
            filter("")
        }
        search.doAfterTextChanged {
            programInitial = null
            filter(it.toString())
        }
        programFilters.indices.forEach { if (programFilters[it] !in options[it]) programFilters[it] = "" }
        drawControls()
        watchShelf(catalog) {
            if (ready()) {
                drawControls()
                filter(search.text.toString())
            }
        }
        count.text = "Loading programs…"
        jump.visibility = View.GONE
        val library = repo.localEngine.db.programLibrary
        catalogJob = viewLifecycleOwner.lifecycleScope.launch {
            if (searchIndex == null) {
                val movements = try {
                    library.programMovements()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    search.hint = "Search by program or goal"
                    emptyMap()
                }
                searchIndex = withContext(kotlinx.coroutines.Dispatchers.Default) { ProgramSearch(plans, movements) }
            }
            if (isAdded && catalog.isAttachedToWindow && repo.uiStateFlow.value.activeUser?.id == user) {
                repo.uiStateFlow.first { state ->
                    !state.authChecking || state.authRequired || state.activeUser?.id != user
                }
            }
            if (ready()) filter(search.text.toString(), restore = true)
        }
    }

    private fun showLibraryDetail(host: LinearLayout, plan: LibraryProgram) {
        (contentContainer.parent as? android.widget.ScrollView)?.scrollTo(0, 0)
        val library = repo.localEngine.db.programLibrary
        val userId = shelfUser
        host.removeAllViews()
        val back = { loadLibrary(host) }
        nestedBack = back
        (header.getChildAt(0) as TextView).text = "← Program library"
        val body = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
        host.addView(body)
        fun current() = isAdded && body.isAttachedToWindow &&
            repo.uiStateFlow.value.activeUser?.id == userId && !repo.uiStateFlow.value.authRequired &&
            !repo.isWeightCurrentlyEngaged()
        recentPrograms=(listOf(plan.id)+recentPrograms.filterNot { it==plan.id }).take(20)
        saveShelf(ShelfEdit("view", plan.id))
        val star=makePillButton(if(plan.id in libraryStars) "★ Favorite" else "☆ Favorite") {}
        star.setOnClickListener {
            if (!current() || repo.uiStateFlow.value.authChecking) return@setOnClickListener
            libraryStars=if(plan.id in libraryStars) libraryStars-plan.id else libraryStars+plan.id
            star.text=if(plan.id in libraryStars) "★ Favorite" else "☆ Favorite"
            saveShelf(ShelfEdit("favorite", plan.id, plan.id in libraryStars))
        }
        fun text(value: String, size: Int = 22, muted: Boolean = false) = pageTitle(value, size).apply {
            setPadding(dp(8), dp(7), dp(8), dp(7))
            if (muted) setTextColor(palette.textMuted)
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        val heading = LinearLayout(requireContext()).apply { gravity = Gravity.CENTER_VERTICAL }
        heading.addView(text(plan.name, 40).apply { typeface = SwonalFonts.interBlack(context) },
            LinearLayout.LayoutParams(0,-2,1f))
        heading.addView(star.apply { textSize = 20f },dp(168),dp(60))
        body.addView(heading, -1, -2)
        watchShelf(star) { star.text = if (plan.id in libraryStars) "★ Favorite" else "☆ Favorite" }
        val tags = listOfNotNull(plan.goals, plan.trainingType, plan.level).filter { it.isNotBlank() }.distinct()
        body.addView(text(tags.joinToString("  ·  "), 20).apply { setTextColor(palette.accentInk) })
        body.addView(text("${plan.weeks} weeks   ·   ${plan.workoutsPerWeek} days/week   ·   ${plan.workouts} workouts", 23))
        if (plan.description.isNotBlank()) body.addView(text(plan.description, 21, true))
        viewLifecycleOwner.lifecycleScope.launch {
            val days = try {
                library.days(plan.id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            if (!current()) return@launch
            if (days.isEmpty()) {
                body.addView(makeSectionLabel("Schedule unavailable"))
                body.programRow(makePillButton("Retry catalog") {
                    if (body.isAttachedToWindow && repo.canEditProgramForActiveLifter(userId)) loadLibrary(host)
                })
            }
            val previous = try {
                repo.localEngine.db.listPrograms(userId).firstOrNull { it.state.root == libraryPlanId(userId, plan.id) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (current()) {
                    body.programRow(makePillButton("Could not check enrollment · Retry") {
                        if (current()) showLibraryDetail(host, plan)
                    })
                }
                return@launch
            }
            if (!current()) return@launch
            if (days.isNotEmpty()) {
                val completed = previous?.completed ?: 0
                val label = when {
                    completed == days.size -> "Program complete"
                    previous == null -> "Start program · Week 1"
                    else -> "Resume · Workout ${completed + 1} of ${days.size}"
                }
                body.addView(text("Personalized weights and V1 modes. New exercises start at 5 lb. Check the load before lifting.", 19, true))
                val preferred = mutableSetOf<Int>()
                if (previous == null) body.weekdays(preferred, large = true)
                val start = makeAccentButton(if(previous?.state?.status=="left") "Restart from history" else label) {}.apply { textSize = 24f; minimumHeight = dp(76) }
                start.isEnabled = completed < days.size && previous?.state?.status!="left"
                body.programRow(start)
                var confirming = false
                start.setOnClickListener {
                    val r = repo
                    fun ready(): Boolean {
                        val ui = r.uiStateFlow.value
                        return isAdded && start.isAttachedToWindow && !ui.authRequired && !ui.authChecking &&
                            ui.activeUser?.id == userId && !r.isWeightCurrentlyEngaged()
                    }
                    if (!ready()) return@setOnClickListener
                    if (previous == null && !confirming) {
                        confirming = true
                        start.text = "Confirm enrollment · Your current program may pause"
                        return@setOnClickListener
                    }
                    start.isEnabled = false
                    start.text = "Preparing workouts…"
                    val generation = r.exerciseSelectionGeneration()
                    viewLifecycleOwner.lifecycleScope.launch {
                        try {
                            val enrolled = withContext(NonCancellable) {
                                check(ready())
                                val saved = r.localEngine.db.enrollLibraryProgram(userId, plan.id, preferred.sorted()) {
                                    r.canEditProgramForActiveLifter(userId)
                                }
                                r.notifyDirtySync()
                                r.refreshAppState()
                                r.emitLocalBroadcast("templates_updated")
                                saved
                            }
                            if (!ready() || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
                            val today=localDay(System.currentTimeMillis())
                            if(preferred.isNotEmpty() && enrolled.calendarDays(today).getOrNull(enrolled.completed)?.let { it>today }==true)
                                return@launch renderContent()
                            val nextId = enrolled.nextActiveTemplateId() ?: return@launch renderContent()
                            val next = r.localEngine.db.currentProgramTemplate(userId, enrolled.id, nextId)
                            if (!ready() || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
                            if (next == null) return@launch renderContent()
                            if (generation != r.exerciseSelectionGeneration()) return@launch
                            preview(next,enrolled)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (isAdded) Toast.makeText(requireContext(),
                                (e as? IllegalArgumentException)?.message ?: "Could not prepare program.", Toast.LENGTH_LONG).show()
                        } finally {
                            start.text = label
                            start.isEnabled = true
                        }
                    }
                }
            }
            if (days.isNotEmpty()) body.programRow(makePillButton("Use my saved routines") {
                if (current() && !repo.uiStateFlow.value.authChecking) adaptLibraryProgram(plan, days)
            }.apply { textSize = 21f })
            for ((week, entries) in days.groupBy { it.week }) {
                body.addView(pageTitle("Week $week", 28))
                for (entry in entries) {
                    val time = entry.seconds?.let { seconds -> " · ${(seconds + 30) / 60} min" }.orEmpty()
                    val info = LinearLayout(requireContext()).apply {
                        orientation = LinearLayout.VERTICAL
                        visibility = View.GONE
                    }
                    val day = "Day ${entry.day}"
                    val title = entry.title.takeUnless { it.equals("Week $week - $day", true) || it.equals(day, true) }
                    val name = listOfNotNull(day, title).joinToString("   ·   ") + time
                    val result = makePillButton(name) {}
                    result.textSize = 21f
                    result.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    result.setPadding(dp(20),dp(10),dp(20),dp(10))
                    result.text = "＋   $name"
                    result.setOnClickListener dayClick@{
                        if (!current() || repo.uiStateFlow.value.authChecking) return@dayClick
                        if (info.visibility == View.VISIBLE) {
                            info.visibility = View.GONE
                            result.text = "＋   $name"
                            return@dayClick
                        }
                        info.visibility = View.VISIBLE
                        result.text = "−   $name"
                        if (info.childCount != 0) return@dayClick
                        info.addView(makeSectionLabel("Loading sets…"))
                        viewLifecycleOwner.lifecycleScope.launch {
                            val sets = try {
                                library.sets(entry.workoutId, repo.localEngine.listExercises())
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                emptyList()
                            }
                            if (current()) {
                                info.removeAllViews()
                                if (sets.isEmpty()) info.addView(makeSectionLabel("Sets unavailable"))
                                for ((block, steps) in sets.groupBy { it.block }) {
                                    info.addView(text(block?.let { "Block $it" } ?: "Sets", 23))
                                    info.addView(text(steps.joinToString("\n\n") { step ->
                                        listOfNotNull("${step.position}. ${step.movement}", step.side,
                                            when {
                                                step.matchMethod == "rest" -> null
                                                step.exerciseId == null -> "Unmapped"
                                                step.swonalName == step.movement -> "✓ Swonal"
                                                else -> "Swonal · ${step.swonalName}"
                                            },
                                            step.reps?.let { "$it reps" }, step.seconds?.let { "$it sec" },
                                            if (step.warmUp == 1) "Warm-up" else null, step.modes, step.note,
                                            step.repetition?.let { "Set $it of ${step.repetitionTotal ?: it}" },
                                            step.weightPercentage?.let { "${it.toFloat()}%" }).joinToString(" · ")
                                    }, 19, true))
                                }
                            }
                        }
                    }
                    body.programRow(result)
                    body.addView(info)
                }
            }
        }
    }

    private fun beginProgramDraft() {
        if (programDraft == null) programDraft = ProgramDraft.EDITING
        nestedBack = ::leaveProgramDraft
    }

    private fun leaveProgramDraft() {
        val ui = repo.uiStateFlow.value
        val session = ui.sessionState
        if (programDraft == ProgramDraft.WAKE_PENDING && session.activeSessionId == null &&
            !session.partnerModeEnabled && session.queuedWorkout == null && ui.routineSteps.isEmpty() &&
            ui.restSecondsRemaining == 0) {
            navigate(-2)
            (activity as? MainActivity)?.deferWakePickerForMotorWarning()
        } else {
            renderContent()
        }
    }

    private fun adaptLibraryProgram(plan: LibraryProgram, days: List<LibraryDay>) {
        val state = repo.uiStateFlow.value
        val userId = state.activeUser?.id ?: return
        if (state.authRequired || repo.isWeightCurrentlyEngaged()) return
        val routines = state.templates.filter { it.userId == userId }.associateBy { it.id }
        val chosen = mutableMapOf<String, String>()
        val host = contentContainer
        host.removeAllViews()
        host.programRow(makePillButton("Back to programs") { leaveProgramDraft() })
        host.addView(makeCardHeading(plan.name, "Choose a saved routine for each workout. Repeated workouts use the same routine."))
        if (routines.isEmpty()) {
            host.addView(makeSectionLabel("Save a routine for this lifter first"))
            return
        }
        beginProgramDraft()
        val selector = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
        host.addView(selector)
        val unique = days.distinctBy { it.workoutId }
        fun pick(index: Int) {
            selector.removeAllViews()
            if (index > 0) selector.programRow(makePillButton("Previous workout") { pick(index - 1) })
            if (index == unique.size) {
                selector.programRow(makeAccentButton("Review my version") {
                    val weeks = days.groupBy { it.week }.toSortedMap().values.map { week ->
                        week.map { chosen.getValue(it.workoutId) }
                    }
                    buildProgram(userId, routines, plan, weeks)
                })
                return
            }
            val day = unique[index]
            selector.addView(makeCardHeading("Workout ${index + 1} of ${unique.size}", "Week ${day.week} · D${day.day} · ${day.title}"))
            for (tpl in routines.values) {
                val label = tpl.name + if (tpl.archivedAt == null) "" else " (archived)"
                selector.programRow(makePillButton(label, active = chosen[day.workoutId] == tpl.id) {
                    chosen[day.workoutId] = tpl.id
                    pick(index + 1)
                })
            }
        }
        pick(0)
    }

    private fun buildProgram(
        userId: String,
        routines: Map<String, WorkoutTemplate>,
        source: LibraryProgram? = null,
        initialWeeks: List<List<String>> = listOf(emptyList())
    ) {
        val r = repo
        val host = contentContainer
        host.removeAllViews()
        host.programRow(makePillButton("Back to programs") { leaveProgramDraft() })
        if (routines.isEmpty()) {
            host.addView(makeSectionLabel("Save a routine for this lifter first"))
            return
        }
        beginProgramDraft()
        val name = makeInput("Program name", source?.name.orEmpty())
        val description = makeInput("About this program (optional)", source?.description.orEmpty())
        val levels = listOf("All levels", "Beginner", "Intermediate", "Advanced")
        var level = levels.indexOf(source?.level).coerceAtLeast(0)
        val difficulty = makePillButton(levels[level]) {}
        difficulty.setOnClickListener {
            level = (level + 1) % levels.size
            difficulty.text = levels[level]
        }
        val preferred = mutableSetOf<Int>()
        val weeks = initialWeeks.map { it.toMutableList() }.toMutableList()
        val schedule = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
        val controls = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
        val save = makeAccentButton("Save program") {}
        val fields = LinearLayout(requireContext())
        fields.addView(name, LinearLayout.LayoutParams(0, dp(52), 1f))
        fields.addView(difficulty, LinearLayout.LayoutParams(dp(156), dp(52)).apply { marginStart = dp(8) })
        host.programRow(fields)
        host.programRow(schedule)
        lateinit var picker: ProgramWeekView
        fun programTitle() = name.text.toString().trim().ifBlank { "New program" }
        fun renderSchedule() {
            val now = System.currentTimeMillis()
            val plan = TrainingProgram(userId, programTitle(), weeks, createdAtMs = now,
                run = ProgramRun("preview", now, weekdays = preferred.sorted()))
            val dates = plan.calendarDays(localDay(now))
            val day = if (weeks.last().isEmpty()) localDay(now) + weeks.lastIndex * 7 else dates.last()
            schedule.removeAllViews()
            schedule.addView(programCalendar(plan, routines, day) { picker = it })
            controls.removeAllViews()
            val buttons = mutableListOf<Pair<String, () -> Unit>>()
            if (weeks.last().isNotEmpty() && weeks.size < 52) {
                buttons.add("+ Add week" to { weeks.add(mutableListOf()); renderSchedule() })
                buttons.add("Repeat last week" to { weeks.add(weeks.last().toMutableList()); renderSchedule() })
            }
            if (weeks.size > 1 || weeks.last().isNotEmpty()) {
                buttons.add((if (weeks.last().isEmpty()) "Undo week" else "Undo last workout") to {
                    if (weeks.last().isEmpty()) weeks.removeAt(weeks.lastIndex)
                    else weeks.last().removeAt(weeks.last().lastIndex)
                    renderSchedule()
                })
            }
            controls.actions(*buttons.toTypedArray())
            if (weeks.last().size < 7) {
                controls.addView(makeSectionLabel("Week ${weeks.size} · Choose workout ${weeks.last().size + 1}"))
                for (tpl in routines.values) {
                    controls.programRow(makePillButton("+ ${tpl.name}" + if (tpl.archivedAt != null) " (archived)" else "") {
                        weeks.last().add(tpl.id)
                        renderSchedule()
                    })
                }
            }
        }
        name.doAfterTextChanged { picker.rename(programTitle()) }
        host.weekdays(preferred) { renderSchedule() }
        host.programRow(description)
        host.programRow(save)
        host.addView(controls)
        renderSchedule()
        save.setOnClickListener {
            if (r.uiStateFlow.value.authRequired || r.uiStateFlow.value.authChecking || r.uiStateFlow.value.activeUser?.id != userId || r.isWeightCurrentlyEngaged()) return@setOnClickListener
            val plan = TrainingProgram(userId, name.text.toString().trim(), weeks.map { it.toList() },
                description.text.toString().trim(), levels[level],weekdays=preferred.sorted())
            if (runCatching { plan.validate() }.isFailure) {
                Toast.makeText(requireContext(), "Enter a name (1–100 characters), up to 2000 characters about the program and a workout each week.", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            save.isEnabled = false
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    withContext(NonCancellable) {
                        r.localEngine.db.createProgram(plan) {
                            r.canEditProgramForActiveLifter(userId)
                        }
                        r.notifyDirtySync()
                        r.refreshAppState()
                        r.emitLocalBroadcast("templates_updated")
                    }
                    if (isAdded && save.isAttachedToWindow) leaveProgramDraft()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (isAdded && save.parent != null) {
                        save.isEnabled = true
                        Toast.makeText(requireContext(), "Could not save. Check the selected routines.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun routinesTabLabel(): String =
        "Saved Routines (${repo.uiStateFlow.value.templates.count { it.archivedAt == null }})"

    /** Sort chips (remembered on this device) and the Archived toggle, under the lifter filter. */
    private fun buildSortRow(archivedCount: Int): LinearLayout {
        val row = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val current = repo.prefs.routineSort
        RoutineSort.values().forEach { option ->
            row.addView(makePillButton(option.label, active = current == option) {
                repo.prefs.routineSort = option
                renderContent()
            }.apply {
                textSize = 11.5f
                contentDescription = "Sort routines: ${option.label}"
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply {
                    marginEnd = dp(6)
                }
            })
        }
        row.addView(View(requireContext()).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        row.addView(makePillButton(if (showArchived) "Back to Saved" else "Archived ($archivedCount)", active = showArchived) {
            showArchived = !showArchived
            renderContent()
        }.apply {
            textSize = 11.5f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48))
        })
        return row
    }

    /** Archive or restore, then refresh the list. History, schedule and blocks are kept either way. */
    private fun setArchived(tpl: WorkoutTemplate, archived: Boolean) {
        // Read now: once the write suspends, the dialog may be closed, and `repo` (requireActivity())
        // would throw then.
        val r = repo
        viewLifecycleOwner.lifecycleScope.launch {
            // Not cancelled by closing the dialog: the write commits either way, and the list and
            // sync have to follow it.
            val updated = withContext(NonCancellable) {
                val result = runCatching { r.localEngine.setTemplateArchived(tpl.id, archived) }.getOrNull()
                r.refreshAppState()
                r.notifyDirtySync()
                r.emitLocalBroadcast("templates_updated")
                result
            }
            if (!isAdded) return@launch
            val msg = when {
                updated == null -> if (archived) "Could not archive \"${tpl.name}\"" else "Could not restore \"${tpl.name}\""
                archived -> "Archived \"${tpl.name}\". Find it under Archived."
                else -> "Restored \"${tpl.name}\" to Saved Routines."
            }
            Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
            renderContent()
        }
    }

    /**
     * Copies [tpl] to [target] (a duplicate for its own lifter), then refreshes the list and sync. The
     * steps are copied as they are (`LocalWorkoutEngine.copyTemplate`); the active lifter and the
     * current workout don't change.
     */
    private fun copyRoutine(tpl: WorkoutTemplate, target: RoutineCopy.Target) {
        if (copyInFlight || repo.uiStateFlow.value.authRequired) return
        copyInFlight = true
        // Read now: once the write suspends, the dialog may be closed, and `repo` (requireActivity())
        // would throw then.
        val r = repo
        renderContent()
        viewLifecycleOwner.lifecycleScope.launch {
            val msg = try {
                // Not cancelled by closing the dialog: the write commits either way, and the list and
                // sync have to follow it.
                withContext(NonCancellable) {
                    val copy = r.localEngine.copyTemplate(tpl.id, target.userId)
                    if (copy != null) {
                        try {
                            r.refreshAppState()
                            r.notifyDirtySync()
                            r.emitLocalBroadcast("templates_updated")
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // Defensive (refreshAppState handles its own errors today): the copy is
                            // committed, so it is still reported as copied.
                        }
                    }
                    when {
                        copy == null -> "Could not copy \"${tpl.name}\": the routine or lifter no longer exists."
                        target.duplicate -> "Duplicated \"${tpl.name}\" for ${target.name} as \"${copy.name}\"."
                        // The copy's name differs (shortened past the sync limit, or renamed meanwhile).
                        copy.name != tpl.name -> "Copied \"${tpl.name}\" to ${target.name} as \"${copy.name}\"."
                        else -> "Copied \"${tpl.name}\" to ${target.name}."
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: UnknownExerciseException) {
                // Its message lists exercise ids, which mean nothing on the kiosk screen.
                "Could not copy \"${tpl.name}\": some of its exercises are missing or deleted. Edit the routine first."
            } catch (e: IllegalArgumentException) {
                "Could not copy \"${tpl.name}\": it has no steps."
            } catch (e: Exception) {
                "Could not copy \"${tpl.name}\"."
            } finally {
                copyInFlight = false
            }
            if (!isAdded) return@launch
            // Closes this routine's panel; one opened for another routine meanwhile stays open.
            if (copySourceId == tpl.id) copySourceId = null
            Toast.makeText(requireContext(), msg, Toast.LENGTH_LONG).show()
            renderContent()
        }
    }

    /**
     * The lifter picker for copying [tpl], inline in the Routines tab (no new modal): other lifters
     * first, then a duplicate for its own lifter, with the weight warning and Cancel.
     */
    private fun renderCopyPanel(tpl: WorkoutTemplate) {
        val ui = repo.uiStateFlow.value
        val p = palette
        val owner = ui.users.firstOrNull { it.id == tpl.userId }

        contentContainer.addView(TextView(requireContext()).apply {
            text = "Copy \"${tpl.name}\""
            textSize = 16f
            typeface = SwonalFonts.sansExtraBold(requireContext())
            setTextColor(p.textPrimary)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        contentContainer.addView(TextView(requireContext()).apply {
            text = if (owner != null) {
                "Weights are copied from ${owner.name}'s routine — review them before lifting. The schedule and history aren't copied."
            } else {
                "Weights are copied as they are — review them before lifting. The schedule and history aren't copied."
            }
            textSize = 13f
            setTextColor(p.textMuted)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
                bottomMargin = dp(12)
            }
        })

        val targets = RoutineCopy.targets(ui.users, tpl.userId)
        if (targets.isEmpty()) {
            contentContainer.addView(TextView(requireContext()).apply {
                text = "No lifters to copy to."
                textSize = 13f
                setTextColor(p.textMuted)
                setPadding(0, dp(4), 0, dp(12))
            })
        }
        targets.forEach { target ->
            val label = if (target.duplicate) "Duplicate for ${target.name}" else "Copy to ${target.name}"
            contentContainer.addView(makePillButton(label) {
                copyRoutine(tpl, target)
            }.apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                contentDescription = "$label \"${tpl.name}\""
                isEnabled = !copyInFlight
                alpha = if (copyInFlight) 0.45f else 1f
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                    bottomMargin = dp(8)
                }
            })
        }

        contentContainer.addView(makePillButton("Cancel") {
            copySourceId = null
            renderContent()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply {
                topMargin = dp(4)
            }
        })
    }

    private fun renderRoutinesTab() {
        val ui = repo.uiStateFlow.value
        val activeUserId = ui.activeUser?.id
        val d = resources.displayMetrics.density
        val p = palette

        // The copy panel replaces the list while it's open; a routine deleted meanwhile closes it.
        copySourceId?.let { id ->
            val source = ui.templates.firstOrNull { it.id == id }
            if (source != null) {
                renderCopyPanel(source)
                return
            }
            copySourceId = null
        }

        val topControls = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        // Horizontal filter chips: Active Lifter, All Lifters, plus individual household profiles
        val filterScroll = HorizontalScrollView(requireContext()).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            ).apply { marginEnd = dp(8) }
        }
        val filterRow = LinearLayout(requireContext()).apply { orientation = LinearLayout.HORIZONTAL }
        val filters = mutableListOf("ACTIVE" to "Active Lifter", "ALL" to "All Lifters")
        ui.users.forEach { u -> filters += u.id to u.name }

        filters.forEach { (key, label) ->
            filterRow.addView(makePillButton(label, active = selectedLifterFilter == key) {
                selectedLifterFilter = key
                renderContent()
            }.apply {
                textSize = 11.5f
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply {
                    marginEnd = dp(6)
                }
            })
        }
        filterScroll.addView(filterRow)
        topControls.addView(filterScroll)
        topControls.addView(makeAccentButton("+ New Routine") {
            val fm = parentFragmentManager
            if (!fm.isStateSaved && fm.findFragmentByTag("routine_builder") == null) {
                RoutineBuilderDialog.newInstance(null) {
                    if (isAdded && dialog?.isShowing == true) renderContent()
                }.show(fm, "routine_builder")
            }
        }.apply {
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36))
        })
        contentContainer.addView(topControls)

        val lifterTemplates = ui.templates.filter { tpl ->
            when (selectedLifterFilter) {
                "ALL" -> true
                "ACTIVE" -> activeUserId == null || tpl.userId == activeUserId
                else -> tpl.userId == selectedLifterFilter
            }
        }
        contentContainer.addView(buildSortRow(lifterTemplates.count { it.archivedAt != null }))
        val filtered = RoutineListOrder.visible(lifterTemplates, showArchived, repo.prefs.routineSort)

        if (filtered.isEmpty()) {
            contentContainer.addView(TextView(requireContext()).apply {
                text = if (showArchived) {
                    "No archived routines. Archive one-off workouts you've done to keep the saved list short; they keep their history and can be restored."
                } else {
                    "No saved routines found. Tap '+ New Routine' to create one directly on Tonal!"
                }
                setTextColor(p.textMuted)
                textSize = 13f
                setPadding(dp(8), dp(20), dp(8), dp(20))
            })
            return
        }

        // Today's scheduled routines stay on top in the main list; the chosen sort orders the rest
        // (sortedByDescending is stable).
        val todayDow = java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_WEEK) - 1 // 0=Sun..6=Sat
        val sortedFiltered = if (showArchived) filtered else filtered.sortedByDescending { tpl -> todayDow in tpl.scheduleDays }

        sortedFiltered.chunked(2).forEach { pair ->
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }
            pair.forEachIndexed { idx, tpl ->
                row.addView(buildRoutineCard(tpl, d).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                        if (idx == 0 && pair.size == 2) marginEnd = dp(10)
                    }
                })
            }
            if (pair.size == 1) {
                // The filler must also be MATCH_PARENT: a WRAP_CONTENT LinearLayout
                // only sizes to its tallest child when every child is MATCH_PARENT,
                // otherwise it uses the fixed-height children and a lone tile collapses.
                row.addView(Space(requireContext()).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                })
            }
            contentContainer.addView(row)
        }
    }

    private fun buildRoutineCard(tpl: WorkoutTemplate, d: Float): LinearLayout {
        val ui = repo.uiStateFlow.value
        val p = palette
        val owner = ui.users.firstOrNull { it.id == tpl.userId }
        val blocks = tpl.blocks.ifEmpty {
            runCatching { SwonalJson.decodeFromString<List<WorkoutBlock>>(tpl.blocksJson) }.getOrDefault(emptyList())
        }
        val totalSets = blocks.sumOf { blk -> blk.items.sumOf { it.sets } }
        val todayDow = java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_WEEK) - 1
        val isArchived = tpl.archivedAt != null
        // An archived routine keeps its schedule (for when it's restored) but isn't today's.
        val isScheduledToday = !isArchived && todayDow in tpl.scheduleDays

        return LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            background = p.elevatedPillDrawable(d, 14f, interactive = false)
            setPadding(dp(14), dp(14), dp(14), dp(14))

            val meta = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            if (owner != null) {
                val ownerColor = ColorMath.parseHexColor(owner.accentColor)
                meta.addView(TextView(requireContext()).apply {
                    text = owner.name
                    textSize = 10.5f
                    typeface = SwonalFonts.sansBold(requireContext())
                    setTextColor(ColorMath.getContrastTextColor(ownerColor))
                    background = GradientDrawable().apply {
                        setColor(ownerColor)
                        cornerRadius = dpf(8f)
                    }
                    setPadding(dp(8), dp(2), dp(8), dp(2))
                })
            }
            if (isArchived) {
                meta.addView(TextView(requireContext()).apply {
                    text = "ARCHIVED"
                    textSize = 9.5f
                    typeface = SwonalFonts.sansExtraBold(requireContext())
                    setTextColor(p.textMuted)
                    background = p.elevatedPillDrawable(d, 7f, interactive = false)
                    setPadding(dp(6), dp(2), dp(6), dp(2))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dp(6) }
                })
            }
            if (isScheduledToday) {
                meta.addView(TextView(requireContext()).apply {
                    text = "TODAY"
                    textSize = 9.5f
                    typeface = SwonalFonts.sansExtraBold(requireContext())
                    setTextColor(p.successText)
                    background = p.successPillDrawable(d, 7f, interactive = false)
                    setPadding(dp(6), dp(2), dp(6), dp(2))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dp(6) }
                })
            }
            meta.addView(TextView(requireContext()).apply {
                text = "${blocks.size} blocks • $totalSets sets"
                textSize = 11f
                typeface = SwonalFonts.monoBold(requireContext())
                fontFeatureSettings = "tnum"
                setTextColor(p.textMuted)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) }
            })
            addView(meta)

            val nameRow = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            nameRow.addView(TextView(requireContext()).apply {
                text = tpl.name
                textSize = 15f
                typeface = SwonalFonts.sansExtraBold(requireContext())
                setTextColor(p.textPrimary)
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            // In the name row: the action row below has no room for a fourth button.
            nameRow.addView(makePillButton("Copy") {
                if (repo.uiStateFlow.value.authRequired) return@makePillButton
                copySourceId = tpl.id
                renderContent()
            }.apply {
                textSize = 12f
                contentDescription = "Copy ${tpl.name} to a lifter"
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply {
                    marginStart = dp(8)
                }
            })
            addView(nameRow)

            if (!tpl.description.isNullOrBlank()) {
                addView(TextView(requireContext()).apply {
                    text = tpl.description
                    textSize = 12f
                    setTextColor(p.textMuted)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(4) }
                })
            }

            if (blocks.isNotEmpty()) {
                val summary = blocks.joinToString(" • ") { blk ->
                    "${blk.blockType.replace('_', ' ')} (${blk.items.size})"
                }
                addView(TextView(requireContext()).apply {
                    text = summary
                    textSize = 10f
                    typeface = SwonalFonts.monoBold(requireContext())
                    setTextColor(p.accentInk)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(8) }
                })
            }

            // Interactive 7-day schedule pill selector (0=Sun..6=Sat)
            val dayLabels = listOf("S", "M", "T", "W", "T", "F", "S")
            val scheduleRow = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            }
            dayLabels.forEachIndexed { dayIdx, letter ->
                val active = dayIdx in tpl.scheduleDays
                scheduleRow.addView(TextView(requireContext()).apply {
                    text = letter
                    textSize = 10.5f
                    gravity = Gravity.CENTER
                    typeface = SwonalFonts.monoBold(requireContext())
                    setTextColor(if (active) p.accentTextColor else p.textMuted)
                    background = if (active) p.accentPillDrawable(d, 8f) else p.elevatedPillDrawable(d, 8f)
                    layoutParams = LinearLayout.LayoutParams(0, dp(28), 1f).apply {
                        if (dayIdx < dayLabels.lastIndex) marginEnd = dp(4)
                    }
                    setOnClickListener {
                        val next = if (active) tpl.scheduleDays - dayIdx else (tpl.scheduleDays + dayIdx).sorted()
                        repo.updateTemplateSchedule(tpl, next)
                        renderContent()
                    }
                })
            }
            addView(scheduleRow)

            addView(View(requireContext()).apply {
                layoutParams = LinearLayout.LayoutParams(1, 0, 1f)
            })

            val actionRow = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            }
            actionRow.addView(makePillButton("Edit") {
                val fm = parentFragmentManager
                if (!fm.isStateSaved && fm.findFragmentByTag("routine_builder") == null) {
                    RoutineBuilderDialog.newInstance(tpl.id) {
                        if (isAdded && dialog?.isShowing == true) renderContent()
                    }.show(fm, "routine_builder")
                }
            }.apply {
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(48)
                ).apply { marginEnd = dp(8) }
            })
            actionRow.addView(makePillButton(if (isArchived) "Restore" else "Archive") {
                setArchived(tpl, archived = !isArchived)
            }.apply {
                textSize = 12f
                contentDescription = if (isArchived) "Restore ${tpl.name} to saved routines" else "Archive ${tpl.name}"
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(48)
                ).apply { marginEnd = dp(8) }
            })
            // "Start Today" (not "Start Today's Routine") so the label fits beside Edit and Archive.
            actionRow.addView(makeAccentButton(if (isScheduledToday) "Start Today" else "Start Routine") {
                repo.startWorkoutTemplate(tpl)
                dismiss()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
            })
            addView(actionRow)
        }
    }

    private fun renderExercisesTab() {
        val ui = repo.uiStateFlow.value
        val owner = ui.activeUser?.id ?: return
        val browser = ExerciseBrowser(requireActivity() as MainActivity, viewLifecycleOwner, palette, ui,
            searchInput("Search movements...")) { exercise ->
            val live = repo.uiStateFlow.value
            if (isResumed && !live.authRequired && !live.authChecking && live.activeUser?.id == owner &&
                live.safetyEvent == null && !repo.isWeightCurrentlyEngaged() && exercise in live.exercises) {
                if (repo.selectFreeExercise(exercise, expectedUserId = owner)) dismiss()
            }
        }
        nestedBack = {
            if (browser.inGroup) browser.allGroups() else navigate(-1)
        }
        contentContainer.addView(pageTitle("Exercise library",42), -1, dp(86))
        contentContainer.addView(browser)
    }
}
