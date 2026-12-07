package com.swonal.kiosk.ui.history

import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.swonal.kiosk.db.achievements.LifterAwards
import com.swonal.kiosk.db.achievements.awardsEarnedInWorkout
import com.swonal.kiosk.model.User
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.ui.dialogs.AWARDS_CARD_HEADER
import com.swonal.kiosk.ui.dialogs.AwardsCardSection
import com.swonal.kiosk.ui.dialogs.AwardsSummaryCard
import com.swonal.kiosk.ui.dialogs.awardsCardContent
import com.swonal.kiosk.ui.dialogs.awardsCardSections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.TimeZone

/**
 * Workout detail's "AWARDS EARNED" card: what the selected lifter earned in this workout, worded as the
 * post-workout summary's card ([awardsCardSections]). Not tappable: the lifter is already on that workout.
 * No gate of its own: workout detail exists only inside the new History.
 */
internal object WorkoutAwardsCard {

    /** The card goes right under the workout's header, the page body's first child. */
    private const val UNDER_HEADER = 1

    private const val LOG_TAG = "SwonalAwards"

    private const val CARD_RADIUS_DP = 18f
    private const val CARD_PADDING_H_DP = 20
    private const val CARD_PADDING_V_DP = 16
    private const val CARD_MARGIN_TOP_DP = 14
    private const val LINE_GAP_DP = 6
    private const val POINTS_GAP_DP = 8
    private const val HEADER_SP = 12f
    private const val AWARD_SP = 15f
    private const val DETAIL_SP = 13f

    /** The totals line may wrap once rather than cut its score. */
    private const val TOTALS_MAX_LINES = 2

    /**
     * Adds the card to [body], hidden, right under the header, and fills it in once the awards of [sessionId]
     * arrive. Call it after the page is built: the read runs on IO in the page's scope ([HistoryHost.scope]),
     * so it never delays the page, and a page that is replaced or rebuilt (after an edit) cancels it. Nothing is
     * read while the workout is the active one ([active]); the card stays hidden when the read fails, takes
     * longer than [AwardsSummaryCard.LOAD_TIMEOUT_MS] or finds nothing [lifterId] earned.
     */
    fun attach(host: HistoryHost, body: LinearLayout, sessionId: String, lifterId: String, active: Boolean) {
        if (active) return
        val card = LinearLayout(host.context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        body.addView(card, UNDER_HEADER)
        val db = host.repo.localDb
        host.scope.launch {
            try {
                val sections = awardsCardContent(
                    AwardsSummaryCard.LOAD_TIMEOUT_MS,
                    read = {
                        withContext(Dispatchers.IO) {
                            db.awardsEarnedInWorkout(sessionId, System.currentTimeMillis(), TimeZone.getDefault())
                        }
                    },
                    // A workout that became the active one meanwhile shows no awards (the page is rebuilt then too).
                    stillWanted = { showsWorkoutAwards(sessionId, host.repo.uiStateFlow.value.sessionState.activeSessionId) }
                ) { lifters ->
                    val ui = host.repo.uiStateFlow.value
                    workoutAwardsSections(lifters, lifterId, ui.users, ui.activeUnit)
                }
                val section = sections.singleOrNull() ?: return@launch
                fill(host, card, section)
                card.visibility = View.VISIBLE
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Never let the card break the page: it stays hidden. Class name only, no ids.
                runCatching { android.util.Log.w(LOG_TAG, "workout awards card: failed (${e.javaClass.simpleName})") }
            }
        }
    }

    private fun fill(host: HistoryHost, card: LinearLayout, section: AwardsCardSection) {
        val ctx = host.context
        val p = host.palette
        card.background = p.surfaceCardDrawable(ctx.resources.displayMetrics.density, CARD_RADIUS_DP)
        card.setPadding(host.dp(CARD_PADDING_H_DP), host.dp(CARD_PADDING_V_DP), host.dp(CARD_PADDING_H_DP), host.dp(CARD_PADDING_V_DP))
        card.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = host.dp(CARD_MARGIN_TOP_DP) }
        fun label(value: String, sp: Float, color: Int, heading: Boolean, topDp: Int): TextView = TextView(ctx).apply {
            text = value
            textSize = sp
            typeface = if (heading) SwonalFonts.interExtraBold(ctx) else SwonalFonts.interSemiBold(ctx)
            includeFontPadding = false
            setTextColor(color)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = host.dp(topDp) }
        }
        card.addView(label(AWARDS_CARD_HEADER, HEADER_SP, p.accentInk, heading = true, topDp = 0))
        section.awards.forEach { award ->
            // Only the title ellipsizes: the points always show in full.
            card.addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = host.dp(LINE_GAP_DP) }
                addView(label(award.title, AWARD_SP, p.textPrimary, heading = false, topDp = 0).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(label(award.points, AWARD_SP, p.accentInk, heading = true, topDp = 0).apply {
                    ellipsize = null
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                        .apply { marginStart = host.dp(POINTS_GAP_DP) }
                })
            })
        }
        card.addView(label(section.totals, DETAIL_SP, p.textMuted, heading = false, topDp = LINE_GAP_DP).apply { maxLines = TOTALS_MAX_LINES })
        section.streak?.let { card.addView(label(it, DETAIL_SP, p.textMuted, heading = false, topDp = LINE_GAP_DP)) }
        readAsOneStop(card, workoutAwardsSpoken(section))
    }
}

/** A workout shows its awards only once it isn't the one in progress ([activeSessionId]). */
internal fun showsWorkoutAwards(sessionId: String, activeSessionId: String?): Boolean = sessionId != activeSessionId

/**
 * The card's one section: [lifterId]'s awards in this workout, worded as the summary card words them for a
 * workout's owner (unnamed). Only [lifterId] is listed, as the page shows only their sets, so a partner
 * workout never shows the other lifter's awards. Empty (the card stays hidden) when they earned nothing.
 */
internal fun workoutAwardsSections(
    lifters: List<LifterAwards>,
    lifterId: String,
    users: List<User>,
    fallbackUnit: String
): List<AwardsCardSection> =
    awardsCardSections(lifters.filter { it.userId == lifterId }, ownerId = lifterId, users = users, fallbackUnit = fallbackUnit)

/** What TalkBack reads for the whole card, as one sentence per line. */
internal fun workoutAwardsSpoken(section: AwardsCardSection): String =
    (listOf("Awards earned") + section.awards.map { it.spoken } + spokenTotals(section.totals) + listOfNotNull(section.streak))
        .joinToString(". ", postfix = ".")

/** The shown totals line without its separator dot, which TalkBack would read out. */
private fun spokenTotals(totals: String): String = totals.replace(" · ", ", ")

/**
 * Makes [group] one TalkBack stop that reads [sentence]: its children are hidden from accessibility, so
 * their pieces aren't read again one by one. The group stays non-focusable for the D-pad (it isn't tappable).
 */
internal fun readAsOneStop(group: ViewGroup, sentence: String) {
    group.contentDescription = sentence
    group.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    for (i in 0 until group.childCount) {
        group.getChildAt(i).importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }
}
