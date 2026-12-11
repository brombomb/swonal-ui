package com.swonal.kiosk.ui.history

import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.swonal.kiosk.R
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette

/**
 * An award's panel, opened from its row or tile on the Awards tab ([AwardsCollection]): its name, points,
 * rule and progress, then every ladder tier (and the endless repeats) or a badge's newest earnings (up to
 * [AwardDetailModel.MAX_LISTED_EARNINGS], older ones counted on one line) ([AwardDetailModel]), under a
 * header with the award's icon badge ([awardIconBadge]). An earned line opens its workout: the panel closes, then History's navigator (the
 * [HistoryScreen] it is shown over) opens the workout.
 *
 * Everything it shows comes from its arguments ([create]), so it reads nothing and a recreated panel shows
 * the same award; arguments that don't describe an award close it. As every [HistoryModalDialog], it closes
 * itself and History when weight is engaged, and Back closes it.
 */
class AwardDetailDialog : HistoryModalDialog() {

    override val maxDialogWidthDp: Int = 560

    /** What is shown; null when the arguments don't describe an award, and the panel closes. */
    private var panel: AwardDetailModel.Panel? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val shown = readArgs(arguments)?.let { AwardDetailModel.panel(it) }
        panel = shown
        if (shown == null) return View(requireContext())
        // Resolved once: every palette read resolves the theme again, and a badge can have many lines.
        val p = palette
        val root = createCardRoot(CARD_PADDING_DP)
        root.addView(createDialogHeader(shown.title, showClose = false).apply {
            // The award's icon badge before the title (decorative: TalkBack reads the title alone).
            addView(awardIconBadge(requireContext(), p, resources.displayMetrics.density, shown.badge, dp(ICON_DP)), 0,
                LinearLayout.LayoutParams(dp(ICON_DP), dp(ICON_DP)).apply { marginEnd = dp(ICON_GAP_DP) })
            addView(closeButton(p))
        })
        val body = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
        body.addView(summary(shown, p))
        body.addView(makeSectionLabel(shown.linesTitle))
        shown.lines.forEach { body.addView(line(it, p)) }
        root.addView(wrapScrollable(body, MAX_BODY_HEIGHT_DP))
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // Its data is gone (or was never there): nothing to show.
        if (panel == null) dismissAllowingStateLoss()
    }

    /** A 48 dp close button (the shared header's is smaller), named for TalkBack. */
    private fun closeButton(p: SwonalPalette): View = FrameLayout(requireContext()).apply {
        layoutParams = LinearLayout.LayoutParams(dp(TOUCH_TARGET_DP), dp(TOUCH_TARGET_DP)).apply { marginStart = dp(12) }
        contentDescription = CLOSE
        addView(ImageView(requireContext()).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(p.textPrimary)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = FrameLayout.LayoutParams(dp(CLOSE_ICON_DP), dp(CLOSE_ICON_DP), Gravity.CENTER)
        })
        val density = resources.displayMetrics.density
        tappableCard(this, p, density, CLOSE_RADIUS_DP, { p.elevatedPillDrawable(density, CLOSE_RADIUS_DP) }) { dismiss() }
    }

    /** Points (badges), the rule, then the progress bar or the done status: one TalkBack stop. */
    private fun summary(panel: AwardDetailModel.Panel, p: SwonalPalette): View = LinearLayout(requireContext()).apply {
        orientation = LinearLayout.VERTICAL
        if (panel.pointsText.isNotEmpty()) addView(text(panel.pointsText, p.textPrimary, bold = true))
        addView(text(panel.rule, p.textMuted, bold = false).apply {
            maxLines = RULE_MAX_LINES
            setPadding(0, dp(4), 0, 0)
        })
        panel.progress?.let { bar ->
            addView(awardBarRow(requireContext(), p, resources.displayMetrics.density, bar, TEXT_SP, p.textPrimary, dp(BAR_GAP_DP)).apply {
                setPadding(0, dp(10), 0, 0)
            })
        }
        panel.done?.let { addView(text(it, p.successText, bold = true).apply { setPadding(0, dp(10), 0, 0) }) }
        readAsOneStop(this, panel.summary)
    }

    /**
     * One tier or earning, or a badge's "and N earlier" line: its label, points and status. An earned line
     * is an accent card that opens its workout; the next tier's status is in the accent ink; a locked line
     * and the earlier line are greyed and not tappable.
     */
    private fun line(line: AwardDetailModel.Line, p: SwonalPalette): View = LinearLayout(requireContext()).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(TOUCH_TARGET_DP)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = dp(LINE_GAP_DP) }
        val muted = when (line.state) {
            AwardDetailModel.LineState.LOCKED, AwardDetailModel.LineState.EARLIER -> true
            AwardDetailModel.LineState.EARNED, AwardDetailModel.LineState.NEXT -> false
        }
        val color = if (muted) p.textMuted else p.textPrimary
        addView(text(line.label, color, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (line.pointsText.isNotEmpty()) addView(text(line.pointsText, color, bold = false).apply { setPadding(dp(12), 0, 0, 0) })
        if (line.status.isNotEmpty()) {
            val statusColor = if (line.state == AwardDetailModel.LineState.NEXT) p.accentInk else color
            addView(text(line.status, statusColor, bold = true).apply { setPadding(dp(12), 0, 0, 0) })
        }
        val density = resources.displayMetrics.density
        val sessionId = line.sessionId
        if (sessionId != null) {
            tappableCard(this, p, density, LINE_RADIUS_DP, { p.accentMutedDrawable(density, LINE_RADIUS_DP) }) { openWorkout(sessionId) }
        } else {
            background = p.elevatedPillDrawable(density, LINE_RADIUS_DP, interactive = false)
        }
        readAsOneStop(this, line.description)
    }

    /** Closes the panel, then opens [sessionId]'s workout in the History screen under it. */
    private fun openWorkout(sessionId: String) {
        if (!isAdded || isRemoving) return
        val navigator = parentFragment as? HistoryNavigator
        dismissAllowingStateLoss()
        // History closes itself on weight engaged: nothing to open then.
        if (repo.isWeightCurrentlyEngaged()) return
        navigator?.openWorkout(sessionId)
    }

    private fun text(value: String, color: Int, bold: Boolean): TextView = TextView(requireContext()).apply {
        text = value
        textSize = TEXT_SP
        typeface = if (bold) SwonalFonts.interBold(requireContext()) else SwonalFonts.interSemiBold(requireContext())
        setTextColor(color)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    companion object {
        const val TAG = "history_award_detail"
        private const val ARG_ID = "id"
        private const val ARG_UNIT = "unit"
        private const val ARG_TZ = "tz"
        private const val ARG_TIERS = "tiers"
        private const val ARG_SESSIONS = "sessions"
        private const val ARG_STARTS = "starts"

        /** How many of a badge's older earnings aren't listed ([AwardDetailModel.Args.earlier]). */
        private const val ARG_EARLIER = "earlier"

        /** The progress entry as [current, target]; absent when the award has none. */
        private const val ARG_PROGRESS = "progress"
        private const val PROGRESS_SIZE = 2

        private const val CLOSE = "Close"
        private const val CARD_PADDING_DP = 22
        private const val TOUCH_TARGET_DP = 48
        private const val CLOSE_ICON_DP = 16
        private const val LINE_RADIUS_DP = 12f
        private const val CLOSE_RADIUS_DP = 12f

        /** The header's icon badge, and the gap before the title. */
        private const val ICON_DP = 48
        private const val ICON_GAP_DP = 14

        /** Between the progress bar and its numbers. */
        private const val BAR_GAP_DP = 12
        private const val LINE_GAP_DP = 8
        private const val TEXT_SP = 15f

        /** The rule can be a long sentence (Full-body week lists every muscle group). */
        private const val RULE_MAX_LINES = 4

        /** The lines scroll past this height (or 65% of the screen, if less). */
        private const val MAX_BODY_HEIGHT_DP = 520

        /** The panel for [args] ([AwardDetailModel.args]). */
        internal fun create(args: AwardDetailModel.Args) = AwardDetailDialog().apply {
            arguments = Bundle().apply {
                putString(ARG_ID, args.id)
                putString(ARG_UNIT, args.unit)
                putString(ARG_TZ, args.tzId)
                putIntArray(ARG_TIERS, args.tiers.toIntArray())
                putStringArrayList(ARG_SESSIONS, ArrayList(args.sessionIds))
                putLongArray(ARG_STARTS, args.startsMs.toLongArray())
                putInt(ARG_EARLIER, args.earlier)
                if (args.progressCurrent != null && args.progressTarget != null) {
                    putDoubleArray(ARG_PROGRESS, doubleArrayOf(args.progressCurrent, args.progressTarget))
                }
            }
        }

        /** [create]'s arguments read back; null when any is missing or malformed. */
        private fun readArgs(bundle: Bundle?): AwardDetailModel.Args? {
            val b = bundle ?: return null
            val progress = b.getDoubleArray(ARG_PROGRESS)
            if (progress != null && progress.size != PROGRESS_SIZE) return null
            if (!b.containsKey(ARG_EARLIER)) return null
            return AwardDetailModel.Args(
                id = b.getString(ARG_ID) ?: return null,
                unit = b.getString(ARG_UNIT) ?: return null,
                tzId = b.getString(ARG_TZ) ?: return null,
                tiers = b.getIntArray(ARG_TIERS)?.toList() ?: return null,
                sessionIds = b.getStringArrayList(ARG_SESSIONS)?.toList() ?: return null,
                startsMs = b.getLongArray(ARG_STARTS)?.toList() ?: return null,
                earlier = b.getInt(ARG_EARLIER),
                progressCurrent = progress?.get(0),
                progressTarget = progress?.get(1)
            )
        }
    }
}
