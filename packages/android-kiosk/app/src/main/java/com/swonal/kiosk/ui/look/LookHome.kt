package com.swonal.kiosk.ui.look

import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextClock
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.swonal.kiosk.db.TrainingProgram
import com.swonal.kiosk.db.currentProgramTemplate
import com.swonal.kiosk.db.listPrograms
import com.swonal.kiosk.model.BarWeight
import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.HeldWorkout
import com.swonal.kiosk.model.User
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.net.KioskUiState
import com.swonal.kiosk.ui.StreakFlame
import com.swonal.kiosk.ui.dialogs.AppSettingsDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.util.Locale

/** The new look's screens before a set: who is lifting, Home, Free Lift's list and people taking turns. */
internal class LookHome(private val look: WorkoutLook) {
    private val repo = look.repo
    private lateinit var k: LookKit
    private lateinit var who: FrameLayout
    private lateinit var home: FrameLayout
    private lateinit var free: FrameLayout
    private lateinit var share: FrameLayout

    private lateinit var people: LinearLayout
    private lateinit var open: TextView
    private lateinit var homeBox: LinearLayout
    private lateinit var filters: LinearLayout
    private lateinit var search: EditText
    private lateinit var shareBox: LinearLayout
    private val list = ExerciseList()

    private var plan: TrainingProgram? = null
    private var planUser: String? = null
    private val refresh = MutableStateFlow(0)

    /** The routine the lifter's program is on now; null without one. */
    val programTemplateName: String?
        get() = programTemplate(look.ui.templates)?.name

    /** Free Lift's list was opened from the workout screen, so Back goes there. */
    var freeFromLift = false
        private set
    private var movement: String? = null
    private var part: String? = null

    /** Who takes turns, in the order they were tapped. */
    private val turns = mutableListOf<String>()
    private var key = ""

    fun build(kit: LookKit) {
        k = kit
        fun layer() = k.place(look.frame, FrameLayout(k.ctx), 0f, 0f, LookKit.MATCH, LookKit.MATCH).also { it.visibility = View.GONE }
        who = layer()
        home = layer()
        free = layer()
        share = layer()
        buildWho()
        homeBox = k.place(home, k.column(8f), 70f, 366f, 300f, LookKit.WRAP)
        buildFree()
        shareBox = k.place(share, k.column(8f), 30f, 170f, 380f, LookKit.WRAP)
        key = ""
    }

    fun showScreen(screen: LookScreen) {
        who.visibility = if (screen == LookScreen.WHO) View.VISIBLE else View.GONE
        home.visibility = if (screen == LookScreen.HOME) View.VISIBLE else View.GONE
        free.visibility = if (screen == LookScreen.FREE) View.VISIBLE else View.GONE
        share.visibility = if (screen == LookScreen.SHARE) View.VISIBLE else View.GONE
        if (screen != LookScreen.FREE) hideKeyboard()
        if (screen == LookScreen.HOME) refresh.value++
        key = ""
        render()
    }

    /** The lifter's program, read off the main thread when the lifter, their sets, the day or this screen changes. */
    suspend fun observe(): Unit = coroutineScope {
        launch {
            repo.heldWorkouts.collect {
                key = ""
                render()
            }
        }
        val user = repo.uiStateFlow.map { ui -> ui.activeUser?.id.takeUnless { ui.authRequired || ui.authChecking } }.distinctUntilChanged()
        combine(user, repo.setsLoggedFlow, StreakFlame.dayTicks(), refresh) { id, _, _, _ -> id }.collectLatest { id ->
            val found = try {
                id?.let { withContext(Dispatchers.IO) { repo.localEngine.db.listPrograms(it) } }?.firstOrNull { it.nextActiveTemplateId() != null }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            planUser = id
            plan = found
            key = ""
            render()
        }
    }

    private fun programTemplate(all: List<WorkoutTemplate>): WorkoutTemplate? =
        plan?.takeIf { planUser == look.ui.activeUser?.id }?.nextActiveTemplateId()?.let { id -> all.firstOrNull { it.id == id } }

    fun render() {
        if (!::k.isInitialized) return
        val ui = look.ui
        // Redrawn only when something it shows changed: state arrives every second while a timer runs.
        val next = "${look.place.shown}|${ui.users.hashCode()}|${ui.activeUser?.id}|${ui.templates.hashCode()}|${ui.activeTemplateName}|${System.identityHashCode(ui.exercises)}|${ui.prs.hashCode()}|${ui.activeUnit}|${plan?.id}|${plan?.completed}|$turns|$movement|$part"
        if (next == key) return
        key = next
        when (look.place.shown) {
            LookScreen.WHO -> drawWho()
            LookScreen.HOME -> drawHome()
            LookScreen.FREE -> drawFree()
            LookScreen.SHARE -> drawShare()
            LookScreen.LIFT -> Unit
        }
    }

    fun openAppSettings() {
        val fm = look.activity.supportFragmentManager
        if (!fm.isStateSaved && fm.findFragmentByTag("app_settings") == null) AppSettingsDialog().show(fm, "app_settings")
    }

    // ---------------------------------------------------------------- who's lifting

    private fun buildWho() {
        val c = k.c
        fun clock(size: Float, h12: String, h24: String, color: Int) = TextClock(k.ctx).apply {
            format12Hour = h12
            format24Hour = h24
            includeFontPadding = false
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_PX, size * k.s)
            typeface = if (size > 30f) com.swonal.kiosk.theme.SwonalFonts.sansExtraBold(k.ctx) else com.swonal.kiosk.theme.SwonalFonts.sansRegular(k.ctx)
            setTextColor(color)
        }
        k.place(who, clock(74f, "h:mm", "H:mm", c.text), 0f, 142f, LookKit.MATCH, 78f)
        k.place(who, clock(15f, "EEEE, MMMM d", "EEEE, MMMM d", c.muted), 0f, 224f, LookKit.MATCH, 20f)
        val title = k.place(who, k.text(24f, 800, c.text, "Who's lifting?"), 0f, 330f, LookKit.MATCH, 30f)
        title.gravity = Gravity.CENTER
        people = k.place(who, k.column(16f), 30f, 384f, 380f, LookKit.WRAP)
        people.gravity = Gravity.CENTER_HORIZONTAL
        open = k.place(who, k.text(13.5f, 400, c.muted), 30f, 690f, 380f, 20f)
        open.gravity = Gravity.CENTER
    }

    private fun person(name: String, face: View, onTap: () -> Unit): View {
        val col = k.column(7f).apply { gravity = Gravity.CENTER_HORIZONTAL }
        col.addView(face, k.lp(FACE, FACE))
        col.addView(k.text(14f, 600, k.c.text, name).apply { gravity = Gravity.CENTER }, k.lp(LookKit.MATCH, LookKit.WRAP))
        return k.tap(col, onTap)
    }

    private fun face(u: User) = k.avatar(u.name, ColorMath.parseHexColor(u.accentColor, k.c.accent), FACE)

    private fun drawWho() {
        val ui = look.ui
        people.removeAllViews()
        val add = LookIcon(k.ctx, "M9 3v12M3 9h12", k.c.text).apply {
            background = k.box(k.c.over(0.1f), FACE / 2f)
            setPadding(k.u(18f), k.u(18f), k.u(18f), k.u(18f))
        }
        val all = ui.users.map { u -> person(u.name, face(u)) { look.logIn(u.id) } } + person("Add", add) { openAppSettings() }
        all.chunked(4).forEach { some ->
            val row = k.row(14f).apply { gravity = Gravity.CENTER }
            some.forEach { row.addView(it, k.lp(80f, LookKit.WRAP)) }
            people.addView(row, k.lp(LookKit.MATCH, LookKit.WRAP))
        }
        if (ui.users.size > 1 && ui.sessionState.activeSessionId == null) {
            people.addView(k.pill("Take turns", 14f, 20f, 40f) { startSharing() }, k.lp(LookKit.WRAP, 40f))
        }
        val working = ui.sessionState.activeSessionId != null || ui.routineSteps.isNotEmpty()
        open.text = if (working) "${ui.activeUser?.name ?: "A lifter"}'s workout is still open" else waiting(ui)
    }

    /** Whose workouts wait to be picked up. */
    private fun waiting(ui: KioskUiState): String {
        val names = repo.heldWorkouts.value.mapNotNull { h -> ui.users.firstOrNull { it.id == h.lifterId }?.name }
        return when (names.size) {
            0 -> ""
            1 -> "${names[0]}'s workout is paused"
            else -> "Paused: ${names.joinToString(", ")}"
        }
    }

    /** A workout stepped away from: on with it, or done with it. */
    private fun pausedCard(held: HeldWorkout): View {
        val c = k.c
        val card = k.row(8f)
        card.background = k.box(ColorMath.withAlpha(c.accent, 0.16f), 18f, c.accent, 1.2f)
        card.setPadding(k.u(14f), k.u(11f), k.u(14f), k.u(11f))
        val words = k.column(3f)
        words.addView(k.text(12.5f, 700, c.accentInk, "Paused"))
        words.addView(k.text(18f, 700, c.text, held.name))
        words.addView(k.text(12.5f, 400, c.soft, "Set ${held.stepIdx + 1} of ${held.steps.size} is next"))
        card.addView(words, k.lp(0f, LookKit.WRAP, 1f))
        card.addView(k.pill("End", 14.5f, 14f, 38f) { look.askEndPaused(held) }, k.lp(LookKit.WRAP, 38f))
        card.addView(k.pill("Resume", 14.5f, 16f, 38f, lit = true) { if (!repo.isWeightCurrentlyEngaged()) repo.resumeHeldWorkout(held) }, k.lp(LookKit.WRAP, 38f))
        return card
    }

    // ---------------------------------------------------------------- home

    private fun drawHome() {
        val ui = look.ui
        val c = k.c
        homeBox.removeAllViews()
        homeBox.addView(k.text(21f, 800, c.text, "What are we doing?"), k.lp(LookKit.MATCH, 30f))
        val paused = repo.heldWorkouts.value.filter { it.isFor(ui.activeUser?.id) }
        paused.forEach { homeBox.addView(pausedCard(it), k.lp(LookKit.MATCH, LookKit.WRAP)) }
        val today = programTemplate(ui.templates)
        val scheduled = if (today == null) scheduledToday(ui.templates, ui.activeUser?.id) else null
        val tpl = today ?: scheduled
        // Paused, today's workout is picked up above, not started over
        if (tpl != null && paused.none { it.templateId == tpl.id }) {
            val week = plan?.takeIf { today != null }?.let { p ->
                "Today · Week ${p.weeks.runningFold(0) { n, w -> n + w.size }.indexOfFirst { it > p.completed }.coerceAtLeast(1)}"
            } ?: "Today"
            val card = k.row(10f)
            card.background = k.box(ColorMath.withAlpha(c.accent, 0.16f), 18f, c.accent, 1.2f)
            card.setPadding(k.u(14f), k.u(11f), k.u(14f), k.u(11f))
            val words = k.column(3f)
            words.addView(k.text(12.5f, 700, c.accentInk, week))
            words.addView(k.text(18f, 700, c.text, tpl.name))
            val moves = tpl.blocks.sumOf { it.items.size }
            words.addView(k.text(12.5f, 400, c.soft, if (moves == 1) "1 exercise" else "$moves exercises"))
            card.addView(words, k.lp(0f, LookKit.WRAP, 1f))
            card.addView(k.pill("Start", 14.5f, 18f, 38f, lit = true) { start(tpl, fromProgram = today != null) }, k.lp(LookKit.WRAP, 38f))
            homeBox.addView(card, k.lp(LookKit.MATCH, LookKit.WRAP))
        }
        val mine = ui.templates.count { it.archivedAt == null && it.userId == ui.activeUser?.id }
        val weeks = plan?.takeIf { today != null }?.name ?: "Plans by the week"
        tiles("Programs" to weeks to { look.openLibrary(2) }, "Routines" to "$mine saved" to { look.openLibrary(0) })
        tiles(
            "Free Lift" to "Pick an exercise" to { openFree(fromLift = false) },
            "Just Lift" to "Nothing is saved" to { justLift() }
        )
    }

    private fun tiles(vararg pair: Pair<Pair<String, String>, () -> Unit>) {
        val row = k.row(8f)
        pair.forEach { (words, onTap) -> row.addView(tile(words.first, words.second, 58f, onTap), k.lp(0f, 58f, 1f)) }
        homeBox.addView(row, k.lp(LookKit.MATCH, 58f))
    }

    private fun tile(name: String, note: String, h: Float, onTap: () -> Unit): View {
        val row = k.row(4f)
        row.background = k.box(k.c.over(0.07f), 15f)
        row.minimumHeight = k.u(h)
        row.setPadding(k.u(12f), 0, k.u(9f), 0)
        val words = k.column(3f)
        words.addView(k.text(15f, 700, k.c.text, name))
        words.addView(k.text(12f, 400, k.c.muted, note))
        row.addView(words, k.lp(0f, LookKit.WRAP, 1f))
        row.addView(LookIcon(k.ctx, LookIcon.NEXT, k.c.muted), k.lp(14f, 14f))
        return k.tap(row, onTap)
    }

    private fun scheduledToday(all: List<WorkoutTemplate>, user: String?): WorkoutTemplate? {
        val day = Calendar.getInstance().get(Calendar.DAY_OF_WEEK) - 1
        return all.firstOrNull { it.archivedAt == null && day in it.scheduleDays && it.userId == user }
    }

    /** A program's day is checked against its progress as it is now, like the classic screen's own button. */
    private fun start(tpl: WorkoutTemplate, fromProgram: Boolean) {
        if (repo.isWeightCurrentlyEngaged()) return
        val p = plan
        if (!fromProgram || p == null) {
            repo.startWorkoutTemplate(tpl)
            return
        }
        val generation = repo.exerciseSelectionGeneration()
        look.launch {
            val now = try {
                withContext(Dispatchers.IO) { repo.localEngine.db.currentProgramTemplate(p.userId, p.id, tpl.id) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            val ui = repo.uiStateFlow.value
            if (now == null) refresh.value++
            else if (!ui.authRequired && ui.activeUser?.id == p.userId && ui.sessionState.activeSessionId == null && ui.routineSteps.isEmpty() && !repo.isWeightCurrentlyEngaged()) {
                repo.startWorkoutTemplateIfCurrent(now, generation)
            }
        }
    }

    private fun justLift() {
        if (repo.isWeightCurrentlyEngaged()) return
        repo.selectJustLift()
        look.go(LookScreen.LIFT)
    }

    // ---------------------------------------------------------------- free lift

    fun openFree(fromLift: Boolean) {
        freeFromLift = fromLift
        look.go(LookScreen.FREE)
    }

    private fun buildFree() {
        val c = k.c
        k.place(free, k.text(26f, 800, c.text, "Free Lift").apply { gravity = Gravity.CENTER_VERTICAL }, 26f, 92f, 170f, 40f)
        search = EditText(k.ctx).apply {
            hint = "Search"
            setHintTextColor(c.muted)
            setTextColor(c.text)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 15f * k.s)
            typeface = com.swonal.kiosk.theme.SwonalFonts.sansRegular(k.ctx)
            background = k.box(c.over(0.08f), 19f)
            setPadding(k.u(16f), 0, k.u(16f), 0)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) = Unit
                override fun afterTextChanged(s: Editable?) = fillList()
            })
            setOnEditorActionListener { _, _, _ ->
                hideKeyboard()
                true
            }
        }
        k.place(free, search, 214f, 93f, 200f, 38f)
        filters = k.column(3f)
        val scroll = ScrollView(k.ctx).apply { isVerticalScrollBarEnabled = false }
        scroll.addView(filters, ViewGroup.LayoutParams(-1, -2))
        k.place(free, scroll, 26f, 152f, 104f, 540f)
        val rows = RecyclerView(k.ctx).apply {
            layoutManager = LinearLayoutManager(k.ctx)
            itemAnimator = null
        }
        list.kit = k
        rows.adapter = list
        k.place(free, rows, 146f, 152f, 268f, 540f)
    }

    private fun drawFree() {
        filters.removeAllViews()
        heading("Movement")
        LiftFilter.MOVEMENTS.forEach { m -> choice(m, m == movement) { movement = if (movement == m) null else m; part = null; redrawFree() } }
        heading("Body part")
        LiftFilter.bodyParts(look.ui.exercises).forEach { p -> choice(p.substringAfter("Legs / "), p == part) { part = if (part == p) null else p; movement = null; redrawFree() } }
        fillList()
    }

    private fun redrawFree() {
        key = ""
        render()
    }

    private fun heading(word: String) = filters.addView(
        k.text(12f, 400, k.c.muted, word).apply { gravity = Gravity.BOTTOM; setPadding(k.u(10f), 0, 0, k.u(3f)) }, k.lp(LookKit.MATCH, 24f)
    )

    private fun choice(name: String, chosen: Boolean, onTap: () -> Unit) {
        val v = k.text(13.5f, if (chosen) 700 else 600, if (chosen) k.c.onAccent else k.c.text, name)
        v.gravity = Gravity.CENTER_VERTICAL
        v.setPadding(k.u(10f), 0, k.u(6f), 0)
        v.isSelected = chosen
        v.background = k.box(if (chosen) k.c.accent else k.c.over(0f), 10f)
        filters.addView(k.tap(v, onTap), k.lp(LookKit.MATCH, 33f))
    }

    private fun fillList() {
        if (!::search.isInitialized) return
        val ui = look.ui
        list.best = ui.prs.filter { ui.prsUserId == null || ui.prsUserId == ui.activeUser?.id }.associate { it.exerciseId to it.maxWeightLb }
        list.show(LiftFilter.pick(ui.exercises, movement, part, search.text?.toString().orEmpty()))
    }

    private fun hideKeyboard() {
        if (!::search.isInitialized) return
        search.clearFocus()
        (k.ctx.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(search.windowToken, 0)
    }

    private fun pick(ex: Exercise) {
        if (repo.isWeightCurrentlyEngaged()) return
        hideKeyboard()
        repo.selectFreeExercise(ex)
        look.go(LookScreen.LIFT)
    }

    private inner class ExerciseList : RecyclerView.Adapter<ExerciseList.Row>() {
        lateinit var kit: LookKit
        var best: Map<String, Double> = emptyMap()
        private var rows: List<Exercise> = emptyList()

        inner class Row(val view: LinearLayout, val name: TextView, val note: TextView) : RecyclerView.ViewHolder(view)

        @android.annotation.SuppressLint("NotifyDataSetChanged")
        fun show(next: List<Exercise>) {
            rows = next
            notifyDataSetChanged()
        }

        override fun getItemCount() = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Row {
            val col = kit.column()
            val line = kit.row(8f)
            val name = kit.text(14.5f, 600)
            val note = kit.text(13f, 400, kit.c.muted)
            line.addView(name, kit.lp(0f, LookKit.WRAP, 1f))
            line.addView(note, kit.lp(LookKit.WRAP, LookKit.WRAP))
            col.addView(line, kit.lp(LookKit.MATCH, 41f))
            col.addView(View(kit.ctx).apply { setBackgroundColor(kit.c.over(0.08f)) }, LinearLayout.LayoutParams(-1, 1))
            col.layoutParams = RecyclerView.LayoutParams(-1, -2)
            val row = Row(col, name, note)
            kit.tap(col) { rows.getOrNull(row.bindingAdapterPosition)?.let { pick(it) } }
            return row
        }

        override fun onBindViewHolder(holder: Row, position: Int) {
            val ex = rows[position]
            val unit = look.ui.activeUnit
            holder.name.text = ex.name
            val top = best[ex.id]
            holder.note.text = if (top != null && top > 0) {
                "${BarWeight.compact(top, unit, BarWeight.isBarMove(ex))} ${unit.lowercase(Locale.US)}"
            } else "New"
        }
    }

    // ---------------------------------------------------------------- taking turns

    /** Take turns was picked on "Who's lifting?", so Back goes there. */
    var shareFromWho = false
        private set

    private fun workoutOpen(ui: KioskUiState) = ui.sessionState.activeSessionId != null || ui.routineSteps.isNotEmpty()

    fun startSharing() {
        val ui = look.ui
        if (ui.users.size < 2) {
            openAppSettings()
            return
        }
        shareFromWho = look.place.shown == LookScreen.WHO
        turns.clear()
        // Turns left over from before end here, as for a login; an open workout keeps them.
        if (ui.sessionState.partnerModeEnabled && !workoutOpen(ui)) repo.setPartnerMode(false)
        // A lifter who is already in goes first; from "Who's lifting?" nobody is in yet.
        if (!shareFromWho) ui.activeUser?.let { turns += it.id }
        look.go(LookScreen.SHARE)
    }

    private fun tapTurn(id: String) {
        val ui = look.ui
        // An open workout is the active lifter's: they stay first.
        if (workoutOpen(ui) && id == ui.activeUser?.id) return
        if (!turns.remove(id)) turns += id
        val first = turns.firstOrNull()
        if (first != null && first != ui.activeUser?.id) repo.switchUser(first)
        redrawFree()
    }

    private fun drawShare() {
        val ui = look.ui
        val c = k.c
        turns.retainAll(ui.users.map { it.id }.toSet())
        shareBox.removeAllViews()
        shareBox.addView(k.text(24f, 800, c.text, "Who's taking turns?").apply { gravity = Gravity.CENTER_HORIZONTAL }, k.lp(LookKit.MATCH, 48f))
        ui.users.chunked(4).forEach { some ->
            val row = k.row(14f).apply { gravity = Gravity.CENTER }
            some.forEach { u ->
                val at = turns.indexOf(u.id)
                val face = FrameLayout(k.ctx)
                face.addView(face(u).apply { alpha = if (at < 0) 0.4f else 1f }, FrameLayout.LayoutParams(k.u(FACE), k.u(FACE)))
                if (at >= 0) {
                    val badge = k.text(13f, 800, ColorMath.getContrastTextColor(c.accent), "${at + 1}").apply {
                        gravity = Gravity.CENTER
                        background = k.box(c.accent, 11f)
                    }
                    face.addView(badge, FrameLayout.LayoutParams(k.u(22f), k.u(22f), Gravity.END or Gravity.BOTTOM))
                }
                val who = person(u.name, face) { tapTurn(u.id) }
                who.contentDescription = if (at < 0) "${u.name}, not taking turns" else "${u.name}, number ${at + 1}"
                row.addView(who, k.lp(80f, LookKit.WRAP))
            }
            shareBox.addView(row, k.lp(LookKit.MATCH, LookKit.WRAP))
        }
        // The first lifter becomes the active one a moment after the tap; the choices need them.
        val ready = turns.size >= 2 && turns.first() == ui.activeUser?.id
        val words = if (ready) "What are we doing?" else "Tap two or more, in the order you'll lift"
        shareBox.addView(k.text(13.5f, 400, c.muted, words).apply { gravity = Gravity.CENTER }, k.lp(LookKit.MATCH, 26f))
        if (!ready) return
        fun choice(name: String, note: String, then: () -> Unit) {
            val onTap = {
                if (!repo.isWeightCurrentlyEngaged()) {
                    repo.startTurns(turns.toList())
                    then()
                }
            }
            shareBox.addView(tile(name, note, 54f, onTap), k.lp(300f, 54f).apply { gravity = Gravity.CENTER_HORIZONTAL })
        }
        if (workoutOpen(ui)) {
            choice("This workout", ui.activeTemplateName ?: "Free Lift") { look.go(LookScreen.LIFT) }
            return
        }
        val first = ui.activeUser ?: return
        val program = programTemplate(ui.templates)
        val today = program ?: scheduledToday(ui.templates, first.id)
        if (today != null) {
            choice("${first.name}'s workout", "${today.name}, today") { start(today, fromProgram = program != null) }
        }
        choice("A routine", "Pick from the saved ones") { look.openLibrary(0) }
        choice("One exercise", "Free Lift, taking turns") { openFree(fromLift = false) }
    }

    private companion object {
        const val FACE = 58f
    }
}
