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
import com.swonal.kiosk.model.User
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.ui.StreakFlame
import com.swonal.kiosk.ui.dialogs.AppSettingsDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.util.Locale

/** The new look's screens before a set: who is lifting, Home, Free Lift's list and two people sharing. */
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
    private var second: String? = null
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
        shareBox = k.place(share, k.column(8f), 70f, 230f, 300f, LookKit.WRAP)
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
    suspend fun observe() {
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
        val next = "${look.place.shown}|${ui.users.hashCode()}|${ui.activeUser?.id}|${ui.templates.hashCode()}|${ui.activeTemplateName}|${ui.exercises.size}|${ui.prs.hashCode()}|${ui.activeUnit}|${plan?.id}|${plan?.completed}|$second|$movement|$part"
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
            people.addView(k.pill("Two people lifting", 14f, 20f, 40f) { startSharing() }, k.lp(LookKit.WRAP, 40f))
        }
        val working = ui.sessionState.activeSessionId != null || ui.routineSteps.isNotEmpty()
        open.text = if (working) "${ui.activeUser?.name ?: "A lifter"}'s workout is still open" else ""
    }

    // ---------------------------------------------------------------- home

    private fun drawHome() {
        val ui = look.ui
        val c = k.c
        homeBox.removeAllViews()
        homeBox.addView(k.text(21f, 800, c.text, "What are we doing?"), k.lp(LookKit.MATCH, 30f))
        val today = programTemplate(ui.templates)
        val scheduled = if (today == null) scheduledToday(ui.templates, ui.activeUser?.id) else null
        val tpl = today ?: scheduled
        if (tpl != null) {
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
        val sharing = ui.sessionState.partnerModeEnabled
        tiles(
            "Free Lift" to "Pick an exercise" to { openFree(fromLift = false) },
            "Two people" to (if (sharing) "Taking turns" else "Take turns") to { startSharing() }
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

    // ---------------------------------------------------------------- two people

    fun startSharing() {
        val ui = look.ui
        if (ui.users.size < 2) openAppSettings() else look.go(LookScreen.SHARE)
    }

    private fun drawShare() {
        val ui = look.ui
        val c = k.c
        val first = ui.activeUser ?: return
        val others = ui.users.filter { it.id != first.id }
        val other = others.firstOrNull { it.id == second } ?: ui.partnerUser ?: others.firstOrNull() ?: return
        shareBox.removeAllViews()
        shareBox.addView(k.text(22f, 800, c.text, "Two people lifting").apply { gravity = Gravity.CENTER }, k.lp(LookKit.MATCH, 34f))
        val pair = k.row(8f).apply { gravity = Gravity.CENTER }
        pair.addView(person("${first.name} first", face(first)) {}, k.lp(104f, LookKit.WRAP))
        pair.addView(k.pill("Swap", 13.5f, 14f, 36f) {
            second = first.id
            repo.switchUser(other.id)
        }, k.lp(LookKit.WRAP, 36f))
        pair.addView(person("${other.name} second", face(other)) {
            second = others[(others.indexOf(other) + 1) % others.size].id
            redrawFree()
        }, k.lp(104f, LookKit.WRAP))
        shareBox.addView(pair, k.lp(LookKit.MATCH, 94f))
        shareBox.addView(k.text(13f, 400, c.muted, "What are you sharing?").apply { gravity = Gravity.CENTER }, k.lp(LookKit.MATCH, 24f).apply { gravity = Gravity.CENTER })
        fun share(then: () -> Unit): () -> Unit = {
            if (!repo.isWeightCurrentlyEngaged()) {
                repo.setPartnerMode(true, other.id, first.id)
                then()
            }
        }
        val working = ui.sessionState.activeSessionId != null || ui.routineSteps.isNotEmpty()
        if (working) {
            shareBox.addView(tile("This workout", ui.activeTemplateName ?: "Free Lift", 54f, share { look.go(LookScreen.LIFT) }), k.lp(LookKit.MATCH, 54f))
            return
        }
        val program = programTemplate(ui.templates)
        val today = program ?: scheduledToday(ui.templates, first.id)
        if (today != null) {
            shareBox.addView(tile("${first.name}'s workout", "${today.name}, today", 54f, share { start(today, fromProgram = program != null) }), k.lp(LookKit.MATCH, 54f))
        }
        shareBox.addView(tile("A routine", "Pick from the saved ones", 54f, share { look.openLibrary(0) }), k.lp(LookKit.MATCH, 54f))
        shareBox.addView(tile("One exercise", "Free Lift, taking turns", 54f, share { openFree(fromLift = false) }), k.lp(LookKit.MATCH, 54f))
    }

    private companion object {
        const val FACE = 58f
    }
}
