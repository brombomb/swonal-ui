package com.swonal.kiosk.ui

import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.swonal.kiosk.R
import com.swonal.kiosk.db.TrainingProgram
import com.swonal.kiosk.db.calendarDays
import com.swonal.kiosk.db.libraryPlanId
import com.swonal.kiosk.db.listPrograms
import com.swonal.kiosk.db.localDay
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** The calendar and the dashboard use the same session-derived dates. */
internal class ProgramStrip(
    private val host: LinearLayout,
    private val repo: SwonalRepository,
    private val palette: () -> SwonalPalette,
    private val open: (String, Long?) -> Unit,
    private val choose: () -> Unit
) {
    private val context = host.context
    private val scale = context.resources.displayMetrics.density
    private fun dp(n: Int) = (n * scale).toInt()
    private val refresh = MutableStateFlow(0)
    fun invalidate() { refresh.value++ }

    private data class State(val user: String?, val active: Boolean, val theme: String, val accent: String)
    private data class Model(val state: State, val plan: TrainingProgram? = null, val minutes: Int? = null,
                             val dates: List<Long> = emptyList(), val today: Long = 0L)
    private var current: Model? = null
    private var deferred: Model? = null
    var pending = false
        private set

    suspend fun observe() {
        val states = repo.uiStateFlow.map { ui ->
            State(ui.activeUser?.id?.takeUnless { ui.authRequired },
                ui.sessionState.activeSessionId != null || ui.routineSteps.isNotEmpty(), ui.activeThemeMode, ui.activeAccentHex)
        }.distinctUntilChanged()
        combine(states, repo.setsLoggedFlow, StreakFlame.dayTicks(), refresh) { state, _, _, _ -> state }
            .collectLatest { state ->
                if (state.user != current?.state?.user) {
                    current = null
                    host.visibility = View.GONE
                }
                val result = try {
                    withContext(Dispatchers.IO) { load(state) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (repo.isWeightCurrentlyEngaged()) {
                    pending = true
                    deferred = result
                } else applyModel(result)
            }
    }

    fun applyDeferred() {
        if (pending && repo.workoutScreenMayChange()) applyModel(deferred)
    }

    private suspend fun load(state: State): Model? {
        val user = state.user ?: return null
        val db = repo.localEngine.db
        val plan = db.listPrograms(user).firstOrNull { it.nextActiveTemplateId() != null }
            ?: return if (state.active) null else Model(state)
        val now = System.currentTimeMillis()
        val today = localDay(now)
        val minutes = if (state.active) null else try {
            val library = db.programLibrary
            val source = library.list().find { libraryPlanId(user, it.id) == (plan.run?.root ?: plan.id) }
            source?.let { library.days(it.id).getOrNull(plan.completed)?.seconds }?.let { (it + 30) / 60 }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { null }
        return Model(state, plan, minutes, plan.calendarDays(today), today)
    }

    private fun applyModel(model: Model?) {
        deferred = null
        pending = false
        current = model
        host.removeAllViews()
        host.visibility = if (model == null) View.GONE else View.VISIBLE
        if (model != null) draw(model)
    }

    private fun ready(m: Model): Boolean {
        val ui = repo.uiStateFlow.value
        return current === m && !ui.authRequired && ui.activeUser?.id == m.state.user && !repo.isWeightCurrentlyEngaged()
    }

    private fun draw(m: Model) {
        val p = palette()
        val plan = m.plan
        if (plan == null) {
            host.addView(TextView(context).apply {
                text = context.getString(R.string.choose_program)
                textSize = 18f
                gravity = Gravity.CENTER
                typeface = SwonalFonts.interExtraBold(context)
                background = p.accentPillDrawable(scale)
                setTextColor(p.accentTextColor)
                isFocusable = true
                setOnClickListener { if (ready(m)) choose() }
            }, LinearLayout.LayoutParams(-1, dp(54)))
            return
        }
        if (m.state.active) {
            val week = plan.weeks.runningFold(0) { n, w -> n + w.size }.indexOfFirst { it > plan.completed }
            host.addView(TextView(context).apply {
                text = context.getString(R.string.program_active_progress, plan.name,
                    context.getString(R.string.program_week_counter, week, plan.weeks.size),
                    plan.history.count { !it.skipped }, m.dates.size)
                textSize = 18f
                typeface = SwonalFonts.interBold(context)
                setTextColor(p.textPrimary)
                gravity = Gravity.CENTER_VERTICAL
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(-1, dp(48)))
            return
        }
        val ui = repo.uiStateFlow.value
        val templates = ui.templates.filter { it.userId == plan.userId }.associateBy { it.id }
        host.addView(ProgramWeekView(context, p, plan, m.dates, m.today, templates,
            ui.exercises.associate { it.id to it.muscleGroup }, minutes = m.minutes,
            openProgram = { if (ready(m)) open(plan.id, null) },
            changeProgram = { if (ready(m)) choose() },
            startWorkout = {
                val live = repo.uiStateFlow.value
                if (ready(m) && live.sessionState.activeSessionId == null && live.routineSteps.isEmpty()) {
                    val id = plan.nextActiveTemplateId()
                    live.templates.find { it.id == id && it.userId == plan.userId }?.let(repo::startWorkoutTemplate)
                }
            }
        ) { date -> if (ready(m)) open(plan.id, date) }, LinearLayout.LayoutParams(-1, -2))
    }
}
