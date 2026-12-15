package com.swonal.kiosk.ui.dialogs

import android.view.View
import android.widget.LinearLayout
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.swonal.kiosk.R
import com.swonal.kiosk.achievements.AwardText
import com.swonal.kiosk.db.achievements.LifterAwards
import com.swonal.kiosk.db.achievements.awardsEarnedInWorkout
import com.swonal.kiosk.model.User
import com.swonal.kiosk.model.WorkoutSession
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.ui.dialogs.summary.SummaryMotion
import com.swonal.kiosk.ui.dialogs.summary.SummaryViews
import com.swonal.kiosk.ui.dialogs.summary.groupedWhole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.TimeZone

/**
 * The post-workout summary's "AWARDS EARNED" section: the awards each lifter earned in the finished
 * workout as chips, with their points and score as of that workout. The same read gives the owner's
 * weekly streak, which the summary shows in its header. Computed when the summary shows
 * ([awardsEarnedInWorkout]); nothing is stored or added to the dialog's arguments, so a summary shown
 * again reads them again.
 */
internal object AwardsSummaryCard {

    /**
     * How long the summary waits for the awards before leaving the card hidden. The read first waits its
     * turn for the database (any other read or write holding it goes first) and then reads every lifter's
     * whole history: well under 100 ms for 30,000 sets on a desktop JVM (#205's benchmark), many times that
     * on the kiosk's MT8173. Past this, the card would pop in long after the lifter started reading the
     * summary.
     *
     * The limit ends the wait, not the database work: a read that already holds the database lock
     * finishes its queries (nothing interrupts them), and its result is then dropped.
     */
    internal const val LOAD_TIMEOUT_MS = 5_000L

    private const val LOG_TAG = "SwonalAwards"

    private const val CHIP_COLUMNS = 3
    private const val CHIP_GAP_DP = 8
    private const val NAME_GAP_DP = 12
    private const val CHIPS_GAP_DP = 10
    private const val LINE_GAP_DP = 8
    private const val NAME_SP = 13f
    private const val DETAIL_SP = 12f

    /** The totals line may wrap once on a narrow dialog rather than cut its score. */
    private const val TOTALS_MAX_LINES = 2

    /**
     * Adds the card to [content], hidden, and fills it in when the awards of [session] arrive; the owner's
     * streak, when they have one, goes to [onOwnerStreak] (once, from the same read). The card stays
     * hidden when the read fails, takes longer than [LOAD_TIMEOUT_MS] or finds nothing earned. The load
     * runs in the dialog's view scope, so a result that arrives after the view is gone is dropped.
     *
     * Called from `onCreateView`, before the fragment's view is set. The load is therefore posted with
     * [Dispatchers.Main], not the scope's `Main.immediate`: an immediate start runs inline here, and a read
     * that finishes before `withContext` suspends would carry on inline too, reaching the `fragment.view`
     * check while it is still null and leaving the card hidden.
     */
    fun attach(
        fragment: Fragment,
        content: LinearLayout,
        session: WorkoutSession,
        repo: SwonalRepository,
        views: SummaryViews,
        motion: SummaryMotion,
        onOwnerStreak: (String) -> Unit
    ) {
        val card = LinearLayout(content.context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        content.addView(card)
        val db = repo.localDb
        // Main, not Main.immediate: start only after onCreateView has returned and the view is set (see KDoc).
        fragment.viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
            try {
                var ownerStreak: String? = null
                val sections = awardsCardContent(
                    LOAD_TIMEOUT_MS,
                    // The query switches threads itself; IO here keeps the call site off Main by construction.
                    read = {
                        withContext(Dispatchers.IO) {
                            db.awardsEarnedInWorkout(session.id, System.currentTimeMillis(), TimeZone.getDefault())
                        }
                    },
                    stillWanted = { fragment.isAdded && fragment.view != null }
                ) { lifters ->
                    val ui = repo.uiStateFlow.value
                    ownerStreak = ownerStreakText(lifters, session.userId)
                    awardsCardSections(lifters, session.userId, ui.users, ui.activeUnit)
                }
                ownerStreak?.let(onOwnerStreak)
                if (sections.isEmpty()) return@launch
                fill(card, sections, views, motion)
                card.visibility = View.VISIBLE
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Never let the card break the summary: it stays hidden. Class name only, no ids.
                runCatching { android.util.Log.w(LOG_TAG, "awards card: failed (${e.javaClass.simpleName})") }
            }
        }
    }

    private fun fill(card: LinearLayout, sections: List<AwardsCardSection>, v: SummaryViews, motion: SummaryMotion) {
        val ctx = card.context
        val p = v.p
        card.layoutParams = v.matchWidth(SummaryViews.SECTION_GAP_DP)
        card.addView(v.heading(AWARDS_CARD_HEADER, p.textMuted, R.drawable.ic_award_medal))
        var popped = 0
        sections.forEach { section ->
            section.name?.let { card.addView(v.text(it, NAME_SP, SwonalFonts.interExtraBold(ctx), p.textPrimary), v.matchWidth(NAME_GAP_DP)) }
            // Titles may wrap to two lines inside a chip; the points always show in full.
            val chips = section.awards.map { award -> v.awardChip(award.title, award.points, award.spoken).also { motion.pop(it, popped++) } }
            card.addView(v.grid(chips, CHIP_COLUMNS, CHIP_GAP_DP), v.matchWidth(CHIPS_GAP_DP))
            card.addView(v.text(section.totals, DETAIL_SP, SwonalFonts.monoBold(ctx), p.textMuted, lines = TOTALS_MAX_LINES), v.matchWidth(LINE_GAP_DP))
            // The owner's streak is in the summary's header; a partner's stays with their awards.
            if (!section.isOwner) {
                section.streak?.let { card.addView(v.text(it, DETAIL_SP, SwonalFonts.monoBold(ctx), p.textMuted), v.matchWidth()) }
            }
        }
    }
}

internal const val AWARDS_CARD_HEADER = "AWARDS EARNED"

/** Shown for a partner whose profile the kiosk doesn't have (deleted, or not synced yet), or whose name is blank. */
internal const val UNKNOWN_LIFTER_NAME = "Partner"

/** Shown for the workout's owner when a partner is listed too and the owner's profile is unknown or has a blank name. */
internal const val UNKNOWN_OWNER_NAME = "Lifter"

/** One earned award as the card shows it: [title] (ellipsized if long), [points] (always whole), and what TalkBack reads. */
internal data class AwardsCardLine(val title: String, val points: String, val spoken: String)

/** One lifter's part of the card. [name] is null for the workout's owner when no one else is listed. */
internal data class AwardsCardSection(
    val name: String?,
    val awards: List<AwardsCardLine>,
    /** "+N points · Score S after this workout". */
    val totals: String,
    /** "N-week streak" as of this workout; null when there is none. */
    val streak: String?,
    /** Whether this is the workout's owner (the lifter the sections were built for). */
    val isOwner: Boolean
)

/**
 * [read] with a time limit: its result, or empty when it took longer than [timeoutMs] or failed (the
 * card then stays hidden; it never shows zeros). Any cancellation propagates: the caller's, and a
 * closed database's ([com.swonal.kiosk.db.DatabaseClosedException] is one).
 */
internal suspend fun loadAwards(timeoutMs: Long, read: suspend () -> List<LifterAwards>): List<LifterAwards> = try {
    withTimeoutOrNull(timeoutMs) { read() }.orEmpty()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    emptyList()
}

/**
 * What the card shows once loaded: [build] over what [loadAwards] read, or nothing (the card stays
 * hidden) when [stillWanted] says no by then, e.g. the dialog's view is gone.
 */
internal suspend fun awardsCardContent(
    timeoutMs: Long,
    read: suspend () -> List<LifterAwards>,
    stillWanted: () -> Boolean,
    build: (List<LifterAwards>) -> List<AwardsCardSection>
): List<AwardsCardSection> {
    val lifters = loadAwards(timeoutMs, read)
    return if (stillWanted()) build(lifters) else emptyList()
}

/**
 * The card's text: one section per lifter of [lifters] who earned something, in the order given (the
 * workout's owner first). Each lifter's awards use their own weight unit, or [fallbackUnit] when their
 * profile is unknown. A lifter other than [ownerId] is listed under their name ([UNKNOWN_LIFTER_NAME]
 * when unknown); the owner is named only when someone else is listed too ([UNKNOWN_OWNER_NAME] when
 * unknown). Empty when nobody earned anything: the card stays hidden.
 */
internal fun awardsCardSections(
    lifters: List<LifterAwards>,
    ownerId: String,
    users: List<User>,
    fallbackUnit: String
): List<AwardsCardSection> {
    val earning = lifters.filter { it.earned.isNotEmpty() }
    val othersListed = earning.any { it.userId != ownerId }
    return earning.map { lifter ->
        val user = users.firstOrNull { it.id == lifter.userId }
        val knownName = user?.name?.takeIf { it.isNotBlank() }
        val unit = user?.weightUnit ?: fallbackUnit
        AwardsCardSection(
            name = when {
                lifter.userId != ownerId -> knownName ?: UNKNOWN_LIFTER_NAME
                othersListed -> knownName ?: UNKNOWN_OWNER_NAME
                else -> null
            },
            awards = lifter.earned.map { award ->
                val title = AwardText.title(award, unit)
                AwardsCardLine(title, AwardText.pointsText(award.points), "$title, ${pointsWord(award.points)}")
            },
            totals = "+${pointsWord(lifter.pointsGained)} · Score ${grouped(lifter.scoreAfter)} after this workout",
            streak = streakText(lifter.streak.current),
            isOwner = lifter.userId == ownerId
        )
    }
}

/**
 * The weekly streak of [ownerId] as of this workout, for the summary's header ("4-week streak"): from the
 * same read as the card, whether or not they earned anything. Null when they have no streak or no live set
 * in the workout (then they are not among [lifters]).
 */
internal fun ownerStreakText(lifters: List<LifterAwards>, ownerId: String): String? =
    lifters.firstOrNull { it.userId == ownerId }?.let { streakText(it.streak.current) }

/** "N-week streak", or null for no streak. */
private fun streakText(weeks: Int): String? = weeks.takeIf { it > 0 }?.let { "${grouped(it)}-week streak" }

/** "1 point", "1,250 points". */
private fun pointsWord(n: Int): String = "${grouped(n)} ${if (n == 1) "point" else "points"}"

private fun grouped(n: Int): String = groupedWhole(n.toLong())
