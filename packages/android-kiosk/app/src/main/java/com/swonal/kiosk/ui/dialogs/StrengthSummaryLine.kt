package com.swonal.kiosk.ui.dialogs

import android.view.View
import android.widget.LinearLayout
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.swonal.kiosk.R
import com.swonal.kiosk.db.history.strengthReportFor
import com.swonal.kiosk.model.WorkoutSession
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.strength.StrengthPoint
import com.swonal.kiosk.strength.StrengthReport
import com.swonal.kiosk.ui.dialogs.summary.STRENGTH_TREND_POINTS
import com.swonal.kiosk.ui.dialogs.summary.SummaryViews
import com.swonal.kiosk.ui.dialogs.summary.sparklineLevels
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.math.abs

/**
 * The post-workout summary's Strength Score tile: the workout owner's score right after the finished
 * workout ("512"), its change since their previous scored workout ("▲ 8") and a trend line of their last
 * few scored workouts. Report-only: it reads the lifter's sets ([strengthReportFor]) when the summary
 * shows, and stores nothing. Owner only: a work-in partner's score is not shown here.
 */
internal object StrengthSummaryLine {

    /**
     * How long the summary waits for the score before leaving the tile hidden: the awards card's limit,
     * for the same reasons ([AwardsSummaryCard.LOAD_TIMEOUT_MS]). Both reads share the database, so the
     * wait includes any time another read or write (the awards read among them) holds it. The limit ends
     * the wait, not a read that already holds the database.
     */
    internal const val LOAD_TIMEOUT_MS = AwardsSummaryCard.LOAD_TIMEOUT_MS

    private const val LOG_TAG = "SwonalStrength"

    /**
     * Adds the tile to [row], hidden, and fills it in when the score of [session]'s owner arrives. It
     * stays hidden when the read fails, takes longer than [LOAD_TIMEOUT_MS], or this
     * workout has no scored set. The dialog never waits for it: the load runs in the dialog's view scope,
     * so a result that arrives after the view is gone is dropped.
     *
     * Called from `onCreateView`, before the fragment's view is set, so the load is posted with
     * [Dispatchers.Main] rather than run inline with `Main.immediate` (see [AwardsSummaryCard.attach]).
     */
    fun attach(fragment: Fragment, row: LinearLayout, session: WorkoutSession, repo: SwonalRepository, views: SummaryViews) {
        val tile = views.tile().apply { visibility = View.GONE }
        row.addView(tile)
        val db = repo.localDb
        // Main, not Main.immediate: start only after onCreateView has returned and the view is set (see KDoc).
        fragment.viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
            try {
                val text = loadStrengthSummary(
                    LOAD_TIMEOUT_MS,
                    session.id,
                    stillWanted = { fragment.isAdded && fragment.view != null },
                    // Owner only: never a work-in partner's score.
                    read = { withContext(Dispatchers.IO) { db.strengthReportFor(session.userId) } }
                ) ?: return@launch
                fill(tile, text, views)
                tile.visibility = View.VISIBLE
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Never let the tile break the summary: it stays hidden. Class name only, no ids.
                runCatching { android.util.Log.w(LOG_TAG, "summary tile: failed (${e.javaClass.simpleName})") }
            }
        }
    }

    private fun fill(tile: LinearLayout, text: StrengthSummaryText, v: SummaryViews) {
        val trend = text.trend
        tile.contentDescription = if (trend.size < 2) {
            text.spoken
        } else {
            "${text.spoken}. Trend over the last ${trend.size} scored workouts, from ${trend.first()} to ${trend.last()}"
        }
        tile.addView(v.tileLabel("STRENGTH SCORE", R.drawable.ic_zap, v.p.accentInk))
        tile.addView(v.horizontal().apply {
            addView(v.number(text.score, SummaryViews.TILE_NUMBER_SP))
            addView(v.chip(text.change, positive = text.up), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = v.dp(10) })
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }, v.matchWidth(8))
        if (trend.size >= 2) tile.addView(v.sparkline(sparklineLevels(trend)))
        v.tileGap(tile)
    }
}

/**
 * The tile's text: the [score], its [change] since the workout before ("▲ 8", "▼ 3", "No change", or
 * "First score"; [up] shows it in the success colors), what TalkBack reads ([spoken], words instead of
 * arrows) and the overall scores of the [trend] line (up to [STRENGTH_TREND_POINTS], oldest first, ending
 * with this workout's).
 */
internal data class StrengthSummaryText(
    val score: String,
    val change: String,
    val up: Boolean,
    val spoken: String,
    val trend: List<Int>
)

/**
 * [read] with a time limit, as [strengthSummaryText] for [sessionId]: null when the read took longer than
 * [timeoutMs], failed, returned no report, or the workout has no point, or when [stillWanted] says no once
 * the read is done (e.g. the dialog's view is gone). The tile then stays hidden; it never shows zeros. Any
 * cancellation propagates.
 */
internal suspend fun loadStrengthSummary(
    timeoutMs: Long,
    sessionId: String,
    stillWanted: () -> Boolean,
    read: suspend () -> StrengthReport?
): StrengthSummaryText? {
    val report = try {
        withTimeoutOrNull(timeoutMs) { read() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }
    if (report == null || !stillWanted()) return null
    return strengthSummaryText(report.history, sessionId)
}

/**
 * The tile for workout [sessionId] from the lifter's score [history] (oldest first, one point per workout
 * with a scored set): the change against the point before it, or "First score" when it is the first. The
 * change is the difference of the two shown (rounded) overall scores. The trend is this point and up to
 * [STRENGTH_TREND_POINTS] - 1 before it (later workouts left out). Null when the workout has no point.
 */
internal fun strengthSummaryText(history: List<StrengthPoint>, sessionId: String): StrengthSummaryText? {
    val index = history.indexOfFirst { it.sessionId == sessionId }
    if (index < 0) return null
    val overall = history[index].score.overall
    val score = number(overall)
    val trend = history.subList((index - STRENGTH_TREND_POINTS + 1).coerceAtLeast(0), index + 1).map { it.score.overall }
    if (index == 0) return StrengthSummaryText(score, "First score", up = false, "First Strength Score: $score", trend)
    val change = overall - history[index - 1].score.overall
    val size = number(abs(change))
    return when {
        change > 0 -> StrengthSummaryText(score, "▲ $size", up = true, "Strength Score $score, up $size", trend)
        change < 0 -> StrengthSummaryText(score, "▼ $size", up = false, "Strength Score $score, down $size", trend)
        else -> StrengthSummaryText(score, "No change", up = false, "Strength Score $score, no change", trend)
    }
}

/** Whole number in ASCII digits, ungrouped, whatever the device locale. */
private fun number(n: Int): String = String.format(Locale.US, "%d", n)
