package com.swonal.kiosk.model

/**
 * What "Spoken Cues" says about a routine's format, made from its steps so it always matches them: the whole
 * workout before the first step ([intro]), and each block when it starts ([block]).
 */
object RoutineCues {

    fun startsBlock(steps: List<RoutineStep>, idx: Int): Boolean {
        val step = steps.getOrNull(idx) ?: return false
        return idx == 0 || steps[idx - 1].blockIndex != step.blockIndex
    }

    /** What to say as step [idx] comes up: empty unless it starts a block. [restOn]: the lifter's rest timer. */
    fun textsFor(
        steps: List<RoutineStep>, idx: Int, restOn: Boolean,
        exerciseOf: (String) -> Exercise?, accessoryOf: (Exercise, RoutineStep) -> String
    ): List<String> {
        if (!startsBlock(steps, idx)) return emptyList()
        val intro = if (idx == 0) intro(steps, exerciseOf, accessoryOf) else null
        return listOfNotNull(intro, block(steps, idx, restOn, exerciseOf))
    }

    /** Everything that can be read at step [idx], format then form, each as recorded on its own. */
    fun partsAt(
        steps: List<RoutineStep>, idx: Int, restOn: Boolean,
        exerciseOf: (String) -> Exercise?, accessoryOf: (Exercise, RoutineStep) -> String
    ): List<String> = textsFor(steps, idx, restOn, exerciseOf, accessoryOf) +
        listOfNotNull(steps.getOrNull(idx)?.let { ExerciseCues.textFor(it, exerciseOf(it.exerciseId)) })

    /** "This workout has 5 parts and 24 sets. You'll use the ankle straps, then the handles." */
    internal fun intro(
        steps: List<RoutineStep>, exerciseOf: (String) -> Exercise?, accessoryOf: (Exercise, RoutineStep) -> String
    ): String? {
        val blocks = steps.map { it.blockIndex }.distinct().size
        if (blocks < 2) return null
        // First sets only: a superset that swaps attachments names each once, not once per round
        val attachments = steps.filter { it.setNumber == 1 }.mapNotNull { s -> exerciseOf(s.exerciseId)?.let { attachmentName(accessoryOf(it, s)) } }
            .fold(emptyList<String>()) { seen, a -> if (seen.lastOrNull() == a) seen else seen + a }
        val use = if (attachments.isEmpty()) "" else " You'll use ${attachments.joinToString(", then ")}."
        // A set done per side is two steps, and one set
        return "This workout has $blocks parts and ${steps.count { it.side != 1 }} sets.$use"
    }

    /** "Superset, 3 rounds. Goblet Squat, then Seated Cable Row, and repeat. Rest 60 seconds between sets." */
    internal fun block(steps: List<RoutineStep>, idx: Int, restOn: Boolean, exerciseOf: (String) -> Exercise?): String? {
        val first = steps[idx]
        val block = steps.drop(idx).takeWhile { it.blockIndex == first.blockIndex }
        val moves = moves(block, exerciseOf) ?: return null
        val alternates = first.blockType == "SUPERSET" || first.blockType == "CIRCUIT"
        val rounds = moves.maxOf { it.sets }
        val name = when (first.blockType) {
            "WARMUP" -> "Warm-up"
            "SUPERSET" -> "Superset"
            "CIRCUIT" -> "Circuit"
            else -> null
        }
        val body = if (alternates) {
            val order = moves.joinToString(", then ") { if (it.eachSide) "${it.name}, one side, then the other" else it.name }
            val fewer = moves.filter { it.sets < rounds }.joinToString("") { " ${it.name} only for ${count(it.sets, "round")}." }
            "$name, ${count(rounds, "round")}. $order${if (rounds > 1) ", and repeat" else ""}.$fewer"
        } else {
            val order = moves.joinToString(", then ") {
                "${count(it.sets, "set")} of ${it.name}${if (it.eachSide) " on each side" else ""}"
            }
            if (name == null) "$order." else "$name. $order."
        }
        // The last set's is the next block's setup time, when that has one
        val rests = if (steps.getOrNull(idx + block.size)?.setupSeconds?.let { it > 0 } == true) block.dropLast(1) else block
        // Side 1's is only the switch to Side 2
        val rest = rests.filter { it.side != 1 }.map { it.restSeconds }.distinct().singleOrNull()?.takeIf { restOn && it > 0 && block.size > 1 }
        return if (rest == null) body else "$body Rest $rest seconds between sets."
    }

    private class Move(val name: String, val sets: Int, val eachSide: Boolean)

    /**
     * The block's moves in order; a one-side move done per side ([RoutineStep.side]), or listed twice in a row, once per
     * side, is one. Null: one is unknown.
     */
    private fun moves(block: List<RoutineStep>, exerciseOf: (String) -> Exercise?): List<Move>? {
        val items = block.distinctBy { it.itemIndex }.sortedBy { it.itemIndex }
        val moves = ArrayList<Move>()
        var i = 0
        while (i < items.size) {
            val ex = exerciseOf(items[i].exerciseId) ?: return null
            val perSide = items[i].side != null
            val pair = items.getOrNull(i + 1)?.takeIf {
                !perSide && it.side == null && it.exerciseId == ex.id && it.totalSetsInItem == items[i].totalSetsInItem &&
                    SidesLabel.sidesOf(ex) == ExerciseFields.SIDES_ONE_SIDE
            }
            moves += Move(ex.name, items[i].totalSetsInItem, perSide || pair != null)
            i += if (pair != null) 2 else 1
        }
        return moves.ifEmpty { null }
    }

    private fun count(n: Int, what: String) = if (n == 1) "1 $what" else "$n ${what}s"

    private fun attachmentName(accessory: String): String? = when (AccessoryCatalog.normalizeOrNull(accessory)) {
        Accessories.HANDLES -> "the handles"
        Accessories.BAR -> "the bar"
        Accessories.ROPE -> "the rope"
        AccessoryCatalog.ANKLE_STRAPS -> "the ankle straps"
        else -> null
    }
}
