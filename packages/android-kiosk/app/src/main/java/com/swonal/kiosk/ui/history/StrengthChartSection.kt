package com.swonal.kiosk.ui.history

import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.swonal.kiosk.strength.StrengthReport
import com.swonal.kiosk.theme.SwonalFonts
import java.util.TimeZone

/**
 * The Strength tab's "Over time" card: metric chips (Overall and each region in the history), timeframe chips
 * (1 month to Lifetime; the row is hidden when Lifetime is the only one), a caption for the selected day and the
 * chart ([ExerciseChartView] with its quiet selection). Laid out like the exercise page's chart
 * ([ExerciseChartSection]). Built from the report the tab already loaded: no reads, no coroutines, and it never
 * changes any weight. Rules live in [StrengthChartModel]. The timeframes are taken when the card is built, as
 * the exercise chart's ranges are; the chip choices start over each time the tab rebuilds its body.
 */
internal object StrengthChartSection {
    private const val TAG = "StrengthChart"
    private const val CHART_HEIGHT_DP = 240
    private const val CHIP_HEIGHT_DP = 48
    private const val CHIP_GAP_DP = 8

    // The card matches the Strength tab's other cards (StrengthTab's cardView and its title size).
    private const val CARD_RADIUS_DP = 16f
    private const val CARD_PAD_H_DP = 16
    private const val CARD_PAD_V_DP = 14
    private const val CARD_GAP_DP = 10
    private const val TITLE_TEXT_SP = 18f
    private const val TITLE_GAP_DP = 10

    // Caption and footnote, as on the exercise page's chart.
    private const val CAPTION_TEXT_SP = 15f
    private const val CAPTION_PAD_TOP_DP = 12
    private const val CAPTION_PAD_BOTTOM_DP = 4
    private const val FOOTNOTE_TEXT_SP = 12f
    private const val FOOTNOTE_PAD_TOP_DP = 6

    /**
     * Adds the card to [parent] when the lifter has scores on at least two different days; otherwise adds nothing.
     * A failure while building it is logged (class name only) and adds nothing, so the rest of the tab still shows.
     * One zone is read for the check and the card, so its days and dates all agree.
     */
    fun addTo(parent: LinearLayout, host: HistoryHost, report: StrengthReport) {
        val tz = TimeZone.getDefault()
        if (!StrengthChartModel.visible(report.history, tz)) return
        val card = try {
            build(host, report, tz)
        } catch (e: Exception) {
            runCatching { Log.w(TAG, "strength chart failed: ${e.javaClass.simpleName}") }
            return
        }
        parent.addView(card)
    }

    private fun build(host: HistoryHost, report: StrengthReport, tz: TimeZone): View {
        val history = report.history
        val ctx = host.context
        val p = host.palette
        val nowMs = System.currentTimeMillis()
        val allSeries = StrengthChartModel.series(history)
        val timeframes = StrengthChartModel.timeframes(history, nowMs, tz)
        var series = StrengthChartModel.OVERALL
        var timeframe = StrengthChartModel.defaultTimeframe(history, nowMs, tz)
        var shown: List<StrengthChartModel.Point> = emptyList()

        val metricRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val timeframeRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, host.dp(CHIP_GAP_DP), 0, 0)
            // One choice is no choice: a history shorter than a month only has Lifetime.
            visibility = if (timeframes.size > 1) View.VISIBLE else View.GONE
        }
        val caption = TextView(ctx).apply {
            textSize = CAPTION_TEXT_SP
            typeface = SwonalFonts.interBold(ctx)
            setTextColor(p.textPrimary)
            setPadding(0, host.dp(CAPTION_PAD_TOP_DP), 0, host.dp(CAPTION_PAD_BOTTOM_DP))
        }
        val empty = ExerciseUi.message(host, "") as TextView
        val chart = ExerciseChartView(ctx, p, quietSelection = true).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, host.dp(CHART_HEIGHT_DP))
        }

        val footnote = TextView(ctx).apply {
            textSize = FOOTNOTE_TEXT_SP
            setTextColor(p.textMuted)
            setPadding(0, host.dp(FOOTNOTE_PAD_TOP_DP), 0, 0)
        }

        fun showCaption(point: StrengthChartModel.Point) {
            val text = StrengthChartModel.caption(point, StrengthChartModel.date(point.dayMs, tz))
            caption.text = text
            chart.contentDescription = StrengthChartModel.description(series, timeframe, text)
        }

        fun chip(label: String, active: Boolean, onClick: () -> Unit): TextView =
            ExerciseUi.pill(host, label, active, onClick).apply {
                // TalkBack announces the chosen chip; the pill's look doesn't depend on this state.
                isSelected = active
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, host.dp(CHIP_HEIGHT_DP))
                    .apply { marginEnd = host.dp(CHIP_GAP_DP) }
            }

        lateinit var render: () -> Unit

        fun renderChips() {
            metricRow.removeAllViews()
            allSeries.forEach { s ->
                metricRow.addView(chip(s.label, active = s == series) {
                    if (series != s) {
                        series = s
                        render()
                    }
                })
            }
            timeframeRow.removeAllViews()
            timeframes.forEach { t ->
                timeframeRow.addView(chip(t.label, active = t == timeframe) {
                    if (timeframe != t) {
                        timeframe = t
                        render()
                    }
                })
            }
        }

        render = {
            renderChips()
            footnote.text = StrengthChartModel.footnote(series)
            val data = StrengthChartModel.chart(history, series, timeframe, nowMs, tz)
            shown = data?.points.orEmpty()
            if (data == null) {
                chart.visibility = View.GONE
                caption.visibility = View.GONE
                empty.visibility = View.VISIBLE
                empty.text = StrengthChartModel.emptyText(timeframe)
            } else {
                chart.visibility = View.VISIBLE
                caption.visibility = View.VISIBLE
                empty.visibility = View.GONE
                val pts = data.points
                chart.setData(
                    LongArray(pts.size) { pts[it].dayMs },
                    DoubleArray(pts.size) { pts[it].value.toDouble() },
                    BooleanArray(pts.size) { pts[it].newHigh },
                    data.startMs,
                    data.endMs,
                    startLabel = StrengthChartModel.date(data.startMs, tz),
                    endLabel = "Today",
                    wholeNumbers = true,
                    selectedIndex = pts.lastIndex
                )
                showCaption(pts.last())
            }
        }
        chart.onSelect = { i -> shown.getOrNull(i)?.let { showCaption(it) } }
        render()

        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = p.surfaceCardDrawable(ctx.resources.displayMetrics.density, CARD_RADIUS_DP)
            setPadding(host.dp(CARD_PAD_H_DP), host.dp(CARD_PAD_V_DP), host.dp(CARD_PAD_H_DP), host.dp(CARD_PAD_V_DP))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = host.dp(CARD_GAP_DP) }
            addView(TextView(ctx).apply {
                text = "Over time"
                textSize = TITLE_TEXT_SP
                typeface = SwonalFonts.interBlack(ctx)
                setTextColor(p.textPrimary)
                setPadding(0, 0, 0, host.dp(TITLE_GAP_DP))
            })
            addView(metricRow)
            addView(timeframeRow)
            addView(caption)
            addView(empty)
            addView(chart)
            addView(footnote)
        }
    }
}
