package com.swonal.kiosk.ui.history

import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.strength.StrengthGroup
import com.swonal.kiosk.strength.StrengthPoint
import com.swonal.kiosk.strength.StrengthRegion
import com.swonal.kiosk.strength.StrengthReport
import com.swonal.kiosk.strength.StrengthScore
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Pure text for the Strength tab ([StrengthTab]), unit-tested without Android views. Every number comes
 * from the engine's [StrengthReport] (rounded there); this file never recomputes a score, it only words
 * it. Always "Strength Score", never "score" alone (the Awards tab shows award points as "SCORE").
 */
internal object StrengthTabModel {

    const val SCORE_LABEL = "STRENGTH SCORE"
    const val SCORE_CAPTION = "Average of the parts you train"
    const val EMPTY_TITLE = "No Strength Score yet"
    const val EMPTY_DETAIL = "Do any workout to get your first Strength Score."
    const val NOT_COUNTED = "Not counted yet"
    const val LOADING = "Loading…"
    const val ERROR = "Couldn't load your Strength Score."
    const val TRY_AGAIN = "Try again"
    const val NO_PROFILE = "No profile selected."

    /**
     * Everything a load reads or is shown with: when any of it differs from what was loaded, the tab
     * reads again. [exercises] is the kiosk's exercise list, so an edited group, accessory, place, sides
     * or tracking (which reclassify a move) reloads. [unit] is the lifter's weight unit: the score itself
     * has none, but sections of the tab that show a move's strength word it in that unit.
     */
    data class LoadKey(
        val lifterId: String,
        val setsVersion: Long,
        val unit: String,
        val exercises: List<Exercise>
    )

    /** The change since the previous score: "▲ 8 since Mar 3"; [up] picks its color. */
    data class Change(val text: String, val up: Boolean, val description: String)

    /** The top card. */
    data class ScoreCard(
        val score: String,
        /** Null when the score didn't change or this is the first one (see [change]). */
        val change: Change?,
        /** What TalkBack reads for the whole card. */
        val description: String
    )

    /** One group line inside a region card: its score, or [NOT_COUNTED]. */
    data class GroupRow(val group: StrengthGroup, val label: String, val value: String, val counted: Boolean)

    /** One region card (Upper body, Lower body, Core): its score or [NOT_COUNTED], then its groups. */
    data class RegionCard(
        val region: StrengthRegion,
        val title: String,
        val value: String,
        val counted: Boolean,
        val groups: List<GroupRow>,
        /** What TalkBack reads for the whole card. */
        val description: String
    )

    /** The score card, or null when nothing the lifter did is scored yet (the tab shows the empty state). */
    fun scoreCard(report: StrengthReport, nowMs: Long, tz: TimeZone): ScoreCard? {
        val current = report.current ?: return null
        val score = number(current.overall)
        val change = change(report.history, nowMs, tz)
        val description = "Strength Score $score" + (change?.let { ", ${it.description}" } ?: "")
        return ScoreCard(score, change, description)
    }

    /**
     * The change since the previous score: the difference of the two latest history points' rounded
     * overall scores, dated by the earlier one. Null when there is no earlier point or the difference is 0.
     */
    fun change(history: List<StrengthPoint>, nowMs: Long, tz: TimeZone): Change? {
        if (history.size < 2) return null
        val previous = history[history.size - 2]
        val diff = history.last().score.overall - previous.score.overall
        if (diff == 0) return null
        val since = dayLabel(previous.startedMs, nowMs, tz)
        val amount = number(Math.abs(diff))
        return if (diff > 0) {
            Change("▲ $amount since $since", up = true, description = "up $amount since $since")
        } else {
            Change("▼ $amount since $since", up = false, description = "down $amount since $since")
        }
    }

    /**
     * Upper body, Lower body and Core, in that order, each with all its groups; a part the lifter hasn't
     * trained reads [NOT_COUNTED].
     */
    fun regionCards(score: StrengthScore): List<RegionCard> = StrengthRegion.values().map { region ->
        val regionScore = score.regions[region]
        val groups = StrengthGroup.values().filter { it.region == region }.map { group ->
            val value = score.groups[group]
            GroupRow(group, group.label, value?.let(::number) ?: NOT_COUNTED, value != null)
        }
        val value = regionScore?.let(::number) ?: NOT_COUNTED
        val description = "${region.label}: $value. " + groups.joinToString(". ") { "${it.label}: ${it.value}" }
        RegionCard(region, region.label, value, regionScore != null, groups, description)
    }

    /** A whole-number score in ASCII digits, whatever the device locale. */
    fun number(value: Int): String = String.format(Locale.US, "%d", value)

    /**
     * "Mar 3" in [tz]; "Mar 3, 2025" when it isn't this year, as [com.swonal.kiosk.ui.LastTimeFormat.formatDay]
     * words a date (that one reads an ISO string; the engine gives epoch ms).
     */
    fun dayLabel(ms: Long, nowMs: Long, tz: TimeZone): String {
        val then = Calendar.getInstance(tz, Locale.US).apply { timeInMillis = ms }
        val now = Calendar.getInstance(tz, Locale.US).apply { timeInMillis = nowMs }
        val pattern = if (then.get(Calendar.YEAR) == now.get(Calendar.YEAR)) "MMM d" else "MMM d, yyyy"
        return SimpleDateFormat(pattern, Locale.US).apply { timeZone = tz }.format(Date(ms))
    }
}
