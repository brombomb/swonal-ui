package com.swonal.kiosk.ui.history

import com.swonal.kiosk.achievements.AwardCatalog
import com.swonal.kiosk.achievements.AwardId
import com.swonal.kiosk.achievements.AwardProgress
import com.swonal.kiosk.achievements.AwardState
import com.swonal.kiosk.achievements.AwardText
import com.swonal.kiosk.achievements.EarnedAward
import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.WeightLimits
import java.text.DateFormatSymbols
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.floor

/**
 * Pure logic for the Awards tab ([AwardsTab]), unit-tested without Android views: the text and row
 * builders, and the reload key, result expiry and day-boundary wait. Award names and weight thresholds come from
 * [AwardText]; this file only adds the tab's own wording (header, this-week line, progress numbers).
 * Each section has its own builder, so a new section is a new function and the existing ones don't change;
 * the Ladders and Badges sections' builders are in [AwardsCollectionModel]. Every row carries its award's
 * icon badge ([AwardBadges]), built from the same earned awards.
 */
internal object AwardsTabModel {

    /** How many "Next up" rows the tab shows. */
    const val NEXT_UP_COUNT = 3

    /** The longest wait before checking again for a new local day (or zone) or an expired result, before [BOUNDARY_SLACK_MS]. */
    const val MAX_RELOAD_WAIT_MS = 60L * 60L * 1000L

    /** Never wait less than this between checks, so a clock oddity or an expired result can't spin the loop. */
    const val MIN_RELOAD_WAIT_MS = 1_000L

    /** Wake a little after midnight or expiry, so the new day's key is the one read and the result has expired. */
    const val BOUNDARY_SLACK_MS = 100L

    /** The day check's interval while the next midnight's first occurrence is already past (see [reloadWaitMs]). */
    const val PAST_MIDNIGHT_WAIT_MS = 60L * 1000L

    /** A result older than this is read again even when nothing in its [LoadKey] changed (see [isStale]). */
    const val RESULT_MAX_AGE_MS = 60L * 60L * 1000L

    /** Everything a load reads: when any of it differs from what is shown, the tab reloads. */
    data class LoadKey(
        val lifterId: String,
        /** The lifter's resolved week start ([HistoryCalendar.resolveWeekStart]). */
        val weekStart: Int,
        val unit: String,
        /** The local day ([HistoryCalendar.dayKey]) "now" fell on in [tzId]. */
        val dayKey: Int,
        val tzId: String
    )

    /** The texts of the tab's top: the score headline and the Weekly streak section. */
    data class Header(
        /** The score headline's value, grouped: "1,250 pts". */
        val score: String,
        /** What TalkBack reads for the score headline: "Score: 1,250 points". */
        val scoreDescription: String,
        val currentStreak: String,
        val longestStreak: String,
        /** The Weekly streak section's status line ([thisWeekLine]). */
        val thisWeek: String,
        /** [thisWeek] as TalkBack reads it: the same words without the emoji. */
        val thisWeekSpoken: String,
        /** The current week already has a workout. */
        val thisWeekDone: Boolean
    )

    /** One "Next up" row: an award the lifter is working toward and how far along they are. */
    data class NextUp(
        val id: AwardId,
        /** The award's icon badge: earned (and its ladder's metal) once any tier or instance is. */
        val badge: AwardBadge,
        /** The award's name ([AwardText.name]). */
        val name: String,
        /** "7 / 10", "45,000 / 100,000 lb", "95 / 100 lb". */
        val progressText: String,
        /** "+25 pts" for the next award of [id]; "" when its points aren't known ([nextPoints] is null). */
        val pointsText: String,
        /** Share of the bar to fill, 0..1. */
        val fraction: Float,
        /** What TalkBack reads for the whole row. */
        val description: String
    )

    /** One tile of the trophy case: an award the lifter has earned. */
    data class Trophy(
        val id: AwardId,
        val badge: AwardBadge,
        /** The award's name ([AwardText.name]). */
        val name: String,
        /** A ladder's highest tier reached ([AwardText.tierLabel], "1,000,000 lb"); a badge's count ("×12", "×1"). */
        val detail: String,
        /** What TalkBack reads for the tile: "Total weight, 1,000,000 lb." or "Big day, earned 12 times." */
        val description: String
    )

    /** The trophy case's line while nothing is earned yet (the Workouts ladder's first tier is one workout). */
    const val TROPHY_CASE_EMPTY = "Your first award is one workout away."

    fun header(state: AwardState, weekStart: Int): Header {
        val score = grouped(state.score.toLong())
        return Header(
            score = "$score pts",
            scoreDescription = "Score: $score points",
            currentStreak = weeks(state.streak.current),
            longestStreak = weeks(state.streak.longest),
            thisWeek = thisWeekLine(state.thisWeekHasWorkout, state.streak.current, weekStart),
            thisWeekSpoken = thisWeekLine(state.thisWeekHasWorkout, state.streak.current, weekStart, spoken = true),
            thisWeekDone = state.thisWeekHasWorkout
        )
    }

    /**
     * The Weekly streak section's status line: praise once this week has a workout; otherwise the day
     * the lifter's week ends ([weekStart]) while a streak is alive, or a nudge to start one. History's
     * streak doesn't break until the current week is over, so a current streak is still the run that
     * ended last week. [spoken] leaves out the emoji, for TalkBack.
     */
    fun thisWeekLine(thisWeekHasWorkout: Boolean, currentStreak: Int, weekStart: Int, spoken: Boolean = false): String = when {
        thisWeekHasWorkout -> if (spoken) DONE_LINE else "$DONE_LINE $DONE_EMOJI"
        currentStreak <= 0 -> "Lift this week to start a streak!"
        else -> "Lift by ${dayName(lastDayOfWeek(weekStart))} to keep your weekly streak going!"
    }

    /** The [Calendar] day constant of the last day of a week that starts on [weekStart]. */
    fun lastDayOfWeek(weekStart: Int): Int {
        val first = HistoryCalendar.resolveWeekStart(weekStart)
        return if (first == Calendar.SUNDAY) Calendar.SATURDAY else first - 1
    }

    /** English day name ("Saturday"), matching the rest of the tab's English text. */
    fun dayName(calendarDay: Int): String = DateFormatSymbols.getInstance(Locale.US).weekdays[calendarDay]

    /**
     * The [count] entries of [progress] closest to done (highest current / target), ties in [AwardId]
     * order. Entries without a positive, finite target and a finite current value are left out.
     */
    fun nextUp(progress: List<AwardProgress>, earned: List<EarnedAward>, unit: String, count: Int = NEXT_UP_COUNT): List<NextUp> {
        val highest = AwardBadges.highestTiers(earned)
        return progress
            .filter { it.target > 0.0 && it.target.isFinite() && it.current.isFinite() }
            .sortedWith(compareByDescending<AwardProgress> { fraction(it) }.thenBy { it.id.ordinal })
            .take(count)
            .map { row(it, AwardBadges.of(it.id, highest), unit) }
    }

    /**
     * The trophy case: one tile per award in [earned] (the engine's list, in workout order), the most
     * recently earned first. A ladder shows its highest tier reached, its endless repeats included; a badge
     * how many times it was earned. Ties (awards earned in the same workout) keep [AwardId] order. Empty
     * when nothing is earned: the tab then shows [TROPHY_CASE_EMPTY].
     */
    fun trophyCase(earned: List<EarnedAward>, unit: String): List<Trophy> {
        // Per award: its highest tier's earning and its latest earning (the engine lists workouts oldest first).
        val top = LinkedHashMap<AwardId, EarnedAward>()
        val latest = HashMap<AwardId, EarnedAward>()
        for (award in earned) {
            val shown = top[award.id]
            if (shown == null || award.tier >= shown.tier) top[award.id] = award
            latest[award.id] = award
        }
        val newestFirst = compareByDescending<AwardId> { checkNotNull(latest[it]).sessionStartMs }
            .thenByDescending { checkNotNull(latest[it]).sessionId }
            .thenBy { it.ordinal }
        return top.keys.sortedWith(newestFirst).map { id ->
            val award = checkNotNull(top[id])
            val name = AwardText.name(id)
            val isLadder = AwardCatalog.LADDERS.any { it.id == id }
            val detail: String
            val spoken: String
            if (isLadder) {
                detail = AwardText.tierLabel(award, unit)
                spoken = detail
            } else {
                // A badge's tier is its instance number, so its highest is how many times it was earned
                // (as the Badges section's "×N").
                val times = award.tier
                detail = "${AwardsCollectionModel.REPEATS_PREFIX}${grouped(times.toLong())}"
                spoken = "earned ${AwardsCollectionModel.timesSpoken(times)}"
            }
            Trophy(id, AwardBadges.of(id, award.tier), name, detail, "$name, $spoken.")
        }
    }

    /**
     * How many tiles at least [minTilePx] wide, [gapPx] apart, fit across [widthPx] (the trophy case's
     * grid, [AwardTileGrid]); always at least 1, so a narrow screen still shows one column.
     */
    fun gridColumns(widthPx: Int, minTilePx: Int, gapPx: Int): Int =
        if (minTilePx <= 0) 1 else ((widthPx + gapPx) / (minTilePx + gapPx)).coerceAtLeast(1)

    /** current / target, clamped to 0..1. */
    fun fraction(p: AwardProgress): Float = (p.current / p.target).coerceIn(0.0, 1.0).toFloat()

    private fun row(p: AwardProgress, badge: AwardBadge, unit: String): NextUp {
        val name = AwardText.name(p.id)
        val progressText = progressText(p, unit)
        val points = nextPoints(p)
        val pointsText = points?.let { AwardText.pointsText(it) }.orEmpty()
        val spoken = progressText(p, unit, SPOKEN_SEPARATOR)
        val description = if (points == null) "$name: $spoken" else "$name: $spoken, next award ${grouped(points.toLong())} points"
        return NextUp(p.id, badge, name, progressText, pointsText, fraction(p), description)
    }

    /**
     * "current / target" ([separator] between). Weights show in [unit], the target with [AwardText]'s
     * own label so it matches the award. Total weight's current value is rounded down to a whole lb/kg;
     * Heavy hitter's is shown as [heaviestText] does. Counts are whole numbers.
     */
    fun progressText(p: AwardProgress, unit: String, separator: String = SEPARATOR): String = when (p.id) {
        AwardId.TOTAL_WEIGHT -> {
            val target = AwardText.weightLabel(p.target.toLong(), unit)
            "${grouped(floor(toUnit(p.current, unit)).toLong())}$separator$target"
        }
        AwardId.HEAVY_HITTER -> {
            val target = AwardText.weightLabel(p.target.toLong(), unit)
            "${heaviestText(p.current, p.target, unit, target)}$separator$target"
        }
        AwardId.WORKOUTS, AwardId.WEEKLY_STREAK, AwardId.PRS_SET, AwardId.EXERCISES_TRIED, AwardId.REPS,
        AwardId.PR_HAUL, AwardId.BIG_DAY, AwardId.WORK_IN, AwardId.FULL_BODY_WEEK, AwardId.COMEBACK,
        AwardId.STRONG_WEEK, AwardId.MODE_EXPLORER, AwardId.NEW_HIGH, AwardId.LEVEL_UP, AwardId.ANNIVERSARY ->
            "${grouped(floor(p.current).toLong())}$separator${grouped(p.target.toLong())}"
    }

    /**
     * Points of the award [p] leads to: the ladder tier whose threshold is the target, or the badge's
     * points; null when the target isn't one of the ladder's thresholds.
     */
    fun nextPoints(p: AwardProgress): Int? {
        val ladder = AwardCatalog.LADDERS.firstOrNull { it.id == p.id } ?: return AwardCatalog.badgePoints(p.id)
        val target = p.target.toLong()
        var tier = 1
        while (true) {
            val threshold = ladder.thresholdOf(tier) ?: return null
            if (threshold == target) return ladder.pointsOf(tier)
            if (threshold > target) return null
            tier++
        }
    }

    /** The key for a load at [nowMs]. */
    fun loadKey(lifterId: String, storedWeekStart: Int?, unit: String, nowMs: Long, tz: TimeZone): LoadKey =
        LoadKey(lifterId, HistoryCalendar.resolveWeekStart(storedWeekStart), unit, HistoryCalendar.dayKey(nowMs, tz), tz.id)

    /** The start of the local day after [nowMs]'s day, from the calendar (a DST day isn't 24 h long). */
    fun nextDayStartMs(nowMs: Long, tz: TimeZone): Long {
        val c = Calendar.getInstance(tz, Locale.US).apply {
            timeInMillis = HistoryCalendar.startOfDay(nowMs, tz)
            add(Calendar.DAY_OF_MONTH, 1)
        }
        return HistoryCalendar.startOfDay(c.timeInMillis, tz)
    }

    /**
     * Whether a result read at [loadedAtMs] with [loaded] must be read again at [nowMs]: its key
     * differs from [current], it is [RESULT_MAX_AGE_MS] old, or the clock has stepped back before the
     * read. Week-based awards count only workouts started by "now" ([com.swonal.kiosk.achievements.AwardEngine]),
     * so a workout stamped ahead by a skewed clock becomes eligible mid-day with no set, key or day
     * change; the age limit shows it within the hour.
     */
    fun isStale(loaded: LoadKey?, loadedAtMs: Long, current: LoadKey, nowMs: Long): Boolean =
        loaded != current || nowMs < loadedAtMs || nowMs - loadedAtMs >= RESULT_MAX_AGE_MS

    /**
     * How long to wait before the next check: until just after local midnight or just after the result
     * read at [loadedAtMs] expires ([isStale]), whichever is first, and at most an hour. Where a DST
     * fall-back steps the clock back past midnight (America/St_Johns, 2010-11-07 00:01 → 23:01 the day
     * before), the next midnight's first occurrence is already past: check again within
     * [PAST_MIDNIGHT_WAIT_MS] until the day really changes.
     */
    fun reloadWaitMs(nowMs: Long, tz: TimeZone, loadedAtMs: Long): Long {
        val untilMidnight = nextDayStartMs(nowMs, tz) - nowMs
        val dayWait = if (untilMidnight <= 0L) {
            PAST_MIDNIGHT_WAIT_MS
        } else {
            untilMidnight.coerceIn(MIN_RELOAD_WAIT_MS, MAX_RELOAD_WAIT_MS) + BOUNDARY_SLACK_MS
        }
        val untilExpiry = loadedAtMs + RESULT_MAX_AGE_MS - nowMs
        // No upper bound needed: dayWait is never above an hour, and the smaller one wins.
        val expiryWait = untilExpiry.coerceAtLeast(MIN_RELOAD_WAIT_MS) + BOUNDARY_SLACK_MS
        return minOf(dayWait, expiryWait)
    }

    fun weeks(n: Int): String = if (n == 1) "1 week" else "${grouped(n.toLong())} weeks"

    private fun toUnit(lb: Double, unit: String): Double = if (Units.isKg(unit)) lb * Units.LB_TO_KG else lb

    /**
     * The heaviest set as the rest of the app shows it ([Units.formatCompactWeight]: 0.5 kg steps for
     * kg), so a set dialled at 45 kg reads "45". When that rounded value would log the target on the
     * dial ([Units.parseDisplayWeightToLb]), e.g. 149.5 lb read in kg rounds to the "68 kg" label, it
     * is rounded down to 0.1 instead ("67.8"), and kept under [targetLabel]'s number: a weight
     * logged off the dial (e.g. 149.95 lb from sync, 68.02 kg) can be within 0.1 kg of a kg label
     * that is itself just under the exact threshold ("68 kg" for 150 lb = 68.04 kg), and shows as
     * "67.9". Below a tier, the shown value is always below the target's own number.
     */
    private fun heaviestText(lb: Double, targetLb: Double, unit: String, targetLabel: String): String {
        val dialLb = Units.parseDisplayWeightToLb(Units.formatDisplayWeight(lb, unit), unit, UNCLAMPED)
        if (dialLb + AwardCatalog.EPS < targetLb) return Units.formatCompactWeight(lb, unit)
        val tenths = floor(toUnit(lb, unit) * TENTHS + AwardCatalog.EPS) / TENTHS
        val labelValue = targetLabel.substringBefore(' ').replace(",", "").toDoubleOrNull()
        val shown = if (labelValue != null && tenths + AwardCatalog.EPS >= labelValue) {
            (Math.round(labelValue * TENTHS) - 1) / TENTHS
        } else {
            tenths
        }
        return String.format(Locale.US, "%.1f", shown).removeSuffix(".0")
    }

    /** The dial's display → lb conversion without the machine's limits (a threshold can be any value). */
    private val UNCLAMPED = WeightLimits(minLb = 0.0, maxLb = Double.MAX_VALUE)

    private const val TENTHS = 10.0

    /** The status line once this week has a workout, as TalkBack reads it… */
    private const val DONE_LINE = "You've lifted this week. Great work!"

    /** …and the flexed biceps (U+1F4AA) shown after it. */
    private const val DONE_EMOJI = "💪"

    /** Between the current value and the target on screen ("7 / 10")… */
    private const val SEPARATOR = " / "

    /** …and as TalkBack reads it ("7 of 10"). */
    private const val SPOKEN_SEPARATOR = " of "

    private fun grouped(n: Long): String = String.format(Locale.US, "%,d", n)
}
