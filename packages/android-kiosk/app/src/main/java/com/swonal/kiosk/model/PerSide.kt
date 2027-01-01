package com.swonal.kiosk.model

/**
 * The Free Lift side tag: which side the next Free Lift set of [exerciseId] is for (1 or 2). It
 * belongs to one exercise, so picking another starts that one at side 1 without a reset anywhere.
 */
data class FreeLiftSide(val exerciseId: String? = null, val side: Int = 1, val userId: String? = null)

/**
 * Per-side sets of one-side moves (each set done as Side 1, then Side 2; see
 * [Units.flattenTemplateBlocks]): the labels the workout screen shows and the Free Lift side tag.
 */
object PerSide {
    /** Steps per per-side set. */
    const val SIDES = 2

    /** Shown in the rest overlay while the short pause after Side 1 runs. */
    const val SWITCH_SIDES_LABEL = "SWITCH SIDES"
    const val REST_LABEL = "REST TIMER"
    const val REST_OVER_LABEL = "REST OVER"

    /**
     * Shown, until the lifter moves on, once Side 1 is logged and its step is still on screen. It never
     * says to turn the weight off: the dial's button reads WEIGHT OFF while it is off, and turns it on.
     */
    const val SIDE_1_DONE = "Side 1 done. With the weight off, switch sides, then tap Next."

    /** [SIDE_1_DONE] for the header's one narrow line. */
    const val SIDE_1_DONE_SHORT = "Side 1 done. With weight off, switch, tap Next."

    /** The routine set line: "Set 1 of 2 • Side 1 of 2 • Target 10 reps" on a per-side step. */
    fun setLine(step: RoutineStep): String {
        val side = step.side?.let { " • Side $it of $SIDES" }.orEmpty()
        return "Set ${step.setNumber} of ${step.totalSetsInItem}$side • Target ${step.targetLabel()}"
    }

    /**
     * Whether going from [from] to [to] only switches sides within one set: same item, set and load,
     * so nothing changes on the motor, but the lifter turns around or swaps hands.
     */
    fun isSideSwitch(from: RoutineStep?, to: RoutineStep?): Boolean =
        from != null && to != null && from.side == 1 && to.side == 2 &&
            from.blockIndex == to.blockIndex && from.itemIndex == to.itemIndex &&
            from.setNumber == to.setNumber && from.exerciseId == to.exerciseId

    /**
     * Whether a set logged on [side] keeps the lifter's Work-In turn: Side 1 does, so each partner does
     * both sides of a one-side set before the rotation hands over (after Side 2). Any other set rotates.
     */
    fun keepsWorkInTurn(side: Int?): Boolean = side == 1

    /** The side the Free Lift tag shows for [exerciseId]: [tag]'s side if it is that exercise's, else 1. */
    fun freeLiftSide(tag: FreeLiftSide, exerciseId: String?): Int =
        if (exerciseId != null && tag.exerciseId == exerciseId && (tag.side == 1 || tag.side == 2)) tag.side else 1

    /** The tag after a tap (or a logged set on [side]): the other side of [exerciseId]. */
    fun otherSide(exerciseId: String, side: Int): FreeLiftSide = FreeLiftSide(exerciseId, if (side == 2) 1 else 2)

    /**
     * Whether the routine builder offers the per-side pick for an item: on one-side moves, and on any
     * item already set to per side (so it can be turned off again).
     */
    fun offersPick(perSide: Boolean?, oneSideMove: Boolean): Boolean = oneSideMove || perSide == true

    /**
     * The builder's per-side pick after a tap: the other of "Both sides" and "One side". Stored as null
     * when that is what the item does anyway ([byDefault], [Units.perSideByDefault]), so it keeps
     * following the exercise.
     */
    fun togglePick(perSide: Boolean?, byDefault: Boolean): Boolean? {
        val next = !(perSide ?: byDefault)
        return if (next == byDefault) null else next
    }

    /** The builder pill's label for an item's pick. */
    fun pickLabel(perSide: Boolean?, byDefault: Boolean): String =
        if (perSide ?: byDefault) "Both sides" else "One side"

    /** The Free Lift tag's label. */
    fun freeLiftLabel(side: Int): String = "Side $side ↔"

    /**
     * How many sets logged rows with these [sides] (null = not per side) are: Side 1 and Side 2 of a set
     * are two rows but one set. A side logged alone is a set. SQL: [SET_COUNT_SQL].
     */
    fun setCount(sides: Collection<Int?>): Int = setCount(sides.size, sides.count { it == 1 }, sides.count { it == 2 })

    fun setCount(rows: Int, side1: Int, side2: Int): Int = rows - minOf(side1, side2)

    /** [setCount] of rows that span more than one [group]: a lone side never pairs with another group's. */
    fun <T> setCountPer(rows: Collection<T>, group: (T) -> Any?, side: (T) -> Int?): Int =
        rows.groupBy(group).values.sumOf { g -> setCount(g.map(side)) }

    /** [setCountPer] workout, lifter and exercise. Server twin: loggedSetCount. */
    fun loggedSetCount(logs: Collection<SetLog>): Int =
        setCountPer(logs, { Triple(it.sessionId, it.userId, it.exerciseId.ifBlank { it.exercise?.name.orEmpty() }) }, SetLog::side)

    /**
     * A logged row as far as pairing sides goes. Only rows of the same [group] pair. [blockIndex]: the routine's block
     * it was a step of; null in Free Lift and for older sets.
     */
    data class SideRow(val side: Int?, val setNumber: Int = 0, val group: Any? = null, val blockIndex: Int? = null) {
        /** Whether [other] can be this set's other side at all: a routine step's is the one of the same block and set. */
        fun mayPair(other: SideRow): Boolean = group == other.group && side != other.side &&
            (blockIndex == null && other.blockIndex == null || blockIndex == other.blockIndex && setNumber == other.setNumber)
    }

    /**
     * For each of [rows], in the order lifted, the index of its set's first row: a side and the last unpaired row
     * of the other side are one set, with the same set number first. In a routine only the two sides of one set pair
     * ([SideRow.mayPair]), so sides left over by skipping steps stay apart. Either side may be lifted first. Same
     * rule as server-app's setOfRows.
     */
    fun setOfRows(rows: List<SideRow>): IntArray {
        val setOf = IntArray(rows.size) { it }
        val waiting = ArrayList<Int>()
        rows.forEachIndexed { i, row ->
            if (row.side != 1 && row.side != 2) return@forEachIndexed
            val others = waiting.filter { row.mayPair(rows[it]) }
            val other = others.lastOrNull { rows[it].setNumber == row.setNumber } ?: others.lastOrNull()
            if (other != null) {
                waiting.remove(other)
                setOf[i] = other
            } else {
                waiting += i
            }
        }
        return setOf
    }

    /** Set numbers to show for rows with these [sides], in the order logged: 1, 2, 3..., a set's two sides sharing one. */
    fun setNumbers(sides: List<Int?>): List<Int> {
        val setOf = setOfRows(sides.map { SideRow(it) })
        val numbers = IntArray(sides.size)
        var n = 0
        for (i in sides.indices) numbers[i] = if (setOf[i] == i) ++n else numbers[setOf[i]]
        return numbers.toList()
    }

    /** How many of a lifter's latest rows of an exercise the +5 lb hint reads: its latest workout's, to pair sides. */
    const val OVERLOAD_RECENT_ROWS = 64

    private fun setsOf(newestFirst: List<SetLog>): IntArray =
        setOfRows(newestFirst.asReversed().map { SideRow(it.side, it.setNumber, it.sessionId, it.blockIndex) })

    /**
     * [newestFirst] with the two sides of each set as one, where its later side was: the fewer reps and the lower
     * weight of the two, so a set is only as strong as its weaker side.
     */
    fun mergeSides(newestFirst: List<SetLog>): List<SetLog> {
        val setOf = setsOf(newestFirst)
        val out = LinkedHashMap<Int, SetLog>()
        newestFirst.forEachIndexed { i, set ->
            val key = setOf[newestFirst.lastIndex - i]
            val later = out[key]
            out[key] = later?.copy(
                repsCompleted = minOf(later.repsCompleted, set.repsCompleted),
                weightLb = minOf(later.weightLb, set.weightLb)
            ) ?: set
        }
        return out.values.toList()
    }

    /** Whether the latest set of [newestFirst] is complete: it has no side, or both of its sides are logged. */
    fun latestSetFinished(newestFirst: List<SetLog>): Boolean {
        val side = newestFirst.firstOrNull()?.side
        if (side != 1 && side != 2) return true
        val setOf = setsOf(newestFirst)
        return setOf.last() != newestFirst.lastIndex
    }

    /** Rows of `sl` with side 1 (or 2) in a grouped query; [setCount]'s arguments. */
    const val SIDE_1_ROWS_SQL = "COALESCE(SUM(sl.side = 1), 0)"
    const val SIDE_2_ROWS_SQL = "COALESCE(SUM(sl.side = 2), 0)"

    /** [setCount] of a grouped query's set_logs rows, aliased `sl`; group by workout and exercise, then add up. */
    const val SET_COUNT_SQL = "(COUNT(*) - MIN($SIDE_1_ROWS_SQL, $SIDE_2_ROWS_SQL))"
}
