package com.swonal.kiosk.ui

import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.swonal.kiosk.db.currentProgramTemplate
import com.swonal.kiosk.R
import com.swonal.kiosk.db.TrainingProgram
import com.swonal.kiosk.db.calendarDays
import com.swonal.kiosk.db.libraryPlanId
import com.swonal.kiosk.db.listPrograms
import com.swonal.kiosk.db.localDay
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.ThemeStyleGate
import com.swonal.kiosk.theme.SwonalPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

/** The calendar and the dashboard use the same session-derived dates. */
internal class ProgramStrip(
    private val host: LinearLayout,
    private val repo: SwonalRepository,
    private val palette: () -> SwonalPalette,
    private val open: (String, Long?) -> Unit
) {
    private val context = host.context
    private val scale = context.resources.displayMetrics.density
    private fun dp(n: Int) = (n * scale).toInt()
    private val refresh = MutableStateFlow(0)
    fun invalidate() { refresh.value++ }

    private data class State(val user: String?, val active: Boolean, val theme: String, val accent: String)
    private data class Model(val state: State, val plan: TrainingProgram, val minutes: Int? = null,
                             val dates: List<Long> = emptyList(), val today: Long = 0L)
    private var current: Model? = null
    private var deferred: Model? = null
    var pending = false
        private set

    suspend fun observe() {
        val states = repo.uiStateFlow.map { ui ->
            State(ui.activeUser?.id?.takeUnless { ui.authRequired || ui.authChecking },
                ui.sessionState.activeSessionId != null || ui.routineSteps.isNotEmpty(), ui.activeThemeMode, ui.activeAccentHex)
        }.distinctUntilChanged()
        // The theme pack's font, once released (ThemeStyleGate): the strip's text is built in it.
        combine(states, repo.setsLoggedFlow, StreakFlame.dayTicks(), refresh, ThemeStyleGate.shownFlow) { state, _, _, _, _ -> state }
            .collectLatest { state ->
                if (state.user != current?.state?.user) {
                    current = null
                    if (host.visibility == View.VISIBLE) host.visibility = View.INVISIBLE
                }
                val result = try {
                    withContext(Dispatchers.IO) { load(state) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (!repo.workoutScreenMayChange()) {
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
            ?: return null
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
        return current === m && !ui.authRequired && !ui.authChecking && ui.activeUser?.id == m.state.user && !repo.isWeightCurrentlyEngaged()
    }

    private fun draw(m: Model) {
        val p = palette()
        val plan = m.plan
        if (m.state.active) {
            val week = plan.weeks.runningFold(0) { n, w -> n + w.size }.indexOfFirst { it > plan.completed }
            host.addView(TextView(context).apply {
                text = context.getString(R.string.program_active_progress, plan.name,
                    context.getString(R.string.program_week_counter, week, plan.weeks.size),
                    plan.history.count { !it.skipped }, m.dates.size)
                textSize = 18f
                typeface = SwonalFonts.sansBold(context)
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
            startWorkout = {
                val id = plan.nextActiveTemplateId()
                val generation = repo.exerciseSelectionGeneration()
                if (id != null && ready(m)) host.findViewTreeLifecycleOwner()?.lifecycleScope?.launch {
                    val template = try {
                        repo.localEngine.db.currentProgramTemplate(plan.userId, plan.id, id)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    val live = repo.uiStateFlow.value
                    if (template == null) invalidate()
                    else if (ready(m) && live.sessionState.activeSessionId == null && live.routineSteps.isEmpty()) {
                        repo.startWorkoutTemplateIfCurrent(template, generation)
                    }
                }
            }
        ) { date -> if (ready(m)) open(plan.id, date) }, LinearLayout.LayoutParams(-1, -2))
    }
}
