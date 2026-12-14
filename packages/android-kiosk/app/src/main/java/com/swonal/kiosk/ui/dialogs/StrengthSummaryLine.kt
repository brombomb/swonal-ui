package com.swonal.kiosk.ui.dialogs

import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.swonal.kiosk.db.history.strengthReportFor
import com.swonal.kiosk.model.WorkoutSession
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.strength.StrengthPoint
import com.swonal.kiosk.strength.StrengthReport
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.math.abs

/**
 * The post-workout summary's Strength Score line ("Strength Score 512 ▲8"): the workout owner's score
 * right after the finished workout and its change since their previous scored workout. Report-only: it
 * reads the lifter's sets ([strengthReportFor]) when the summary shows, and stores nothing. Owner only:
 * a work-in partner's score is not shown here.
 */
internal object StrengthSummaryLine {

    /**
     * How long the summary waits for the score before leaving the line hidden: the awards card's limit,
     * for the same reasons ([AwardsSummaryCard.LOAD_TIMEOUT_MS]). Both reads share the database, so the
     * wait includes any time another read or write (the awards read among them) holds it. The limit ends
     * the wait, not a read that already holds the database.
     */
    internal const val LOAD_TIMEOUT_MS = AwardsSummaryCard.LOAD_TIMEOUT_MS

    private const val LOG_TAG = "SwonalStrength"

    private const val CARD_RADIUS_DP = 14f
    private const val CARD_PADDING_H_DP = 14
    private const val CARD_PADDING_V_DP = 12
    private const val CARD_MARGIN_TOP_DP = 4
    private const val CARD_MARGIN_BOTTOM_DP = 10
    private const val TEXT_SP = 14f

    /**
     * Adds the line to [content], hidden, and fills it in when the score of [session]'s owner arrives. It
     * stays hidden when the read fails, takes longer than [LOAD_TIMEOUT_MS], or this
     * workout has no scored set. The dialog never waits for it: the load runs in the dialog's view scope,
     * so a result that arrives after the view is gone is dropped.
     *
     * Called from `onCreateView`, before the fragment's view is set, so the load is posted with
     * [Dispatchers.Main] rather than run inline with `Main.immediate` (see [AwardsSummaryCard.attach]).
     */
    fun attach(fragment: Fragment, content: LinearLayout, session: WorkoutSession, repo: SwonalRepository, palette: SwonalPalette) {
        val line = TextView(content.context).apply { visibility = View.GONE }
        content.addView(line)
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
                fill(line, text, palette)
                line.visibility = View.VISIBLE
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Never let the line break the summary: it stays hidden. Class name only, no ids.
                runCatching { android.util.Log.w(LOG_TAG, "summary line: failed (${e.javaClass.simpleName})") }
            }
        }
    }

    private fun fill(line: TextView, text: StrengthSummaryText, p: SwonalPalette) {
        val ctx = line.context
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        line.background = p.elevatedPillDrawable(d, CARD_RADIUS_DP, interactive = false)
        line.setPadding(dp(CARD_PADDING_H_DP), dp(CARD_PADDING_V_DP), dp(CARD_PADDING_H_DP), dp(CARD_PADDING_V_DP))
        line.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(CARD_MARGIN_TOP_DP); bottomMargin = dp(CARD_MARGIN_BOTTOM_DP) }
        // Short, fixed-shape text (a few digits at most): it wraps rather than cut the change.
        line.text = text.text
        line.contentDescription = text.spoken
        line.textSize = TEXT_SP
        line.typeface = SwonalFonts.monoExtraBold(ctx)
        line.fontFeatureSettings = "tnum"
        line.setTextColor(p.textPrimary)
    }
}

/** The summary line as shown ([text]) and as TalkBack reads it ([spoken], without the arrows). */
internal data class StrengthSummaryText(val text: String, val spoken: String)

/**
 * [read] with a time limit, as [strengthSummaryText] for [sessionId]: null when the read took longer than
 * [timeoutMs], failed, returned no report, or the workout has no point, or when [stillWanted] says no once
 * the read is done (e.g. the dialog's view is gone). The line then stays hidden; it never shows zeros. Any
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
 * The line for workout [sessionId] from the lifter's score [history] (oldest first, one point per workout
 * with a scored set): "Strength Score 512 ▲8" / "▼3" / "(no change)" against the point before it, or
 * "First Strength Score: 512" when it is the first. The change is the difference of the two shown (rounded)
 * overall scores. Null when the workout has no point.
 */
internal fun strengthSummaryText(history: List<StrengthPoint>, sessionId: String): StrengthSummaryText? {
    val index = history.indexOfFirst { it.sessionId == sessionId }
    if (index < 0) return null
    val overall = history[index].score.overall
    val score = number(overall)
    if (index == 0) return StrengthSummaryText("First Strength Score: $score", "First Strength Score: $score")
    val change = overall - history[index - 1].score.overall
    val size = number(abs(change))
    return when {
        change > 0 -> StrengthSummaryText("Strength Score $score ▲$size", "Strength Score $score, up $size")
        change < 0 -> StrengthSummaryText("Strength Score $score ▼$size", "Strength Score $score, down $size")
        else -> StrengthSummaryText("Strength Score $score (no change)", "Strength Score $score, no change")
    }
}

/** Whole number in ASCII digits, ungrouped, whatever the device locale. */
private fun number(n: Int): String = String.format(Locale.US, "%d", n)
