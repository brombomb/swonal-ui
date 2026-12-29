package com.swonal.kiosk.model

import java.util.Locale

/** The set logs of one workout session, as last read from the kiosk's database. */
data class SessionSets(val sessionId: String, val logs: List<SetLog>)

/** Where one routine step stands for the progress strip. */
enum class StepMark {
    /** A set is logged for it. */
    DONE,

    /** Behind the current step but no set was logged for it (stepped past with Next). */
    SKIPPED,

    /** The step on screen now. */
    CURRENT,

    /** Behind the current step while the session's set logs aren't known yet: logged or not, we can't say. */
    PASSED,

    /** Not reached yet. */
    UPCOMING
}

/** One move (block item) of the current block, with one mark per set it has. */
data class MoveProgress(
    val itemIndex: Int,
    val exerciseId: String,
    val sets: Int,
    val targetReps: Int,
    /** Index = set number - 1. A superset item with fewer sets than its partner has a shorter list. */
    val marks: List<StepMark>,
    val isCurrent: Boolean
) {
    /** Every set of this move is behind the lifter (done, skipped or passed) and it isn't the current move. */
    val isFinished: Boolean
        get() = !isCurrent && marks.none { it == StepMark.CURRENT || it == StepMark.UPCOMING }
}

/** One block of the routine, for the whole-workout bar. */
data class BlockProgress(
    val blockIndex: Int,
    val blockType: String,
    val stepCount: Int,
    /** Steps of this block that come before the current step (by position, not by logs). */
    val stepsBefore: Int,
    val isCurrent: Boolean
)

/**
 * The current step's side of a per-side set (two steps: Side 1, Side 2), and which sides are logged.
 * Null on any other step. See [RoutineProgress.sideStatus].
 */
data class SideStatus(
    /** 1 or 2: the side of the step on screen. */
    val side: Int,
    val side1Done: Boolean,
    val side2Done: Boolean,
    /**
     * Side 1 on screen is logged and Side 2 is the next step, not logged: the step is waiting for the
     * lifter to turn the weight off, switch sides and tap Next (or they came back to it with Prev).
     */
    val awaitingSwitch: Boolean
) {
    /** The side on screen is logged. */
    val currentDone: Boolean get() = if (side == 1) side1Done else side2Done

    /** "SIDE 1 OF 2", on the progress card and the header's tag. */
    val label: String get() = "SIDE $side OF ${PerSide.SIDES}"

    /** The header tag: [label], ticked once this side is logged. */
    val tag: String get() = if (currentDone) "$label ✓" else label

    /** The same facts for a screen reader. */
    val description: String
        get() = "Side $side of ${PerSide.SIDES}, side 1 " + (if (side1Done) "done" else "not done") +
            ", side 2 " + (if (side2Done) "done" else "not done") +
            if (awaitingSwitch) ". ${PerSide.SIDE_1_DONE}" else ""
}

/**
 * "Where am I in the routine", derived from the flattened steps ([Units.flattenTemplateBlocks]) and
 * the current step index. Pure: no Android, no I/O, so the strip can be tested on the JVM.
 *
 * Rounds: supersets and circuits are flattened round by round, so the current step's set number is
 * the round, out of the block's largest set count. Straight sets and warm-ups run each move's sets
 * back to back, so there the "round" is the set of the current move ([roundIsSet] = true).
 */
data class RoutineProgress(
    /** 1-based, counting only blocks that have steps. */
    val blockNumber: Int,
    val blockCount: Int,
    val blockType: String,
    val roundNumber: Int,
    val roundCount: Int,
    /** True for straight sets / warm-ups: [roundNumber] is "set N of [roundCount]" of the current move. */
    val roundIsSet: Boolean,
    /** 1-based. */
    val stepNumber: Int,
    val stepCount: Int,
    /** The current block's moves, in block order. */
    val moves: List<MoveProgress>,
    val blocks: List<BlockProgress>,
    /** The current step's side, on a per-side step. */
    val side: SideStatus? = null
) {
    val isLastStep: Boolean get() = stepNumber == stepCount

    /** Share of the routine behind the lifter (steps before the current one), 0..1. */
    val fractionBefore: Float get() = if (stepCount == 0) 0f else (stepNumber - 1).toFloat() / stepCount

    /** "ROUND 2 OF 3", or "SET 2 OF 3" for straight sets and warm-ups. */
    val roundLabel: String get() = (if (roundIsSet) "SET " else "ROUND ") + "$roundNumber OF $roundCount"

    /** The compact card's one line of text. */
    val compactLabel: String
        get() = "Block $blockNumber/$blockCount · ${if (roundIsSet) "Set" else "Round"} $roundNumber/$roundCount" +
            " · Step $stepNumber/$stepCount"

    /**
     * What a screen reader says for the card. [moveNames] holds the display names in [moves] order;
     * [withMoves] adds each move's sets, which only the full card draws.
     */
    fun description(moveNames: List<String>, withMoves: Boolean): String {
        val round = (if (roundIsSet) "set " else "round ") + "$roundNumber of $roundCount"
        val current = moves.indexOfFirst { it.isCurrent }.let { moveNames.getOrNull(it) }
        val head = "Routine progress: block $blockNumber of $blockCount, ${blockTypeLabel(blockType).lowercase(Locale.US)}, " +
            "$round, step $stepNumber of $stepCount" + (current?.let { ", now $it" } ?: "") +
            (side?.let { ". ${it.description.removeSuffix(".")}" } ?: "")
        if (!withMoves) return head
        val perMove = moves.mapIndexed { i, move ->
            val counts = listOf(
                StepMark.DONE to "done",
                StepMark.SKIPPED to "skipped",
                StepMark.PASSED to "passed",
                StepMark.CURRENT to "current",
                StepMark.UPCOMING to "to go"
            ).mapNotNull { (mark, word) ->
                move.marks.count { it == mark }.takeIf { it > 0 }?.let { "$it $word" }
            }
            "${moveNames.getOrNull(i) ?: "Move ${i + 1}"}: ${counts.joinToString(", ")}"
        }
        return head + ". Sets in this block. " + perMove.joinToString(". ")
    }

    companion object {
        /**
         * Progress at [currentIndex] (clamped into range) of [steps], or null when there is no routine.
         * [loggedSteps]: indices of steps with a logged set (see [loggedStepIndices]); null when the
         * logs aren't known yet, in which case steps before the current one are only [StepMark.PASSED].
         */
        fun from(
            steps: List<RoutineStep>,
            currentIndex: Int,
            loggedSteps: Set<Int>? = null,
            ownLoggedSteps: Set<Int>? = loggedSteps
        ): RoutineProgress? {
            if (steps.isEmpty()) return null
            val cur = currentIndex.coerceIn(0, steps.lastIndex)
            val current = steps[cur]

            fun markOf(i: Int): StepMark = when {
                i == cur -> StepMark.CURRENT
                loggedSteps == null -> if (i < cur) StepMark.PASSED else StepMark.UPCOMING
                i in loggedSteps -> StepMark.DONE
                i < cur -> StepMark.SKIPPED
                else -> StepMark.UPCOMING
            }

            // Blocks in step order. Flattening keeps a block's steps together; group by run, not by
            // index, so a block index that (oddly) reappears later still reads as its own block.
            val runs = mutableListOf<IntRange>()
            var start = 0
            for (i in 1..steps.size) {
                if (i == steps.size || steps[i].blockIndex != steps[start].blockIndex) {
                    runs += start until i
                    start = i
                }
            }
            val runIdx = runs.indexOfFirst { cur in it }
            val run = runs[runIdx]
            val blockSteps = run.map { it to steps[it] }

            val moves = blockSteps
                .groupBy { (_, s) -> s.itemIndex }
                .toSortedMap()
                .map { (itemIndex, list) ->
                    val first = list.first().second
                    val sets = list.maxOf { (_, s) -> maxOf(s.totalSetsInItem, s.setNumber) }
                    // A per-side set is two steps (Side 1, Side 2) with one set number: its mark is the
                    // pair's, CURRENT on either side, DONE only once both are.
                    val marks = list.groupBy({ (_, s) -> s.setNumber }, { (i, _) -> markOf(i) })
                        .let { bySet -> List(sets) { n -> bySet[n + 1]?.let(::combinedMark) ?: StepMark.UPCOMING } }
                    MoveProgress(
                        itemIndex = itemIndex,
                        exerciseId = first.exerciseId,
                        sets = sets,
                        targetReps = first.targetReps,
                        marks = marks,
                        isCurrent = itemIndex == current.itemIndex
                    )
                }

            val interleaved = isInterleaved(current.blockType)
            val roundCount = if (interleaved) moves.maxOf { it.sets } else current.totalSetsInItem

            return RoutineProgress(
                blockNumber = runIdx + 1,
                blockCount = runs.size,
                blockType = current.blockType,
                roundNumber = current.setNumber,
                roundCount = roundCount,
                roundIsSet = !interleaved,
                stepNumber = cur + 1,
                stepCount = steps.size,
                moves = moves,
                blocks = runs.mapIndexed { r, range ->
                    BlockProgress(
                        blockIndex = steps[range.first].blockIndex,
                        blockType = steps[range.first].blockType,
                        stepCount = range.count(),
                        stepsBefore = range.count { it < cur },
                        isCurrent = r == runIdx
                    )
                },
                side = sideStatus(steps, cur, loggedSteps, ownLoggedSteps)
            )
        }

        /**
         * The side facts of the step at [currentIndex], or null when it isn't a per-side step. A side is
         * done when [loggedSteps] holds its step (anyone's set, as for the card's marks), except Side 2 while
         * the lifter on screen is still to do it after their Side 1.
         * [SideStatus.awaitingSwitch] goes by [ownLoggedSteps], the lifter's on screen: after a lifter
         * change the step still asks them for Side 1, and another lifter's Side 2 isn't theirs.
         */
        fun sideStatus(
            steps: List<RoutineStep>,
            currentIndex: Int,
            loggedSteps: Set<Int>?,
            ownLoggedSteps: Set<Int>? = loggedSteps
        ): SideStatus? {
            val step = steps.getOrNull(currentIndex) ?: return null
            val side = step.side ?: return null
            val other = if (side == 1) currentIndex + 1 else currentIndex - 1
            val paired = if (side == 1) {
                PerSide.isSideSwitch(step, steps.getOrNull(other))
            } else {
                PerSide.isSideSwitch(steps.getOrNull(other), step)
            }
            fun done(i: Int) = loggedSteps != null && i in loggedSteps
            val here = done(currentIndex)
            val there = paired && done(other)
            fun own(i: Int) = ownLoggedSteps != null && i in ownLoggedSteps
            val awaitingSwitch = side == 1 && paired && own(currentIndex) && !own(other)
            return SideStatus(
                side = side,
                side1Done = if (side == 1) here else there,
                // Another lifter's Side 2 never shows as done while this one is asked to switch to it
                side2Done = if (side == 1) there && !awaitingSwitch else here,
                awaitingSwitch = awaitingSwitch
            )
        }

        /**
         * Widths for [count] move chips sharing [total]: equal, except that the chip at [wide] gets at
         * least [minWide] (never more than half of [total]) and the others share what is left.
         */
        fun chipWidths(total: Float, gap: Float, count: Int, wide: Int, minWide: Float): List<Float> {
            val room = total - gap * (count - 1)
            val equal = room / count
            if (wide !in 0 until count || count < 2 || equal >= minWide) return List(count) { equal }
            val big = minOf(minWide, room / 2)
            return List(count) { if (it == wide) big else (room - big) / (count - 1) }
        }

        /**
         * Which steps have a logged set among [logs] (one session's sets). A set saved with its step
         * ([SetLog.stepIndex]) counts for that step. One without (an older client) counts for the
         * first step still unclaimed with its exercise and set number, so a routine that repeats a
         * move (warm-up and work sets) is matched in order.
         */
        fun loggedStepIndices(steps: List<RoutineStep>, logs: List<SetLog>): Set<Int> {
            val out = HashSet<Int>()
            val unplaced = ArrayList<SetLog>()
            logs.forEach { log ->
                val i = log.stepIndex
                if (i != null && steps.getOrNull(i)?.exerciseId == log.exerciseId) out += i else unplaced += log
            }
            unplaced.forEach { log ->
                val i = steps.indices.firstOrNull {
                    it !in out && steps[it].exerciseId == log.exerciseId && steps[it].setNumber == log.setNumber
                }
                if (i != null) out += i
            }
            return out
        }

        /**
         * Which of [moveCount] move chips to draw when [fit] fit across the card, or [fitWithMore]
         * with a "+n" at both ends: all of them, or a window around the move at [current].
         */
        fun moveWindow(moveCount: Int, current: Int, fit: Int, fitWithMore: Int): IntRange {
            if (moveCount <= fit) return 0 until moveCount
            val count = fitWithMore.coerceIn(1, moveCount)
            val first = (current.coerceAtLeast(0) - (count - 1) / 2).coerceIn(0, moveCount - count)
            return first until first + count
        }

        /**
         * How much of the current block's bar segment, [segment] wide, is filled: [fraction] of it, at
         * least [minimum] (a round dot) and never past the segment, which a many-block routine can make
         * narrower than that.
         */
        fun fillWidth(segment: Float, minimum: Float, fraction: Float): Float =
            minOf(segment, maxOf(minimum, segment * fraction))

        /** One set's mark from its steps' (two for a per-side set): the first of these that any step has. */
        private fun combinedMark(marks: List<StepMark>): StepMark =
            listOf(StepMark.CURRENT, StepMark.SKIPPED, StepMark.PASSED, StepMark.UPCOMING, StepMark.DONE).first { it in marks }

        fun isInterleaved(blockType: String): Boolean = blockType == "SUPERSET" || blockType == "CIRCUIT"

        /** Short label for a block type ("WARM-UP", "STRAIGHT SETS", "SUPERSET", "CIRCUIT"). */
        fun blockTypeLabel(blockType: String): String = when (blockType) {
            "WARMUP" -> "WARM-UP"
            "STRAIGHT_SET" -> "STRAIGHT SETS"
            else -> blockType.replace('_', ' ')
        }
    }
}
