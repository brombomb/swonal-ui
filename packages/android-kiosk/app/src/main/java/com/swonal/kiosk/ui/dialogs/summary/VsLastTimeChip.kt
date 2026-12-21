package com.swonal.kiosk.ui.dialogs.summary

import android.view.View
import android.widget.LinearLayout
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.swonal.kiosk.db.history.previousRoutineVolume
import com.swonal.kiosk.model.WorkoutSession
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.ui.dialogs.AwardsSummaryCard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The post-workout summary's "▲ 6% vs last time" chip under the total: the change in the workout
 * owner's own volume since the last time they did this routine ([previousRoutineVolume], [VsLastTime]).
 * Report-only and owner only, like the Strength tile: it reads when the summary shows and stores nothing.
 */
internal object VsLastTimeChip {

    /** How long the summary waits for the earlier volume before leaving the chip out: the awards card's limit. */
    internal const val LOAD_TIMEOUT_MS = AwardsSummaryCard.LOAD_TIMEOUT_MS

    private const val LOG_TAG = "SwonalSummary"
    private const val CHIP_GAP_DP = 8

    /**
     * Adds the chip under [hero] when the volume of [session]'s owner the last time they did its routine
     * arrives, compared with [ownVolumeLb]: this workout's volume of the owner's own sets, the same sets
     * the read sums for the earlier workout. Once the chip shows, the hero's spoken text says the change
     * too. Until then, and when there is nothing to compare with (a Free Lift, no earlier workout, no
     * volume this time) or the read fails or takes longer than [LOAD_TIMEOUT_MS], there is no chip. The
     * load runs in the dialog's view scope, posted with [Dispatchers.Main] (see [AwardsSummaryCard.attach]),
     * and the view is checked again once the read is done, so a result that arrives after it is gone is
     * dropped.
     */
    fun attach(fragment: Fragment, hero: LinearLayout, session: WorkoutSession, ownVolumeLb: Double, repo: SwonalRepository, views: SummaryViews) {
        val db = repo.localDb
        // Main, not Main.immediate: start only after onCreateView has returned and the view is set.
        fragment.viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
            try {
                val change = loadVsLastTime(
                    LOAD_TIMEOUT_MS,
                    ownVolumeLb,
                    stillWanted = { fragment.isAdded && fragment.view != null },
                    // Owner only, as the hero total: never a work-in partner's volume.
                    read = { withContext(Dispatchers.IO) { db.previousRoutineVolume(session.userId, session.templateId, session.id) } }
                ) ?: return@launch
                val chip = views.chip(change.text, positive = change.trend == VolumeTrend.UP).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                hero.addView(chip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = views.dp(CHIP_GAP_DP) })
                hero.contentDescription = "${hero.contentDescription}. ${change.spokenText}"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Never let the chip break the summary: it stays out. Class name only, no ids.
                runCatching { android.util.Log.w(LOG_TAG, "vs last time: failed (${e.javaClass.simpleName})") }
            }
        }
    }
}

/**
 * [read] (the owner's volume the last time, null when there is none) with a time limit, compared with
 * [currentVolumeLb] by [VsLastTime.of]: null when the read took longer than [timeoutMs], failed or found
 * nothing, when there is nothing to compare, or when [stillWanted] says no once the read is done (e.g.
 * the dialog's view is gone). The chip then stays out; it never shows a made-up change. Any
 * cancellation propagates.
 */
internal suspend fun loadVsLastTime(
    timeoutMs: Long,
    currentVolumeLb: Double,
    stillWanted: () -> Boolean,
    read: suspend () -> Double?
): VsLastTime? {
    val previous = try {
        withTimeoutOrNull(timeoutMs) { read() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }
    if (previous == null || !stillWanted()) return null
    return VsLastTime.of(currentVolumeLb, previous)
}
