package com.swonal.kiosk.ui.history

import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.swonal.kiosk.db.history.ExerciseChartRules
import com.swonal.kiosk.strength.StrengthReport
import com.swonal.kiosk.theme.SwonalFonts
import java.util.TimeZone

/**
 * The Strength tab's "Over time" section: metric chips (Overall and each region in the history), range chips
 * (3 months / 1 year / All), a caption for the selected workout and the chart ([ExerciseChartView], unchanged).
 * Built from the report the tab already loaded: no reads, no coroutines, and it never changes any weight.
 * Rules live in [StrengthChartModel].
 */
internal object StrengthChartSection {
    private const val CHART_HEIGHT_DP = 240
    private const val CHIP_HEIGHT_DP = 48
    private const val CHIP_GAP_DP = 8
    private const val CARD_RADIUS_DP = 16f
    private const val CARD_GAP_DP = 10
    private const val TITLE_TEXT_SP = 18f

    /** Adds the section to [parent] when the overall score has at least two workouts; otherwise adds nothing. */
    fun addTo(parent: LinearLayout, host: HistoryHost, report: StrengthReport) {
        val history = report.history
        if (!StrengthChartModel.visible(history)) return
        val ctx = host.context
        val p = host.palette
        val tz = TimeZone.getDefault()
        val nowMs = System.currentTimeMillis()
        val allSeries = StrengthChartModel.series(history)
        var series = StrengthChartModel.OVERALL
        var range = StrengthChartModel.defaultRange(history, nowMs, tz)
        var shown: List<StrengthChartModel.Point> = emptyList()

        val metricRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val rangeRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, host.dp(CHIP_GAP_DP), 0, 0)
        }
        val caption = TextView(ctx).apply {
            textSize = 15f
            typeface = SwonalFonts.interBold(ctx)
            setTextColor(p.textPrimary)
            setPadding(0, host.dp(12), 0, host.dp(4))
        }
        val empty = ExerciseUi.message(host, "") as TextView
        val chart = ExerciseChartView(ctx, p).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, host.dp(CHART_HEIGHT_DP))
        }

        fun showCaption(point: StrengthChartModel.Point) {
            val text = StrengthChartModel.caption(point, ExerciseUi.date(point.startedMs))
            caption.text = text
            chart.contentDescription = StrengthChartModel.description(series, text)
        }

        fun chipParams() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, host.dp(CHIP_HEIGHT_DP))
            .apply { marginEnd = host.dp(CHIP_GAP_DP) }

        lateinit var render: () -> Unit

        fun renderChips() {
            metricRow.removeAllViews()
            allSeries.forEach { s ->
                metricRow.addView(ExerciseUi.pill(host, s.label, active = s == series) {
                    if (series != s) {
                        series = s
                        render()
                    }
                }.apply { layoutParams = chipParams() })
            }
            rangeRow.removeAllViews()
            ExerciseChartRules.Range.values().forEach { r ->
                rangeRow.addView(ExerciseUi.pill(host, r.label, active = r == range) {
                    if (range != r) {
                        range = r
                        render()
                    }
                }.apply { layoutParams = chipParams() })
            }
        }

        render = {
            renderChips()
            val data = StrengthChartModel.chart(history, series, range, nowMs, tz)
            shown = data?.points.orEmpty()
            if (data == null) {
                chart.visibility = View.GONE
                caption.visibility = View.GONE
                empty.visibility = View.VISIBLE
                empty.text = StrengthChartModel.emptyText(range)
            } else {
                chart.visibility = View.VISIBLE
                caption.visibility = View.VISIBLE
                empty.visibility = View.GONE
                val pts = data.points
                chart.setData(
                    LongArray(pts.size) { pts[it].startedMs },
                    DoubleArray(pts.size) { pts[it].value.toDouble() },
                    BooleanArray(pts.size) { pts[it].newHigh },
                    data.startMs,
                    data.endMs,
                    startLabel = ExerciseUi.date(data.startMs),
                    endLabel = "Today",
                    wholeNumbers = true,
                    selectedIndex = pts.lastIndex
                )
                showCaption(pts.last())
            }
        }
        chart.onSelect = { i -> shown.getOrNull(i)?.let { showCaption(it) } }
        render()

        // A card like the tab's other sections.
        parent.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = p.surfaceCardDrawable(ctx.resources.displayMetrics.density, CARD_RADIUS_DP)
            setPadding(host.dp(16), host.dp(14), host.dp(16), host.dp(14))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = host.dp(CARD_GAP_DP) }
            addView(TextView(ctx).apply {
                text = "Over time"
                textSize = TITLE_TEXT_SP
                typeface = SwonalFonts.interBlack(ctx)
                setTextColor(p.textPrimary)
                setPadding(0, 0, 0, host.dp(10))
            })
            addView(metricRow)
            addView(rangeRow)
            addView(caption)
            addView(empty)
            addView(chart)
            addView(TextView(ctx).apply {
                text = "Each dot is a workout · ringed dots are new highs · tap to see a workout"
                textSize = 12f
                setTextColor(p.textMuted)
                setPadding(0, host.dp(6), 0, 0)
            })
        })
    }
}
