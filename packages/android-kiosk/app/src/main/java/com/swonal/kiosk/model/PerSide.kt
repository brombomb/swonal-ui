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

    /**
     * Set numbers to show for rows with these [sides], in the order logged: 1, 2, 3..., a Side 2 right
     * after a Side 1 keeping its number.
     */
    fun setNumbers(sides: List<Int?>): List<Int> {
        var n = 0
        return sides.mapIndexed { i, side -> if (side == 2 && i > 0 && sides[i - 1] == 1) n else ++n }
    }

    /**
     * [newestFirst] with the two sides of each set as one: a Side 2 and the Side 1 logged just before it
     * become one entry with the fewer reps and the lower weight, so a set is only as strong as its weaker side.
     */
    fun mergeSides(newestFirst: List<SetLog>): List<SetLog> {
        val out = ArrayList<SetLog>()
        var i = 0
        while (i < newestFirst.size) {
            val set = newestFirst[i]
            val before = newestFirst.getOrNull(i + 1)
            if (set.side == 2 && before?.side == 1 && before.sessionId == set.sessionId) {
                out += set.copy(
                    repsCompleted = minOf(set.repsCompleted, before.repsCompleted),
                    weightLb = minOf(set.weightLb, before.weightLb)
                )
                i += 2
            } else {
                out += set
                i++
            }
        }
        return out
    }

    /** Rows of `sl` with side 1 (or 2) in a grouped query; [setCount]'s arguments. */
    const val SIDE_1_ROWS_SQL = "COALESCE(SUM(sl.side = 1), 0)"
    const val SIDE_2_ROWS_SQL = "COALESCE(SUM(sl.side = 2), 0)"

    /** [setCount] of a grouped query's set_logs rows, aliased `sl`. */
    const val SET_COUNT_SQL = "(COUNT(*) - MIN($SIDE_1_ROWS_SQL, $SIDE_2_ROWS_SQL))"
}
