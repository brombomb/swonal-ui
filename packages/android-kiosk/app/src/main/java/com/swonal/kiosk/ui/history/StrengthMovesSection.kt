package com.swonal.kiosk.ui.history

import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.swonal.kiosk.model.BarWeight
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.strength.StrengthReport
import com.swonal.kiosk.theme.SwonalFonts

/**
 * The Strength tab's "what counts" section, under the region cards: the lifter's scored moves per region
 * (name, points, estimated 1RM in the lifter's unit, workouts), the moves that aren't scored and why, and
 * "How it works". Text comes from [StrengthMovesModel]. With no score yet it still lists any not-scored
 * moves and always explains how it works. Read-only: nothing here is tappable, and it never changes a weight.
 */
internal object StrengthMovesSection {
    private const val CARD_RADIUS_DP = 16f
    private const val ROW_MIN_HEIGHT_DP = 48
    private const val HEADING_TEXT_SP = 20f
    private const val CARD_TITLE_TEXT_SP = 18f
    private const val NAME_TEXT_SP = 16f
    private const val BODY_TEXT_SP = 15f
    private const val DETAIL_TEXT_SP = 13f

    /**
     * Adds the section's views to the end of [parent], the tab's body, for [report] shown in [unit]; Smart Bar moves
     * among [exercises] (the library the tab was read with) as bar totals ([BarWeight]).
     */
    fun addTo(parent: LinearLayout, host: HistoryHost, report: StrengthReport, unit: String, exercises: List<Exercise>) {
        val section = StrengthMovesModel.section(report.moves, unit) { BarWeight.isBarMove(it, exercises) }
        if (section.regions.isNotEmpty() || section.notScored.isNotEmpty()) {
            parent.addView(heading(host, StrengthMovesModel.TITLE))
        }
        section.regions.forEach { region ->
            parent.addView(card(host).apply {
                addView(cardTitle(host, region.heading))
                region.moves.forEach { addView(moveRow(host, it)) }
            })
        }
        if (section.notScored.isNotEmpty()) {
            parent.addView(card(host).apply {
                addView(cardTitle(host, StrengthMovesModel.NOT_SCORED_TITLE))
                section.notScored.forEach { addView(notScoredRow(host, it)) }
            })
        }
        parent.addView(heading(host, StrengthMovesModel.HOW_TITLE))
        parent.addView(card(host).apply {
            StrengthMovesModel.HOW_IT_WORKS.forEach { line ->
                addView(text(host, "• $line", BODY_TEXT_SP, host.palette.textPrimary, oneLine = false).apply {
                    setPadding(0, host.dp(4), 0, host.dp(4))
                    contentDescription = line // without the bullet, which TalkBack would read aloud
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                })
            }
        })
    }

    /** Name and points on the first line, "Est. 1RM 185 lb · 4 workouts" under it; read as one sentence. */
    private fun moveRow(host: HistoryHost, line: StrengthMovesModel.MoveLine): View =
        row(host, line.description).apply {
            addView(LinearLayout(host.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(text(host, line.name, NAME_TEXT_SP, host.palette.textPrimary).apply {
                    typeface = SwonalFonts.interBold(host.context)
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(text(host, line.points, NAME_TEXT_SP, host.palette.textPrimary).apply {
                    typeface = SwonalFonts.monoBold(host.context)
                    setPadding(host.dp(12), 0, 0, 0)
                })
            })
            addView(text(host, line.detail, DETAIL_TEXT_SP, host.palette.textMuted))
        }

    /** The move's name, and its reason under it. */
    private fun notScoredRow(host: HistoryHost, line: StrengthMovesModel.NotScoredLine): View =
        row(host, line.description).apply {
            addView(text(host, line.name, NAME_TEXT_SP, host.palette.textPrimary).apply {
                typeface = SwonalFonts.interBold(host.context)
            })
            addView(text(host, line.reason, DETAIL_TEXT_SP, host.palette.textMuted))
        }

    /** A vertical row at least 48 dp tall that TalkBack reads as [description]; not clickable. */
    private fun row(host: HistoryHost, description: String): LinearLayout = LinearLayout(host.context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = host.dp(ROW_MIN_HEIGHT_DP)
        setPadding(0, host.dp(6), 0, host.dp(6))
        contentDescription = description
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    private fun card(host: HistoryHost): LinearLayout = LinearLayout(host.context).apply {
        orientation = LinearLayout.VERTICAL
        background = host.palette.surfaceCardDrawable(host.context.resources.displayMetrics.density, CARD_RADIUS_DP)
        setPadding(host.dp(16), host.dp(14), host.dp(16), host.dp(14))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = host.dp(10) }
    }

    private fun heading(host: HistoryHost, value: String): TextView =
        text(host, value, HEADING_TEXT_SP, host.palette.textPrimary, oneLine = false).apply {
            typeface = SwonalFonts.interBlack(host.context)
            setPadding(host.dp(4), host.dp(16), 0, host.dp(8))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }

    private fun cardTitle(host: HistoryHost, value: String): TextView =
        text(host, value, CARD_TITLE_TEXT_SP, host.palette.textPrimary).apply {
            typeface = SwonalFonts.interBlack(host.context)
            setPadding(0, 0, 0, host.dp(4))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }

    /**
     * Text in a theme color; one ellipsized line unless [oneLine] is false. Hidden from TalkBack, as its row
     * speaks for it; text outside a row (headings, "How it works") turns it back on.
     */
    private fun text(host: HistoryHost, value: String, size: Float, color: Int, oneLine: Boolean = true): TextView =
        TextView(host.context).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (oneLine) {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
}
