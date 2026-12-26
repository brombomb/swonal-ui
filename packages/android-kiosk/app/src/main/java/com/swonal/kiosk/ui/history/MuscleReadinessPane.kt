package com.swonal.kiosk.ui.history

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.swonal.kiosk.db.history.muscleReadiness
import com.swonal.kiosk.history.MuscleReadiness
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.ui.PressFeedback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private typealias PaneLoad = MuscleReadinessRules.Load

/**
 * Native, offline "Muscle Recovery & Readiness": the same dashboard the web Companion shows
 * (stat cards, front/back muscle map with picker and legend, ranked muscle table, training
 * recommendation), drawn with views so the kiosk needs no embedded browser engine.
 */
internal class MuscleReadinessPane(private val host: HistoryHost, private val lifterId: String) {
    private val context = host.context
    private val palette = host.palette
    private val density = context.resources.displayMetrics.density
    private val dateLabel = SimpleDateFormat("MMM d", Locale.getDefault())

    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(host.dp(24), host.dp(8), host.dp(24), host.dp(28))
    }
    private var estimate: MuscleReadiness.Estimate? = null
    private var failed = false
    private var selected: String? = null
    private var pickerOpen = false
    private var refreshJob: Job? = null
    private var scrollToRow: View? = null

    val view: View = FrameLayout(context).apply {
        setBackgroundColor(palette.bgCanvas)
        addView(ScrollView(context).apply { addView(content) }, FrameLayout.LayoutParams(MATCH, MATCH))
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = startRefreshing()
            override fun onViewDetachedFromWindow(v: View) {
                refreshJob?.cancel()
                refreshJob = null
            }
        })
        render()
    }

    private fun startRefreshing() {
        refreshJob?.cancel()
        refreshJob = host.scope.launch {
            while (isActive) {
                val nextDelayMs = if (load()) REFRESH_INTERVAL_MS else CONTENTION_RETRY_MS
                delay(nextDelayMs)
            }
        }
    }

    /** Returns false if the shared readiness mutex was busy so the caller can retry sooner. */
    private suspend fun load(): Boolean {
        if (host.repo.uiStateFlow.value.authRequired) return true
        val permit = host.repo.readinessReadMutex
        if (!permit.tryLock()) return false
        try {
            val result = withContext(Dispatchers.IO) { host.repo.localDb.muscleReadiness(lifterId, System.currentTimeMillis()) }
            if (host.repo.uiStateFlow.value.authRequired) return true
            estimate = result
            failed = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (host.repo.uiStateFlow.value.authRequired) return true
            failed = true
        } finally {
            permit.unlock()
        }
        render()
        return true
    }

    private fun retry() {
        if (host.repo.uiStateFlow.value.authRequired) return
        failed = false
        render()
        startRefreshing()
    }

    private val unit: String
        get() = host.repo.uiStateFlow.value.let { ui -> ui.users.firstOrNull { it.id == lifterId }?.weightUnit ?: ui.activeUnit }

    private fun formatVolume(lb: Double): String {
        val shown = Units.formatDisplayWeight(lb, unit)
        val label = if (Units.isKg(unit)) "kg" else "lb"
        return "${String.format(Locale.getDefault(), "%,d", Math.round(shown))} $label"
    }

    // ---- rendering ----

    private fun render(scrollToGroup: String? = null) {
        val scrollView = content.parent as? ScrollView
        val scrollY = scrollView?.scrollY ?: 0
        val focusedTag = content.findFocus()?.tag as? String
        scrollToRow = null
        content.removeAllViews()
        content.addView(header())
        val current = estimate
        if (failed) content.addView(errorRow(current != null))
        if (current == null) {
            if (!failed) content.addView(text("Loading muscle recovery…", 15f, palette.textMuted, bold = false))
        } else {
            body(current, scrollToGroup)
        }
        content.addView(text(
            "Recent load fades over 72 hours. Each mapped muscle gets its own load estimate. " +
                "Broad tags on custom exercises stay in the table. Unmapped areas remain neutral.",
            12f, palette.textMuted, bold = false
        ).apply { setPadding(0, host.dp(10), 0, 0) })
        val focusTarget = focusedTag?.let { tag ->
            content.findViewWithTag<View>(tag)
                ?: selected?.let { content.findViewWithTag<View>("$TAG_ROW_PREFIX$it") }
                ?: content.findViewWithTag<View>(TAG_PICKER)
        }
        val targetRow = scrollToRow
        scrollToRow = null
        if (scrollView != null) {
            scrollView.post {
                if (targetRow != null) {
                    var top = targetRow.top
                    var parent = targetRow.parent
                    while (parent is View && parent !== content) {
                        top += parent.top
                        parent = parent.parent
                    }
                    scrollView.smoothScrollTo(0, (top - host.dp(16)).coerceAtLeast(0))
                } else {
                    scrollView.scrollTo(0, scrollY)
                }
                focusTarget?.requestFocus()
            }
        } else {
            focusTarget?.requestFocus()
        }
    }

    private fun body(current: MuscleReadiness.Estimate, scrollToGroup: String?) {
        val ranked = MuscleReadinessRules.ranked(current.muscles)
        val byGroup = ranked.associateBy { it.group }
        val chosen = selected ?: ranked.firstOrNull()?.group

        val stats = MuscleReadinessRules.stats(current.muscles, formatVolume(current.volumeLb))
        val dots = intArrayOf(PaneLoad.LOW.color, 0xFF69A9F7.toInt(), 0xFF69A9F7.toInt(), palette.accentPrimary)
        stats.chunked(2).forEachIndexed { r, pair ->
            content.addView(LinearLayout(context).apply {
                pair.forEachIndexed { c, stat ->
                    addView(statCard(stat, dots[r * 2 + c]),
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            if (c == 0) marginEnd = host.dp(10)
                            bottomMargin = host.dp(10)
                        })
                }
            })
        }

        content.addView(figuresCard(byGroup, current, chosen))
        content.addView(tableCard(ranked, chosen, scrollToGroup), LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = host.dp(12) })
        content.addView(insightCard(MuscleReadinessRules.insight(ranked)), LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = host.dp(12) })
    }

    private fun header(): View = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, 0, 0, host.dp(14))
        addView(PulseIcon(), LinearLayout.LayoutParams(host.dp(52), host.dp(52)).apply { marginEnd = host.dp(14) })
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(text("Muscle Recovery & Readiness", 24f, palette.textPrimary))
            addView(text("Muscle load from the last 72 hours, with a seven-day training summary.", 13f, palette.textMuted, bold = false))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    private fun errorRow(hasData: Boolean): View = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, 0, 0, host.dp(10))
        addView(text(if (hasData) "Couldn’t refresh muscle recovery." else "Couldn’t load muscle recovery.", 14f, palette.textPrimary, bold = false))
        addView(button("Retry") { retry() }.apply { tag = TAG_RETRY }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, host.dp(48))
            .apply { marginStart = host.dp(12) })
    }

    private fun statCard(stat: MuscleReadinessRules.Stat, dot: Int) = LinearLayout(context).apply {
        background = palette.surfaceCardDrawable(density, 16f)
        setPadding(host.dp(16), host.dp(14), host.dp(16), host.dp(14))
        minimumHeight = host.dp(104)
        addView(View(context).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(dot) }
        }, LinearLayout.LayoutParams(host.dp(12), host.dp(12)).apply { topMargin = host.dp(6); marginEnd = host.dp(10) })
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(stat.label, 14f, palette.textPrimary))
            addView(text(stat.value, 24f, palette.textPrimary))
            addView(text(stat.detail, 12f, palette.textMuted, bold = false))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    private fun figuresCard(
        byGroup: Map<String, MuscleReadiness.Muscle>,
        current: MuscleReadiness.Estimate,
        chosen: String?
    ): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = palette.surfaceCardDrawable(density, 18f)
        setPadding(host.dp(16), host.dp(14), host.dp(16), host.dp(14))

        // Muscle picker.
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(text("Inspect a muscle", 14f, palette.textPrimary), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val label = if (chosen != null && chosen in BodyMapPaths.MUSCLES) MuscleReadinessRules.regionName(chosen) else "Select a muscle"
            addView(button("$label ▾") {
                pickerOpen = !pickerOpen
                render()
            }.apply {
                tag = TAG_PICKER
                contentDescription = "Inspect a muscle"
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, host.dp(48)))
        })
        if (pickerOpen) {
            MuscleReadinessRules.ANATOMICAL_GROUPS.chunked(3).forEach { row ->
                addView(LinearLayout(context).apply {
                    row.forEach { group ->
                        addView(button(MuscleReadinessRules.regionName(group), group == chosen) {
                            selected = group
                            pickerOpen = false
                            render()
                        }.apply { tag = "$TAG_PICKER_PREFIX$group" }, LinearLayout.LayoutParams(0, host.dp(48), 1f).apply { topMargin = host.dp(6); marginEnd = host.dp(6) })
                    }
                    repeat(3 - row.size) { addView(View(context), LinearLayout.LayoutParams(0, 1, 1f)) }
                })
            }
        }
        if (chosen != null) {
            val muscle = current.muscles.firstOrNull { it.group == chosen }
            val detail = StringBuilder(chosen).append(" · ")
            detail.append(if (muscle != null) "Last trained ${dateLabel.format(Date(muscle.lastTrainedMs))}" else "No mapped load in the last 72 hours")
            if (muscle != null && muscle.inferredSets > 0) detail.append(" · Includes sets attributed from the workout owner")
            addView(text(detail.toString(), 13f, palette.textMuted, bold = false).apply { setPadding(0, host.dp(8), 0, host.dp(8)) })
        }

        // Legend.
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, host.dp(4), 0, host.dp(8))
            listOf(PaneLoad.LOW to "Lower load", PaneLoad.MID to "Moderate load", PaneLoad.HIGH to "Higher load", PaneLoad.EMPTY to "No mapped load")
                .forEach { (load, label) ->
                    addView(View(context).apply {
                        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(load.color) }
                    }, LinearLayout.LayoutParams(host.dp(10), host.dp(10)).apply { marginEnd = host.dp(6) })
                    addView(text(label, 12f, palette.textMuted), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = host.dp(16) })
                }
        })

        addView(MuscleRecoveryFigures(context, palette) { group ->
            selected = group
            render()
        }.apply {
            setState({ group -> MuscleReadinessRules.load(byGroup[group]) }, chosen)
            contentDescription = "Muscle map, front and back"
        }, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun tableCard(ranked: List<MuscleReadiness.Muscle>, chosen: String?, scrollToGroup: String?): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = palette.surfaceCardDrawable(density, 18f)
        setPadding(host.dp(12), host.dp(12), host.dp(12), host.dp(12))
        addView(LinearLayout(context).apply {
            setPadding(host.dp(10), 0, host.dp(10), host.dp(6))
            addView(text("Muscle group", 12f, palette.textMuted), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(text("Load (sets)", 12f, palette.textMuted), LinearLayout.LayoutParams(host.dp(96), ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(text("Recent load", 12f, palette.textMuted), LinearLayout.LayoutParams(host.dp(130), ViewGroup.LayoutParams.WRAP_CONTENT))
        })
        if (ranked.isEmpty()) {
            addView(text("No muscle load from sets logged in the last 72 hours.", 14f, palette.textMuted, bold = false)
                .apply { setPadding(host.dp(10), host.dp(6), host.dp(10), host.dp(6)) })
        }
        ranked.forEach { muscle ->
            val load = MuscleReadinessRules.load(muscle)
            val row = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = host.dp(56)
                isClickable = true
                isFocusable = true
                tag = "$TAG_ROW_PREFIX${muscle.group}"
                isSelected = muscle.group == chosen
                contentDescription = "${muscle.group}, ${load.label}"
                background = palette.elevatedPillDrawable(
                    density, 10f, if (muscle.group == chosen) palette.accentPrimary else palette.borderSubtle
                )
                PressFeedback.attach(this)
                setPadding(host.dp(10), host.dp(6), host.dp(10), host.dp(6))
                setOnClickListener {
                    selected = muscle.group
                    render()
                }
                addView(LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(MuscleThumbnailView(context, muscle.group, load.color),
                        LinearLayout.LayoutParams(host.dp(40), host.dp(32)).apply { marginEnd = host.dp(10) })
                    addView(LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(text(MuscleReadinessRules.regionName(muscle.group), 15f, palette.textPrimary))
                        addView(text(
                            if (muscle.group == "Arms") "Specific muscle unknown"
                            else "Last trained ${dateLabel.format(Date(muscle.lastTrainedMs))}",
                            12f, palette.textMuted, bold = false
                        ))
                    })
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(text(MuscleReadinessRules.number(muscle.recentWeightedSets), 16f, palette.textPrimary),
                    LinearLayout.LayoutParams(host.dp(96), ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(FrameLayout(context).apply {
                    addView(text(load.pill, 12f, load.pillText).apply {
                        gravity = Gravity.CENTER
                        background = GradientDrawable().apply { cornerRadius = palette.cornerRadiusPx(16f, density); setColor(load.color) }
                        setPadding(host.dp(12), host.dp(4), host.dp(12), host.dp(4))
                    }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL))
                }, LinearLayout.LayoutParams(host.dp(130), ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            if (muscle.group == scrollToGroup) scrollToRow = row
            addView(row, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = host.dp(6) })
        }
    }

    private fun insightCard(insight: MuscleReadinessRules.Insight): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(0x55692999, 0x2D61235B, 0x33E10B65)
        ).apply { cornerRadius = palette.cornerRadiusPx(16f, density); setStroke(host.dp(1), 0x7A8859C4) }
        setPadding(host.dp(18), host.dp(14), host.dp(18), host.dp(14))
        addView(text("Training recommendation", 14f, palette.accentPrimary))
        addView(text(insight.title, 19f, palette.textPrimary).apply { setPadding(0, host.dp(6), 0, 0) })
        addView(text(insight.body, 14f, palette.textMuted, bold = false))
        insight.reviewGroup?.let { group ->
            addView(TextView(context).apply {
                text = "Review muscle ›"
                textSize = 14f
                typeface = SwonalFonts.sansBold(context)
                setTextColor(palette.accentTextColor)
                gravity = Gravity.CENTER
                background = palette.accentPillDrawable(density, 24f)
                setPadding(host.dp(18), 0, host.dp(18), 0)
                isFocusable = true
                tag = TAG_REVIEW
                setOnClickListener {
                    selected = group
                    render(scrollToGroup = group)
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, host.dp(48)).apply { topMargin = host.dp(10) })
        }
    }

    // ---- small helpers ----

    private fun text(value: String, size: Float, color: Int, bold: Boolean = true) = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(color)
        typeface = if (bold) SwonalFonts.sansBold(context) else SwonalFonts.sansSemiBold(context)
    }

    private fun button(label: String, active: Boolean = false, onClick: () -> Unit) = TextView(context).apply {
        text = label
        textSize = 14f
        gravity = Gravity.CENTER
        typeface = SwonalFonts.sansSemiBold(context)
        setTextColor(palette.textPrimary)
        isClickable = true
        isFocusable = true
        minHeight = host.dp(48)
        setPadding(host.dp(12), 0, host.dp(12), 0)
        background = palette.elevatedPillDrawable(density, 10f, if (active) palette.accentPrimary else palette.borderSubtle)
        setOnClickListener { onClick() }
    }

    /** The header's activity (pulse) glyph on a rounded tile. */
    private inner class PulseIcon : View(context) {
        private val tile = GradientDrawable().apply {
            cornerRadius = palette.cornerRadiusPx(18f, density)
            setColor(palette.bgDialog)
            setStroke(density.toInt().coerceAtLeast(1), palette.borderSubtle)
        }
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = 2.5f * density
            color = palette.accentPrimary
        }
        private val path = Path()

        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

        override fun onDraw(canvas: Canvas) {
            tile.setBounds(0, 0, width, height)
            tile.draw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            path.reset()
            path.moveTo(w * .22f, h * .52f)
            path.lineTo(w * .36f, h * .52f)
            path.lineTo(w * .45f, h * .28f)
            path.lineTo(w * .56f, h * .74f)
            path.lineTo(w * .65f, h * .52f)
            path.lineTo(w * .78f, h * .52f)
            canvas.drawPath(path, line)
        }
    }

    private companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val REFRESH_INTERVAL_MS = 60_000L
        const val CONTENTION_RETRY_MS = 1_000L
        const val TAG_RETRY = "readiness:retry"
        const val TAG_PICKER = "readiness:picker"
        const val TAG_PICKER_PREFIX = "readiness:picker:"
        const val TAG_ROW_PREFIX = "readiness:row:"
        const val TAG_REVIEW = "readiness:review"
    }
}
