package com.swonal.kiosk.achievements

import com.swonal.kiosk.db.history.HistoryRules

/**
 * Every achievements number in one place: ladder tiers, points and badge rules. Weights are in pounds
 * (the storage unit); labels convert at display time. Nothing here is stored, so changing a number
 * re-derives every lifter's awards the next time they are computed.
 */
object AwardCatalog {

    /**
     * A ladder of [tierCount] fixed tiers: tier `t` (1-based) is reached at `thresholds[t - 1]` and is
     * worth `points[t - 1]`. After the top tier, an [endlessStep] ladder repeats every [endlessStep] for
     * [repeatPoints] each, up to [MAX_ENDLESS_REPEATS] repeats; a ladder has both [endlessStep] and
     * [repeatPoints] or neither. The two arrays are copied and validated on construction and never
     * exposed, so no caller can change the catalog; read it with [thresholdOf] and [pointsOf].
     *
     * The catalog pays a repeat at the top tier's rate: `repeatPoints / endlessStep` equals the top tier's
     * points over its gap from the tier below (checked by `AwardEngineTest`).
     */
    class Ladder(
        val id: AwardId,
        thresholds: LongArray,
        points: IntArray,
        val endlessStep: Long?,
        /** Points for each endless repeat; set exactly when [endlessStep] is. */
        val repeatPoints: Int?
    ) {
        private val thresholds: LongArray = thresholds.copyOf()
        private val points: IntArray = points.copyOf()

        /** Number of fixed tiers; tier `tierCount + k` is the k-th endless repeat. */
        val tierCount: Int = this.thresholds.size

        init {
            val t = this.thresholds
            val p = this.points
            require(t.isNotEmpty() && t.size == p.size) { "tiers and points must match" }
            require((1 until t.size).all { t[it] > t[it - 1] }) { "thresholds must rise" }
            require(p.all { it >= 0 }) { "points can't be negative" }
            require(endlessStep == null || endlessStep > 0) { "the endless step must be positive" }
            require((endlessStep == null) == (repeatPoints == null)) { "an endless step needs repeat points, and only it does" }
            require(repeatPoints == null || repeatPoints >= 0) { "repeat points can't be negative" }
        }

        /**
         * The threshold of [tier] (1-based; tier `tierCount + k` is the k-th endless repeat), or null
         * when the ladder has no such tier (below 1, past the top without an endless step, or past the cap).
         */
        fun thresholdOf(tier: Int): Long? {
            if (tier < 1) return null
            if (tier <= thresholds.size) return thresholds[tier - 1]
            val step = endlessStep ?: return null
            val repeat = tier - thresholds.size
            return if (repeat > MAX_ENDLESS_REPEATS) null else thresholds.last() + repeat * step
        }

        /** Points for [tier]: its own points, [repeatPoints] for an endless repeat, null when [thresholdOf] is null. */
        fun pointsOf(tier: Int): Int? = when {
            thresholdOf(tier) == null -> null
            tier <= points.size -> points[tier - 1]
            else -> repeatPoints
        }
    }

    /**
     * Guard against corrupt values (e.g. a 1e15 lb set): no ladder awards more endless repeats than this.
     * Far above anything reachable (1,000 repeats = 1 billion lb or 50 million reps).
     */
    const val MAX_ENDLESS_REPEATS = 1_000

    val TOTAL_WEIGHT = Ladder(
        AwardId.TOTAL_WEIGHT,
        longArrayOf(10_000, 100_000, 500_000, 1_000_000, 2_500_000, 5_000_000),
        intArrayOf(10, 25, 75, 100, 150, 250),
        endlessStep = 1_000_000,
        repeatPoints = 100
    )
    val WORKOUTS = Ladder(
        AwardId.WORKOUTS,
        longArrayOf(1, 10, 50, 100, 250, 500),
        intArrayOf(10, 25, 75, 100, 150, 250),
        endlessStep = 100,
        repeatPoints = 100
    )

    /** Longest run of consecutive weeks with a workout. */
    val WEEKLY_STREAK = Ladder(
        AwardId.WEEKLY_STREAK,
        longArrayOf(4, 12, 26, 52),
        intArrayOf(25, 75, 150, 250),
        endlessStep = 26,
        repeatPoints = 250
    )
    val PRS_SET = Ladder(
        AwardId.PRS_SET,
        longArrayOf(10, 50, 100, 250),
        intArrayOf(25, 75, 150, 250),
        endlessStep = 150,
        repeatPoints = 250
    )
    val EXERCISES_TRIED = Ladder(
        AwardId.EXERCISES_TRIED,
        longArrayOf(5, 15, 30, 50),
        intArrayOf(10, 25, 75, 150),
        endlessStep = null,
        repeatPoints = null
    )
    val REPS = Ladder(
        AwardId.REPS,
        longArrayOf(1_000, 10_000, 50_000, 100_000),
        intArrayOf(25, 75, 150, 250),
        endlessStep = 50_000,
        repeatPoints = 250
    )

    /** Heaviest single set (lb), bodyweight exercises and 0-rep sets excluded. */
    val HEAVY_HITTER = Ladder(
        AwardId.HEAVY_HITTER,
        longArrayOf(100, 150, 200),
        intArrayOf(25, 50, 100),
        endlessStep = null,
        repeatPoints = null
    )

    /** Every ladder, in [AwardId] declaration order (for screens that list them all). */
    val LADDERS: List<Ladder> = listOf(TOTAL_WEIGHT, WORKOUTS, WEEKLY_STREAK, PRS_SET, EXERCISES_TRIED, REPS, HEAVY_HITTER)

    // Badges.
    const val PR_HAUL_POINTS = 15
    const val BIG_DAY_POINTS = 5
    const val WORK_IN_POINTS = 50
    const val FULL_BODY_WEEK_POINTS = 15
    const val COMEBACK_POINTS = 25
    const val STRONG_WEEK_POINTS = 10
    const val MODE_EXPLORER_POINTS = 50
    const val NEW_HIGH_POINTS = 15
    const val LEVEL_UP_POINTS = 10
    const val ANNIVERSARY_POINTS = 100

    /** PR haul: this many PRs in one workout. */
    const val PR_HAUL_PRS = 3

    /** Big day: this much volume (lb) in one workout. */
    const val BIG_DAY_LB = 10_000.0

    /** Work-in: this many workouts shared with another lifter. */
    const val WORK_IN_WORKOUTS = 10

    /** Comeback: the previous workout week started at least this many days earlier (≥ 4 empty weeks between). */
    const val COMEBACK_GAP_DAYS = 35L

    /** Strong week: workouts on this many different days of one week. */
    const val STRONG_WEEK_DAYS = 2

    /** Mode explorer: a set in each of these built-in modes (stored lowercase; experimental modes never count). */
    val EXPLORER_MODES: Set<String> = setOf("eccentric", "chains", "smart_flex", "spotter", "burnout")

    /** Full-body week: every named display group in one week (custom exercises map to Other, which doesn't count). */
    val FULL_BODY_GROUPS: Set<String> = (HistoryRules.MUSCLE_GROUP_ORDER - HistoryRules.OTHER).toSet()

    /** New high: only once the lifter has this many earlier workouts (the first ones set the bar). */
    const val NEW_HIGH_MIN_PRIOR = 5

    /** Level up: beat last time on this many different exercises in one workout. */
    const val LEVEL_UP_EXERCISES = 3

    /** Badge points by id (ladders use [Ladder.pointsOf]). */
    fun badgePoints(id: AwardId): Int = when (id) {
        AwardId.PR_HAUL -> PR_HAUL_POINTS
        AwardId.BIG_DAY -> BIG_DAY_POINTS
        AwardId.WORK_IN -> WORK_IN_POINTS
        AwardId.FULL_BODY_WEEK -> FULL_BODY_WEEK_POINTS
        AwardId.COMEBACK -> COMEBACK_POINTS
        AwardId.STRONG_WEEK -> STRONG_WEEK_POINTS
        AwardId.MODE_EXPLORER -> MODE_EXPLORER_POINTS
        AwardId.NEW_HIGH -> NEW_HIGH_POINTS
        AwardId.LEVEL_UP -> LEVEL_UP_POINTS
        AwardId.ANNIVERSARY -> ANNIVERSARY_POINTS
        AwardId.TOTAL_WEIGHT, AwardId.WORKOUTS, AwardId.WEEKLY_STREAK, AwardId.PRS_SET,
        AwardId.EXERCISES_TRIED, AwardId.REPS, AwardId.HEAVY_HITTER -> throw IllegalArgumentException("$id is a ladder")
    }

    /** Float noise allowance when a value (summed weight, heaviest set, count) is compared with a threshold. */
    internal const val EPS = 1e-6
}
