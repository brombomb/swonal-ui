package com.swonal.kiosk.ui.history

import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.swonal.kiosk.achievements.AwardId
import com.swonal.kiosk.achievements.AwardState
import com.swonal.kiosk.theme.SwonalFonts
import java.util.TimeZone

/**
 * The Awards tab's Ladders and Badges sections, appended to [AwardsTab]'s body after "Next up" (after
 * the header when Next up is empty) in the same render pass, from the same [AwardState] and load key
 * (no read of its own). Every ladder row shows its progress toward the next tier and that tier's points
 * (or that it is complete), and every badge tile its points and its progress, this week's status or its
 * rule ([AwardsCollectionModel]). A whole row or tile is one tappable card, D-pad focusable with a focus
 * ring ([tappableCard]) and one TalkBack stop ([readAsOneStop]); it opens the award's panel
 * ([AwardDetailDialog]) through History's [HistoryHost.showDialog], so History's own weight-engaged
 * handling applies, and workouts are opened from there. Earned badges and tiers are accent-tinted; text
 * on the accent tint is [com.swonal.kiosk.theme.SwonalPalette.textPrimary], readable on every accent. Each
 * row and tile starts with the award's round icon badge ([awardIconBadge]), which TalkBack skips.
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
        val open = { id: AwardId -> openAwardPanel(host, id, state, key) }
        body.addView(heading("Ladders"))
        AwardsCollectionModel.ladders(state.earned, state.progress, key.unit, tz).forEach { body.addView(ladderCard(it, open)) }
        body.addView(heading("Badges"))
        AwardsCollectionModel.badges(state.earned, state.progress, key.unit, tz).chunked(BADGE_COLUMNS).forEach { body.addView(badgeRow(it, open)) }
    }

    private fun heading(value: String): TextView = sectionTitle(value).apply { setPadding(0, host.dp(16), 0, host.dp(10)) }

    /**
     * The ladder's icon badge, then its name and next points (or [AwardsCollectionModel.COMPLETE]) over the
     * bar toward the next tier with its numbers; then a row of equal-width pips.
     */
    private fun ladderCard(row: AwardsCollectionModel.LadderRow, open: (AwardId) -> Unit): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        minimumHeight = host.dp(CARD_MIN_HEIGHT_DP)
        setPadding(host.dp(12), host.dp(12), host.dp(12), host.dp(12))
        layoutParams = fullWidth()
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            setPadding(host.dp(4), 0, host.dp(4), 0)
            addView(iconBadge(row.badge), iconParams())
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(line(row.name, NAME_SP, p.textPrimary, bold = true).apply { gravity = Gravity.START },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    if (row.complete) {
                        addView(line(AwardsCollectionModel.COMPLETE, DETAIL_SP, p.successText, bold = true).apply { setPadding(host.dp(12), 0, 0, 0) })
                    } else if (row.nextPointsText.isNotEmpty()) {
                        addView(line(row.nextPointsText, DETAIL_SP, p.textMuted, bold = true).apply { setPadding(host.dp(12), 0, 0, 0) })
                    }
                })
                row.bar?.let { addView(barRow(it, p.textPrimary).apply { setPadding(0, host.dp(8), 0, 0) }) }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        })
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            setPadding(0, host.dp(10), 0, 0)
            row.pips.forEachIndexed { i, pip ->
                addView(pip(pip), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (i < row.pips.lastIndex) marginEnd = host.dp(PIP_GAP_DP)
                })
            }
        })
        tappableCard(this, p, density, CARD_RADIUS_DP, { p.surfaceCardDrawable(density, CARD_RADIUS_DP) }) { open(row.id) }
        readAsOneStop(this, row.description)
    }

    /** The tier's label, then "×N" on the endless pip, then the date once earned. Not tappable: the row is. */
    private fun pip(pip: AwardsCollectionModel.Pip): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        minimumHeight = host.dp(PIP_MIN_HEIGHT_DP)
        setPadding(host.dp(4), host.dp(6), host.dp(4), host.dp(6))
        addView(line(pip.label, PIP_LABEL_SP, if (pip.earned) p.textPrimary else p.textMuted, bold = true))
        if (pip.repeats.isNotEmpty()) addView(line(pip.repeats, PIP_LABEL_SP, p.textPrimary, bold = true))
        pip.date?.let { addView(line(it, PIP_DATE_SP, p.textPrimary, bold = false)) }
        background = if (pip.earned) {
            p.accentMutedDrawable(density, PIP_RADIUS_DP, interactive = false)
        } else {
            p.elevatedPillDrawable(density, PIP_RADIUS_DP, interactive = false)
        }
    }

    /** One row of the badge grid; a short last row keeps its tiles the same width. */
    private fun badgeRow(tiles: List<AwardsCollectionModel.BadgeTile>, open: (AwardId) -> Unit): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        isBaselineAligned = false
        layoutParams = fullWidth()
        for (i in 0 until BADGE_COLUMNS) {
            val params = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                if (i < BADGE_COLUMNS - 1) marginEnd = host.dp(BADGE_GAP_DP)
            }
            addView(tiles.getOrNull(i)?.let { badgeTile(it, open) } ?: View(ctx), params)
        }
    }

    /**
     * The badge's icon badge, then its name and points, "×N · date" once earned, and its status: a bar with
     * its numbers, [AwardsCollectionModel.DONE_THIS_WEEK], or its rule.
     */
    private fun badgeTile(tile: AwardsCollectionModel.BadgeTile, open: (AwardId) -> Unit): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        minimumHeight = host.dp(BADGE_MIN_HEIGHT_DP)
        setPadding(host.dp(14), host.dp(10), host.dp(14), host.dp(10))
        val earned = tile.earned != null
        // Greyed until earned; on the accent tint every line is textPrimary (muted text is weak there).
        val color = if (earned) p.textPrimary else p.textMuted
        addView(iconBadge(tile.badge), iconParams())
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(line(tile.name, NAME_SP, color, bold = true).apply { gravity = Gravity.START },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(line(tile.pointsText, DETAIL_SP, color, bold = true).apply { setPadding(host.dp(12), 0, 0, 0) })
            })
            tile.earned?.let { addView(detail(it, p.textPrimary)) }
            when (val status = tile.status) {
                is AwardsCollectionModel.BadgeStatus.Progress ->
                    addView(barRow(status.bar, color).apply { setPadding(0, host.dp(8), 0, 0) })
                AwardsCollectionModel.BadgeStatus.DoneThisWeek -> addView(detail(AwardsCollectionModel.DONE_THIS_WEEK, p.textPrimary))
                is AwardsCollectionModel.BadgeStatus.Rule -> addView(detail(status.text, color).apply { maxLines = RULE_MAX_LINES })
                AwardsCollectionModel.BadgeStatus.None -> Unit
            }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val base = {
            if (earned) p.accentMutedDrawable(density, CARD_RADIUS_DP) else p.elevatedPillDrawable(density, CARD_RADIUS_DP)
        }
        tappableCard(this, p, density, CARD_RADIUS_DP, base) { open(tile.id) }
        readAsOneStop(this, tile.description)
    }

    /** [badge] as a round icon badge, [ICON_DP] across ([awardIconBadge]). */
    private fun iconBadge(badge: AwardBadge): View = awardIconBadge(ctx, p, density, badge, host.dp(ICON_DP))

    /** The icon badge's size, with the gap before the text after it. */
    private fun iconParams() = LinearLayout.LayoutParams(host.dp(ICON_DP), host.dp(ICON_DP)).apply { marginEnd = host.dp(ICON_GAP_DP) }

    /** [bar] with its numbers at the end in [color] ([awardBarRow]). */
    private fun barRow(bar: AwardsCollectionModel.Bar, color: Int): View =
        awardBarRow(ctx, p, density, bar, DETAIL_SP, color, host.dp(BAR_GAP_DP))

    /** A tile's line under its name, start-aligned. */
    private fun detail(value: String, color: Int): TextView = line(value, DETAIL_SP, color, bold = false).apply {
        gravity = Gravity.START
        setPadding(0, host.dp(4), 0, 0)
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

        /** The round icon badge at the start of a row or tile, and the gap after it. */
        const val ICON_DP = 40
        const val ICON_GAP_DP = 12

        /** Between a bar and its numbers. */
        const val BAR_GAP_DP = 10

        /** A ladder row is the touch target: above 48 dp, whatever it holds. */
        const val CARD_MIN_HEIGHT_DP = 56

        /** Room for a pip's label and date. */
        const val PIP_MIN_HEIGHT_DP = 56

        /** Above the 48 dp touch target, with room for the name, the earned line and a two-line rule. */
        const val BADGE_MIN_HEIGHT_DP = 88
        const val NAME_SP = 16f
        const val PIP_LABEL_SP = 12f
        const val PIP_DATE_SP = 11f
        const val DETAIL_SP = 13f

        /**
         * A badge's rule is a sentence: the longest a tile shows (Comeback's; Full-body week's only when its
         * progress can't be drawn) takes two lines on half the tab, three at a larger font scale.
         */
        const val RULE_MAX_LINES = 3
    }
}

/**
 * Shows [id]'s panel ([AwardDetailDialog]) through History's [HistoryHost.showDialog], built from the [state]
 * and [key] the Awards tab rendered (no read of its own). Every tappable award card on the tab opens it here.
 */
internal fun openAwardPanel(host: HistoryHost, id: AwardId, state: AwardState, key: AwardsTabModel.LoadKey) {
    val args = AwardDetailModel.args(id, state.earned, state.progress, key.unit, key.tzId)
    host.showDialog(AwardDetailDialog.create(args), AwardDetailDialog.TAG)
}
