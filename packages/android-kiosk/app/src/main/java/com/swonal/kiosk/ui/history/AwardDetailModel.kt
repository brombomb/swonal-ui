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
 * Pure logic for the award panel ([AwardDetailDialog]) opened from a ladder row or badge tile on the
 * Awards tab, unit-tested without Android views. Names, rules, labels and points come from [AwardText]
 * and [AwardCatalog], and progress is written as the tab writes it ([AwardsCollectionModel.bar]).
 *
 * The panel's input travels in the dialog's arguments ([Args]), so a recreated panel shows the same
 * award without a read; [panel] gives null for arguments that don't describe an award, and the dialog
 * then closes.
 */
internal object AwardDetailModel {

    /**
     * Where a line stands: earned (it opens its workout), the next tier to earn, not reachable yet, or
     * the count of a badge's earnings older than the ones listed ([MAX_LISTED_EARNINGS]).
     */
    enum class LineState { EARNED, NEXT, LOCKED, EARLIER }

    /**
     * One line of the panel: a ladder tier, the ladder's endless repeats, one earning of a badge, or the
     * badge's "and N earlier" line.
     */
    data class Line(
        /** "100,000 lb" (a tier), "Every 1,000,000 lb after" (the endless repeats), "Mar 3, 2026" (a badge's earning), "and 12 earlier". */
        val label: String,
        /** "+25 pts". */
        val pointsText: String,
        /** "Mar 3, 2026", "×3 · Feb 13, 2026", [NEXT], [LOCKED], or a badge earning's "×N" ("" the first time). */
        val status: String,
        val state: LineState,
        /** The workout that earned it (the latest repeat's, on the endless line); null while not earned, and on the "earlier" line. */
        val sessionId: String?,
        /** What TalkBack reads for the line. */
        val description: String
    )

    /** Everything the panel shows. */
    data class Panel(
        /** The award's name. */
        val title: String,
        /** Badges: "+15 pts", what each earning is worth; ladders: "" (each tier line has its own). */
        val pointsText: String,
        /** What earns it ([AwardText.rule]). */
        val rule: String,
        /** Where the lifter is now: toward the next tier, or the badge's open or weekly progress; null when there is none to show. */
        val progress: AwardsCollectionModel.Bar?,
        /** [AwardsCollectionModel.COMPLETE] or [AwardsCollectionModel.DONE_THIS_WEEK] when that is the status; else null. */
        val done: String?,
        /** The heading over [lines]: [TIERS] or [EARNED]. */
        val linesTitle: String,
        /**
         * Ladders: every listed tier, then the endless line on a ladder that repeats past its top tier; badges:
         * the newest [MAX_LISTED_EARNINGS] earnings, newest first, then an [LineState.EARLIER] line counting the
         * older ones when there are any ([NOT_EARNED] alone when none).
         */
        val lines: List<Line>,
        /** What TalkBack reads for the panel's top: name, points (badges), rule, then progress or the done status. */
        val summary: String,
        /**
         * The award's icon badge for the header, from its highest listed tier or earning: a ladder's tiers
         * are all listed, and a badge with older earnings lists its newest, so it is earned either way.
         */
        val badge: AwardBadge
    )

    /**
     * The panel's input, as its arguments hold it: the award's [id] (an [AwardId] name), the lifter's
     * weight [unit] and time zone ([tzId]), each listed earning's tier, workout and start (in workout order,
     * oldest first), how many older earnings aren't listed ([earlier], a badge's only), and its progress
     * entry ([progressCurrent] and [progressTarget], both null when it has none). Thresholds and points
     * aren't kept: they are the catalog's for the tier.
     */
    data class Args(
        val id: String,
        val unit: String,
        val tzId: String,
        val tiers: List<Int>,
        val sessionIds: List<String>,
        val startsMs: List<Long>,
        val earlier: Int,
        val progressCurrent: Double?,
        val progressTarget: Double?
    )

    /** A tier that isn't earned or next. */
    const val LOCKED = "Locked"

    /** The next tier to earn. */
    const val NEXT = "Next"

    /** A ladder's lines' heading. */
    const val TIERS = "Tiers"

    /** A badge's lines' heading. */
    const val EARNED = "Earned"

    /** A badge's only line while it hasn't been earned. */
    const val NOT_EARNED = "Not earned yet"

    /**
     * The most earnings a badge's panel lists, newest first; older ones are counted on one line. It keeps
     * the panel's arguments small (about 10 KB at ~96 bytes an earning), since a dialog's arguments share
     * the activity's saved-state budget, and the list quick to build and scroll; the calendar reaches older
     * workouts.
     */
    const val MAX_LISTED_EARNINGS = 100

    /**
     * [id]'s panel input from the tab's [earned] and [progress] (every award's), read with [unit] and [tzId].
     * Only what the panel lists is kept, which keeps the arguments small: a ladder's endless repeats are
     * one line, so only its latest repeat; a badge's newest [MAX_LISTED_EARNINGS] earnings, with the rest
     * counted in [Args.earlier]. So the panel lists the same lines before and after it is recreated.
     */
    fun args(id: AwardId, earned: List<EarnedAward>, progress: List<AwardProgress>, unit: String, tzId: String): Args {
        val all = earned.filter { it.id == id }
        val ladder = AwardCatalog.LADDERS.firstOrNull { it.id == id }
        val latestRepeat = ladder?.let { l -> all.lastOrNull { it.tier > l.tierCount } }
        val mine = if (ladder == null) all.takeLast(MAX_LISTED_EARNINGS) else all.filter { it.tier <= ladder.tierCount || it === latestRepeat }
        val entry = progress.firstOrNull { it.id == id }
        val earlier = if (ladder == null) all.size - mine.size else 0
        return Args(id.name, unit, tzId, mine.map { it.tier }, mine.map { it.sessionId }, mine.map { it.sessionStartMs },
            earlier, entry?.current, entry?.target)
    }

    /**
     * The panel for [args]; null when they don't describe an award: an unknown id, lists of different
     * lengths, half a progress entry, a tier the award doesn't have, a badge listing more than
     * [MAX_LISTED_EARNINGS] earnings, or an [Args.earlier] count that [args] wouldn't give (negative, on a
     * ladder, or with fewer than [MAX_LISTED_EARNINGS] listed).
     */
    fun panel(args: Args): Panel? {
        val id = AwardId.entries.firstOrNull { it.name == args.id } ?: return null
        val n = args.tiers.size
        if (args.sessionIds.size != n || args.startsMs.size != n) return null
        if ((args.progressCurrent == null) != (args.progressTarget == null)) return null
        val entry = if (args.progressCurrent != null && args.progressTarget != null) {
            AwardProgress(id, args.progressCurrent, args.progressTarget)
        } else {
            null
        }
        val ladder = AwardCatalog.LADDERS.firstOrNull { it.id == id }
        if (args.earlier < 0 || args.earlier > 0 && (ladder != null || n != MAX_LISTED_EARNINGS)) return null
        if (ladder == null && n > MAX_LISTED_EARNINGS) return null
        val earned = (0 until n).map { i ->
            val tier = args.tiers[i]
            if (tier < 1) return null
            val threshold = if (ladder != null) ladder.thresholdOf(tier) ?: return null else null
            val points = if (ladder != null) checkNotNull(ladder.pointsOf(tier)) { "a tier with a threshold has points" } else AwardCatalog.badgePoints(id)
            EarnedAward(id, tier, threshold, points, args.sessionIds[i], args.startsMs[i], weekKey = null)
        }
        val tz = TimeZone.getTimeZone(args.tzId)
        val badge = AwardBadges.of(id, earned.maxOfOrNull { it.tier })
        return if (ladder != null) {
            ladderPanel(ladder, earned, entry, args.unit, tz, badge)
        } else {
            badgePanel(id, earned, args.earlier, entry, args.unit, tz, badge)
        }
    }

    private fun ladderPanel(
        ladder: AwardCatalog.Ladder,
        earned: List<EarnedAward>,
        entry: AwardProgress?,
        unit: String,
        tz: TimeZone,
        badge: AwardBadge
    ): Panel {
        val id = ladder.id
        val dates = AwardsCollectionModel.dateFormat(tz)
        val progress = entry?.let { AwardsCollectionModel.bar(it, unit, weekly = false) }
        val nextTarget = entry?.target?.toLong()
        val listed = (1..ladder.tierCount).map { tier ->
            val threshold = checkNotNull(ladder.thresholdOf(tier)) { "a listed tier has a threshold" }
            val points = checkNotNull(ladder.pointsOf(tier)) { "a listed tier has points" }
            val award = earned.lastOrNull { it.tier == tier }
            val label = AwardsCollectionModel.tierLabel(id, tier, threshold, unit)
            val title = AwardsCollectionModel.tierTitle(id, tier, threshold, unit)
            val worth = AwardsCollectionModel.pointsSpoken(points)
            when {
                award != null -> {
                    val date = dates.format(Date(award.sessionStartMs))
                    Line(label, AwardText.pointsText(points), date, LineState.EARNED, award.sessionId, "$title, $worth, earned on $date")
                }
                threshold == nextTarget -> Line(label, AwardText.pointsText(points), NEXT, LineState.NEXT, null, "$title, $worth, next tier")
                else -> Line(label, AwardText.pointsText(points), LOCKED, LineState.LOCKED, null, "$title, $worth, locked")
            }
        }
        val step = ladder.endlessStep
        val endless = if (step == null) null else endlessLine(ladder, step, earned, nextTarget, unit, dates)
        val done = if (entry == null) AwardsCollectionModel.COMPLETE else null
        val name = AwardText.name(id)
        val rule = AwardText.rule(id, unit)
        return Panel(name, "", rule, progress, done, TIERS, listed + listOfNotNull(endless), summary(name, null, rule, progress, done), badge)
    }

    /**
     * "Every 1,000,000 lb after", worth the ladder's [AwardCatalog.Ladder.repeatPoints] each: "×N · latest
     * date" once a repeat is earned (opening the latest one's workout), [NEXT] while the next tier is the
     * first repeat, else [LOCKED].
     */
    private fun endlessLine(
        ladder: AwardCatalog.Ladder,
        step: Long,
        earned: List<EarnedAward>,
        nextTarget: Long?,
        unit: String,
        dates: SimpleDateFormat
    ): Line {
        val firstRepeat = ladder.tierCount + 1
        val points = checkNotNull(ladder.pointsOf(firstRepeat)) { "an endless ladder has a first repeat" }
        val stepLabel = AwardsCollectionModel.tierLabel(ladder.id, firstRepeat, step, unit)
        val label = "$EVERY_PREFIX$stepLabel$EVERY_SUFFIX"
        val worth = "${AwardsCollectionModel.pointsSpoken(points)} each"
        val latest = earned.lastOrNull { it.tier > ladder.tierCount }
        val topThreshold = checkNotNull(ladder.thresholdOf(ladder.tierCount)) { "a ladder has a top tier" }
        return when {
            latest != null -> {
                val repeats = latest.tier - ladder.tierCount
                val date = dates.format(Date(latest.sessionStartMs))
                val status = "${AwardsCollectionModel.REPEATS_PREFIX}$repeats${AwardsCollectionModel.DETAIL_SEPARATOR}$date"
                Line(label, AwardText.pointsText(points), status, LineState.EARNED, latest.sessionId,
                    "$label, $worth, earned ${AwardsCollectionModel.timesSpoken(repeats)}, latest on $date")
            }
            nextTarget != null && nextTarget > topThreshold ->
                Line(label, AwardText.pointsText(points), NEXT, LineState.NEXT, null, "$label, $worth, next tier")
            else -> Line(label, AwardText.pointsText(points), LOCKED, LineState.LOCKED, null, "$label, $worth, locked")
        }
    }

    /** [earned] is the listed earnings, oldest first; [earlier] counts the older ones that aren't listed. */
    private fun badgePanel(
        id: AwardId,
        earned: List<EarnedAward>,
        earlier: Int,
        entry: AwardProgress?,
        unit: String,
        tz: TimeZone,
        badge: AwardBadge
    ): Panel {
        val dates = AwardsCollectionModel.dateFormat(tz)
        val points = AwardCatalog.badgePoints(id)
        val rule = AwardText.rule(id, unit)
        val status = AwardsCollectionModel.badgeStatus(id, entry, earned.isNotEmpty(), unit)
        val progress = (status as? AwardsCollectionModel.BadgeStatus.Progress)?.bar
        val done = if (status == AwardsCollectionModel.BadgeStatus.DoneThisWeek) AwardsCollectionModel.DONE_THIS_WEEK else null
        val name = AwardText.name(id)
        val total = earlier + earned.size
        // Spoken without "×N", which TalkBack would read as a symbol: "Strong week, earning 3 of 3, on Jan 21, 2026".
        val listed = earned.asReversed().map { award ->
            val date = dates.format(Date(award.sessionStartMs))
            Line(date, AwardText.pointsText(points), AwardText.tierLabel(award, unit), LineState.EARNED, award.sessionId,
                "$name, earning ${award.tier} of $total, on $date")
        }
        val older = if (earlier > 0) {
            val label = earlierText(earlier)
            listOf(Line(label, "", "", LineState.EARLIER, null, "$name, ${earlierSpoken(earlier)}"))
        } else {
            emptyList()
        }
        val lines = (listed + older).ifEmpty {
            listOf(Line(NOT_EARNED, "", "", LineState.LOCKED, null, NOT_EARNED))
        }
        return Panel(name, AwardText.pointsText(points), rule, progress, done, EARNED, lines,
            summary(name, points, rule, progress, done), badge)
    }

    /** "Strong week, 10 points. Work out on 2 different days in one week. 1 of 2 this week." (points only for a badge). */
    private fun summary(name: String, points: Int?, rule: String, progress: AwardsCollectionModel.Bar?, done: String?): String {
        val parts = listOfNotNull(
            points?.let { "$name, ${AwardsCollectionModel.pointsSpoken(it)}" } ?: name,
            rule,
            progress?.spoken,
            done?.let { AwardsCollectionModel.spokenDone(it) }
        )
        return parts.joinToString(". ", postfix = ".")
    }

    /** "and 1,234 earlier", grouped as thresholds and points are (US-style, ASCII digits). */
    fun earlierText(count: Int): String = "$EARLIER_PREFIX${String.format(Locale.US, "%,d", count)}$EARLIER_SUFFIX"

    /** What TalkBack reads for [earlierText]: "and 1 earlier earning", "and 1,234 earlier earnings". */
    fun earlierSpoken(count: Int): String = earlierText(count) + if (count == 1) " earning" else " earnings"

    /** Around the count of a badge's unlisted earnings ("and 12 earlier"). */
    private const val EARLIER_PREFIX = "and "
    private const val EARLIER_SUFFIX = " earlier"

    /** Around the endless step ("Every 1,000,000 lb after"). */
    private const val EVERY_PREFIX = "Every "
    private const val EVERY_SUFFIX = " after"
}
