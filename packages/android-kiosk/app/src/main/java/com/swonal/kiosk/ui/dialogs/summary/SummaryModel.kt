package com.swonal.kiosk.ui.dialogs.summary

import com.swonal.kiosk.db.history.ExerciseHistoryRules
import com.swonal.kiosk.db.history.PrRule
import com.swonal.kiosk.model.BarWeight
import com.swonal.kiosk.model.PerSide
import com.swonal.kiosk.model.PrHit
import com.swonal.kiosk.model.SetLog
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.util.IsoTime
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.roundToLong

// The post-workout summary's numbers and text, kept free of Android views so they can be unit-tested.
// Every number is formatted with Locale.US (ASCII digits, comma grouping) whatever the device locale.

/** Longest text [writeGrouped] can write: 19 digits of Long.MAX_VALUE and their 6 commas. */
internal const val GROUPED_MAX_CHARS = 25

/** The muscle bar shows at most this many groups; past it the smallest ones are merged into [OTHER_MUSCLE]. */
internal const val MAX_MUSCLE_SEGMENTS = 5

/** A set's muscle group when its exercise has none, and the merged rest when there are too many. */
internal const val OTHER_MUSCLE = "Other"

/** The narrowest a muscle segment is drawn, in percent of the bar, so a small share stays visible. */
internal const val MIN_SEGMENT_PERCENT = 2f

/** How many Strength Score points the summary's trend line shows at most (this workout and those before). */
internal const val STRENGTH_TREND_POINTS = 7

private const val UNNAMED_EXERCISE = "Exercise"
private const val NO_BEST_SET = "—"
private const val PERCENT = 100.0

/** A set's volume as the summary totals count it (the dialog's own total uses the same rule): the stored volume, else weight × reps. */
internal fun setVolumeLb(set: SetLog): Double = set.volumeLb ?: (set.weightLb * set.repsCompleted)

/** The hero number: [volumeLb] in [unit], rounded once to a whole number; 0 when not a positive number. */
internal fun heroValue(volumeLb: Double, unit: String): Long {
    val shown = if (Units.isKg(unit)) volumeLb * Units.LB_TO_KG else volumeLb
    return if (shown.isFinite() && shown > 0.0) shown.roundToLong() else 0L
}

/**
 * Writes [value] with comma thousands ("12,480") into [out] from index 0 and returns its length. A
 * negative [value] is written as 0. Allocates nothing, so the hero's count-up can call it every frame.
 */
internal fun writeGrouped(value: Long, out: CharArray): Int {
    var rest = if (value < 0L) 0L else value
    var digits = 1
    var probe = rest
    while (probe >= 10L) {
        probe /= 10L
        digits++
    }
    val length = digits + (digits - 1) / 3
    var i = length - 1
    var written = 0
    do {
        if (written > 0 && written % 3 == 0) out[i--] = ','
        out[i--] = '0' + (rest % 10L).toInt()
        rest /= 10L
        written++
    } while (rest > 0L)
    return length
}

/** [value] with comma thousands, as [writeGrouped] writes it. */
internal fun groupedWhole(value: Long): String {
    val buffer = CharArray(GROUPED_MAX_CHARS)
    return String(buffer, 0, writeGrouped(value, buffer))
}

/** The stat strip's duration: "42:18", or "1:05:09" from an hour. */
internal fun stripDuration(totalSec: Long): String {
    val safe = totalSec.coerceAtLeast(0L)
    val hours = safe / 3600L
    val minutes = (safe % 3600L) / 60L
    val seconds = safe % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%d:%02d", minutes, seconds)
    }
}

/** [stripDuration] as TalkBack reads it: "42 minutes 18 seconds", "1 hour 5 minutes 9 seconds". */
internal fun spokenDuration(totalSec: Long): String {
    val safe = totalSec.coerceAtLeast(0L)
    val parts = listOf(safe / 3600L to "hour", (safe % 3600L) / 60L to "minute", safe % 60L to "second")
        .filter { it.first > 0L }
        .map { (n, word) -> "$n $word" + if (n == 1L) "" else "s" }
    return if (parts.isEmpty()) "0 seconds" else parts.joinToString(" ")
}

/**
 * The header's line under the routine name: "Alex · Mon, Dec 14". The date is the workout's end (its
 * start when it has none) in [tz]; a part that is missing or unreadable is left out. Null when both are.
 */
internal fun headerSubline(lifterName: String?, completedAt: String?, startedAt: String, tz: TimeZone): String? {
    val name = lifterName?.trim()?.takeIf { it.isNotEmpty() }
    val ms = IsoTime.parseUtcMs(completedAt?.takeIf { it.isNotBlank() } ?: startedAt, fallbackMs = -1L)
    val date = if (ms < 0L) null else SimpleDateFormat("EEE, MMM d", Locale.US).apply { timeZone = tz }.format(Date(ms))
    return listOfNotNull(name, date).joinToString(" · ").takeIf { it.isNotEmpty() }
}

/**
 * One muscle group's part of the bar: its rounded [percent], the [weight] its segment is drawn with, and
 * the legend's [label] ("38%", or "<1%" for a share that rounds to 0, since its segment still shows).
 */
internal data class MuscleShare(val name: String, val percent: Int, val weight: Float, val label: String)

/** The "Muscles worked" bar, largest first and a merged "Other" last. [bySets] when no set had any volume, so the split counts sets. */
internal data class MuscleSplit(val shares: List<MuscleShare>, val bySets: Boolean)

/**
 * How [sets] split across muscle groups by volume ([setVolumeLb]), or by set count when they have no
 * volume at all (bodyweight only); a split by volume leaves out groups with none. Largest first (ties keep first appearance); past [MAX_MUSCLE_SEGMENTS]
 * groups the smallest are merged into [OTHER_MUSCLE], listed last (whatever its size). Percentages sum to
 * exactly 100.
 * Null when there are no sets.
 */
internal fun muscleSplit(sets: List<SetLog>): MuscleSplit? {
    if (sets.isEmpty()) return null
    val volume = LinkedHashMap<String, Double>()
    val rows = LinkedHashMap<String, MutableList<SetLog>>()
    sets.forEach { set ->
        val group = set.exercise?.muscleGroup?.trim()?.takeIf { it.isNotEmpty() } ?: OTHER_MUSCLE
        volume[group] = (volume[group] ?: 0.0) + setVolumeLb(set).coerceAtLeast(0.0)
        rows.getOrPut(group) { mutableListOf() } += set
    }
    // The two sides of a one-side set count once, as in the SETS total.
    val count = rows.mapValues { PerSide.loggedSetCount(it.value).toDouble() }
    val bySets = volume.values.sum() <= 0.0
    // In a split by volume, a group with none (bodyweight or 0-rep sets only) has no share to show.
    val ranked = (if (bySets) count else volume).entries.map { it.key to it.value }
        .filter { bySets || it.second > 0.0 }
        .sortedByDescending { it.second }
    val shown = if (ranked.size <= MAX_MUSCLE_SEGMENTS) {
        ranked
    } else {
        val head = ranked.filter { it.first != OTHER_MUSCLE }.take(MAX_MUSCLE_SEGMENTS - 1)
        head + (OTHER_MUSCLE to (ranked.sumOf { it.second } - head.sumOf { it.second }))
    }
    val percents = roundedPercents(shown.map { it.second })
    return MuscleSplit(
        shown.mapIndexed { i, (name, _) ->
            MuscleShare(name, percents[i], percents[i].toFloat().coerceAtLeast(MIN_SEGMENT_PERCENT), if (percents[i] == 0) "<1%" else "${percents[i]}%")
        },
        bySets
    )
}

/**
 * Whole percentages of [amounts] that sum to exactly 100 (largest remainder: the floors, then one more
 * point each to the largest fractions, earlier first on a tie). All zeros when the total is not positive.
 */
internal fun roundedPercents(amounts: List<Double>): List<Int> {
    val total = amounts.sum()
    if (total <= 0.0) return amounts.map { 0 }
    val exact = amounts.map { it * PERCENT / total }
    val result = exact.map { floor(it).toInt() }.toMutableList()
    var left = PERCENT.toInt() - result.sum()
    for (i in exact.indices.sortedByDescending { exact[it] - result[it] }) {
        if (left <= 0) break
        result[i]++
        left--
    }
    return result
}

/** One row of the exercise breakdown, and what TalkBack reads for it. */
internal data class ExerciseLine(val name: String, val sets: String, val best: String, val pr: Boolean, val spoken: String)

/**
 * [sets] grouped by exercise in first-appearance order: its name, set count and best set, chosen as the
 * PR log ranks sets ([PrRule]: heaviest, then most reps; a bodyweight exercise by reps alone). [pr] when
 * one of [prHits] names the exercise. A set with no counted rep is never the best ("—" when none counts).
 * A Smart Bar move ([isBarMove] by exercise id) shows its best set as the bar total ([BarWeight]).
 */
internal fun exerciseBreakdown(
    sets: List<SetLog>,
    prHits: List<PrHit>,
    unit: String,
    isBarMove: (String) -> Boolean = { false }
): List<ExerciseLine> {
    val groups = LinkedHashMap<String, MutableList<SetLog>>()
    sets.forEach { set -> groups.getOrPut(set.exerciseId.ifBlank { set.exercise?.name.orEmpty() }) { ArrayList() }.add(set) }
    val prNames = prHits.map { it.exerciseName }.toSet()
    return groups.values.map { group ->
        val name = group.first().exercise?.name?.takeIf { it.isNotBlank() } ?: UNNAMED_EXERCISE
        val bodyweight = ExerciseHistoryRules.isBodyweight(group.first().exercise?.accessory)
        var best: PrRule.Best? = null
        group.forEach { set ->
            if (PrRule.evaluate(best, set.weightLb, set.repsCompleted, bodyweight).kind != null) {
                best = PrRule.Best(set.weightLb, set.repsCompleted)
            }
        }
        val bar = isBarMove(group.first().exerciseId)
        val bestText = best?.let { setText(BarWeight.shownLb(it.weightLb, bar), it.reps, bodyweight, unit, bar) } ?: NO_BEST_SET
        val bestSpoken = best?.let { setSpoken(BarWeight.shownLb(it.weightLb, bar), it.reps, bodyweight, unit, bar) } ?: "no counted set"
        val pr = name in prNames
        val setCount = plural(PerSide.setCount(group.map { it.side }), "set", "sets")
        ExerciseLine(name, setCount, bestText, pr, "$name, $setCount, best $bestSpoken" + if (pr) ", personal record" else "")
    }
}

/** A PR card's text (D3): the set that made the record, with the record it beat and the estimated 1RM as a detail. */
internal data class PrCardText(val name: String, val headline: String, val unitLabel: String, val detail: String?, val spoken: String)

/**
 * [hit] as a card: "155 × 6" lb with "was 150 × 6 · est. 1RM 185.8", or "15" reps with "was 12 reps" for
 * a bodyweight exercise (one of [sets] of that exercise has the bodyweight accessory), which has no 1RM.
 * "was" is the record this PR beat (D15). Every PR card has one (a first record is never a card), except
 * in a summary saved before it was kept: there it is left out. When two different weights would read
 * the same in kg's 0.5 kg steps ("71 × 5, was 71 × 6"), the card shows both to 0.1 kg (D21), as History's
 * PR log does; the breakdown keeps 0.5 kg steps, so in that case only it can read 71 where the card reads 71.2.
 * A Smart Bar move (one of [sets] of that exercise is one, [isBarMove] by exercise id) shows the bar totals
 * ([BarWeight]), the record it beat included; the 0.1 kg rule then compares the totals.
 */
internal fun prCardText(hit: PrHit, sets: List<SetLog>, unit: String, isBarMove: (String) -> Boolean = { false }): PrCardText {
    val bodyweight = sets.any { it.exercise?.name == hit.exerciseName && ExerciseHistoryRules.isBodyweight(it.exercise?.accessory) }
    val bar = sets.any { it.exercise?.name == hit.exerciseName && isBarMove(it.exerciseId) }
    val weight = BarWeight.shownLb(hit.weightLb, bar)
    // A bodyweight record is its reps, whatever weight it carried.
    val prevWeightLb = if (bodyweight) 0.0 else hit.prevWeightLb?.let { BarWeight.shownLb(it, bar) }
    val prevReps = hit.prevReps
    val beaten = if (prevWeightLb != null && prevReps != null) prevWeightLb to prevReps else null
    val exact = !bodyweight && prevWeightLb != null && prevWeightLb != weight &&
        Units.formatCompactWeight(prevWeightLb, unit) == Units.formatCompactWeight(weight, unit)
    val was = beaten?.let { (w, r) -> "was ${setText(w, r, bodyweight, unit, exact = exact)}" }
    val wasSpoken = beaten?.let { (w, r) -> ", was ${setSpoken(w, r, bodyweight, unit, bar, exact)}" }.orEmpty()
    val spoken = "${hit.exerciseName}, new personal record, ${setSpoken(weight, hit.reps, bodyweight, unit, bar, exact)}$wasSpoken"
    if (bodyweight) {
        return PrCardText(hit.exerciseName, number(hit.reps), if (hit.reps == 1) "rep" else "reps", was, spoken)
    }
    val oneRm = BarWeight.compact(hit.oneRepMaxEst, unit, bar)
    val word = if (bar) "${unitWord(unit)} ${BarWeight.TOTAL_WORD}" else unitWord(unit)
    return PrCardText(
        hit.exerciseName,
        setText(weight, hit.reps, bodyweight = false, unit = unit, exact = exact),
        word,
        listOfNotNull(was, "est. 1RM $oneRm").joinToString(" · "),
        "$spoken, estimated one rep max $oneRm $word"
    )
}

/**
 * The heart-rate zone with the most time, as "Mostly Zone 3 · 37% of the time" (zones count from 1;
 * a tie goes to the lower zone). Null when no zone has any time.
 */
internal fun dominantZoneText(zoneMs: List<Long>): String? {
    val total = zoneMs.sumOf { it.coerceAtLeast(0L) }
    if (total <= 0L) return null
    val zone = zoneMs.indices.maxByOrNull { zoneMs[it] } ?: return null
    val percent = (zoneMs[zone] * PERCENT / total).roundToInt()
    return "Mostly Zone ${zone + 1} · $percent% of the time"
}

/**
 * [values] as heights from 0 (the lowest) to 1 (the highest) for the trend line; all 0.5 when they are
 * all equal (a flat line in the middle).
 */
internal fun sparklineLevels(values: List<Int>): FloatArray {
    val low = values.minOrNull() ?: return FloatArray(0)
    val span = (values.maxOrNull() ?: low) - low
    return FloatArray(values.size) { i -> if (span == 0) 0.5f else (values[i] - low).toFloat() / span }
}

/**
 * "155 × 6" in [unit] (kg to 0.1 kg when [exact], else in 0.5 kg steps; "80 total × 6" for a bar total, [barTotal]),
 * or "15 reps" for a bodyweight exercise.
 */
private fun setText(
    weightLb: Double, reps: Int, bodyweight: Boolean, unit: String, barTotal: Boolean = false, exact: Boolean = false
): String =
    if (bodyweight) plural(reps, "rep", "reps")
    else "${Units.formatCompactWeight(weightLb, unit, exact)}${if (barTotal) " ${BarWeight.TOTAL_WORD}" else ""} × ${number(reps)}"

/** [setText] as TalkBack reads it: "155 lb for 6 reps" (no multiplication sign); "lb total" on a bar move. */
private fun setSpoken(
    weightLb: Double, reps: Int, bodyweight: Boolean, unit: String, barTotal: Boolean = false, exact: Boolean = false
): String =
    if (bodyweight) plural(reps, "rep", "reps")
    else "${Units.formatCompactWeight(weightLb, unit, exact)} ${BarWeight.unitWord(unit, barTotal)} for ${plural(reps, "rep", "reps")}"

/** "lb" or "kg". */
internal fun unitWord(unit: String): String = if (Units.isKg(unit)) "kg" else "lb"

private fun plural(n: Int, one: String, many: String): String = "${number(n)} ${if (n == 1) one else many}"

private fun number(n: Int): String = String.format(Locale.US, "%d", n)
