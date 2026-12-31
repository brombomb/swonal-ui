package com.swonal.kiosk.model

/**
 * "Spoken Cues": decides when an exercise's cue is read aloud. Once per lifter and cue in one run of a
 * routine, on the first set. The text is the routine step's own note, else the
 * exercise's.
 *
 * [run] is the step list shown, compared by identity, so a routine started again reads its cues again. In memory
 * only. Main thread only.
 */
class ExerciseCues {

    private var run: List<RoutineStep>? = null
    private val done = HashSet<String>()

    /** The cue to read now for step [idx] of [steps], or null. It is not returned a second time. */
    fun take(steps: List<RoutineStep>, idx: Int, lifterId: String?, exercise: Exercise?): String? {
        val (key, text) = find(steps, idx, lifterId, exercise) ?: return null
        return text.takeIf { done.add(key) }
    }

    /** Whether the format of the block step [idx] starts ([RoutineCues]) is due now; true once per lifter and block. */
    fun takeFormat(steps: List<RoutineStep>, idx: Int, lifterId: String?): Boolean {
        follow(steps)
        return RoutineCues.startsBlock(steps, idx) && done.add(formatKey(steps[idx], lifterId))
    }

    private fun follow(steps: List<RoutineStep>) {
        if (run !== steps) {
            run = steps
            done.clear()
        }
    }

    private fun formatKey(step: RoutineStep, lifterId: String?) = "$lifterId|block ${step.blockIndex}"

    private fun find(
        steps: List<RoutineStep>, idx: Int, lifterId: String?, exercise: Exercise?
    ): Pair<String, String>? {
        follow(steps)
        val step = steps.getOrNull(idx) ?: return null
        if (step.setNumber != 1 || exercise == null || exercise.id != step.exerciseId) return null
        val text = textFor(step, exercise) ?: return null
        return "$lifterId|${step.exerciseId}|$text" to text
    }

    companion object {
        private val LIST_MARKER = Regex("^(?:\\d{1,2}[.)]|[-*\u2022])\\s+")
        private val MARKDOWN = Regex("[*_#`]+")

        /** What is read for [exercise], on [step] or in Free Lift (null): its name, then its cue. Null: no cue. */
        fun textFor(step: RoutineStep?, exercise: Exercise?): String? {
            if (exercise == null) return null
            val cue = sequenceOf(step?.note, exercise.notes).firstNotNullOfOrNull { spoken(it) } ?: return null
            return "${exercise.name}. $cue"
        }

        /** [raw] as sentences: a numbered or bulleted list is read as one sentence per line, without its markers. */
        internal fun spoken(raw: String?): String? = raw.orEmpty().lineSequence()
            .map { it.trim().replace(LIST_MARKER, "").replace(MARKDOWN, "").trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" ") { if (it.last() in ".!?:;,") it else "$it." }
            .ifEmpty { null }
    }
}
