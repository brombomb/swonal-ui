package com.swonal.kiosk.ui.history

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.swonal.kiosk.db.history.ExerciseHistoryCursor
import com.swonal.kiosk.db.history.ExerciseHistoryHeader
import com.swonal.kiosk.db.history.ExerciseHistoryRules
import com.swonal.kiosk.db.history.ExerciseWorkoutEntry
import com.swonal.kiosk.db.history.HistoryRules
import com.swonal.kiosk.db.history.PrRule
import com.swonal.kiosk.db.history.exerciseChartPoints
import com.swonal.kiosk.db.history.exerciseHistoryHeader
import com.swonal.kiosk.db.history.exerciseHistoryWorkouts
import com.swonal.kiosk.model.BarWeight
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.theme.SwonalFonts
import kotlinx.coroutines.launch

/**
 * Exercise history page (design §8): a header with the PR, per-mode bests (information only),
 * times done and first date; the progress chart ([ExerciseChartSection]); then every workout with this
 * exercise, newest first, [ExerciseHistoryRules.PAGE_SIZE] at a time. A deleted or merged exercise
 * still opens here under its current name.
 */
class ExerciseHistoryScreen(private val exerciseId: String) : HistoryPage {
    override val title: String = "Exercise history"

    // The shell keeps this object while it's on the back stack, so Back from a workout returns here:
    // these fields bring back how many workouts were loaded, the chart toggles, and scroll position.
    private var loadedCount = 0
    private var scrollY = 0
    private var chartState: ExerciseChartSection.State? = null
    /** A Smart Bar move: its weights show as bar totals ([BarWeight]); read as the page is made. */
    private var bar = false

    override fun createView(host: HistoryHost, lifterId: String): View {
        val ctx = host.context
        val ui = host.repo.uiStateFlow.value
        val unit = ui.users.firstOrNull { it.id == lifterId }?.weightUnit ?: ui.activeUnit
        bar = BarWeight.isBarMove(exerciseId, ui.exercises)

        val headerBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        // The progress chart (ExerciseChartSection), shown once its points load.
        val chartSlot = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val workoutList = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val footer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val scroll = ScrollView(ctx).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            // View.setOnScrollChangeListener is API 23. Qualified: a bare scrollY here is the ScrollView's own.
            setOnScrollChangeListener { _, _, y, _, _ -> this@ExerciseHistoryScreen.scrollY = y }
        }
        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(host.dp(24), 0, host.dp(24), host.dp(24))
            addView(headerBox)
            addView(chartSlot)
            addView(sectionLabel(host, "Workouts"))
            addView(workoutList)
            addView(footer)
        }
        headerBox.addView(ExerciseUi.message(host, "Loading…"))

        var bodyweight = false
        var next: ExerciseHistoryCursor? = null
        var loadingMore = false
        // Assigned below; showFooter's button needs it before it can be declared.
        var loadMore: () -> Unit = {}

        /** [text] alone (loading, empty), or the Load more button; with [failed], the error and a retry button. */
        fun showFooter(text: String? = null, failed: Boolean = false) {
            footer.removeAllViews()
            if (text != null) footer.addView(ExerciseUi.message(host, text))
            if ((text == null || failed) && next != null) {
                footer.addView(ExerciseUi.pill(host, if (failed) "Try again" else "Load more", active = false) { loadMore() }.apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, host.dp(48))
                        .apply { topMargin = host.dp(4) }
                })
            }
        }

        fun addEntries(entries: List<ExerciseWorkoutEntry>) {
            entries.forEach { e ->
                workoutList.addView(
                    ExerciseUi.row(
                        host,
                        title = "${ExerciseUi.date(e.startMs)} · ${e.routineName ?: "Free Lift"}",
                        subtitle = workoutSubtitle(e, bodyweight, unit),
                        badge = if (e.hadPr) "PR" else null
                    ) { host.navigator.openWorkout(e.sessionId) }
                )
            }
        }

        loadMore = load@{
            val after = next ?: return@load
            if (loadingMore) return@load
            loadingMore = true
            showFooter("Loading…")
            host.scope.launch {
                val page = ExerciseUi.load { host.repo.localDb.exerciseHistoryWorkouts(lifterId, exerciseId, after) }
                loadingMore = false
                if (page == null) {
                    // The cursor is unchanged, so the retry asks for the same page.
                    showFooter("Couldn't load more workouts.", failed = true)
                    return@launch
                }
                next = page.next
                loadedCount += page.entries.size
                addEntries(page.entries)
                showFooter()
            }
        }

        // Shown again (Back from a workout): reload as many workouts as were loaded, so edits show, then
        // return to the same scroll position.
        val restoreCount = loadedCount
        val restoreScroll = scrollY
        host.scope.launch {
            val loaded = ExerciseUi.load {
                val db = host.repo.localDb
                db.exerciseHistoryHeader(lifterId, exerciseId) to
                    db.exerciseHistoryWorkouts(lifterId, exerciseId, limit = maxOf(ExerciseHistoryRules.PAGE_SIZE, restoreCount))
            }
            headerBox.removeAllViews()
            if (loaded == null) {
                headerBox.addView(ExerciseUi.message(host, "Couldn't load this exercise."))
                return@launch
            }
            val (header, firstPage) = loaded
            bodyweight = header.bodyweight
            renderHeader(host, headerBox, header, unit)
            next = firstPage.next
            loadedCount = firstPage.entries.size
            if (firstPage.entries.isEmpty()) {
                showFooter("No workouts with this exercise yet.")
                return@launch
            }
            // The chart's space is reserved before the list renders, so rows never shift under a tap
            // when the chart arrives.
            chartSlot.visibility = View.VISIBLE
            chartSlot.addView(sectionLabel(host, "Progress"))
            val chartBox = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                minimumHeight = host.dp(ExerciseChartSection.reservedHeightDp(header.bodyweight))
            }
            chartSlot.addView(chartBox)
            chartBox.addView(ExerciseUi.message(host, "Loading chart…"))
            addEntries(firstPage.entries)
            showFooter()
            if (restoreScroll > 0) scroll.post { scroll.scrollTo(0, restoreScroll) }

            // The chart's all-time read starts only after the header and list reads (they share the
            // database lock), and in its own load, so it never holds up or breaks the rest of the page.
            val points = ExerciseUi.load { host.repo.localDb.exerciseChartPoints(lifterId, exerciseId) }
            chartBox.removeAllViews()
            chartBox.addView(
                if (points == null) ExerciseUi.message(host, "Couldn't load the chart.")
                else ExerciseChartSection.build(
                    host,
                    points,
                    header.bodyweight,
                    unit,
                    initial = chartState,
                    onState = { chartState = it },
                    bar = bar
                )
            )
        }

        scroll.addView(body)
        return scroll
    }

    private fun renderHeader(host: HistoryHost, box: LinearLayout, h: ExerciseHistoryHeader, unit: String) {
        val ctx = host.context
        val p = host.palette
        val d = ctx.resources.displayMetrics.density
        box.addView(TextView(ctx).apply {
            text = h.name ?: "Unknown exercise"
            textSize = 26f
            typeface = SwonalFonts.interBlack(ctx)
            setTextColor(p.textPrimary)
        })
        box.addView(TextView(ctx).apply {
            text = HistoryRules.displayMuscleGroup(h.muscleGroup) + if (h.bodyweight) " · Bodyweight" else ""
            textSize = 14f
            setTextColor(p.textMuted)
            setPadding(0, host.dp(2), 0, host.dp(14))
        })

        val stats = listOf(
            "PR" to (h.pr?.let { formatBest(it, h.bodyweight, unit) } ?: "—"),
            "TIMES DONE" to h.timesDone.toString(),
            "FIRST DONE" to (h.firstDoneMs?.let { ExerciseUi.date(it) } ?: "—")
        )
        box.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            stats.forEachIndexed { idx, (label, value) ->
                addView(LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = p.elevatedPillDrawable(d, 16f, interactive = false)
                    setPadding(host.dp(16), host.dp(14), host.dp(16), host.dp(14))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx < stats.lastIndex) marginEnd = host.dp(10)
                    }
                    addView(TextView(ctx).apply {
                        text = label
                        textSize = 11f
                        letterSpacing = 0.08f
                        typeface = SwonalFonts.interExtraBold(ctx)
                        setTextColor(p.textMuted)
                    })
                    addView(TextView(ctx).apply {
                        text = value
                        textSize = 20f
                        typeface = SwonalFonts.monoBold(ctx)
                        setTextColor(p.accentInk)
                        setPadding(0, host.dp(4), 0, 0)
                    })
                })
            }
        })

        if (h.modeBests.isNotEmpty()) {
            box.addView(TextView(ctx).apply {
                text = h.modeBests.joinToString(" · ") {
                    "Best in ${ExerciseHistoryRules.modeLabel(it.mode)}: ${formatModeBest(it.best, h.bodyweight, unit)}"
                }
                textSize = 14f
                setTextColor(p.textMuted)
                setPadding(0, host.dp(12), 0, 0)
            })
        }
    }

    private fun sectionLabel(host: HistoryHost, text: String): View = TextView(host.context).apply {
        this.text = text.uppercase()
        textSize = 12f
        letterSpacing = 0.08f
        typeface = SwonalFonts.interExtraBold(host.context)
        setTextColor(host.palette.textMuted)
        setPadding(0, host.dp(20), 0, host.dp(10))
    }

    private fun workoutSubtitle(e: ExerciseWorkoutEntry, bodyweight: Boolean, unit: String): String {
        val parts = ArrayList<String>()
        parts += if (e.sets == 1) "1 set" else "${e.sets} sets"
        e.best?.let { best ->
            val mode = e.bestMode?.takeUnless { ExerciseHistoryRules.isStandardMode(it) }
            parts += "Best " + formatBest(best, bodyweight, unit) + (mode?.let { " (${ExerciseHistoryRules.modeLabel(it)})" } ?: "")
        }
        if (bodyweight) parts += "${e.reps} reps total"
        return parts.joinToString(" · ")
    }

    private fun weight(lb: Double, unit: String): String =
        BarWeight.compact(lb, unit, bar) + " " + BarWeight.unitWord(unit, bar)

    /** "105 lb × 8", or "25 reps" for bodyweight. */
    private fun formatBest(b: PrRule.Best, bodyweight: Boolean, unit: String): String =
        if (bodyweight) "${b.reps} reps" else "${weight(b.weightLb, unit)} × ${b.reps}"

    /** The design's "Best in Eccentric: 105 lb" (reps for bodyweight). */
    private fun formatModeBest(b: PrRule.Best, bodyweight: Boolean, unit: String): String =
        if (bodyweight) "${b.reps} reps" else weight(b.weightLb, unit)
}
