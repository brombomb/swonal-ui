package com.swonal.kiosk.ui.history

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.swonal.kiosk.history.HistoryCalendar.PeriodKind
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.ui.PressFeedback

/** Current muscle readiness and the lifter's date-filtered period totals. */
class SummaryTab : HistoryPage {
    override val title: String = "Summary"
    private var showReadiness = true

    /** The toggle choice shown; starts on the first one, the last 7 days. */
    internal var kind: PeriodKind = SummaryPanelRules.TOGGLE.first().kind
        private set

    /** Any instant in the period shown; null = the current window/week/month (follows the clock). */
    private var anchorMs: Long? = null

    /** The last panel shown, so switching back returns to the same scroll position. */
    private var panel: PeriodSummaryPanel? = null

    override fun createView(host: HistoryHost, lifterId: String): View {
        val context = host.context
        val palette = host.palette
        val density = context.resources.displayMetrics.density
        val scopes = PageScopes()
        val controls = LinearLayout(context).apply {
            setPadding(host.dp(24), 0, host.dp(24), host.dp(8))
        }
        val content = FrameLayout(context)

        fun renderPane() {
            content.removeAllViews()
            val paneHost = object : HistoryHost by host {
                override val scope = scopes.next(host.scope)
            }
            val child = if (showReadiness) {
                MuscleReadinessWebPane(paneHost, lifterId).view
            } else {
                PeriodSummaryPanel(paneHost, lifterId, kind, anchorMs, showKindToggle = true,
                    restoreScrollY = panel?.scrollY ?: 0
                ) { k, a ->
                    kind = k
                    anchorMs = a
                }.also { panel = it }.root
            }
            content.addView(child, FrameLayout.LayoutParams(MATCH, MATCH))
        }

        fun markSelected(readiness: TextView, totals: TextView) {
            for ((button, active) in listOf(readiness to showReadiness, totals to !showReadiness)) {
                button.isSelected = active
                button.background = if (active) palette.accentPillDrawable(density, 10f)
                    else palette.elevatedPillDrawable(density, 10f)
                button.setTextColor(if (active) palette.accentTextColor else palette.textPrimary)
            }
        }

        fun button(label: String) = TextView(context).apply {
            text = label
            textSize = 14f
            typeface = SwonalFonts.interBold(context)
            gravity = Gravity.CENTER
            isFocusable = true
        }.also { PressFeedback.attachSingle(it) }

        val readiness = button("Readiness")
        val totals = button("Period totals")
        fun select(readinessSelected: Boolean) {
            if (showReadiness == readinessSelected) return
            showReadiness = readinessSelected
            markSelected(readiness, totals)
            renderPane()
        }
        readiness.setOnClickListener { select(true) }
        totals.setOnClickListener { select(false) }
        controls.addView(readiness, LinearLayout.LayoutParams(0, host.dp(48), 1f).apply {
            marginEnd = host.dp(8)
        })
        controls.addView(totals, LinearLayout.LayoutParams(0, host.dp(48), 1f))
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(controls, LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(content, LinearLayout.LayoutParams(MATCH, 0, 1f))
            markSelected(readiness, totals)
            renderPane()
        }
    }

    private companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    }
}
