package com.swonal.kiosk.ui.history

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.swonal.kiosk.db.history.ExerciseListItem
import com.swonal.kiosk.db.history.HistoryRules
import com.swonal.kiosk.db.history.historyExercises
import com.swonal.kiosk.theme.SwonalFonts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Exercises tab (design §8): every exercise the lifter has done, most recent first, filterable by
 * display muscle group. Tapping one opens its history page.
 */
class ExercisesTab : HistoryPage {
    override val title: String = "Exercises"

    /** Selected display muscle group, or null for all. Kept across tab and lifter switches. */
    private var filter: String? = null

    /** The list's scroll position, so Back from an exercise returns to the same place; reset for another lifter or filter. */
    private var scrollY = 0
    private var scrollLifterId: String? = null

    override fun createView(host: HistoryHost, lifterId: String): View {
        val ctx = host.context
        val filterRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(host.dp(24), 0, host.dp(24), host.dp(12))
        }
        val list = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(host.dp(24), 0, host.dp(24), host.dp(24))
        }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            addView(HorizontalScrollView(ctx).apply {
                isHorizontalScrollBarEnabled = false
                addView(filterRow)
            })
        }
        if (scrollLifterId != lifterId) {
            scrollLifterId = lifterId
            scrollY = 0
        }
        val scroll = ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(list)
            // View.setOnScrollChangeListener is API 23. Qualified: a bare scrollY here is the ScrollView's own.
            setOnScrollChangeListener { _, _, y, _, _ -> this@ExercisesTab.scrollY = y }
        }
        root.addView(scroll)

        var items: List<ExerciseListItem>? = null
        // True after a failed load, until the next load starts; filter changes keep the error showing.
        var failed = false
        // Assigned below; the error's retry button needs it before it can be declared.
        var load: () -> Unit = {}

        fun renderList() {
            list.removeAllViews()
            val all = items
            if (all == null) {
                if (failed) {
                    list.addView(ExerciseUi.message(host, "Couldn't load exercises."))
                    list.addView(LinearLayout(ctx).apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                        addView(ExerciseUi.pill(host, "Try again", active = false) { load() }.apply {
                            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, host.dp(48))
                        })
                    })
                } else {
                    list.addView(ExerciseUi.message(host, "Loading…"))
                }
                return
            }
            val shown = filter?.let { f -> all.filter { it.displayGroup == f } } ?: all
            if (shown.isEmpty()) {
                list.addView(
                    ExerciseUi.message(
                        host,
                        if (all.isEmpty()) "No exercises yet. Finish a set and it shows up here." else "No ${filter} exercises yet."
                    )
                )
                return
            }
            shown.forEach { item ->
                list.addView(
                    ExerciseUi.row(
                        host,
                        title = item.name ?: "Unknown exercise",
                        subtitle = "${item.displayGroup} · ${timesLabel(item.timesDone)} · last ${ExerciseUi.date(item.lastDoneMs)}"
                    ) { host.navigator.openExercise(item.exerciseId) }
                )
            }
        }

        fun renderFilters() {
            filterRow.removeAllViews()
            val options = listOf<String?>(null) + HistoryRules.MUSCLE_GROUP_ORDER
            options.forEachIndexed { idx, group ->
                filterRow.addView(ExerciseUi.pill(host, group ?: "All", active = group == filter) {
                    if (filter != group) {
                        filter = group
                        renderFilters()
                        renderList()
                        scrollY = 0
                        scroll.scrollTo(0, 0)
                    }
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, host.dp(48)).apply {
                        if (idx < options.lastIndex) marginEnd = host.dp(8)
                    }
                })
            }
        }

        var loading = false
        load = start@{
            if (loading) return@start
            loading = true
            failed = false
            renderList()
            host.scope.launch {
                val loaded = ExerciseUi.load { host.repo.localDb.historyExercises(lifterId) }
                loading = false
                items = loaded
                failed = loaded == null
                renderList()
                // Back to where the list was before an exercise was opened (0 on first view).
                val restoreTo = scrollY
                if (loaded != null && restoreTo > 0) scroll.post { scroll.scrollTo(0, restoreTo) }
            }
        }

        renderFilters()
        load()
        return root
    }

    private fun timesLabel(n: Int): String = if (n == 1) "1 time" else "$n times"
}

/** Small views shared by the Exercises tab and the exercise history page. */
internal object ExerciseUi {
    /** Runs [block] on Dispatchers.IO; null if it failed. Cancellation (the screen closing) still propagates. */
    suspend fun <T> load(block: suspend () -> T): T? =
        try {
            withContext(Dispatchers.IO) { block() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }

    /** "Nov 28, 2026" in the kiosk's time zone. A new formatter each call: SimpleDateFormat isn't thread-safe. */
    fun date(ms: Long): String = SimpleDateFormat("MMM d, yyyy", Locale.US).format(Date(ms))

    /** A short centered muted line (loading, empty, error). */
    fun message(host: HistoryHost, text: String): View = TextView(host.context).apply {
        this.text = text
        textSize = 15f
        gravity = Gravity.CENTER
        setTextColor(host.palette.textMuted)
        setPadding(0, host.dp(32), 0, host.dp(32))
    }

    /** A pill-shaped toggle button (>= 48dp tall). */
    fun pill(host: HistoryHost, label: String, active: Boolean, onClick: () -> Unit): TextView {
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

    /** A tappable list card: a bold title, a muted subtitle and an optional badge on the right. */
    fun row(
        host: HistoryHost,
        title: String,
        subtitle: String,
        badge: String? = null,
        onClick: () -> Unit
    ): View {
        val ctx = host.context
        val p = host.palette
        val d = ctx.resources.displayMetrics.density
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
            setOnClickListener { onClick() }
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(TextView(ctx).apply {
                    text = title
                    textSize = 17f
                    typeface = SwonalFonts.interBold(ctx)
                    setTextColor(p.textPrimary)
                })
                addView(TextView(ctx).apply {
                    text = subtitle
                    textSize = 13f
                    setTextColor(p.textMuted)
                    setPadding(0, host.dp(4), 0, 0)
                })
            })
            if (badge != null) {
                addView(TextView(ctx).apply {
                    text = badge
                    textSize = 12f
                    typeface = SwonalFonts.interExtraBold(ctx)
                    setTextColor(p.accentTextColor)
                    background = p.accentPillDrawable(d, 999f, interactive = false)
                    setPadding(host.dp(10), host.dp(4), host.dp(10), host.dp(4))
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                        .apply { marginStart = host.dp(12) }
                })
            }
        }
    }
}
