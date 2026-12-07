package com.swonal.kiosk.ui.history

import com.swonal.kiosk.achievements.AwardCatalog
import com.swonal.kiosk.achievements.AwardId
import com.swonal.kiosk.achievements.AwardText
import com.swonal.kiosk.achievements.EarnedAward
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Pure logic for the Awards tab's Ladders and Badges sections ([AwardsCollection]), unit-tested
 * without Android views. Every award string comes from [AwardText]; this file adds only the dates,
 * the endless "×N" and what TalkBack reads. Rows are built from [EarnedAward]s in the engine's
 * workout order (oldest first), so the last instance of an award is its latest.
 */
internal object AwardsCollectionModel {

    /** One listed tier of a ladder, or one pip for all of its endless repeats past the listed tiers. */
    data class Pip(
        /** The tier's threshold in the lifter's unit ([AwardText.tierLabel]), e.g. "100,000 lb"; the latest repeat's on the endless pip. */
        val label: String,
        /** "×N" on the endless pip (N repeats earned past the listed tiers); "" on a listed tier. */
        val repeats: String,
        /** The local date it was earned ("Mar 3, 2026"); null while not earned. */
        val date: String?,
        /** The workout that earned it (the latest repeat's, on the endless pip); null while not earned. */
        val sessionId: String?,
        /** What TalkBack reads for the pip. */
        val description: String
    )

    /** One ladder: its listed tiers in order, then the endless pip once a repeat is earned. */
    data class LadderRow(val id: AwardId, val name: String, val pips: List<Pip>)

    /** One badge of the grid. */
    data class BadgeTile(
        val id: AwardId,
        val name: String,
        /** Earned: the latest date, after "×N" from the second time on ("×3 · Mar 3, 2026"); not earned: the rule. */
        val detail: String,
        /** The workout of the latest instance; null while not earned. */
        val sessionId: String?,
        /** What TalkBack reads for the tile. */
        val description: String
    )

    /** Every badge (each [AwardId] that isn't a ladder), in [AwardId] order. */
    val BADGES: List<AwardId> = AwardId.values().filter { id -> AwardCatalog.LADDERS.none { it.id == id } }

    /** Every ladder of [AwardCatalog.LADDERS], in order, with [earned]'s tiers marked; weights in [unit], dates in [tz]. */
    fun ladders(earned: List<EarnedAward>, unit: String, tz: TimeZone): List<LadderRow> =
        AwardCatalog.LADDERS.map { ladder ->
            val mine = earned.filter { it.id == ladder.id }
            val listed = (1..ladder.tierCount).mapNotNull { tier ->
                val award = mine.lastOrNull { it.tier == tier }
                if (award != null) earnedPip(award, unit, tz) else ladder.thresholdOf(tier)?.let { openPip(ladder.id, tier, it, unit) }
            }
            val latestRepeat = mine.lastOrNull { it.tier > ladder.tierCount }
            val endless = latestRepeat?.let { endlessPip(it, it.tier - ladder.tierCount, unit, tz) }
            LadderRow(ladder.id, AwardText.name(ladder.id), listed + listOfNotNull(endless))
        }

    /** Every badge of [BADGES], earned or not; rules and weights in [unit], dates in [tz]. */
    fun badges(earned: List<EarnedAward>, unit: String, tz: TimeZone): List<BadgeTile> =
        BADGES.map { id ->
            val name = AwardText.name(id)
            val latest = earned.lastOrNull { it.id == id }
            if (latest == null) {
                val rule = AwardText.rule(id, unit)
                BadgeTile(id, name, rule, sessionId = null, description = "$name: not earned yet. $rule")
            } else {
                val date = dateText(latest.sessionStartMs, tz)
                // A badge's tier is its instance number: "" the first time, "×N" from the second.
                val times = AwardText.tierLabel(latest, unit)
                val detail = if (times.isEmpty()) date else "$times$DETAIL_SEPARATOR$date"
                val spoken = if (latest.tier > 1) "earned ${grouped(latest.tier.toLong())} times, latest on $date" else "earned on $date"
                BadgeTile(id, name, detail, latest.sessionId, "$name: $spoken")
            }
        }

    /** "Mar 3, 2026": the local date of [ms] in [tz], as History's other dates. A new formatter each call: SimpleDateFormat isn't thread-safe. */
    fun dateText(ms: Long, tz: TimeZone): String =
        SimpleDateFormat(DATE_PATTERN, Locale.US).apply { timeZone = tz }.format(Date(ms))

    private fun earnedPip(award: EarnedAward, unit: String, tz: TimeZone): Pip {
        val date = dateText(award.sessionStartMs, tz)
        return Pip(AwardText.tierLabel(award, unit), "", date, award.sessionId, "${AwardText.title(award, unit)}, earned on $date")
    }

    /** The pip of [repeats] endless repeats; [latest] is the newest one, so the pip opens its workout. */
    private fun endlessPip(latest: EarnedAward, repeats: Int, unit: String, tz: TimeZone): Pip {
        val date = dateText(latest.sessionStartMs, tz)
        val count = grouped(repeats.toLong())
        val description = "${AwardText.name(latest.id)}: top tier repeated $count " +
            "${if (repeats == 1) "time" else "times"}, latest ${AwardText.title(latest, unit)} on $date"
        return Pip(AwardText.tierLabel(latest, unit), "$REPEATS_PREFIX$count", date, latest.sessionId, description)
    }

    /**
     * A tier not earned yet. [AwardText.tierLabel] labels an [EarnedAward], so the label is read from a
     * stand-in with the tier's id, number and threshold; nothing else of it is used.
     */
    private fun openPip(id: AwardId, tier: Int, threshold: Long, unit: String): Pip {
        val label = AwardText.tierLabel(
            EarnedAward(id, tier, threshold, points = 0, sessionId = "", sessionStartMs = 0L, weekKey = null), unit
        )
        return Pip(label, "", date = null, sessionId = null, description = "${AwardText.name(id)} $label: not earned yet")
    }

    /** History's date format ("MMM d, yyyy", as the Exercises tab). */
    private const val DATE_PATTERN = "MMM d, yyyy"

    /** Before the endless repeat count ("×3"), as [AwardText] writes a badge's instance. */
    private const val REPEATS_PREFIX = "×"

    /** Between a badge's "×N" and its date. */
    private const val DETAIL_SEPARATOR = " · "

    private fun grouped(n: Long): String = String.format(Locale.US, "%,d", n)
}
