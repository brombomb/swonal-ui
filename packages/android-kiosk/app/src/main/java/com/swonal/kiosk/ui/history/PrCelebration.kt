package com.swonal.kiosk.ui.history

import com.swonal.kiosk.model.PrHit
import com.swonal.kiosk.model.Units
import java.util.Locale
import kotlin.math.abs

/**
 * What the kiosk shows right after a set is logged (docs/history-design.md §14), decided from the PR
 * log's verdict on that set. Pure logic: no Android types, so it is covered by JVM tests. The
 * overlay that draws it is [PrCelebrationOverlay].
 *
 * The message never names the mode (Spotter, Eccentric, ...): a PR counts from any mode, and the
 * celebration is about the lift, not how it was loaded.
 */
object PrCelebration {

    sealed interface Event {
        /** Spoken / announced text (accessibility); the overlay draws the parts separately. */
        val announcement: String
        /** The lifter's accent color ("#RRGGBB"), or null for the current theme accent. */
        val accentHex: String?
    }

    /** A new best set: trophy, confetti and "New PR! Bench Press · 110 lb × 8 · +10 lb". */
    data class Celebrate(
        val headline: String,
        val detail: String,
        override val accentHex: String?
    ) : Event {
        override val announcement: String get() = "$headline $detail"
    }

    /** The lifter's first counted set of this exercise: a small note, not a celebration. */
    data class FirstTime(
        val note: String,
        override val accentHex: String?
    ) : Event {
        override val announcement: String get() = note
    }

    /**
     * One logged set, as the PR log judged it. [previousBestWeightLb] / [previousBestReps] are the best
     * set it beat (null when there was none). [lifterName] is set only in partner mode.
     */
    data class LoggedSet(
        val exerciseName: String,
        val weightLb: Double,
        val reps: Int,
        val unit: String,
        val newPr: Boolean,
        val firstTime: Boolean,
        val previousBestWeightLb: Double? = null,
        val previousBestReps: Int? = null,
        val lifterName: String? = null,
        val accentHex: String? = null
    )

    /** Null: an ordinary set, nothing to show. A PR wins over "first" if both were ever reported. */
    fun eventFor(set: LoggedSet): Event? {
        val lifter = set.lifterName?.trim()?.takeIf { it.isNotEmpty() }
        val exercise = set.exerciseName.trim().ifEmpty { "Exercise" }
        return when {
            set.newPr -> Celebrate(
                headline = if (lifter != null) "New PR for $lifter!" else "New PR!",
                detail = listOfNotNull(
                    exercise,
                    liftText(set.weightLb, set.reps, set.unit),
                    gainText(set.previousBestWeightLb, set.previousBestReps, set.weightLb, set.reps, set.unit)
                ).joinToString(SEPARATOR),
                accentHex = set.accentHex
            )
            set.firstTime -> FirstTime(
                note = (if (lifter != null) "First time for $lifter! " else "First time! ") + exercise,
                accentHex = set.accentHex
            )
            else -> null
        }
    }

    /** One PR on the post-workout summary; [lifterLabel] is set for a partner's PR (not the starter's). */
    data class SummaryLine(val hit: PrHit, val lifterLabel: String?)

    /**
     * Every PR of the workout for the post-workout summary: the starter's own first (unlabelled, like
     * the KPIs above it), then each partner's, labelled with their name, in the order they were set.
     * A hit with no lifter (older saved state) counts as the starter's.
     */
    fun summaryLines(hits: List<PrHit>, starterUserId: String): List<SummaryLine> {
        val (own, partners) = hits.partition { it.userId.isEmpty() || it.userId == starterUserId }
        return own.map { SummaryLine(it, null) } +
            partners.groupBy { it.userId }.values.flatten().map {
                SummaryLine(it, it.lifterName?.trim()?.takeIf { n -> n.isNotEmpty() } ?: "Partner")
            }
    }

    /** "110 lb × 8"; a bodyweight set (no load) is "15 reps". */
    fun liftText(weightLb: Double, reps: Int, unit: String): String =
        if (isBodyweight(weightLb)) repsText(reps)
        else "${Units.formatCompactWeight(weightLb, unit)} ${unitLabel(unit)} × $reps"

    /**
     * How much the set beat the old best: "+10 lb" when heavier, "+2 reps" at the same weight, null when
     * there was no old best or the gain doesn't show at display precision (e.g. 1 lb in kg).
     * Weight gains are the difference of the two displayed weights, so the numbers on screen add up.
     */
    fun gainText(previousWeightLb: Double?, previousReps: Int?, weightLb: Double, reps: Int, unit: String): String? {
        if (previousWeightLb == null || previousReps == null) return null
        val shownNow = Units.formatDisplayWeight(weightLb, unit)
        val shownBefore = Units.formatDisplayWeight(previousWeightLb, unit)
        val weightGain = shownNow - shownBefore
        return when {
            weightGain > WEIGHT_EPSILON ->
                "+${formatGain(weightGain)} ${unitLabel(unit)}"
            abs(weightLb - previousWeightLb) <= WEIGHT_EPSILON && reps > previousReps ->
                "+${repsText(reps - previousReps)}"
            else -> null
        }
    }

    private fun formatGain(value: Double): String =
        String.format(Locale.US, "%.1f", value).removeSuffix(".0")

    private fun repsText(reps: Int): String = if (reps == 1) "1 rep" else "$reps reps"

    private fun unitLabel(unit: String): String = if (Units.isKg(unit)) "kg" else "lb"

    private fun isBodyweight(weightLb: Double): Boolean = weightLb <= WEIGHT_EPSILON

    const val SEPARATOR = " · "
    private const val WEIGHT_EPSILON = 1e-6

    /** Timings shared by the overlay; ~3 s for a PR, shorter for the "first time" note. */
    const val CELEBRATE_DURATION_MS = 3000L
    const val FIRST_TIME_DURATION_MS = 1800L
}
