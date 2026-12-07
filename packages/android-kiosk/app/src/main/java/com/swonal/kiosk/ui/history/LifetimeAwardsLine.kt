package com.swonal.kiosk.ui.history

import android.view.View
import android.widget.LinearLayout
import com.swonal.kiosk.achievements.AwardState
import com.swonal.kiosk.db.achievements.awardsFor
import com.swonal.kiosk.ui.dialogs.AwardsSummaryCard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.TimeZone

/**
 * The Lifetime tab's "Award score N · longest streak N weeks" line, under the all-time totals. Not tappable:
 * History has no way to switch tabs from a page. No gate of its own: the Lifetime tab exists only inside the
 * new History.
 */
internal object LifetimeAwardsLine {

    private const val LOG_TAG = "SwonalAwards"

    /**
     * Reads [lifterId]'s awards as of [nowMs] ([awardsFor], on IO, in the page's scope) and adds their line to
     * the end of [into], built by [row] (the tab's labelled line). Call it once the totals are shown, with the
     * totals' [nowMs] and [tz]: the read never delays or fails them, and since it runs with each totals load
     * it reloads when they do. Nothing is added when the read fails, returns null or takes longer than
     * [AwardsSummaryCard.LOAD_TIMEOUT_MS] (the line would otherwise push the page down long after it showed).
     */
    fun attach(
        host: HistoryHost,
        into: LinearLayout,
        lifterId: String,
        nowMs: Long,
        tz: TimeZone,
        row: (label: String, value: String) -> View
    ) {
        val db = host.repo.localDb
        host.scope.launch {
            try {
                val state = withTimeoutOrNull(AwardsSummaryCard.LOAD_TIMEOUT_MS) {
                    withContext(Dispatchers.IO) { db.awardsFor(lifterId, nowMs, tz) }
                }
                val text = lifetimeAwardsText(state) ?: return@launch
                val line = row(text.label, text.value)
                readAsOneStop(line, text.spoken)
                into.addView(line)
                keepContentInPlace(line)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Never let the line break the tab: it just isn't shown. Class name only, no ids.
                runCatching { android.util.Log.w(LOG_TAG, "lifetime awards line: failed (${e.javaClass.simpleName})") }
            }
        }
    }
}

/** The line's two parts as the tab shows them ([label] in its label column), and the sentence TalkBack reads. */
internal data class LifetimeAwardsText(val label: String, val value: String) {
    /** "Award score 1,250 · longest streak 12 weeks". */
    val full: String get() = "$label $value"

    val spoken: String get() = spokenText(full)
}

/**
 * "Award score" + "1,250 · longest streak 12 weeks" (a singular "1 week"). Null when [state] is null (the
 * read failed or timed out), and when the lifter has nothing counted yet (no points and no streak): the tab
 * already says "No workouts yet", so a line of zeros would add nothing.
 */
internal fun lifetimeAwardsText(state: AwardState?): LifetimeAwardsText? {
    if (state == null || (state.score == 0 && state.streak.longest == 0)) return null
    val longest = state.streak.longest
    return LifetimeAwardsText(
        label = "Award score",
        value = "${grouped(state.score)} · longest streak ${grouped(longest)} ${if (longest == 1) "week" else "weeks"}"
    )
}

private fun grouped(n: Int): String = String.format(Locale.US, "%,d", n)
