package com.swonal.kiosk.ui.views

import com.swonal.kiosk.model.BarWeight
import com.swonal.kiosk.model.PrAchievementDto
import com.swonal.kiosk.model.Units
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.round
import kotlin.math.roundToInt

/**
 * PR categories celebrated by the Pelotonal-style notification banner, ordered by visual priority
 * when a single set breaks multiple records simultaneously.
 */
enum class PrNotificationType(
    val wireType: String,
    val badgeLabel: String,
    val shortLabel: String,
    val priority: Int
) {
    ONE_REP_MAX("one_rep_max", "1RM PR", "1RM", 0),
    MAX_WEIGHT("max_weight", "MAX WEIGHT PR", "WEIGHT", 1),
    MAX_REPS("max_reps", "REP PR", "REPS", 2),
    SET_VOLUME("set_volume", "VOLUME PR", "VOLUME", 3);

    companion object {
        fun fromWireType(value: String?): PrNotificationType? = when (value) {
            ONE_REP_MAX.wireType -> ONE_REP_MAX
            MAX_WEIGHT.wireType -> MAX_WEIGHT
            MAX_REPS.wireType -> MAX_REPS
            SET_VOLUME.wireType -> SET_VOLUME
            else -> null
        }
    }
}

/** Pure input sample for evaluating PR achievements against prior live sets. */
data class PriorSetSample(
    val weightLb: Double,
    val repsCompleted: Int,
    val volumeLb: Double? = null
)

/** Fallback stored single-best record when no prior counted sets exist (seeded/synced PRs). */
data class StoredPrFallback(
    val maxWeightLb: Double,
    val oneRepMaxEst: Double
)

/**
 * Dual-engine parity evaluator matching `packages/server-app/src/server/services/prAchievements.ts`.
 * Evaluates 1RM, max weight, rep PR (at same or heavier weight, or overall for bodyweight), and
 * set volume PR in priority order.
 */
object PrAchievementEvaluator {
    private const val EPS = 0.05

    private fun round1(v: Double): Double = round(v * 10.0) / 10.0

    fun evaluate(
        weightLb: Double,
        repsCompleted: Int,
        volumeLb: Double? = null,
        bodyweight: Boolean = false,
        priorSets: List<PriorSetSample>,
        storedFallback: StoredPrFallback? = null
    ): List<PrAchievementDto> {
        if (repsCompleted < 1) return emptyList()
        val safeWeight = if (weightLb.isFinite() && weightLb > 0.0) weightLb else 0.0
        val isBodyweight = bodyweight || safeWeight <= 0.0

        if (isBodyweight) {
            var bestReps = 0
            var hasPrior = false
            for (s in priorSets) {
                if (s.repsCompleted >= 1) {
                    hasPrior = true
                    if (s.repsCompleted > bestReps) bestReps = s.repsCompleted
                }
            }
            if (!hasPrior) {
                return listOf(
                    PrAchievementDto(
                        type = PrNotificationType.MAX_REPS.wireType,
                        value = repsCompleted.toDouble(),
                        previousBest = null,
                        delta = null,
                        unit = "reps",
                        firstTime = true
                    )
                )
            }
            if (repsCompleted > bestReps) {
                return listOf(
                    PrAchievementDto(
                        type = PrNotificationType.MAX_REPS.wireType,
                        value = repsCompleted.toDouble(),
                        previousBest = bestReps.toDouble(),
                        delta = (repsCompleted - bestReps).toDouble(),
                        unit = "reps",
                        firstTime = false
                    )
                )
            }
            return emptyList()
        }

        val oneRepMaxEst = Units.estimateEpley1Rm(safeWeight, repsCompleted)
        val setVolume = if (volumeLb != null && volumeLb.isFinite() && volumeLb > 0.0) {
            round1(volumeLb)
        } else {
            round1(safeWeight * repsCompleted)
        }

        var hasPriorSets = false
        var best1Rm = 0.0
        var bestWeight = 0.0
        var bestReps = 0
        var bestRepsWeightLb = 0.0
        var bestVolume = 0.0

        for (s in priorSets) {
            if (s.repsCompleted < 1 || s.weightLb <= 0.0) continue
            hasPriorSets = true
            val s1Rm = Units.estimateEpley1Rm(s.weightLb, s.repsCompleted)
            val sVol = if (s.volumeLb != null && s.volumeLb.isFinite() && s.volumeLb > 0.0) {
                s.volumeLb
            } else {
                s.weightLb * s.repsCompleted
            }
            if (s1Rm > best1Rm) best1Rm = s1Rm
            if (s.weightLb > bestWeight) bestWeight = s.weightLb
            if (s.repsCompleted > bestReps || (s.repsCompleted == bestReps && s.weightLb > bestRepsWeightLb)) {
                bestReps = s.repsCompleted
                bestRepsWeightLb = s.weightLb
            }
            if (sVol > bestVolume) bestVolume = sVol
        }

        val hasStoredFallback = !hasPriorSets &&
            storedFallback != null &&
            (storedFallback.maxWeightLb > 0.0 || storedFallback.oneRepMaxEst > 0.0)

        if (!hasPriorSets && !hasStoredFallback) {
            val isMultiRep = repsCompleted > 1
            return listOf(
                PrAchievementDto(
                    type = if (isMultiRep) PrNotificationType.ONE_REP_MAX.wireType else PrNotificationType.MAX_WEIGHT.wireType,
                    value = round1(if (isMultiRep) oneRepMaxEst else safeWeight),
                    previousBest = null,
                    delta = null,
                    unit = "lb",
                    firstTime = true
                )
            )
        }

        if (hasStoredFallback && storedFallback != null) {
            best1Rm = max(best1Rm, storedFallback.oneRepMaxEst)
            bestWeight = max(bestWeight, storedFallback.maxWeightLb)
        }

        val out = ArrayList<PrAchievementDto>(4)
        if (oneRepMaxEst > best1Rm + EPS) {
            out.add(
                PrAchievementDto(
                    type = PrNotificationType.ONE_REP_MAX.wireType,
                    value = round1(oneRepMaxEst),
                    previousBest = round1(best1Rm),
                    delta = round1(oneRepMaxEst - best1Rm),
                    unit = "lb",
                    firstTime = false
                )
            )
        }
        if (safeWeight > bestWeight + EPS) {
            out.add(
                PrAchievementDto(
                    type = PrNotificationType.MAX_WEIGHT.wireType,
                    value = round1(safeWeight),
                    previousBest = round1(bestWeight),
                    delta = round1(safeWeight - bestWeight),
                    unit = "lb",
                    firstTime = false
                )
            )
        }
        if (hasPriorSets && repsCompleted > bestReps && safeWeight >= bestRepsWeightLb - EPS) {
            out.add(
                PrAchievementDto(
                    type = PrNotificationType.MAX_REPS.wireType,
                    value = repsCompleted.toDouble(),
                    previousBest = bestReps.toDouble(),
                    delta = (repsCompleted - bestReps).toDouble(),
                    unit = "reps",
                    firstTime = false
                )
            )
        }
        if (hasPriorSets && setVolume > bestVolume + EPS) {
            out.add(
                PrAchievementDto(
                    type = PrNotificationType.SET_VOLUME.wireType,
                    value = round1(setVolume),
                    previousBest = round1(bestVolume),
                    delta = round1(setVolume - bestVolume),
                    unit = "lb",
                    firstTime = false
                )
            )
        }
        return out
    }
}

/** Formatted, immutable PR celebration banner model ready for [PrNotificationBannerView]. */
data class PrNotificationItem(
    val id: String,
    val type: PrNotificationType,
    val badgeText: String,
    val secondaryBadges: List<String>,
    val exerciseName: String,
    val lifterName: String?,
    val valueText: String,
    val deltaText: String,
    val previousBestText: String?,
    val firstTime: Boolean,
    val accentHex: String?,
    val durationMs: Long = DEFAULT_DURATION_MS
) {
    companion object {
        const val DEFAULT_DURATION_MS = 5500L
    }
}

/**
 * Pure JVM formatter for Pelotonal-style PR notifications, matching
 * `packages/server-app/src/client/src/utils/prNotifications.ts`.
 */
object PrNotificationFormatter {
    private fun formatNumber(value: Double): String {
        val rounded = round(value * 10.0) / 10.0
        val nearest = round(rounded)
        return if (abs(rounded - nearest) < 0.05) {
            NumberFormat.getIntegerInstance(Locale.US).format(nearest.toLong())
        } else {
            val whole = nearest.toLong()
            val intPart = NumberFormat.getIntegerInstance(Locale.US).format(rounded.toLong())
            val frac = abs(round((rounded - rounded.toLong()) * 10.0).toInt())
            if (frac == 0) {
                NumberFormat.getIntegerInstance(Locale.US).format(whole)
            } else {
                "$intPart.$frac"
            }
        }
    }

    private fun displayMetricValue(
        rawValue: Double,
        canonicalUnit: String,
        displayUnit: String,
        barMove: Boolean
    ): Double {
        if (canonicalUnit == "reps") return round(rawValue)
        val shownLb = BarWeight.shownLb(rawValue, barMove)
        return Units.formatDisplayWeight(shownLb, displayUnit, exact = false)
    }

    private fun formatMetricWithUnit(
        value: Double,
        canonicalUnit: String,
        displayUnit: String,
        barMove: Boolean
    ): String {
        if (canonicalUnit == "reps") {
            val n = value.roundToInt()
            val formatted = NumberFormat.getIntegerInstance(Locale.US).format(n)
            return "$formatted ${if (n == 1) "rep" else "reps"}"
        }
        val unitLabel = if (Units.isKg(displayUnit)) "kg" else "lb"
        val totalPart = if (barMove) " ${BarWeight.TOTAL_WORD}" else ""
        return "${formatNumber(value)} $unitLabel$totalPart"
    }

    fun format(
        id: String,
        exerciseName: String,
        achievements: List<PrAchievementDto>,
        unit: String,
        barMove: Boolean = false,
        lifterName: String? = null,
        accentHex: String? = null,
        durationMs: Long = PrNotificationItem.DEFAULT_DURATION_MS
    ): PrNotificationItem? {
        val typed = ArrayList<Pair<PrNotificationType, PrAchievementDto>>(achievements.size)
        for (a in achievements) {
            val t = PrNotificationType.fromWireType(a.type) ?: continue
            typed.add(t to a)
        }
        if (typed.isEmpty()) return null

        typed.sortBy { it.first.priority }
        val (primaryType, primary) = typed[0]
        val isBarWeight = barMove && primary.unit == "lb"

        val displayNow = displayMetricValue(primary.value, primary.unit, unit, isBarWeight)
        val valueText = formatMetricWithUnit(displayNow, primary.unit, unit, isBarWeight)

        val deltaText: String
        val previousBestText: String?

        if (primary.firstTime) {
            deltaText = "FIRST RECORD"
            previousBestText = null
        } else if (primary.previousBest == null) {
            deltaText = "NEW PR"
            previousBestText = null
        } else {
            val displayPrev = displayMetricValue(primary.previousBest, primary.unit, unit, isBarWeight)
            val displayDelta = if (primary.unit == "reps") {
                max(0.0, round(displayNow - displayPrev))
            } else {
                max(0.0, round((displayNow - displayPrev) * 10.0) / 10.0)
            }
            deltaText = if (displayDelta > 0.0) {
                "NEW PR \u00B7 +${formatMetricWithUnit(displayDelta, primary.unit, unit, isBarWeight)}"
            } else {
                "NEW PR"
            }
            previousBestText = "Prev ${formatMetricWithUnit(displayPrev, primary.unit, unit, isBarWeight)}"
        }

        val secondaryBadges = ArrayList<String>(max(0, typed.size - 1))
        for (i in 1 until typed.size) {
            secondaryBadges.add(typed[i].first.shortLabel)
        }

        val cleanExercise = exerciseName.trim().ifEmpty { "Exercise" }
        val cleanLifter = lifterName?.trim()?.takeIf { it.isNotEmpty() }

        return PrNotificationItem(
            id = id,
            type = primaryType,
            badgeText = primaryType.badgeLabel,
            secondaryBadges = secondaryBadges,
            exerciseName = cleanExercise,
            lifterName = cleanLifter,
            valueText = valueText,
            deltaText = deltaText,
            previousBestText = previousBestText,
            firstTime = primary.firstTime,
            accentHex = accentHex,
            durationMs = durationMs
        )
    }

    /**
     * Resolves PR achievements for a logged set.
     *
     * When [prAchievements] is non-null (including an explicit empty list), it came from a
     * structured-PR-aware engine and is authoritative — never synthesize a fallback PR from
     * [newPr] / [firstTime] / [previousBestWeightLb]. Only when [prAchievements] is null
     * (omitted by an older backend) do we fall back to [buildFallbackAchievements].
     */
    fun resolveAchievements(
        prAchievements: List<PrAchievementDto>?,
        newPr: Boolean,
        firstTime: Boolean,
        weightLb: Double,
        repsCompleted: Int,
        previousBestWeightLb: Double? = null,
        previousBestReps: Int? = null
    ): List<PrAchievementDto> {
        if (prAchievements != null) return prAchievements
        if (!newPr && !firstTime) return emptyList()
        return buildFallbackAchievements(
            weightLb = weightLb,
            repsCompleted = repsCompleted,
            previousBestWeightLb = previousBestWeightLb,
            previousBestReps = previousBestReps,
            firstTime = firstTime
        )
    }

    /** Fallback when connected to an older backend that only returns `newPr = true`. */
    fun buildFallbackAchievements(
        weightLb: Double,
        repsCompleted: Int,
        previousBestWeightLb: Double? = null,
        previousBestReps: Int? = null,
        firstTime: Boolean = false
    ): List<PrAchievementDto> {
        if (repsCompleted < 1) return emptyList()
        if (weightLb <= 0.0) {
            return listOf(
                PrAchievementDto(
                    type = PrNotificationType.MAX_REPS.wireType,
                    value = repsCompleted.toDouble(),
                    previousBest = if (firstTime) null else previousBestReps?.toDouble(),
                    delta = if (!firstTime && previousBestReps != null && repsCompleted > previousBestReps) {
                        (repsCompleted - previousBestReps).toDouble()
                    } else null,
                    unit = "reps",
                    firstTime = firstTime
                )
            )
        }
        val est1Rm = round(Units.estimateEpley1Rm(weightLb, repsCompleted) * 10.0) / 10.0
        val prev1Rm = if (previousBestWeightLb != null && previousBestReps != null && previousBestWeightLb > 0.0 && previousBestReps > 0) {
            round(Units.estimateEpley1Rm(previousBestWeightLb, previousBestReps) * 10.0) / 10.0
        } else null
        if (firstTime) {
            return listOf(
                PrAchievementDto(
                    type = if (repsCompleted > 1) PrNotificationType.ONE_REP_MAX.wireType else PrNotificationType.MAX_WEIGHT.wireType,
                    value = if (repsCompleted > 1) est1Rm else weightLb,
                    previousBest = null,
                    delta = null,
                    unit = "lb",
                    firstTime = true
                )
            )
        }
        if (previousBestWeightLb != null && previousBestWeightLb > 0.0) {
            val out = ArrayList<PrAchievementDto>(2)
            if (prev1Rm != null && est1Rm > prev1Rm + 0.05) {
                out.add(
                    PrAchievementDto(
                        type = PrNotificationType.ONE_REP_MAX.wireType,
                        value = est1Rm,
                        previousBest = prev1Rm,
                        delta = round((est1Rm - prev1Rm) * 10.0) / 10.0,
                        unit = "lb",
                        firstTime = false
                    )
                )
            }
            if (weightLb > previousBestWeightLb + 0.05) {
                out.add(
                    PrAchievementDto(
                        type = PrNotificationType.MAX_WEIGHT.wireType,
                        value = weightLb,
                        previousBest = previousBestWeightLb,
                        delta = round((weightLb - previousBestWeightLb) * 10.0) / 10.0,
                        unit = "lb",
                        firstTime = false
                    )
                )
            }
            if (out.isNotEmpty()) return out
        }
        return listOf(
            PrAchievementDto(
                type = if (repsCompleted > 1) PrNotificationType.ONE_REP_MAX.wireType else PrNotificationType.MAX_WEIGHT.wireType,
                value = if (repsCompleted > 1) est1Rm else weightLb,
                previousBest = null,
                delta = null,
                unit = "lb",
                firstTime = false
            )
        )
    }
}

/**
 * Pure FIFO queue for PR notifications with bounded ID deduplication, auto-dismiss / tap-to-dismiss
 * promotion, and auth-lock clearing.
 */
class PrNotificationQueue(private val maxSeenIds: Int = 64) {
    var active: PrNotificationItem? = null
        private set

    private val pending = ArrayList<PrNotificationItem>()
    private val seenIds = ArrayList<String>()

    val queuedCount: Int get() = pending.size

    /**
     * Enqueues [item] if its [PrNotificationItem.id] has not been seen recently.
     * Returns true if [item] became the newly active notification immediately.
     */
    fun enqueue(item: PrNotificationItem): Boolean {
        if (seenIds.contains(item.id)) return false
        seenIds.add(item.id)
        if (seenIds.size > maxSeenIds) {
            seenIds.removeAt(0)
        }
        if (active == null) {
            active = item
            return true
        }
        pending.add(item)
        return false
    }

    /**
     * Dismisses the current active notification and promotes the next queued item, if any.
     * Returns the newly active notification, or null if the queue is now empty.
     */
    fun dismissCurrent(): PrNotificationItem? {
        if (pending.isEmpty()) {
            active = null
            return null
        }
        active = pending.removeAt(0)
        return active
    }

    /** Clears active and pending notifications (e.g. on auth lock) while preserving deduplication. */
    fun clearAll() {
        active = null
        pending.clear()
    }
}
