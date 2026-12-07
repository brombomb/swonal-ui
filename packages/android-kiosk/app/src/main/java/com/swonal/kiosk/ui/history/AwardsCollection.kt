package com.swonal.kiosk.ui.history

import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.swonal.kiosk.achievements.AwardState
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.ui.PressFeedback
import java.util.TimeZone

/**
 * The Awards tab's Ladders and Badges sections, appended to [AwardsTab]'s body after "Next up" in the
 * same render pass, from the same [AwardState] and load key (no read of its own). An earned pip or
 * tile opens the workout that earned it (its latest instance) through History's navigator, so
 * History's own weight-engaged and lock handling apply. Earned items are D-pad focusable with a
 * focused outline and [PressFeedback]; awards not earned yet are greyed, read by TalkBack but not focusable.
 *
 * @param sectionTitle the tab's own section heading, so these sections look like the ones above them.
 */
internal class AwardsCollection(
    private val host: HistoryHost,
    private val sectionTitle: (String) -> TextView
) {
    private val ctx = host.context
    private val p = host.palette
    private val density = ctx.resources.displayMetrics.density

    /** Adds the Ladders and Badges sections to [body]: weights in [key]'s unit, dates in its time zone. */
    fun render(body: LinearLayout, state: AwardState, key: AwardsTabModel.LoadKey) {
        val tz = TimeZone.getTimeZone(key.tzId)
        body.addView(heading("Ladders"))
        AwardsCollectionModel.ladders(state.earned, key.unit, tz).forEach { body.addView(ladderCard(it)) }
        body.addView(heading("Badges"))
        AwardsCollectionModel.badges(state.earned, key.unit, tz).chunked(BADGE_COLUMNS).forEach { body.addView(badgeRow(it)) }
    }

    private fun heading(value: String): TextView = sectionTitle(value).apply { setPadding(0, host.dp(16), 0, host.dp(10)) }

    /** The ladder's name over a row of equal-width pips. */
    private fun ladderCard(row: AwardsCollectionModel.LadderRow): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = p.surfaceCardDrawable(density, CARD_RADIUS_DP)
        setPadding(host.dp(12), host.dp(12), host.dp(12), host.dp(12))
        layoutParams = fullWidth()
        addView(TextView(ctx).apply {
            text = row.name
            textSize = 16f
            typeface = SwonalFonts.interBold(ctx)
            setTextColor(p.textPrimary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(host.dp(4), 0, host.dp(4), host.dp(8))
        })
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            row.pips.forEachIndexed { i, pip ->
                addView(pip(pip), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (i < row.pips.lastIndex) marginEnd = host.dp(PIP_GAP_DP)
                })
            }
        })
    }

    /** The tier's label, then "×N" on the endless pip, then the date once earned. */
    private fun pip(pip: AwardsCollectionModel.Pip): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        minimumHeight = host.dp(PIP_MIN_HEIGHT_DP)
        setPadding(host.dp(4), host.dp(6), host.dp(4), host.dp(6))
        val earned = pip.sessionId != null
        addView(line(pip.label, PIP_LABEL_SP, if (earned) p.accentInk else p.textMuted, bold = true))
        if (pip.repeats.isNotEmpty()) addView(line(pip.repeats, PIP_LABEL_SP, p.accentInk, bold = true))
        pip.date?.let { addView(line(it, PIP_DATE_SP, p.textPrimary, bold = false)) }
        describe(this, pip.description)
        if (pip.sessionId != null) opensWorkout(this, pip.sessionId, PIP_RADIUS_DP)
        else background = p.elevatedPillDrawable(density, PIP_RADIUS_DP, interactive = false)
    }

    /** One row of the badge grid; a short last row keeps its tiles the same width. */
    private fun badgeRow(tiles: List<AwardsCollectionModel.BadgeTile>): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        isBaselineAligned = false
        layoutParams = fullWidth()
        for (i in 0 until BADGE_COLUMNS) {
            val params = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                if (i < BADGE_COLUMNS - 1) marginEnd = host.dp(BADGE_GAP_DP)
            }
            addView(tiles.getOrNull(i)?.let { badgeTile(it) } ?: View(ctx), params)
        }
    }

    /** The badge's name, then "×N · date" once earned or its rule while not. */
    private fun badgeTile(tile: AwardsCollectionModel.BadgeTile): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = host.dp(BADGE_MIN_HEIGHT_DP)
        setPadding(host.dp(14), host.dp(10), host.dp(14), host.dp(10))
        val earned = tile.sessionId != null
        addView(line(tile.name, BADGE_NAME_SP, if (earned) p.accentInk else p.textMuted, bold = true))
        addView(line(tile.detail, BADGE_DETAIL_SP, if (earned) p.textPrimary else p.textMuted, bold = false).apply {
            gravity = Gravity.START
            maxLines = if (earned) 1 else RULE_MAX_LINES
            setPadding(0, host.dp(4), 0, 0)
        })
        describe(this, tile.description)
        if (tile.sessionId != null) opensWorkout(this, tile.sessionId, CARD_RADIUS_DP)
        else background = p.elevatedPillDrawable(density, CARD_RADIUS_DP, interactive = false)
    }

    /** One TalkBack stop that reads [description]; the text inside isn't read again. */
    private fun describe(view: LinearLayout, description: String) {
        view.contentDescription = description
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        for (i in 0 until view.childCount) view.getChildAt(i).importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /**
     * Makes [view] open [sessionId]'s workout: clickable and D-pad focusable, an accent card with a
     * thicker outline while focused (the pressed tint comes with the interactive drawables), and
     * [PressFeedback] as History's other tappable cards.
     */
    private fun opensWorkout(view: View, sessionId: String, radiusDp: Float) {
        view.background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), p.accentMutedDrawable(density, radiusDp, FOCUSED_STROKE_DP))
            addState(intArrayOf(), p.accentMutedDrawable(density, radiusDp))
        }
        view.isClickable = true
        view.isFocusable = true
        view.setOnClickListener { host.navigator.openWorkout(sessionId) }
        PressFeedback.attachSingle(view)
    }

    private fun line(value: String, sizeSp: Float, color: Int, bold: Boolean): TextView = TextView(ctx).apply {
        text = value
        textSize = sizeSp
        typeface = if (bold) SwonalFonts.interBold(ctx) else SwonalFonts.interSemiBold(ctx)
        setTextColor(color)
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun fullWidth() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        .apply { bottomMargin = host.dp(10) }

    private companion object {
        const val BADGE_COLUMNS = 2
        const val CARD_RADIUS_DP = 16f
        const val PIP_RADIUS_DP = 12f
        const val PIP_GAP_DP = 6
        const val BADGE_GAP_DP = 10

        /** Above the 48 dp touch target, with room for the label and the date. */
        const val PIP_MIN_HEIGHT_DP = 56
        const val BADGE_MIN_HEIGHT_DP = 88
        const val PIP_LABEL_SP = 12f
        const val PIP_DATE_SP = 11f
        const val BADGE_NAME_SP = 16f
        const val BADGE_DETAIL_SP = 13f

        /** A badge's rule is a sentence; the longest (Full-body week) needs three lines on half the tab. */
        const val RULE_MAX_LINES = 3

        /** The focused card's outline, thicker than the normal 1.5 dp so D-pad focus is visible. */
        const val FOCUSED_STROKE_DP = 3f
    }
}
