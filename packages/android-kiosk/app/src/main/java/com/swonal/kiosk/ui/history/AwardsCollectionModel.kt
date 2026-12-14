package com.swonal.kiosk.ui.history

import com.swonal.kiosk.achievements.AwardCatalog
import com.swonal.kiosk.achievements.AwardId
import com.swonal.kiosk.achievements.AwardProgress
import com.swonal.kiosk.achievements.AwardText
import com.swonal.kiosk.achievements.EarnedAward
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Pure logic for the Awards tab's Ladders and Badges sections ([AwardsCollection]), unit-tested
 * without Android views. Every award name, label, title, rule and points figure comes from [AwardText]
 * and [AwardCatalog], and progress is written as "Next up" writes it ([AwardsTabModel.progressText],
 * [AwardsTabModel.fraction], [AwardsTabModel.nextPoints]); this file adds only the dates, the endless
 * "×N", the status words and what TalkBack reads. Rows are built from [EarnedAward]s in the engine's
 * workout order (oldest first), so the last instance of an award is its latest.
 *
 * Progress comes from [com.swonal.kiosk.achievements.AwardState.progress], which has an entry for an
 * unfinished ladder, for Work-in and Mode explorer until earned, and for Strong week and Full-body week
 * until earned this week. A missing entry means the ladder is complete, the one-time badge is earned, or
 * the weekly badge is done this week.
 */
internal object AwardsCollectionModel {

    /** One listed tier of a ladder, or one pip for all of its endless repeats past the listed tiers. */
    data class Pip(
        /** The tier's threshold in the lifter's unit ([AwardText.tierLabel]), e.g. "100,000 lb"; on the endless pip, the latest repeat's. */
        val label: String,
        /** "×N" on the endless pip (N repeats earned past the listed tiers); "" on a listed tier. */
        val repeats: String,
        /** The local date it was earned ("Mar 3, 2026"); null while not earned. */
        val date: String?
    ) {
        val earned: Boolean get() = date != null
    }

    /** A bar toward a target, written as "Next up" writes it. */
    data class Bar(
        /** "45,000 / 100,000 lb", with [THIS_WEEK] after it for a weekly badge. */
        val text: String,
        /** Share of the bar to fill, 0..1. */
        val fraction: Float,
        /** [text] as TalkBack reads it ("45,000 of 100,000 lb"). */
        val spoken: String
    )

    /** One ladder: its progress toward the next tier, then its listed tiers in order and the endless pip once a repeat is earned. */
    data class LadderRow(
        val id: AwardId,
        /** Its icon badge, ringed in the metal of the highest tier reached ([AwardBadges]). */
        val badge: AwardBadge,
        val name: String,
        val pips: List<Pip>,
        /** Progress toward the next tier; null once the ladder is complete (or its progress can't be drawn). */
        val bar: Bar?,
        /** "next +25 pts" while a next tier's points are known; "" otherwise. */
        val nextPointsText: String,
        /** Every tier is earned: the row shows [COMPLETE] and no bar. */
        val complete: Boolean,
        /** What TalkBack reads for the whole row: name, tiers earned, progress and points. */
        val description: String
    )

    /** What a badge tile shows under its name and earned line. */
    sealed class BadgeStatus {
        /** Work-in or Mode explorer while open, or Strong week or Full-body week this week. */
        data class Progress(val bar: Bar) : BadgeStatus()

        /** Strong week or Full-body week, already earned this week: [DONE_THIS_WEEK]. */
        object DoneThisWeek : BadgeStatus()

        /**
         * The badge's rule ([AwardText.rule]): the one-workout feats (PR haul, Big day, Comeback), and any
         * badge whose progress can't be drawn.
         */
        data class Rule(val text: String) : BadgeStatus()

        /** Nothing more: a one-time badge already earned. */
        object None : BadgeStatus()
    }

    /** One badge of the grid. */
    data class BadgeTile(
        val id: AwardId,
        /** Its icon badge: accent-ringed once earned, dimmed until then ([AwardBadges]). */
        val badge: AwardBadge,
        val name: String,
        /** "+15 pts": what each earning is worth ([AwardCatalog.badgePoints]). */
        val pointsText: String,
        /** Once earned: the latest date, after "×N" from the second time on ("×3 · Mar 3, 2026"); null while not earned. */
        val earned: String?,
        val status: BadgeStatus,
        /** What TalkBack reads for the whole tile: name, points, times earned and progress. */
        val description: String
    )

    /** Ends [COMPLETE] and [DONE_THIS_WEEK], with its space. */
    private const val CHECK_MARK = " ✓"

    /** A finished ladder's status, where an open one shows its next points. */
    const val COMPLETE = "Complete$CHECK_MARK"

    /** A weekly badge already earned this week. */
    const val DONE_THIS_WEEK = "Done this week$CHECK_MARK"

    /** After a weekly badge's progress ("1 / 2 this week"). */
    const val THIS_WEEK = "this week"

    /** Every badge (each [AwardId] that isn't a ladder), in [AwardId] order. */
    val BADGES: List<AwardId> = AwardId.entries.filter { id -> AwardCatalog.LADDERS.none { it.id == id } }

    /**
     * Every ladder of [AwardCatalog.LADDERS], in order, with [earned]'s tiers marked and [progress]'s entry
     * toward the next tier; weights in [unit], dates in [tz].
     */
    fun ladders(earned: List<EarnedAward>, progress: List<AwardProgress>, unit: String, tz: TimeZone): List<LadderRow> {
        val dates = dateFormat(tz)
        val highest = AwardBadges.highestTiers(earned)
        return AwardCatalog.LADDERS.map { ladder ->
            val mine = earned.filter { it.id == ladder.id }
            val listed = (1..ladder.tierCount).map { tier ->
                val award = mine.lastOrNull { it.tier == tier }
                if (award != null) {
                    Pip(AwardText.tierLabel(award, unit), "", dates.format(Date(award.sessionStartMs)))
                } else {
                    Pip(tierLabel(ladder.id, tier, checkNotNull(ladder.thresholdOf(tier)) { "a listed tier has a threshold" }, unit), "", null)
                }
            }
            val latestRepeat = mine.lastOrNull { it.tier > ladder.tierCount }
            val endless = latestRepeat?.let {
                Pip(AwardText.tierLabel(it, unit), "$REPEATS_PREFIX${it.tier - ladder.tierCount}", dates.format(Date(it.sessionStartMs)))
            }
            val entry = progress.firstOrNull { it.id == ladder.id }
            val bar = entry?.let { bar(it, unit, weekly = false) }
            val points = entry?.let { AwardsTabModel.nextPoints(it) }
            val name = AwardText.name(ladder.id)
            val tiersEarned = listed.count { it.earned }
            val repeats = latestRepeat?.let { it.tier - ladder.tierCount } ?: 0
            LadderRow(
                id = ladder.id,
                badge = AwardBadges.of(ladder.id, highest),
                name = name,
                pips = listed + listOfNotNull(endless),
                bar = bar,
                nextPointsText = points?.let { "$NEXT_PREFIX${AwardText.pointsText(it)}" }.orEmpty(),
                complete = entry == null,
                description = ladderDescription(name, tiersEarned, ladder.tierCount, repeats, entry == null, bar, points)
            )
        }
    }

    /** Every badge of [BADGES], earned or not, with [progress]'s entry; rules and weights in [unit], dates in [tz]. */
    fun badges(earned: List<EarnedAward>, progress: List<AwardProgress>, unit: String, tz: TimeZone): List<BadgeTile> {
        val dates = dateFormat(tz)
        val highest = AwardBadges.highestTiers(earned)
        return BADGES.map { id ->
            val name = AwardText.name(id)
            val points = AwardCatalog.badgePoints(id)
            val latest = earned.lastOrNull { it.id == id }
            val date = latest?.let { dates.format(Date(it.sessionStartMs)) }
            val earnedText = latest?.let { award ->
                // A badge's tier is its instance number: "" the first time, "×N" from the second.
                val times = AwardText.tierLabel(award, unit)
                if (times.isEmpty()) date else "$times$DETAIL_SEPARATOR$date"
            }
            val status = badgeStatus(id, progress.firstOrNull { it.id == id }, latest != null, unit)
            val spokenEarned = when {
                latest == null -> "not earned yet"
                latest.tier > 1 -> "earned ${timesSpoken(latest.tier)}, latest on $date"
                else -> "earned on $date"
            }
            val description = "$name, ${pointsSpoken(points)}. ${sentence(spokenEarned)}." + statusSpoken(status)
            BadgeTile(id, AwardBadges.of(id, highest), name, AwardText.pointsText(points), earnedText, status, description)
        }
    }

    /**
     * What [id]'s tile shows under its name: the one-time badges' bar while open ([BadgeStatus.None] once
     * earned), the weekly badges' bar for this week (or [BadgeStatus.DoneThisWeek] once earned this week),
     * and the one-workout feats' rule. [entry] is [id]'s progress, if any. A one-time badge with neither
     * progress nor an earning (which the engine never produces) and any progress that can't be drawn show
     * the rule instead.
     *
     * @throws IllegalArgumentException for a ladder.
     */
    fun badgeStatus(id: AwardId, entry: AwardProgress?, earned: Boolean, unit: String): BadgeStatus {
        val rule = BadgeStatus.Rule(AwardText.rule(id, unit))
        return when (id) {
            AwardId.WORK_IN, AwardId.MODE_EXPLORER -> when {
                entry != null -> bar(entry, unit, weekly = false)?.let { BadgeStatus.Progress(it) } ?: rule
                earned -> BadgeStatus.None
                else -> rule
            }
            AwardId.STRONG_WEEK, AwardId.FULL_BODY_WEEK ->
                if (entry == null) BadgeStatus.DoneThisWeek else bar(entry, unit, weekly = true)?.let { BadgeStatus.Progress(it) } ?: rule
            AwardId.PR_HAUL, AwardId.BIG_DAY, AwardId.COMEBACK, AwardId.NEW_HIGH, AwardId.LEVEL_UP, AwardId.ANNIVERSARY -> rule
            AwardId.TOTAL_WEIGHT, AwardId.WORKOUTS, AwardId.WEEKLY_STREAK, AwardId.PRS_SET,
            AwardId.EXERCISES_TRIED, AwardId.REPS, AwardId.HEAVY_HITTER -> throw IllegalArgumentException("$id is a ladder")
        }
    }

    /**
     * [p] as a bar, as "Next up" writes it, with [THIS_WEEK] after it when [weekly]; null when it can't be
     * drawn (a target that isn't positive and finite, or a current value that isn't finite), as "Next up"
     * leaves such entries out.
     */
    fun bar(p: AwardProgress, unit: String, weekly: Boolean): Bar? {
        if (!(p.target > 0.0 && p.target.isFinite() && p.current.isFinite())) return null
        val suffix = if (weekly) " $THIS_WEEK" else ""
        return Bar(
            AwardsTabModel.progressText(p, unit) + suffix,
            AwardsTabModel.fraction(p),
            AwardsTabModel.progressText(p, unit, SPOKEN_SEPARATOR) + suffix
        )
    }

    /**
     * How [AwardText.tierLabel] labels tier [tier] of ladder [id] at [threshold], earned or not: it labels
     * an [EarnedAward], so the label is read from a stand-in with the tier's id, number and threshold;
     * nothing else of it is used.
     */
    fun tierLabel(id: AwardId, tier: Int, threshold: Long, unit: String): String = AwardText.tierLabel(standIn(id, tier, threshold), unit)

    /** As [tierLabel], for [AwardText.title] ("100,000 lb lifted"). */
    fun tierTitle(id: AwardId, tier: Int, threshold: Long, unit: String): String = AwardText.title(standIn(id, tier, threshold), unit)

    /** [done] ([COMPLETE] or [DONE_THIS_WEEK]) as TalkBack should read it: without the check mark, which it would read out. */
    fun spokenDone(done: String): String = done.removeSuffix(CHECK_MARK)

    /** "3 times" ("1 time"), grouped, as TalkBack should read a count such as "×3". */
    fun timesSpoken(n: Int): String = if (n == 1) "1 time" else "${String.format(Locale.US, "%,d", n)} times"

    /** "25 points" ("1 point"), grouped, as TalkBack should read [AwardText.pointsText]'s "+25 pts". */
    fun pointsSpoken(points: Int): String = if (points == 1) "1 point" else "${String.format(Locale.US, "%,d", points)} points"

    /**
     * "Mar 3, 2026": History's date format, local dates in [tz], English with ASCII digits whatever the
     * default locale. One per section build: SimpleDateFormat isn't thread-safe, so it is never shared.
     */
    fun dateFormat(tz: TimeZone): SimpleDateFormat = SimpleDateFormat(DATE_PATTERN, Locale.US).apply { timeZone = tz }

    private fun standIn(id: AwardId, tier: Int, threshold: Long) =
        EarnedAward(id, tier, threshold, points = 0, sessionId = "", sessionStartMs = 0L, weekKey = null)

    /**
     * "Total weight, 1 of 6 tiers earned. 45,000 of 100,000 lb, next tier 25 points." The top tier's
     * repeats are counted when there are any; a [complete] ladder ends "Complete."
     */
    private fun ladderDescription(name: String, tiersEarned: Int, tierCount: Int, repeats: Int, complete: Boolean, bar: Bar?, points: Int?): String {
        val repeated = if (repeats > 0) ", top tier repeated ${timesSpoken(repeats)}" else ""
        val next = listOfNotNull(bar?.spoken, points?.let { "next tier ${pointsSpoken(it)}" }).joinToString(", ")
        val status = when {
            complete -> " ${spokenDone(COMPLETE)}."
            next.isEmpty() -> ""
            else -> " ${sentence(next)}."
        }
        return "$name, $tiersEarned of $tierCount tiers earned$repeated.$status"
    }

    /** The status as TalkBack reads it, after the tile's other sentences ("" for none). */
    private fun statusSpoken(status: BadgeStatus): String = when (status) {
        is BadgeStatus.Progress -> " ${sentence(status.bar.spoken)}."
        BadgeStatus.DoneThisWeek -> " ${spokenDone(DONE_THIS_WEEK)}."
        is BadgeStatus.Rule -> " ${status.text}."
        BadgeStatus.None -> ""
    }

    /** [s] with its first letter capitalized, to start a sentence. */
    private fun sentence(s: String): String = s.replaceFirstChar { it.uppercase(Locale.US) }

    /** History's date format ("MMM d, yyyy", as the Exercises tab). */
    private const val DATE_PATTERN = "MMM d, yyyy"

    /** Before the endless repeat count ("×3"). */
    const val REPEATS_PREFIX = "×"

    /** Between a count ("×N") and its date. */
    const val DETAIL_SEPARATOR = " · "

    /** Before a ladder's next points ("next +25 pts"). */
    private const val NEXT_PREFIX = "next "

    /** Between the current value and the target as TalkBack reads it ("7 of 10"), as "Next up" reads it. */
    private const val SPOKEN_SEPARATOR = " of "
}
