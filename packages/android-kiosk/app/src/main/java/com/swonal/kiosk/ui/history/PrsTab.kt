package com.swonal.kiosk.ui.history

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.swonal.kiosk.db.history.PrTimelineEntry
import com.swonal.kiosk.db.history.PrTimelineRules
import com.swonal.kiosk.db.history.prTimeline
import com.swonal.kiosk.model.BarWeight
import com.swonal.kiosk.theme.SwonalFonts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * PRs tab (design §9): the lifter's PR log, newest first and grouped by month, e.g.
 * "Mar 3 — Deadlift — 185 lb (+10)". Filter by exercise; "first time" entries only when switched on.
 * Tapping a row opens its workout.
 */
class PrsTab : HistoryPage {
    override val title: String = "PRs"

    /** Selected exercise, or null for all. Kept across tab switches; dropped if the new lifter never did it. */
    private var exerciseFilter: String? = null
    private var showFirsts: Boolean = false
    private var lastLifterId: String? = null
    private var shownLimit: Int = PAGE_SIZE
    private var scrollY: Int = 0

    /**
     * Bumped by every [createView]. The tab outlives its views; [HistoryHost.scope] already cancels
     * an old view's load when the page is replaced, and this is a second guard so a load that
     * completes anyway (e.g. past its last suspension point) never touches the fields above.
     */
    private var generation = 0

    override fun createView(host: HistoryHost, lifterId: String): View {
        if (lastLifterId != lifterId) {
            lastLifterId = lifterId
            shownLimit = PAGE_SIZE
            scrollY = 0
        }
        val restoreScroll = scrollY
        val ctx = host.context
        val ui = host.repo.uiStateFlow.value
        val unit = ui.users.firstOrNull { it.id == lifterId }?.weightUnit ?: ui.activeUnit
        val filterRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(host.dp(24), 0, host.dp(24), host.dp(12))
        }
        val list = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(host.dp(24), 0, host.dp(24), host.dp(24))
        }
        val scroller = ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            // View.setOnScrollChangeListener is API 23. Qualified: a bare scrollY here is the ScrollView's own.
            setOnScrollChangeListener { _, _, y, _, _ -> this@PrsTab.scrollY = y }
            addView(list)
        }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            addView(HorizontalScrollView(ctx).apply {
                isHorizontalScrollBarEnabled = false
                addView(filterRow)
            })
            addView(scroller)
        }

        val myGeneration = ++generation
        var entries: List<PrTimelineEntry>? = null
        var failed = false
        var pendingRestoreScroll = restoreScroll
        // Assigned below; the error state's Retry button calls it.
        var load: () -> Unit = {}

        fun renderList() {
            list.removeAllViews()
            val all = entries
            if (failed) {
                list.addView(message(host, "Couldn't load PRs."))
                list.addView(pill(host, "Retry", active = false) { load() }.apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, host.dp(48))
                        .apply { gravity = Gravity.CENTER_HORIZONTAL }
                })
                return
            }
            if (all == null) {
                list.addView(message(host, "Loading…"))
                return
            }
            val visible = PrTimelineRules.visible(all, exerciseFilter, showFirsts)
            if (visible.isEmpty()) {
                val hiddenFirsts = !showFirsts && PrTimelineRules.visible(all, exerciseFilter, true).isNotEmpty()
                list.addView(
                    message(
                        host,
                        when {
                            all.isEmpty() -> "No PRs yet. Beat your best set and it shows up here."
                            hiddenFirsts -> "No PRs yet — only first times. Turn on \"First times\" to see them."
                            else -> "No PRs for this exercise yet."
                        }
                    )
                )
                return
            }
            val tz = TimeZone.getDefault()
            PrTimelineRules.byMonth(visible.take(shownLimit), tz).forEach { month ->
                list.addView(monthHeader(host, monthLabel(month.monthKey)))
                month.entries.forEach { e -> list.addView(row(host, e, unit, tz)) }
            }
            if (visible.size > shownLimit) {
                list.addView(pill(host, "Show more", active = false) {
                    shownLimit += PAGE_SIZE
                    renderList()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, host.dp(48)).apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                        topMargin = host.dp(8)
                    }
                })
            }
        }

        fun renderFilters() {
            filterRow.removeAllViews()
            fun add(view: View) {
                filterRow.addView(view.apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, host.dp(48))
                        .apply { marginEnd = host.dp(8) }
                })
            }
            fun refresh() {
                shownLimit = PAGE_SIZE
                scrollY = 0
                pendingRestoreScroll = 0
                scroller.scrollTo(0, 0)
                renderFilters()
                renderList()
            }
            add(pill(host, if (showFirsts) "First times: on" else "First times: off", active = showFirsts) {
                showFirsts = !showFirsts
                refresh()
            })
            val options = listOf<Pair<String?, String?>>(null to "All") + PrTimelineRules.exercises(entries.orEmpty())
            options.forEach { (id, name) ->
                add(pill(host, name ?: "Unknown exercise", active = id == exerciseFilter) {
                    if (exerciseFilter != id) {
                        exerciseFilter = id
                        refresh()
                    }
                })
            }
        }

        load = {
            failed = false
            renderList()
            host.scope.launch {
                val loaded = try {
                    withContext(Dispatchers.IO) { host.repo.localDb.prTimeline(lifterId) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                if (myGeneration != generation) return@launch // a newer view replaced this one
                if (loaded == null) {
                    failed = true
                    renderList()
                    return@launch
                }
                if (exerciseFilter != null && loaded.none { it.exerciseId == exerciseFilter }) {
                    exerciseFilter = null
                    shownLimit = PAGE_SIZE
                    scrollY = 0
                    pendingRestoreScroll = 0
                }
                entries = loaded
                renderFilters()
                renderList()
                val y = pendingRestoreScroll
                pendingRestoreScroll = 0
                if (y > 0) scroller.post { scroller.scrollTo(0, y) }
            }
        }
        renderFilters()
        load()
        return root
    }

    /** "March 2026". A new formatter each call: SimpleDateFormat isn't thread-safe. */
    private fun monthLabel(monthKey: Int): String {
        val cal = Calendar.getInstance().apply {
            clear()
            set(monthKey / 100, monthKey % 100 - 1, 1)
        }
        return SimpleDateFormat("MMMM yyyy", Locale.US).format(cal.time)
    }

    private fun monthHeader(host: HistoryHost, label: String): View = TextView(host.context).apply {
        text = label
        textSize = 15f
        typeface = SwonalFonts.interExtraBold(host.context)
        setTextColor(host.palette.textMuted)
        setPadding(host.dp(4), host.dp(16), 0, host.dp(8))
    }

    /** "Mar 3 — Deadlift — 185 lb (+10)", a mode tag for non-Standard sets, "FIRST" for a first time. */
    private fun row(host: HistoryHost, e: PrTimelineEntry, unit: String, tz: TimeZone): View {
        val ctx = host.context
        val p = host.palette
        val d = ctx.resources.displayMetrics.density
        val date = SimpleDateFormat("MMM d", Locale.US).apply { timeZone = tz }.format(Date(e.achievedAtMs))
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = host.dp(64)
            background = p.elevatedPillDrawable(d, 16f)
            setPadding(host.dp(18), host.dp(12), host.dp(18), host.dp(12))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = host.dp(10) }
            isClickable = true
            isFocusable = true
            setOnClickListener { host.navigator.openWorkout(e.sessionId) }
            addView(TextView(ctx).apply {
                text = date
                textSize = 15f
                typeface = SwonalFonts.interBold(ctx)
                setTextColor(p.textMuted)
                layoutParams = LinearLayout.LayoutParams(host.dp(72), ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            addView(TextView(ctx).apply {
                text = e.exerciseName ?: "Unknown exercise"
                textSize = 17f
                typeface = SwonalFonts.interBold(ctx)
                setTextColor(p.textPrimary)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            PrTimelineRules.modeTag(e.mode)?.let { addView(tag(host, it)) }
            if (e.isFirst) addView(tag(host, "FIRST"))
            addView(TextView(ctx).apply {
                text = PrTimelineRules.recordText(e, unit, BarWeight.isBarMove(e.exerciseId, host.repo.uiStateFlow.value.exercises))
                textSize = 17f
                typeface = SwonalFonts.interExtraBold(ctx)
                setTextColor(p.textPrimary)
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { marginStart = host.dp(12) }
            })
        }
    }

    private fun tag(host: HistoryHost, label: String): View {
        val ctx = host.context
        val p = host.palette
        val d = ctx.resources.displayMetrics.density
        return TextView(ctx).apply {
            text = label
            textSize = 12f
            typeface = SwonalFonts.interExtraBold(ctx)
            setTextColor(p.textMuted)
            background = p.elevatedPillDrawable(d, 999f)
            setPadding(host.dp(10), host.dp(4), host.dp(10), host.dp(4))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = host.dp(8) }
        }
    }

    private fun message(host: HistoryHost, text: String): View = TextView(host.context).apply {
        this.text = text
        textSize = 15f
        gravity = Gravity.CENTER
        setTextColor(host.palette.textMuted)
        setPadding(0, host.dp(32), 0, host.dp(32))
    }

    /** A pill-shaped toggle button (>= 48dp tall). */
    private fun pill(host: HistoryHost, label: String, active: Boolean, onClick: () -> Unit): TextView {
        val ctx = host.context
        val p = host.palette
        val d = ctx.resources.displayMetrics.density
        return TextView(ctx).apply {
            text = label
            textSize = 14f
            typeface = SwonalFonts.interBold(ctx)
            gravity = Gravity.CENTER
            minHeight = host.dp(48)
            setPadding(host.dp(18), host.dp(9), host.dp(18), host.dp(9))
            if (active) {
                background = p.accentPillDrawable(d, 999f)
                setTextColor(p.accentTextColor)
            } else {
                background = p.elevatedPillDrawable(d, 999f)
                setTextColor(p.textPrimary)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    private companion object {
        const val PAGE_SIZE = 60
    }
}
